#!/usr/bin/env python3
"""Receive signed Submarine group traffic over Yandex Disk."""
import argparse
import base64
from datetime import datetime
import getpass
import hashlib
import json
import os
from pathlib import Path
import re
import random
import sqlite3
import struct
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zlib

from cryptography import x509
from cryptography.exceptions import InvalidSignature, InvalidTag
from cryptography.hazmat.primitives import hashes, hmac, serialization
from cryptography.hazmat.primitives.asymmetric import ec, x25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDFExpand
from meshcore_data import MSK, PingBotReplies, radiation, snapshot, weather

MAGIC = b"SubmarineBot\x01"
API = "https://cloud-api.yandex.net/v1/disk"
LIMIT = 21 * 1024 * 1024
MESSAGE_ID = re.compile(r"[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
COMMAND_FILES = ("weather", "weather_hourly", "weather_daily", "radiation", "radiation_history")
SOURCE_FILES = {"weather.json": "weather_cache.json", "radiation.json": "rad_history.json"}
BOT_VERSION = "detailed-format-12"
COMMAND_MAX_AGE_MS = 60 * 60 * 1000
PROGRESSIVE_GROUP_EPOCH = 1
SHARED_FEED_CAPABILITY = "shared-feed-v1"
SHARED_FEED_PATH = "/group-feed"
SHARED_FEED_MIN_SIZE = 10
SHARED_FEED_MAX_BYTES = 512 * 1024
HELP_TEXT = (
    "/w погода\n"
    "/wh прогноз 3ч\n"
    "/wd дни\n"
    "/rad радиация\n"
    "/radh история измерений"
)

# На роутере впишите сюда пароль, заданный при экспорте файла .sbot.
CONFIG_PASSWORD = ""


def millis():
    return int(time.time() * 1000)


def load_profile(path, password):
    with path.open("rb") as stream:
        raw = stream.read(1024 * 1024 + 128)
        if stream.read(1):
            raise ValueError("Файл бота слишком большой")
    if not raw.startswith(MAGIC) or len(raw) < len(MAGIC) + 44:
        raise ValueError("Нужен файл .sbot из Submarine Bot")
    salt, nonce, body = raw[len(MAGIC):len(MAGIC)+16], raw[len(MAGIC)+16:len(MAGIC)+28], raw[len(MAGIC)+28:]
    key = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, 600_000, 32)
    profile = json.loads(AESGCM(key).decrypt(nonce, body, MAGIC))
    if profile.get("group", {}).get("noAdminRelay"):
        raise ValueError("Этот профиль запрещает пересылку через администратора, которую использует роутер")
    return profile


def kotlin_bytes(values):
    return bytes(value & 255 for value in values)


def fingerprint(key):
    return hashlib.sha256(key.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)).hexdigest()


def checked_delegate(der, root):
    cert = x509.load_der_x509_certificate(der)
    subject = cert.subject.get_attributes_for_oid(x509.NameOID.COMMON_NAME)
    if len(subject) != 1 or subject[0].value != "Submarine Profile Transfer v1":
        raise ValueError("Неизвестный сертификат делегирования")
    now = datetime.now().astimezone()
    if not cert.not_valid_before_utc <= now <= cert.not_valid_after_utc:
        raise ValueError("Срок действия сертификата делегирования истёк")
    root.verify(cert.signature, cert.tbs_certificate_bytes, ec.ECDSA(hashes.SHA256()))
    key = cert.public_key()
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError("Неверный тип открытого ключа")
    return key


def proto_uint(data, offset):
    """Read the uint32 varints used by the cloud keyset schema."""
    value = 0
    for shift in range(0, 35, 7):
        if offset == len(data):
            break
        byte = data[offset]
        offset += 1
        value |= (byte & 127) << shift
        if byte < 128 and value <= 0xffffffff:
            return value, offset
    raise ValueError("Некорректный varint в ключе HPKE")


def proto_fields(data, schema, repeated=None):
    """Read only the fields and wire types of the Tink messages used here."""
    fields = {repeated: []} if repeated is not None else {}
    offset = 0
    while offset < len(data):
        tag, offset = proto_uint(data, offset)
        field, wire = divmod(tag, 8)
        if schema.get(field) != wire or (field in fields and field != repeated):
            raise ValueError("Неподдерживаемое поле ключа HPKE")
        value, offset = proto_uint(data, offset)
        if wire == 2:
            end = offset + value
            if end > len(data):
                raise ValueError("Неполное поле ключа HPKE")
            value, offset = data[offset:end], end
        if field == repeated:
            fields[field].append(value)
        else:
            fields[field] = value
    return fields


def read_cloud_key(data, private):
    # Tink KeyData with ASYMMETRIC_PRIVATE (2) or ASYMMETRIC_PUBLIC (3).
    key_data = proto_fields(data, {1: 2, 2: 2, 3: 0})
    key_type = b"HpkePrivateKey" if private else b"HpkePublicKey"
    if key_data.get(1) != b"type.googleapis.com/google.crypto.tink." + key_type or key_data.get(3) != (2 if private else 3):
        raise ValueError("Неподдерживаемый тип ключа Submarine. Нужен обычный ключ HPKE X25519")
    key = proto_fields(key_data.get(2, b""), {1: 0, 2: 2, 3: 2})
    public = proto_fields(key.get(2, b""), {1: 0, 2: 2, 3: 2}) if private else key
    params = proto_fields(public.get(2, b""), {1: 0, 2: 0, 3: 0})
    if key.get(1, 0) != 0 or public.get(1, 0) != 0 or params != {1: 1, 2: 1, 3: 2}:
        raise ValueError("Неподдерживаемые параметры ключа HPKE")
    public_bytes = public.get(3, b"")
    if not private:
        return x25519.X25519PublicKey.from_public_bytes(public_bytes)
    secret = x25519.X25519PrivateKey.from_private_bytes(key.get(3, b""))
    if secret.public_key().public_bytes_raw() != public_bytes:
        raise ValueError("Открытый ключ HPKE не соответствует закрытому")
    return secret


def read_cloud_keyset(data, private):
    if not 0 < len(data) <= 65536:
        raise ValueError("Недопустимый размер ключа HPKE")
    keyset = proto_fields(data, {1: 0, 2: 2}, repeated=2)
    keys, seen = {}, set()
    for encoded in keyset[2]:
        entry = proto_fields(encoded, {1: 2, 2: 0, 3: 0, 4: 0})
        key_id, status, prefix_type = entry.get(3, 0), entry.get(2), entry.get(4)
        if not key_id or key_id in seen or status not in (1, 2, 3) or prefix_type not in (1, 2, 3, 4):
            raise ValueError("Некорректная запись в наборе ключей HPKE")
        seen.add(key_id)
        if status != 1:
            if not private and 1 in entry and proto_fields(entry[1], {1: 2, 2: 2, 3: 0}).get(3) != 3:
                raise ValueError("Закрытый или неподдерживаемый ключ в открытом наборе HPKE")
            continue
        # TINK = 01 || id, LEGACY/CRUNCHY = 00 || id, RAW has no prefix.
        prefix = b"" if prefix_type == 3 else bytes([int(prefix_type == 1)]) + key_id.to_bytes(4, "big")
        keys[key_id] = (prefix, read_cloud_key(entry.get(1, b""), private))
    primary = keyset.get(1)
    if primary not in keys:
        raise ValueError("В наборе нет активного основного ключа HPKE")
    return keys[primary], tuple(keys.values())


# RFC 9180 base mode, DHKEM(X25519, HKDF-SHA256), HKDF-SHA256, AES-256-GCM.
# Tink uses contextInfo for HPKE info, empty AEAD AAD, and one record (sequence 0).
KEM_SUITE = b"KEM\x00\x20"
HPKE_SUITE = b"HPKE\x00\x20\x00\x01\x00\x02"


def labeled_extract(suite, salt, label, ikm):
    mac = hmac.HMAC(salt or bytes(32), hashes.SHA256())
    mac.update(b"HPKE-v1" + suite + label + ikm)
    return mac.finalize()


def labeled_expand(suite, prk, label, info, length):
    labeled_info = length.to_bytes(2, "big") + b"HPKE-v1" + suite + label + info
    return HKDFExpand(algorithm=hashes.SHA256(), length=length, info=labeled_info).derive(prk)


def cloud_hpke_context(dh, enc, recipient, info):
    prk = labeled_extract(KEM_SUITE, b"", b"eae_prk", dh)
    shared = labeled_expand(KEM_SUITE, prk, b"shared_secret", enc + recipient, 32)
    psk_id_hash = labeled_extract(HPKE_SUITE, b"", b"psk_id_hash", b"")
    info_hash = labeled_extract(HPKE_SUITE, b"", b"info_hash", info)
    context = b"\x00" + psk_id_hash + info_hash
    secret = labeled_extract(HPKE_SUITE, shared, b"secret", b"")
    key = labeled_expand(HPKE_SUITE, secret, b"key", context, 32)
    nonce = labeled_expand(HPKE_SUITE, secret, b"base_nonce", context, 12)
    return AESGCM(key), nonce


def cloud_encrypt(key, plaintext, info):
    prefix, recipient = key
    ephemeral = x25519.X25519PrivateKey.generate()
    enc = ephemeral.public_key().public_bytes_raw()
    aead, nonce = cloud_hpke_context(ephemeral.exchange(recipient), enc, recipient.public_bytes_raw(), info)
    return prefix + enc + aead.encrypt(nonce, plaintext, b"")


def cloud_decrypt(keys, ciphertext, info):
    # Try the matching five-byte prefix before any RAW keys.
    prefix = ciphertext[:5]
    for candidate in (prefix, b""):
        for key_prefix, recipient in keys:
            if key_prefix != candidate or len(ciphertext) < len(key_prefix) + 32 + 16:
                continue
            payload = ciphertext[len(key_prefix):]
            enc = payload[:32]
            try:
                dh = recipient.exchange(x25519.X25519PublicKey.from_public_bytes(enc))
                aead, nonce = cloud_hpke_context(dh, enc, recipient.public_key().public_bytes_raw(), info)
                return aead.decrypt(nonce, payload[32:], b"")
            except (InvalidTag, ValueError):
                continue
    raise InvalidTag("Пакет HPKE не прошёл проверку")


def proof_key(proof, root):
    if len(proof) <= 128:
        return root, proof
    magic, length = struct.unpack(">4sH", proof[:6])
    if magic != b"SMT1" or not 1 <= length <= 1536 or not 8 <= len(proof)-6-length <= 128:
        raise ValueError("Неверная подпись пакета")
    return checked_delegate(proof[6:6+length], root), proof[6+length:]


class Envelope:
    def __init__(self, profile, peer=None):
        self.own = profile["identity"]
        admin = profile["admin"] if peer is None else peer
        self.peer = admin["id"]
        self.peer_key = serialization.load_der_public_key(base64.b64decode(admin["signingKey"], validate=True))
        signer = profile["signer"]
        self.leaf = kotlin_bytes(signer["leaf"])
        root = x509.load_der_x509_certificate(kotlin_bytes(signer["root"])).public_key()
        self.signer = serialization.load_der_private_key(kotlin_bytes(signer["secret"]), password=None)
        if fingerprint(root) != self.own or fingerprint(self.peer_key) != self.peer:
            raise ValueError("Отпечаток ключа не совпадает с профилем")
        if fingerprint(checked_delegate(self.leaf, root)) != fingerprint(self.signer.public_key()):
            raise ValueError("Ключ бота не совпадает с сертификатом")
        _, self.cloud_private = read_cloud_keyset(kotlin_bytes(profile["cloud"]), private=True)
        self.cloud_public, _ = read_cloud_keyset(base64.b64decode(admin["encryptionKey"], validate=True), private=False)

    @staticmethod
    def binding(sender, recipient):
        return f"submarine-cloud-v1\n{sender}\n{recipient}".encode()

    def decrypt_bytes(self, raw):
        size = int.from_bytes(raw[:4], "big")
        if not 8 <= size <= 2048 or len(raw) <= size+4:
            raise ValueError("Неизвестный формат пакета")
        proof, ciphertext = raw[4:4+size], raw[4+size:]
        context = self.binding(self.peer, self.own)
        key, proof = proof_key(proof, self.peer_key)
        key.verify(proof, context+ciphertext, ec.ECDSA(hashes.SHA256()))
        return cloud_decrypt(self.cloud_private, ciphertext, context)

    def decode(self, raw):
        inflater = zlib.decompressobj()
        plain = inflater.decompress(self.decrypt_bytes(raw), LIMIT+1)
        if len(plain) > LIMIT or not inflater.eof or inflater.unused_data:
            raise ValueError("Некорректный размер пакета")
        return json.loads(plain)

    def encrypt_bytes(self, payload):
        context = self.binding(self.own, self.peer)
        ciphertext = cloud_encrypt(self.cloud_public, payload, context)
        signature = self.signer.sign(context+ciphertext, ec.ECDSA(hashes.SHA256()))
        proof = struct.pack(">4sH", b"SMT1", len(self.leaf)) + self.leaf + signature
        return struct.pack(">I", len(proof)) + proof + ciphertext

    def encode(self, payload):
        return self.encrypt_bytes(zlib.compress(json.dumps(payload, ensure_ascii=False).encode()))

    def decode_shared(self, raw, line_id):
        post = json.loads(raw)
        if not isinstance(post, dict) or not isinstance(post.get("tickets"), dict) or not 2 <= len(post["tickets"]) <= 100:
            raise ValueError("Некорректная общая публикация")
        sealed = post["tickets"].get(shared_ticket_tag(line_id, self.own))
        if sealed is None:
            return None
        ticket = json.loads(self.decrypt_bytes(base64.b64decode(sealed, validate=True)))
        body = base64.b64decode(post["body"], validate=True)
        if hashlib.sha256(body).hexdigest() != ticket["bodyHash"]:
            raise ValueError("Публикация изменена")
        secret = base64.b64decode(ticket["key"]["key"], validate=True)
        nonce = base64.b64decode(ticket["key"]["nonce"], validate=True)
        if len(secret) != 32 or len(nonce) != 12:
            raise ValueError("Некорректный ключ общей публикации")
        message = json.loads(AESGCM(secret).decrypt(nonce, body, shared_context(self.peer, line_id)))
        wire = json.loads(message["text"])
        row = wire.get("line")
        if (wire.get("op") != "meshLine" or not isinstance(row, dict) or row.get("id") != line_id
                or row.get("author") != self.peer or row.get("attachment") is not None
                or not MESSAGE_ID.fullmatch(ticket["event"]) or not MESSAGE_ID.fullmatch(ticket["message"])
                or type(ticket["timestamp"]) is not int or ticket["timestamp"] <= 0):
            raise ValueError("Некорректное групповое сообщение")
        event = {"id": ticket["event"], "chatId": self.own, "origin": self.peer, "messageId": ticket["message"],
                 "kind": "GROUP", "revision": 0, "timestamp": ticket["timestamp"], "text": message["text"],
                 "quote": "", "forwarded": False, "attachment": None, "targetAuthor": ""}
        return {"packet": {"name": message["name"], "status": message["status"], "event": event}}


def shared_ticket_tag(line_id, recipient):
    return hashlib.sha256(f"submarine-group-feed-ticket/v1\n{line_id}\n{recipient}".encode()).hexdigest()


def shared_context(author, line_id):
    return f"submarine-group-feed/v1\n{author}\n{line_id}".encode()


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def allowed_transfer(url):
    parsed = urllib.parse.urlsplit(url)
    host = parsed.hostname or ""
    suffixes = ("yandex.net", "yandex.ru", "yandex.com", "yandexcloud.net")
    return (parsed.scheme == "https" and parsed.port in (None, 443) and parsed.username is None
            and any(host == suffix or host.endswith("." + suffix) for suffix in suffixes))


def mailbox(sender, recipient):
    return "c-" + hashlib.sha256(f"{sender}:{recipient}".encode()).hexdigest()[:32]


class Disk:
    def __init__(self, profile, peer=None):
        self.opener = urllib.request.build_opener(NoRedirect())
        self.ready_folders = set()
        self.token = profile["token"]
        admin = profile["admin"] if peer is None else peer
        self.public = admin["diskUrl"]
        self.incoming = "/" + mailbox(admin["id"], profile["identity"])
        self.outgoing = profile["diskPath"] + "/" + mailbox(profile["identity"], admin["id"])
        if not re.fullmatch(r"app:/submarine-[0-9a-f-]{36}/c-[0-9a-f]{32}", self.outgoing):
            raise ValueError("Некорректная папка Диска")

    def api(self, endpoint, params, method="GET", private=False):
        url = API + endpoint + "?" + urllib.parse.urlencode(params)
        headers = {"Authorization": "OAuth " + self.token} if private else {}
        with self.opener.open(urllib.request.Request(url, headers=headers, method=method), timeout=15) as result:
            body = result.read(1024 * 1024 + 1)
        if len(body) > 1024 * 1024:
            raise ValueError("Ответ API слишком большой")
        return json.loads(body) if body else {}

    def transfer(self, href, data=None, limit=LIMIT+4096):
        for _ in range(4):
            if not allowed_transfer(href):
                raise ValueError("Некорректный адрес передачи Диска")
            method = "GET" if data is None else "PUT"
            try:
                with self.opener.open(urllib.request.Request(href, data=data, method=method), timeout=20) as result:
                    body = result.read(limit+1)
                    if len(body) > limit:
                        raise ValueError("Файл Диска слишком большой")
                    return body
            except urllib.error.HTTPError as error:
                if error.code not in (307, 308) and not (data is None and error.code in (301, 302, 303)):
                    raise
                href = urllib.parse.urljoin(href, error.headers.get("Location", ""))
        raise ValueError("Слишком много перенаправлений Диска")

    def listing(self, path):
        offset = 0
        while offset < 100000:
            limit = 1000 if path in (self.incoming, SHARED_FEED_PATH) else 100
            page = self.api("/public/resources", {"public_key": self.public, "path": path, "limit": limit,
                            "offset": offset, "sort": "-modified",
                            "fields": "_embedded.total,_embedded.items.name,_embedded.items.type,_embedded.items.modified"})["_embedded"]
            rows = page["items"]
            yield from rows
            offset += len(rows)
            if not rows or (offset >= page["total"] if "total" in page else len(rows) < limit):
                break

    def read_packet(self, name):
        path = self.incoming + "/" + name
        if name.endswith(".bin"):
            href = self.api("/public/resources/download", {"public_key": self.public, "path": path})["href"]
            return self.transfer(href)
        names = {row["name"] for row in self.listing(path)}
        for commit in sorted(names):
            marker = re.fullmatch(r"done_([1-9][0-9]{0,2})_([0-9a-f]{64})", commit)
            if not marker or int(marker[1]) > 100:
                continue
            checksum = marker[2]
            blocks = []
            for index in range(int(marker[1])):
                prefix = f"g{checksum[:12]}_p{index:03d}_"
                part = next((name[len(prefix):] for name in sorted(names) if name.startswith(prefix)), "")
                if not re.fullmatch(r"[A-Za-z0-9_-]{1,220}", part):
                    break
                blocks.append(part)
            if len(blocks) == int(marker[1]):
                encoded = "".join(blocks)
                raw = base64.urlsafe_b64decode(encoded + "=" * (-len(encoded) % 4))
                if len(raw) <= 16384 and hashlib.sha256(raw).hexdigest() == checksum:
                    return raw
        return None

    def read_shared(self, name):
        href = self.api("/public/resources/download", {"public_key": self.public, "path": SHARED_FEED_PATH+"/"+name})["href"]
        return self.transfer(href, limit=SHARED_FEED_MAX_BYTES)

    def send_shared(self, filename, data):
        self.send_to(self.outgoing.rsplit("/", 1)[0]+SHARED_FEED_PATH, filename, data)

    def send(self, filename, data):
        self.send_to(self.outgoing, filename, data)

    def send_to(self, folder, filename, data):
        if folder not in self.ready_folders:
            try:
                self.api("/resources", {"path": folder}, "PUT", private=True)
            except urllib.error.HTTPError as error:
                if error.code != 409:
                    raise
            self.ready_folders.add(folder)
        path = folder + "/" + filename
        try:
            href = self.api("/resources/upload", {"path": path, "overwrite": "false"}, private=True)["href"]
            self.transfer(href, data, 65536)
        except urllib.error.HTTPError as error:
            if error.code == 409 or error.code == 404:
                self.ready_folders.discard(folder)
            if error.code != 409:
                raise
            info = self.api("/resources", {"path": path, "fields": "sha256,size"}, private=True)
            if filename.startswith("ack-") and info.get("size", 0) > 0:
                return
            if info.get("sha256") != hashlib.sha256(data).hexdigest() or info.get("size") != len(data):
                raise ValueError("Пакет с этим именем уже существует") from None

    def source(self, name):
        href = self.api("/resources/download", {"path": "app:/" + name}, private=True)["href"]
        return json.loads(self.transfer(href, limit=128 * 1024))


def read_meshcore(source_dir, filename):
    return snapshot(source_dir / SOURCE_FILES[filename])[1]


def response_for(disk, definition, cache, source_dir, replies, now=None):
    source = definition["source"]
    filename, field = source["file"], source["field"]
    now = now or datetime.now(MSK)

    def load(name, interval):
        stored, refreshed = cache.get(name, (None, 0))
        try:
            if source_dir is not None:
                return read_meshcore(source_dir, name)
            if stored is None or time.monotonic()-refreshed >= interval:
                stored = disk.source(SOURCE_FILES[name])
                cache[name] = (stored, time.monotonic())
        except (OSError, ValueError, KeyError, TypeError, IndexError, OverflowError) as error:
            print(f"MeshCore: {name}: {type(error).__name__}", file=sys.stderr)
        return stored

    data = load(filename, source["refreshSeconds"])
    meshcore_format = True
    try:
        if filename == "weather.json" and field == "text":
            value = replies.current_weather(data["data"], load("radiation.json", 300), now, data.get("ts"))
        elif filename == "weather.json" and field in ("hourly_text", "daily_text"):
            value = replies.forecast(data["data"], field, now)
        elif filename == "radiation.json" and field in ("text", "history_text"):
            value = replies.radiation(data, field, now)
        else:
            meshcore_format = False
            convert = weather if filename == "weather.json" else radiation
            value = convert(data).get(field)
    except (ValueError, KeyError, TypeError, IndexError, OverflowError):
        value = None
    if not isinstance(value, str) or not value.strip():
        return {"/w": "Погода недоступна.", "/wh": "Прогноз недоступен.", "/wd": "Дневной прогноз недоступен.",
                "/rad": "Радиация недоступна.", "/radh": "Радиация недоступна."}.get(
                    definition["command"], "Данные пока недоступны")
    # Old installations may still have the original headings in their JSON templates.
    return (value if meshcore_format else definition["reply"].replace("{value}", value))[:3000]


def packet_for(profile, recipient, wire, event_id):
    event = {"id": event_id, "messageId": event_id, "origin": profile["identity"], "chatId": recipient,
             "kind": "GROUP", "timestamp": millis(), "text": json.dumps(wire, ensure_ascii=False)}
    return {"packet": {"name": profile["name"], "status": profile["status"],
                       "avatar": profile.get("avatar") or profile["icon"], "event": event}}


def send_response(profile, text, event_id, reply_to=None, relay=None):
    wire = {"op": "say", "group": profile["group"]["id"], "value": text}
    if reply_to is not None:
        wire["author"] = reply_to
    if relay is not None:
        wire["members"] = ["relay:"+peer for peer in sorted(relay)]
    return packet_for(profile, profile["admin"]["id"], wire, event_id)


def queue_response(db, envelope, profile, text, response_id, reply_to=None, relay=None):
    payload = envelope.encode(send_response(profile, text, response_id, reply_to, relay))
    db.execute("INSERT OR IGNORE INTO outbox VALUES (?,?)", (response_id+".bin", payload))


def welcome_member(db, envelope, profile, event, wire, row):
    if not (wire.get("op") == "memberEvent" and wire.get("value") == "join"
            and isinstance(row, dict) and row.get("author") and row["author"] != profile["identity"]
            and isinstance(row.get("id"), str) and MESSAGE_ID.fullmatch(row["id"])
            and isinstance(event.get("timestamp"), int) and event["timestamp"] >= profile["exportedAt"]):
        return
    response_id = str(uuid.uuid5(uuid.UUID(row["id"]), "welcome:"+profile["identity"]))
    if not db.execute("INSERT OR IGNORE INTO received VALUES (?,?)", ("welcome:"+response_id, millis())).rowcount:
        return
    name = " ".join(row["name"].split())[:80] if isinstance(row.get("name"), str) else ""
    greeting = f"👋 Добро пожаловать, {name}!" if name else "👋 Добро пожаловать в группу!"
    message = greeting + "\n\nЯ Submarine Bot. Могу показать текущую погоду, прогноз и историю измерений радиации.\n\nДля списка команд отправьте /help"
    queue_response(db, envelope, profile, message, response_id)


def peer_from_invitation(link, author):
    prefix = "submarine://invite/"
    if not isinstance(link, str) or not link.startswith(prefix) or len(link) >= 10000:
        raise ValueError("Неизвестный формат ключей группы")
    encoded = link[len(prefix):]
    invitation = json.loads(base64.b64decode(encoded + "="*(-len(encoded)%4), altchars=b"-_", validate=True))
    fields = ("version", "fingerprint", "name", "hosts", "port", "diskUrl", "signingKey", "encryptionKey", "signature")
    if not isinstance(invitation, dict) or set(invitation) != set(fields):
        raise ValueError("Некорректные поля ключей группы")
    if invitation["version"] != 2 or invitation["fingerprint"] != author or invitation["hosts"] != []:
        raise ValueError("Отпечаток участника не совпадает")
    url = urllib.parse.urlsplit(invitation["diskUrl"])
    if (url.scheme != "https" or url.netloc not in ("disk.yandex.ru", "disk.yandex.com", "disk.yandex.com.tr", "yadi.sk")
            or not url.path.startswith("/d/") or len(invitation["diskUrl"]) > 2048):
        raise ValueError("Недопустимый адрес Диска участника")
    root = serialization.load_der_public_key(base64.b64decode(invitation["signingKey"], validate=True))
    if not isinstance(root, ec.EllipticCurvePublicKey) or fingerprint(root) != author:
        raise ValueError("Ключ участника не совпадает")
    signed = {k: invitation[k] for k in fields}
    signed["signature"] = ""
    key, proof = proof_key(base64.b64decode(invitation["signature"], validate=True), root)
    key.verify(proof, json.dumps(signed, ensure_ascii=False, separators=(",", ":")).encode(), ec.ECDSA(hashes.SHA256()))
    read_cloud_keyset(base64.b64decode(invitation["encryptionKey"], validate=True), private=False)
    return {"id": author, **{k: invitation[k] for k in ("name", "diskUrl", "signingKey", "encryptionKey")}}


class GroupMesh:
    def __init__(self, profile, disk, envelope, db):
        self.profile, self.disk, self.envelope, self.db = profile, disk, envelope, db
        self.members = frozenset()
        self.channels = {}
        self.poll_cursor = 0
        self.feed_polls = {}
        saved = db.execute("SELECT value FROM setting WHERE key='direct_group'").fetchone()
        self.state = json.loads(saved[0]) if saved else {}

    @property
    def group(self):
        return self.profile["group"]

    @property
    def active(self):
        return bool(self.state.get("active") and self.members == frozenset(self.group["members"])
                    and self.state.get("ready") == self.state.get("epoch"))

    def save(self):
        self.db.execute("REPLACE INTO setting VALUES ('direct_group',?)", (json.dumps(self.state),))

    def reconcile(self):
        members = frozenset(self.group["members"])
        if members != self.members:
            if members != frozenset(self.state.get("members", [])):
                routes = {peer: route for peer, route in self.state.get("routes", {}).items() if peer in members}
                revisions = {peer: version for peer, version in self.state.get("route_versions", {}).items()
                             if peer in routes}
                ready_peers = sorted(set(self.state.get("progressive_peers", [])) & members)
                shared_peers = sorted(set(self.state.get("shared_peers", [])) & members)
                self.state = {"members": sorted(members), "routes": routes, "route_versions": revisions,
                              "membership_proof": self.state.get("membership_proof", 0),
                              "progressive_peers": ready_peers, "progressive_probes": ready_peers.copy(),
                              "shared_peers": shared_peers}
                self.channels = {peer: channel for peer, channel in self.channels.items() if peer in routes}
            self.members = members
            for peer, route in self.state.get("routes", {}).items():
                if peer in members and peer not in self.channels:
                    self.channels[peer] = (Disk(self.profile, route), Envelope(self.profile, route))
        if self.profile["identity"] not in members:
            self.save()
            return
        targets = members - {self.profile["identity"], self.profile["admin"]["id"]}
        now = millis()
        # A missing offline member should not trigger a full directory broadcast every minute.
        missing = sorted(targets - self.channels.keys())
        pending = [not bool(self.state.get("epoch")), missing]
        if self.state.get("advertise_pending") != pending:
            self.state.update(advertise_pending=pending, advertise_attempt=0)
        attempt = min(6, max(0, int(self.state.get("advertise_attempt", 0))))
        interval = min(3_600_000, 60_000 * (2 ** attempt))
        if (pending[0] or missing) and now-self.state.get("advertised", 0) >= interval:
            self.control("meshRoute", now, value=self.profile["directInvitation"], author="requestRoutes")
            self.state["advertised"] = now
            self.state["advertise_attempt"] = min(6, attempt + 1)
        epoch = self.state.get("epoch")
        if epoch and self.state.get("ready") != epoch and targets <= self.channels.keys():
            self.control("meshReady", epoch)
            self.state["ready"] = epoch
        if self.envelope is not None:
            probed = self.state.setdefault("progressive_probes", [])
            candidates = self.channels.keys() | {self.profile["admin"]["id"]}
            for peer in sorted((candidates & members) - set(probed)):
                self.probe(peer)
                probed.append(peer)
        self.save()

    def probe(self, peer, confirmed=False):
        wire = {"op": "meshRouteAck", "group": self.group["id"], "members": sorted(self.members),
                "author": "confirmed" if confirmed else "", "value": SHARED_FEED_CAPABILITY}
        event_id = str(uuid.uuid4())
        self.queue(peer, event_id, packet_for(self.profile, peer, wire, event_id))

    def receive_probe(self, sender, wire):
        if self.members != frozenset(self.group["members"]):
            self.reconcile()
        if sender not in self.members or wire.get("author", "") not in ("", "confirmed"):
            return
        peers = self.state.setdefault("progressive_peers", [])
        if sender not in peers:
            peers.append(sender)
        shared = set(self.state.get("shared_peers", []))
        if wire.get("value") == SHARED_FEED_CAPABILITY:
            shared.add(sender)
        else:
            shared.discard(sender)
        self.state["shared_peers"] = sorted(shared)
        if not wire.get("author"):
            self.probe(sender, confirmed=True)
        self.save()

    def control(self, op, version, **fields):
        wire = {"op": op, "group": self.group["id"], "members": sorted(self.members),
                "version": version, **fields}
        event_id = str(uuid.uuid4())
        self.queue(self.profile["admin"]["id"], event_id, packet_for(self.profile, self.profile["admin"]["id"], wire, event_id))

    def receive_control(self, wire):
        op = wire.get("op")
        if op not in ("meshRouteRelay", "meshRoster", "meshActive"):
            return True
        version = wire.get("version")
        members = wire.get("members")
        if (type(version) is not int or version <= 0 or not isinstance(members, list)
                or not all(isinstance(item, str) for item in members)):
            return True
        if frozenset(members) != frozenset(self.group["members"]):
            return not frozenset(members) - frozenset(self.group["members"])
        if self.members != frozenset(members):
            self.reconcile()
        if op == "meshRouteRelay":
            author = wire.get("author")
            if author not in self.members - {self.profile["identity"], self.profile["admin"]["id"]}:
                return True
            revisions = self.state.setdefault("route_versions", {})
            if version <= revisions.get(author, 0):
                return True
            try:
                route = peer_from_invitation(wire.get("value"), author)
                self.channels[author] = (Disk(self.profile, route), Envelope(self.profile, route))
            except (ValueError, KeyError, TypeError, InvalidSignature):
                return True
            self.state.setdefault("routes", {})[author] = route
            revisions[author] = version
        elif op == "meshRoster" and version >= self.group["version"] and version > self.state.get("epoch", 0):
            self.state.update(epoch=version, active=False)
        elif op == "meshActive":
            if version > self.state.get("epoch", 0):
                return False
            if version == self.state.get("epoch"):
                self.state["active"] = True
        self.save()
        return True

    def receive_membership(self, wire, sender):
        admin = self.profile["admin"]
        identity = self.profile["identity"]
        members, version = wire.get("members"), wire.get("version")
        author, status = wire.get("author"), wire.get("value", "")
        if (type(version) is not int or not self.group["version"] <= version < 2**63-2
                or version <= self.state.get("membership_proof", 0)
                or not isinstance(members, list) or not 1 <= len(members) <= 100
                or not all(isinstance(item, str) and re.fullmatch(r"[a-f0-9]{64}", item) for item in members)
                or len(set(members)) != len(members) or admin["id"] not in members
                or (sender != admin["id"] and (sender not in self.group["members"] or sender not in members))
                or (version == self.group["version"] and set(members) != set(self.group["members"]))
                or wire.get("line") is not None or not isinstance(status, str) or len(status) > 80
                or not isinstance(author, str) or "\n" not in author or len(author) > 40000):
            return
        signature, names = author.split("\n", 1)
        if not 1 <= len(signature) <= 3072 or not names:
            return
        roster = {"op": "roster", "group": self.group["id"], "value": status, "line": None,
                  "members": sorted(members), "version": version, "author": names}
        payload = b"submarine/group-membership/v1\n" + json.dumps(
            roster, ensure_ascii=False, separators=(",", ":")).encode()
        try:
            root = serialization.load_der_public_key(base64.b64decode(admin["signingKey"], validate=True))
            if not isinstance(root, ec.EllipticCurvePublicKey) or fingerprint(root) != admin["id"]:
                return
            key, proof = proof_key(base64.b64decode(signature, validate=True), root)
            key.verify(proof, payload, ec.ECDSA(hashes.SHA256()))
        except (ValueError, KeyError, TypeError, InvalidSignature):
            return
        self.group.update(version=version, members=members)
        self.state["membership_proof"] = version
        self.reconcile()
        if identity in members:
            peers = sorted(set(members) - {admin["id"]})
            position = peers.index(identity)
            for offset in range(1, min(4, len(peers))):
                recipient = peers[(position+offset) % len(peers)]
                if recipient != sender and recipient in self.channels:
                    event_id = str(uuid.uuid4())
                    self.queue(recipient, event_id, packet_for(self.profile, recipient, wire, event_id))

    def incoming_routes(self):
        peers = sorted(self.channels.items())
        if not peers:
            return []
        cursor = self.poll_cursor % len(peers)
        self.poll_cursor = (cursor+min(8, len(peers))) % len(peers)
        return (peers[cursor:] + peers[:cursor])[:8]

    def queue(self, recipient, file_id, packet):
        is_admin = recipient == self.profile["admin"]["id"]
        envelope = self.envelope if is_admin else self.channels[recipient][1]
        filename = file_id + ".bin" + ("" if is_admin else ":" + recipient)
        self.db.execute("INSERT OR IGNORE INTO outbox VALUES (?,?)", (filename, envelope.encode(packet)))

    def send(self, name, payload):
        filename, sep, peer = name.partition(":")
        if not sep:
            return self.disk.send(filename, payload)
        if peer == "feed":
            return self.disk.send_shared(filename, payload)
        if peer not in self.group["members"] or self.profile["identity"] not in self.group["members"]:
            raise ValueError("Участник больше не входит в группу")
        if peer not in self.channels:
            raise OSError("Маршрут участника пока недоступен")
        return self.channels[peer][0].send(filename, payload)

    def publish_shared(self, line_id, packets):
        body = {"text": next(iter(packets.values()))["packet"]["event"]["text"],
                "name": self.profile["name"], "status": self.profile["status"]}
        key, nonce = os.urandom(32), os.urandom(12)
        encoded_key = {"key": base64.b64encode(key).decode(), "nonce": base64.b64encode(nonce).decode()}
        encoded_body = AESGCM(key).encrypt(nonce, json.dumps(body, ensure_ascii=False).encode(),
                                           shared_context(self.profile["identity"], line_id))
        checksum = hashlib.sha256(encoded_body).hexdigest()
        tickets = {}
        for recipient, packet in packets.items():
            event = packet["packet"]["event"]
            ticket = json.dumps({"event": event["id"], "message": event["messageId"],
                                 "timestamp": event["timestamp"], "key": encoded_key, "bodyHash": checksum}).encode()
            envelope = self.envelope if recipient == self.profile["admin"]["id"] else self.channels[recipient][1]
            tickets[shared_ticket_tag(line_id, recipient)] = base64.b64encode(envelope.encrypt_bytes(ticket)).decode()
        post = json.dumps({"body": base64.b64encode(encoded_body).decode(), "tickets": tickets}).encode()
        if len(post) > SHARED_FEED_MAX_BYTES:
            return False
        self.db.execute("INSERT OR IGNORE INTO outbox VALUES (?,?)", (line_id+".bin:feed", post))
        return True

    def response(self, row, text):
        reply_id = str(uuid.uuid5(uuid.UUID(row["id"]), self.profile["identity"]))
        admin = self.profile["admin"]["id"]
        others = self.members - {self.profile["identity"]}
        direct = others if self.active else others & set(self.state.get("progressive_peers", [])) & (self.channels.keys() | {admin})
        pending = others - direct
        if pending:
            queue_response(self.db, self.envelope, self.profile, text, reply_id, reply_to=row["id"],
                           relay=pending if direct else None)
            direct = direct - {admin}
        line_id = (str(uuid.UUID(bytes=hashlib.md5((self.profile["identity"]+"/"+reply_id).encode()).digest(), version=3))
                   if not self.active else reply_id)
        reply = {"messageId": row["id"], "author": row["author"], "excerpt": row["text"][:500], "attachmentName": ""}
        wire = {"op": "meshLine", "group": self.group["id"],
                "version": self.state["epoch"] if self.active else PROGRESSIVE_GROUP_EPOCH,
                "author": row["id"], "value": json.dumps(reply, ensure_ascii=False),
                "line": {"id": line_id, "author": self.profile["identity"], "name": self.profile["name"],
                         "text": text, "time": millis()}}
        packets = {peer: packet_for(self.profile, peer, wire, reply_id) for peer in sorted(direct)}
        shared = set()
        if len(self.members) >= SHARED_FEED_MIN_SIZE:
            compatible = {peer: packet for peer, packet in packets.items() if peer in self.state.get("shared_peers", [])}
            if len(compatible) >= 2 and self.publish_shared(line_id, compatible):
                shared = set(compatible)
                packets = {peer: packet for peer, packet in packets.items() if peer not in compatible}
        for peer, packet in packets.items():
            self.queue(peer, reply_id, packet)
        # A progressive feed uses line_id, which differs from the event UUID.
        if row["author"] in shared:
            return line_id+".bin:feed"
        if row["author"] in packets and row["author"] != admin:
            return reply_id+".bin:"+row["author"]
        return reply_id+".bin"


def process(profile, disk, envelope, db, commands, cache, source_dir=None, replies=None, mesh=None, sender=None,
            shared=False):
    replies = replies if replies is not None else PingBotReplies()
    group = profile["group"]
    cutoff = max(profile["exportedAt"] - 30_000, millis() - 172_800_000)
    if shared:
        cutoff = max(cutoff, millis()-COMMAND_MAX_AGE_MS)
    with db:
        db.execute("""CREATE TABLE IF NOT EXISTS received_events(
            id TEXT PRIMARY KEY, digest TEXT NOT NULL, received_at INTEGER NOT NULL)""")
        db.execute("CREATE TABLE IF NOT EXISTS cooldown(command TEXT PRIMARY KEY,at INTEGER)")
        db.execute("""CREATE TABLE IF NOT EXISTS foreign_group_packets(
            group_id TEXT, file_id TEXT, modified INTEGER, PRIMARY KEY(group_id,file_id))""")
    candidates = []
    activity = False
    suffixes = (".bin",) if shared else (".bin", ".meta")
    for row in disk.listing(SHARED_FEED_PATH if shared else disk.incoming):
        modified = int(datetime.fromisoformat(row["modified"].replace("Z", "+00:00")).timestamp() * 1000)
        if modified < cutoff:
            # Disk returns directories before files, each sorted independently.
            if row.get("type") == "file":
                break
            continue
        name = row["name"]
        if not name.startswith("00000000-") and name.endswith(suffixes) and MESSAGE_ID.fullmatch(name.rsplit(".", 1)[0]):
            candidates.append((modified, name))
    retry_by_packet = cache.setdefault(("packet-retry", sender, shared), {})
    now = time.monotonic()
    for key, (retry_at, _) in list(retry_by_packet.items()):
        if retry_at + 120 <= now:
            del retry_by_packet[key]
    for modified, name in sorted(candidates):
        file_id = name.rsplit(".", 1)[0]
        file_key = file_id if sender is None else sender + ":" + file_id
        if shared:
            file_key = "feed:" + file_key
        if db.execute("SELECT 1 FROM received WHERE name=?", (file_key,)).fetchone():
            continue
        if db.execute("SELECT 1 FROM foreign_group_packets WHERE group_id=? AND file_id=? AND modified=?",
                      (group.get("id"), file_key, modified)).fetchone():
            continue
        retry_key = (name, modified)
        retry_at, attempts = retry_by_packet.get(retry_key, (0, 0))
        if time.monotonic() < retry_at:
            continue
        try:
            raw = disk.read_shared(name) if shared else disk.read_packet(name)
        except urllib.error.HTTPError as error:
            if error.code != 404 and not 500 <= error.code < 600:
                raise
            defer_packet_read(retry_by_packet, retry_key, attempts)
            if error.code != 404:
                raise
            continue
        except OSError:
            defer_packet_read(retry_by_packet, retry_key, attempts)
            raise
        except (ValueError, zlib.error):
            defer_packet_read(retry_by_packet, retry_key, attempts)
            continue
        if raw is None:
            defer_packet_read(retry_by_packet, retry_key, attempts)
            continue
        retry_by_packet.pop(retry_key, None)
        activity = True
        try:
            decoded = envelope.decode_shared(raw, file_id) if shared else envelope.decode(raw)
            if decoded is None:
                with db:
                    db.execute("INSERT OR IGNORE INTO received VALUES (?,?)", (file_key, millis()))
                continue
            packet = decoded.get("packet")
            event = packet.get("event") if isinstance(packet, dict) else None
        except (ValueError, KeyError, TypeError, AttributeError, InvalidSignature, InvalidTag, zlib.error):
            print("Пропущен пакет с неверной подписью или форматом", file=sys.stderr)
            continue
        event_id = event.get("id") if isinstance(event, dict) else None
        if not isinstance(event_id, str) or not MESSAGE_ID.fullmatch(event_id):
            continue
        # Android uses a name-based UUID for retries. The stable ID belongs to the authenticated event.
        if not shared and event_id != file_id and uuid.UUID(file_id).version != 3:
            continue
        wire = None
        if event.get("kind") == "GROUP":
            try:
                wire = json.loads(event["text"])
            except (KeyError, TypeError, ValueError):
                continue
            if not isinstance(wire, dict):
                continue
            if wire.get("group") != group["id"]:
                # Remember authenticated objects that belong to another group without acknowledging them.
                with db:
                    db.execute("INSERT OR REPLACE INTO foreign_group_packets VALUES (?,?,?)",
                               (group["id"], file_key, modified))
                continue
            row = wire.get("line")
            version = wire.get("version")
            if (wire.get("op") == "line" and isinstance(row, dict) and type(version) is int
                    and version > group["version"] and row.get("author") not in group["members"]
                    and isinstance(row.get("time"), int) and row["time"] >= max(profile["exportedAt"], millis()-COMMAND_MAX_AGE_MS)):
                # The administrator's roster may arrive after a new member's command.
                continue
        row = wire.get("line") if wire is not None else None
        direct = wire is not None and wire.get("op") == "meshLine"
        membership = wire is not None and wire.get("op") == "meshMembership"
        probe = wire is not None and wire.get("op") == "meshRouteAck"
        if sender is not None and not (direct or membership or probe):
            continue
        if (membership or probe) and (event.get("origin") != (sender or profile["admin"]["id"])
                           or event.get("chatId") != profile["identity"] or event.get("attachment")):
            continue
        if probe:
            members = wire.get("members")
            if (mesh is None or not isinstance(members, list) or not all(isinstance(item, str) for item in members)
                    or set(members) != set(group["members"])):
                continue
        if direct:
            author = sender or profile["admin"]["id"]
            if (mesh is None or not (mesh.active and wire.get("version") == mesh.state.get("epoch")
                    or wire.get("version") == PROGRESSIVE_GROUP_EPOCH
                    and (author in mesh.state.get("progressive_probes", [])
                         or author in mesh.state.get("progressive_peers", [])))
                    or event.get("origin") != author or event.get("chatId") != profile["identity"]
                    or not isinstance(row, dict) or row.get("author") != author
                    or not isinstance(row.get("id"), str) or not MESSAGE_ID.fullmatch(row["id"])
                    or not isinstance(row.get("text"), str) or len(row["text"]) > 3000
                    or type(row.get("time")) is not int):
                continue
        event_key = event_id if sender is None else sender + ":" + event_id
        fingerprint = hashlib.sha256(json.dumps(event, sort_keys=True, separators=(",",":")).encode()).hexdigest()
        ack_name = "ack-" + file_id + ".bin" + ("" if sender is None else ":" + sender)
        immediate = None
        with db:
            original = db.execute("SELECT digest FROM received_events WHERE id=?", (event_key,)).fetchone()
            if original:
                db.execute("INSERT OR IGNORE INTO received VALUES (?,?)", (file_key, millis()))
                if original[0] == fingerprint:
                    db.execute("INSERT OR IGNORE INTO outbox VALUES (?,?)", (ack_name,envelope.encode({"ack":event_id})))
                continue
            if event_id != file_id and db.execute("SELECT 1 FROM received WHERE name=?", (event_key,)).fetchone():
                # Legacy markers do not identify the original content.
                continue
            if sender is None and mesh is not None and wire is not None and not mesh.receive_control(wire):
                continue
            db.execute("INSERT INTO received_events VALUES (?,?,?)", (event_key,fingerprint,millis()))
            db.execute("INSERT INTO received VALUES (?,?)", (file_key, millis()))
            if wire is not None:
                if wire.get("group") == group["id"]:
                    if membership and mesh is not None:
                        mesh.receive_membership(wire, sender or profile["admin"]["id"])
                    if probe:
                        mesh.receive_probe(sender or profile["admin"]["id"], wire)
                    if sender is None and wire.get("op") == "roster" and wire.get("version", 0) > group["version"]:
                        group.update(version=wire["version"], members=wire["members"])
                    if sender is None and wire.get("op") == "delete":
                        group["members"] = []
                    if profile["identity"] not in group["members"]:
                        db.execute("DELETE FROM outbox")
                    db.execute("REPLACE INTO setting VALUES ('roster',?)", (json.dumps(group),))
                    row = wire.get("line")
                    if sender is None and profile["identity"] in group["members"]:
                        welcome_member(db, envelope, profile, event, wire, row)
                    if (profile["identity"] in group["members"] and (direct or wire.get("op") == "line") and wire.get("author") != "forwarded"
                            and isinstance(row, dict) and not row.get("attachment") and not event.get("attachment") and not row.get("system")
                            and row.get("author") != profile["identity"] and row.get("author") in group["members"]
                            and MESSAGE_ID.fullmatch(row.get("id", ""))
                            and type(row.get("time")) is int):
                        command = row.get("text", "").strip()
                        if command in ("/h", "/help."):
                            command = "/help"
                        now_ms = millis()
                        fresh = max(profile["exportedAt"], now_ms-COMMAND_MAX_AGE_MS) <= row["time"] <= now_ms+30_000
                        known_command = command == "/help" or command in commands
                        if known_command and not fresh:
                            print(f"Команда пропущена вне окна обработки, возраст {now_ms-row['time']} мс", flush=True)
                        cooldown_key = row["author"] + "/" + command
                        previous = db.execute("SELECT at FROM cooldown WHERE command=?", (cooldown_key,)).fetchone()
                        if (known_command and fresh and
                                (not previous or millis()-previous[0]>=10_000) and
                                db.execute("INSERT OR IGNORE INTO received VALUES (?,?)",
                                           ("command:"+row["id"], millis())).rowcount):
                            text = HELP_TEXT if command == "/help" else response_for(disk, commands[command], cache, source_dir, replies)
                            reply_id = str(uuid.uuid5(uuid.UUID(row["id"]), profile["identity"]))
                            if mesh is not None:
                                immediate = mesh.response(row, text)
                            else:
                                queue_response(db, envelope, profile, text, reply_id, reply_to=row["id"])
                            db.execute("REPLACE INTO cooldown VALUES (?,?)", (cooldown_key, millis()))
                            print(f"Ответ бота поставлен в очередь, возраст команды {max(0, millis()-row['time'])} мс",
                                  flush=True)
            db.execute("INSERT OR IGNORE INTO outbox VALUES (?,?)", (ack_name, envelope.encode({"ack": event_id})))
        if immediate is not None:
            # Commit the command and its reply before network I/O. Keep FIFO per destination.
            flush_outbox(mesh, db, immediate=immediate)
    if mesh is None:
        flush_outbox(disk, db)
    with db:
        cutoff = millis()-259_200_000
        db.execute("DELETE FROM received WHERE at<?", (cutoff,))
        db.execute("DELETE FROM received_events WHERE received_at<?", (cutoff,))
        db.execute("DELETE FROM foreign_group_packets WHERE modified<?", (cutoff,))
        db.execute("DELETE FROM cooldown WHERE at<?", (cutoff,))
    return activity


def defer_packet_read(retry_by_packet, key, attempts):
    attempts = min(attempts + 1, 4)
    retry_by_packet[key] = (time.monotonic() + (4 << attempts), attempts)


def flush_outbox(disk, db, immediate=None):
    with db:
        db.execute("""CREATE TABLE IF NOT EXISTS outbox_retry(
            name TEXT PRIMARY KEY, attempts INTEGER NOT NULL, retry_at INTEGER NOT NULL,
            permanent INTEGER NOT NULL DEFAULT 0)""")
        db.execute("DELETE FROM outbox_retry WHERE name != '' AND name NOT IN (SELECT name FROM outbox)")
    now = millis()
    pause = db.execute("SELECT retry_at FROM outbox_retry WHERE name = ''").fetchone()
    if pause and pause[0] > now:
        return
    queue = """SELECT outbox.name, packet, COALESCE(attempts, 0), COALESCE(retry_at, 0)
        FROM outbox LEFT JOIN outbox_retry USING (name)
        WHERE COALESCE(permanent, 0) = 0 AND """
    replies = db.execute("""SELECT name,packet,attempts,retry_at FROM (
        SELECT outbox.name AS name, packet, COALESCE(attempts,0) AS attempts,
               COALESCE(retry_at,0) AS retry_at, outbox.rowid AS sequence,
               row_number() OVER (PARTITION BY CASE
                   WHEN instr(outbox.name,':')=0 THEN '' ELSE substr(outbox.name,instr(outbox.name,':')+1) END
                   ORDER BY outbox.rowid) AS destination_position
        FROM outbox LEFT JOIN outbox_retry USING (name)
        WHERE COALESCE(permanent,0)=0 AND outbox.name NOT LIKE 'ack-%'
        ) WHERE destination_position<=8 ORDER BY destination_position,sequence""").fetchall()
    acks = db.execute(queue + """outbox.name LIKE 'ack-%' AND COALESCE(retry_at, 0) <= ?
        ORDER BY outbox.rowid LIMIT 12""", (now,)).fetchall()
    if immediate is not None:
        # Never pass an earlier packet for the same recipient, even if it is in backoff.
        destination = immediate.partition(":")[2]
        head = next((r for r in replies if r[0].partition(":")[2] == destination), None)
        replies = [head] if head and head[0] == immediate else []
        acks = []
    blocked_destinations = set()
    reply_attempts = 0
    for name, packet, attempts, retry_at in replies + acks:
        is_reply = not name.startswith("ack-")
        destination = name.partition(":")[2]
        if is_reply:
            if destination in blocked_destinations or retry_at > now or reply_attempts >= 8:
                blocked_destinations.add(destination)
                continue
            reply_attempts += 1
        try:
            disk.send(name, packet)
        except urllib.error.HTTPError as error:
            if error.code == 401:
                raise
            if error.code == 429:
                header = (error.headers or {}).get("Retry-After", "")
                delay = int(header) if header.isdecimal() and len(header) <= 10 else 60
                with db:
                    db.execute("REPLACE INTO outbox_retry VALUES ('',1,?,0)", (millis()+max(1, delay)*1000,))
                return
            permanent = error.code in (400, 413, 414, 422)
            save_outbox_failure(db, name, attempts, permanent)
            if is_reply and not permanent:
                blocked_destinations.add(destination)
            print(f"Исходящий объект: Диск HTTP {error.code}", file=sys.stderr)
        except ValueError:
            # A conflicting immutable object must not disable the entire outbox.
            save_outbox_failure(db, name, attempts, True)
            print("Исходящий объект: конфликт или ошибка формата", file=sys.stderr)
        except OSError as error:
            save_outbox_failure(db, name, attempts, False)
            if is_reply:
                blocked_destinations.add(destination)
            print(f"Исходящий объект: {type(error).__name__}", file=sys.stderr)
        else:
            with db:
                db.execute("DELETE FROM outbox WHERE name=?", (name,))
                db.execute("DELETE FROM outbox_retry WHERE name=?", (name,))


def save_outbox_failure(db, name, attempts, permanent):
    delay = min(900, 5 * 2 ** min(attempts, 8)) + random.uniform(0, 3)
    with db:
        db.execute("REPLACE INTO outbox_retry VALUES (?,?,?,?)",
                   (name, attempts+1, millis()+int(delay*1000), int(permanent)))


def read_definition(data_dir, name):
    return json.loads((data_dir / (name+".json")).read_text(encoding="utf-8"))


def exchange_group(profile, disk, envelope, db, commands, cache, source_dir, replies, mesh):
    if mesh is None:
        process(profile, disk, envelope, db, commands, cache, source_dir, replies)
        return
    with db:
        mesh.reconcile()
    mailboxes = [(None, disk, envelope)]
    if profile["identity"] in mesh.group["members"]:
        mailboxes.extend((peer, peer_disk, peer_envelope)
                         for peer, (peer_disk, peer_envelope) in mesh.incoming_routes())
    for sender, peer_disk, peer_envelope in mailboxes:
        if sender is not None and (sender not in mesh.group["members"] or profile["identity"] not in mesh.group["members"]):
            continue
        try:
            process(profile, peer_disk, peer_envelope, db, commands, cache, source_dir, replies, mesh, sender)
        except urllib.error.HTTPError as error:
            if error.code == 429:
                raise
            if error.code != 404:
                print(f"Входящий обмен: Диск HTTP {error.code}", file=sys.stderr)
        except OSError as error:
            print(f"Входящий обмен: {type(error).__name__}", file=sys.stderr)
        publisher = sender or profile["admin"]["id"]
        when, interval = mesh.feed_polls.get(publisher, (0, 4_000))
        if (len(mesh.group["members"]) >= SHARED_FEED_MIN_SIZE
                and publisher in mesh.state.get("shared_peers", []) and millis() >= when):
            activity = False
            try:
                activity = process(profile, peer_disk, peer_envelope, db, commands, cache, source_dir,
                                   replies, mesh, sender, shared=True)
            except urllib.error.HTTPError as error:
                if error.code == 429:
                    raise
                if error.code != 404:
                    print(f"Общая публикация: Диск HTTP {error.code}", file=sys.stderr)
            except OSError as error:
                print(f"Общая публикация: {type(error).__name__}", file=sys.stderr)
            interval = 8_000 if activity else min(30_000, interval * 2)
            mesh.feed_polls[publisher] = (millis()+interval, interval)
        if sender is None:
            flush_outbox(mesh, db)
    with db:
        mesh.reconcile()
    flush_outbox(mesh, db)


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--version", action="version", version=f"Submarine Router Bot {BOT_VERSION}")
    here = Path(__file__).resolve().parent
    data_dir = here/"submarine-bot-json"
    args.add_argument("--config", type=Path, default=data_dir/"submarine-bot.sbot")
    args.add_argument("--source-dir", type=Path, default=here, help="Каталог с исходными JSON MeshCore")
    args.add_argument("--preview-replies", action="store_true", help="Показать ответы из локальных файлов без запуска бота")
    args.add_argument("--disk-sources", action="store_true", help="Читать подготовленные данные с Яндекс Диска")
    args.add_argument("--check-sources", action="store_true", help="Проверить локальные файлы MeshCore без подключения к Диску")
    args.add_argument("--password-file", type=Path, help="Закрытый файл с паролем для запуска службой")
    args.add_argument("--non-interactive", action="store_true", help="Завершить работу вместо запроса пароля")
    args.add_argument("--once", action="store_true")
    options = args.parse_args()
    if options.preview_replies:
        replies = PingBotReplies()
        for name in COMMAND_FILES:
            definition = read_definition(data_dir, name)
            print(definition["command"] + "\n" + response_for(None, definition, {}, options.source_dir, replies) + "\n")
        return 0
    if options.check_sources:
        ok=True
        for filename, validate in (("weather.json",weather),("radiation.json",radiation)):
            try:
                validate(read_meshcore(options.source_dir, filename))
            except (OSError, ValueError, KeyError, TypeError, IndexError, OverflowError) as error:
                print(f"{filename}: не удалось прочитать данные MeshCore ({type(error).__name__})", file=sys.stderr)
                ok=False
            else:
                print(f"{filename}: данные MeshCore читаются")
        return 0 if ok else 1
    os.umask(0o077)
    if options.password_file and options.password_file.stat().st_mode & 0o077:
        raise ValueError("У файла пароля должны быть права 600")
    if options.password_file:
        password = options.password_file.read_text(encoding="utf-8").rstrip("\r\n")
    elif CONFIG_PASSWORD:
        password = CONFIG_PASSWORD
    elif options.non_interactive:
        raise ValueError("Укажите пароль файла .sbot в CONFIG_PASSWORD в router_bot.py")
    else:
        password = getpass.getpass("Пароль файла бота: ")
    profile = load_profile(options.config, password)
    del password
    icon = options.config.with_suffix(".png")
    if not icon.exists():
        with icon.open("xb") as stream:
            stream.write(base64.b64decode(profile["icon"], validate=True))
    envelope, disk = Envelope(profile), Disk(profile)
    definitions = [read_definition(data_dir, name) for name in COMMAND_FILES]
    commands = {entry["command"]: entry for entry in definitions}
    db = sqlite3.connect(options.config.with_suffix(".sqlite"))
    db.executescript("CREATE TABLE IF NOT EXISTS received(name TEXT PRIMARY KEY, at INTEGER);"
                     "CREATE TABLE IF NOT EXISTS outbox(name TEXT PRIMARY KEY, packet BLOB);"
                     "CREATE TABLE IF NOT EXISTS setting(key TEXT PRIMARY KEY,value TEXT);")
    marker = profile["identity"] + "/" + profile["group"]["id"]
    saved = db.execute("SELECT value FROM setting WHERE key='profile'").fetchone()
    if saved and saved[0] != marker:
        raise ValueError("Этот файл состояния принадлежит другому боту или группе")
    with db:
        db.execute("INSERT OR IGNORE INTO setting VALUES ('profile',?)", (marker,))
    roster = db.execute("SELECT value FROM setting WHERE key='roster'").fetchone()
    if roster:
        group = json.loads(roster[0])
        if group["version"] >= profile["group"]["version"]:
            profile["group"] = group
    mesh = None
    if profile.get("directInvitation"):
        own_route = peer_from_invitation(profile["directInvitation"], profile["identity"])
        if own_route["diskUrl"] != profile.get("diskUrl"):
            raise ValueError("Адрес прямого обмена не совпадает с профилем бота")
        mesh = GroupMesh(profile, disk, envelope, db)
    print("Submarine Bot ожидает команды")
    cache, replies = {}, PingBotReplies()
    while True:
        try:
            exchange_group(profile, disk, envelope, db, commands, cache,
                           None if options.disk_sources else options.source_dir, replies, mesh)
        except urllib.error.HTTPError as error:
            if error.code == 401:
                raise ValueError("Срок входа Яндекс истёк. Выполните вход и экспорт заново.") from None
            if error.code != 404 or options.once:
                print(f"Диск HTTP {error.code}", file=sys.stderr)
            if options.once:
                return 1
            time.sleep(60 if error.code == 429 else 15)
        except (OSError, ValueError, KeyError) as error:
            print(f"Обмен временно остановлен ({type(error).__name__})", file=sys.stderr)
            if options.once:
                return 1
            time.sleep(15)
        else:
            if options.once:
                return 0
        time.sleep(8)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except InvalidTag:
        sys.exit("Неверный пароль или файл бота повреждён")
    except (ValueError, ImportError, OSError) as exc:
        sys.exit(str(exc) if isinstance(exc, (ValueError, ImportError)) else type(exc).__name__)

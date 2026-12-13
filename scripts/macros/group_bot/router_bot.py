#!/usr/bin/env python3
"""Receive signed Submarine group traffic via the administrator's Disk mailbox."""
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
BOT_VERSION = "detailed-format-4"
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
    return json.loads(AESGCM(key).decrypt(nonce, body, MAGIC))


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


class Envelope:
    def __init__(self, profile):
        self.own = profile["identity"]
        admin = profile["admin"]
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

    def decode(self, raw):
        size = int.from_bytes(raw[:4], "big")
        if not 8 <= size <= 2048 or len(raw) <= size+4:
            raise ValueError("Неизвестный формат пакета")
        proof, ciphertext = raw[4:4+size], raw[4+size:]
        context = self.binding(self.peer, self.own)
        key = self.peer_key
        if size > 128:
            magic, length = struct.unpack(">4sH", proof[:6])
            if magic != b"SMT1" or not 1 <= length <= 1536 or not 8 <= size-6-length <= 128:
                raise ValueError("Неверная подпись пакета")
            key = checked_delegate(proof[6:6+length], key)
            proof = proof[6+length:]
        key.verify(proof, context+ciphertext, ec.ECDSA(hashes.SHA256()))
        inflater = zlib.decompressobj()
        plain = inflater.decompress(cloud_decrypt(self.cloud_private, ciphertext, context), LIMIT+1)
        if len(plain) > LIMIT or not inflater.eof or inflater.unused_data:
            raise ValueError("Некорректный размер пакета")
        return json.loads(plain)

    def encode(self, payload):
        context = self.binding(self.own, self.peer)
        ciphertext = cloud_encrypt(self.cloud_public, zlib.compress(json.dumps(payload, ensure_ascii=False).encode()), context)
        signature = self.signer.sign(context+ciphertext, ec.ECDSA(hashes.SHA256()))
        proof = struct.pack(">4sH", b"SMT1", len(self.leaf)) + self.leaf + signature
        return struct.pack(">I", len(proof)) + proof + ciphertext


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
    def __init__(self, profile):
        self.opener = urllib.request.build_opener(NoRedirect())
        self.token = profile["token"]
        admin = profile["admin"]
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
        for offset in range(0, 100000, 100):
            rows = self.api("/public/resources", {"public_key": self.public, "path": path, "limit": 100,
                            "offset": offset, "sort": "-modified"})["_embedded"]["items"]
            yield from rows
            if len(rows) < 100:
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

    def send(self, filename, data):
        try:
            self.api("/resources", {"path": self.outgoing}, "PUT", private=True)
        except urllib.error.HTTPError as error:
            if error.code != 409:
                raise
        path = self.outgoing + "/" + filename
        try:
            href = self.api("/resources/upload", {"path": path, "overwrite": "false"}, private=True)["href"]
            self.transfer(href, data, 65536)
        except urllib.error.HTTPError as error:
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


def send_response(profile, text, event_id, reply_to=None):
    wire = {"op": "say", "group": profile["group"]["id"], "value": text}
    if reply_to is not None:
        wire["author"] = reply_to
    event = {"id": event_id, "messageId": event_id, "origin": profile["identity"], "chatId": profile["admin"]["id"],
             "kind": "GROUP", "timestamp": millis(), "text": json.dumps(wire, ensure_ascii=False)}
    return {"packet": {"name": profile["name"], "status": profile["status"],
                       "avatar": profile.get("avatar") or profile["icon"], "event": event}}


def queue_response(db, envelope, profile, text, response_id, reply_to=None):
    payload = envelope.encode(send_response(profile, text, response_id, reply_to))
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
    message = greeting + "\n\nЯ Submarine Bot. Могу показать текущую погоду, прогноз и историю измерений радиации.\n\nДля списка команд отправьте /help."
    queue_response(db, envelope, profile, message, response_id)


def process(profile, disk, envelope, db, commands, cache, source_dir=None, replies=None):
    replies = replies if replies is not None else PingBotReplies()
    group = profile["group"]
    cutoff = max(profile["exportedAt"] - 30_000, millis() - 172_800_000)
    with db:
        db.execute("""CREATE TABLE IF NOT EXISTS received_events(
            id TEXT PRIMARY KEY, digest TEXT NOT NULL, received_at INTEGER NOT NULL)""")
    candidates = []
    for row in disk.listing(disk.incoming):
        modified = int(datetime.fromisoformat(row["modified"].replace("Z", "+00:00")).timestamp() * 1000)
        if modified < cutoff:
            break
        name = row["name"]
        if not name.startswith("00000000-") and name.endswith((".bin", ".meta")) and MESSAGE_ID.fullmatch(name.rsplit(".", 1)[0]):
            candidates.append((modified, name))
    for _, name in sorted(candidates):
        file_id = name.rsplit(".", 1)[0]
        if db.execute("SELECT 1 FROM received WHERE name=?", (file_id,)).fetchone():
            continue
        try:
            raw = disk.read_packet(name)
        except (ValueError, zlib.error):
            # One malformed metadata object must not stall unrelated deliveries.
            continue
        if raw is None:
            continue
        try:
            packet = envelope.decode(raw).get("packet")
            event = packet.get("event") if isinstance(packet, dict) else None
        except (ValueError, InvalidSignature, InvalidTag, zlib.error):
            print("Пропущен пакет с неверной подписью или форматом", file=sys.stderr)
            continue
        event_id = event.get("id") if isinstance(event, dict) else None
        if not isinstance(event_id, str) or not MESSAGE_ID.fullmatch(event_id):
            continue
        # Android uses a name-based UUID for retries. The stable ID belongs to the authenticated event.
        if event_id != file_id and uuid.UUID(file_id).version != 3:
            continue
        wire = None
        if event.get("kind") == "GROUP":
            try:
                wire = json.loads(event["text"])
            except (KeyError, TypeError, ValueError):
                continue
            if not isinstance(wire, dict) or wire.get("group") != group["id"]:
                # Another group export can share this mailbox. Only its own worker acknowledges it.
                continue
        fingerprint = hashlib.sha256(json.dumps(event, sort_keys=True, separators=(",",":")).encode()).hexdigest()
        ack_name = "ack-" + file_id + ".bin"
        with db:
            original = db.execute("SELECT digest FROM received_events WHERE id=?", (event_id,)).fetchone()
            if original:
                db.execute("INSERT OR IGNORE INTO received VALUES (?,?)", (file_id, millis()))
                if original[0] == fingerprint:
                    db.execute("INSERT OR IGNORE INTO outbox VALUES (?,?)", (ack_name,envelope.encode({"ack":event_id})))
                continue
            if event_id != file_id and db.execute("SELECT 1 FROM received WHERE name=?", (event_id,)).fetchone():
                # Legacy markers do not identify the original content.
                continue
            db.execute("INSERT INTO received_events VALUES (?,?,?)", (event_id,fingerprint,millis()))
            db.execute("INSERT INTO received VALUES (?,?)", (file_id, millis()))
            if wire is not None:
                if wire.get("group") == group["id"]:
                    if wire.get("op") == "roster" and wire.get("version", 0) > group["version"]:
                        group.update(version=wire["version"], members=wire["members"])
                    if wire.get("op") == "delete":
                        group["members"] = []
                    if profile["identity"] not in group["members"]:
                        db.execute("DELETE FROM outbox")
                    db.execute("REPLACE INTO setting VALUES ('roster',?)", (json.dumps(group),))
                    row = wire.get("line")
                    if profile["identity"] in group["members"]:
                        welcome_member(db, envelope, profile, event, wire, row)
                    if (profile["identity"] in group["members"] and wire.get("op") == "line" and wire.get("author") != "forwarded"
                            and isinstance(row, dict) and not row.get("attachment") and not event.get("attachment") and not row.get("system")
                            and row.get("author") != profile["identity"] and row.get("author") in group["members"]
                            and MESSAGE_ID.fullmatch(row.get("id", ""))
                            and max(profile["exportedAt"], millis()-120_000) <= row.get("time", 0) <= millis()+30_000):
                        command = row.get("text", "").strip()
                        if command == "/h":
                            command = "/help"
                        previous = db.execute("SELECT at FROM cooldown WHERE command=?", (command,)).fetchone()
                        if (command == "/help" or command in commands) and (not previous or millis()-previous[0]>=60_000):
                            text = HELP_TEXT if command == "/help" else response_for(disk, commands[command], cache, source_dir, replies)
                            reply_id = str(uuid.uuid5(uuid.UUID(row["id"]), profile["identity"]))
                            queue_response(db, envelope, profile, text, reply_id, reply_to=row["id"])
                            db.execute("REPLACE INTO cooldown VALUES (?,?)", (command, millis()))
            db.execute("INSERT OR IGNORE INTO outbox VALUES (?,?)", (ack_name, envelope.encode({"ack": event_id})))
    flush_outbox(disk, db)
    with db:
        cutoff = millis()-259_200_000
        db.execute("DELETE FROM received WHERE at<?", (cutoff,))
        db.execute("DELETE FROM received_events WHERE received_at<?", (cutoff,))


def flush_outbox(disk, db):
    with db:
        db.execute("""CREATE TABLE IF NOT EXISTS outbox_retry(
            name TEXT PRIMARY KEY, attempts INTEGER NOT NULL, retry_at INTEGER NOT NULL,
            permanent INTEGER NOT NULL DEFAULT 0)""")
        db.execute("DELETE FROM outbox_retry WHERE name != '' AND name NOT IN (SELECT name FROM outbox)")
    now = millis()
    pause = db.execute("SELECT retry_at FROM outbox_retry WHERE name = ''").fetchone()
    if pause and pause[0] > now:
        return
    ready = db.execute("""SELECT outbox.name, packet, COALESCE(attempts, 0)
        FROM outbox LEFT JOIN outbox_retry USING (name)
        WHERE COALESCE(retry_at, 0) <= ? AND COALESCE(permanent, 0) = 0
          AND (outbox.name LIKE 'ack-%' OR outbox.rowid = (
              SELECT min(q.rowid) FROM outbox q LEFT JOIN outbox_retry r USING(name)
              WHERE q.name NOT LIKE 'ack-%' AND COALESCE(r.permanent,0)=0))
        ORDER BY outbox.rowid LIMIT 20""", (now,)).fetchall()
    for name, packet, attempts in ready:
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
            print(f"Исходящий объект: Диск HTTP {error.code}", file=sys.stderr)
        except ValueError:
            # A conflicting immutable object must not disable the entire outbox.
            save_outbox_failure(db, name, attempts, True)
            print("Исходящий объект: конфликт или ошибка формата", file=sys.stderr)
        except OSError as error:
            save_outbox_failure(db, name, attempts, False)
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
                     "CREATE TABLE IF NOT EXISTS cooldown(command TEXT PRIMARY KEY,at INTEGER);"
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
    print("Submarine Bot ожидает команды")
    cache, replies = {}, PingBotReplies()
    while True:
        try:
            process(profile, disk, envelope, db, commands, cache,
                    source_dir=None if options.disk_sources else options.source_dir, replies=replies)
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

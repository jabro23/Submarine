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
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = b"SubmarineBot\x01"
API = "https://cloud-api.yandex.net/v1/disk"
LIMIT = 21 * 1024 * 1024
MESSAGE_ID = re.compile(r"[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
COMMAND_FILES = ("weather", "weather_hourly", "weather_daily", "radiation", "radiation_history")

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


class Envelope:
    def __init__(self, profile):
        import tink
        from tink import hybrid, secret_key_access

        hybrid.register()
        self.tink_error = tink.TinkError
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
        self.decryptor = tink.proto_keyset_format.parse(kotlin_bytes(profile["cloud"]), secret_key_access.TOKEN).primitive(hybrid.HybridDecrypt)
        self.encryptor = tink.proto_keyset_format.parse_without_secret(
            base64.b64decode(admin["encryptionKey"], validate=True)).primitive(hybrid.HybridEncrypt)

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
        plain = inflater.decompress(self.decryptor.decrypt(ciphertext, context), LIMIT+1)
        if len(plain) > LIMIT or not inflater.eof or inflater.unused_data:
            raise ValueError("Некорректный размер пакета")
        return json.loads(plain)

    def encode(self, payload):
        context = self.binding(self.own, self.peer)
        ciphertext = self.encryptor.encrypt(zlib.compress(json.dumps(payload, ensure_ascii=False).encode()), context)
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


def response_for(disk, definition, cache):
    source = definition["source"]
    filename = source["file"]
    data, refreshed = cache.get(filename, ({}, 0))
    stale = False
    if time.monotonic() - refreshed >= source["refreshSeconds"] or not data:
        try:
            data = disk.source(filename)
            cache[filename] = (data, time.monotonic())
        except (OSError, ValueError):
            stale = True
    value = data.get(source["field"]) if isinstance(data, dict) else None
    if not isinstance(value, str) or not value.strip():
        return "Данные пока недоступны"
    suffix = "\n\nПоследние доступные данные" if stale else ""
    return definition["reply"].replace("{value}", value)[:3000-len(suffix)] + suffix


def send_response(profile, text, event_id):
    wire = {"op": "say", "group": profile["group"]["id"], "value": text}
    event = {"id": event_id, "messageId": event_id, "origin": profile["identity"], "chatId": profile["admin"]["id"],
             "kind": "GROUP", "timestamp": millis(), "text": json.dumps(wire, ensure_ascii=False)}
    return {"packet": {"name": profile["name"], "status": profile["status"],
                       "avatar": profile.get("avatar") or profile["icon"], "event": event}}


def process(profile, disk, envelope, db, commands, cache):
    group = profile["group"]
    cutoff = max(profile["exportedAt"] - 30_000, millis() - 172_800_000)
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
        raw = disk.read_packet(name)
        if raw is None:
            continue
        try:
            packet = envelope.decode(raw).get("packet")
            event = packet.get("event") if isinstance(packet, dict) else None
        except (ValueError, InvalidSignature, envelope.tink_error, zlib.error):
            print("Пропущен пакет с неверной подписью или форматом", file=sys.stderr)
            continue
        if not isinstance(event, dict) or event.get("id") != file_id:
            continue
        event_id = event["id"]
        with db:
            db.execute("INSERT INTO received VALUES (?,?)", (file_id, millis()))
            if event.get("kind") == "GROUP":
                wire = json.loads(event["text"])
                if wire.get("group") == group["id"]:
                    if wire.get("op") == "roster" and wire.get("version", 0) > group["version"]:
                        group.update(version=wire["version"], members=wire["members"])
                    if wire.get("op") == "delete":
                        group["members"] = []
                    if profile["identity"] not in group["members"]:
                        db.execute("DELETE FROM outbox")
                    db.execute("REPLACE INTO setting VALUES ('roster',?)", (json.dumps(group),))
                    row = wire.get("line")
                    if (profile["identity"] in group["members"] and wire.get("op") == "line" and wire.get("author") != "forwarded"
                            and isinstance(row, dict) and not row.get("attachment") and not event.get("attachment") and not row.get("system")
                            and row.get("author") != profile["identity"] and row.get("author") in group["members"]
                            and MESSAGE_ID.fullmatch(row.get("id", ""))
                            and max(profile["exportedAt"], millis()-120_000) <= row.get("time", 0) <= millis()+30_000):
                        command = row.get("text", "").strip()
                        previous = db.execute("SELECT at FROM cooldown WHERE command=?", (command,)).fetchone()
                        if command in commands and (not previous or millis()-previous[0]>=60_000):
                            text = response_for(disk, commands[command], cache)
                            reply_id = str(uuid.uuid5(uuid.UUID(row["id"]), profile["identity"]))
                            payload = envelope.encode(send_response(profile, text, reply_id))
                            db.execute("INSERT OR IGNORE INTO outbox VALUES (?,?)", (reply_id+".bin", payload))
                            db.execute("REPLACE INTO cooldown VALUES (?,?)", (command, millis()))
            ack_name = "ack-" + event_id + ".bin"
            db.execute("INSERT OR IGNORE INTO outbox VALUES (?,?)", (ack_name, envelope.encode({"ack": event_id})))
    for name, packet in db.execute("SELECT name,packet FROM outbox ORDER BY rowid").fetchall():
        disk.send(name, packet)
        with db:
            db.execute("DELETE FROM outbox WHERE name=?", (name,))
    with db:
        db.execute("DELETE FROM received WHERE at<?", (millis()-259_200_000,))


def main():
    args = argparse.ArgumentParser(description=__doc__)
    here = Path(__file__).resolve().parent
    data_dir = here/"submarine-bot-json"
    args.add_argument("--config", type=Path, default=data_dir/"submarine-bot.sbot")
    args.add_argument("--password-file", type=Path, help="Закрытый файл с паролем для запуска службой")
    args.add_argument("--non-interactive", action="store_true", help="Завершить работу вместо запроса пароля")
    args.add_argument("--once", action="store_true")
    options = args.parse_args()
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
    definitions = [json.loads((data_dir / (name+".json")).read_text(encoding="utf-8")) for name in COMMAND_FILES]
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
    cache = {}
    while True:
        try:
            process(profile, disk, envelope, db, commands, cache)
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

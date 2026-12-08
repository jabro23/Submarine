#!/usr/bin/env python3
"""Publish a signed Quick Tunnel address using a Submarine Bot export."""

import argparse
import base64
import getpass
import json
import os
from pathlib import Path
import re
import selectors
import signal
import stat
import subprocess
import sys
import time
import urllib.error
import urllib.request

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

HERE = Path(__file__).resolve().parent
BOT_MODULES = HERE / "macros" / "group_bot"
if BOT_MODULES.is_dir():
    sys.path.insert(0, str(BOT_MODULES))
from router_bot import CONFIG_PASSWORD, Disk, NoRedirect, load_profile

PUBLIC_FOLDER = "app:/submarine-push-discovery-v1"
PUBLIC_FILE = "push-endpoint.json"
ORIGIN = "http://127.0.0.1:8791"
QUICK_URL = re.compile(r"https://[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.trycloudflare\.com")
QUICK_LOG_URL = re.compile(QUICK_URL.pattern + r"(?=\s|\||$)")
LEASE_SECONDS = 24 * 60 * 60
RENEW_SECONDS = 60 * 60


def private_file(path):
    mode = path.stat().st_mode
    if not stat.S_ISREG(mode) or (os.name != "nt" and mode & 0o077):
        raise ValueError(f"Файл {path.name} должен быть обычным файлом с правами 600")


def signing_key(path):
    try:
        private_file(path)
    except FileNotFoundError:
        path.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
        key = Ed25519PrivateKey.generate()
        try:
            with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "wb") as stream:
                stream.write(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                               serialization.NoEncryption()))
        except FileExistsError:
            return signing_key(path)
        return key
    key = serialization.load_pem_private_key(path.read_bytes(), password=None)
    if not isinstance(key, Ed25519PrivateKey):
        raise ValueError("Нужен отдельный ключ Ed25519 для публикации адреса")
    return key


def encoded(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode("ascii")


def manifest(address, key, now=None):
    if not QUICK_URL.fullmatch(address):
        raise ValueError("Нужен HTTPS-адрес Quick Tunnel вида https://имя.trycloudflare.com")
    now = int(time.time()) if now is None else now
    payload = json.dumps({"version": 1, "url": address, "issuedAt": now, "expiresAt": now + LEASE_SECONDS},
                         separators=(",", ":"), sort_keys=True).encode("ascii")
    return json.dumps({"signed": encoded(payload), "signature": encoded(key.sign(payload))},
                      separators=(",", ":")).encode("ascii")


def require_reachable_relay(address):
    request = urllib.request.Request(address + "/v1", data=b"{}", headers={"Content-Type": "application/json"})
    try:
        with urllib.request.build_opener(NoRedirect()).open(request, timeout=10):
            pass
    except urllib.error.HTTPError as error:
        with error:
            if error.code == 400 and not error.read(1):
                return
        raise RuntimeError(f"Проверка push-сервера через туннель вернула HTTP {error.code}") from None
    raise RuntimeError("Push-сервер не подтвердил доступность через туннель")


def publish(disk, contents):
    try:
        disk.api("/resources", {"path": PUBLIC_FOLDER}, "PUT", private=True)
    except urllib.error.HTTPError as error:
        if error.code != 409:
            raise
        error.close()
    remote_file = PUBLIC_FOLDER + "/" + PUBLIC_FILE
    upload = disk.api("/resources/upload", {"path": remote_file, "overwrite": "true"}, private=True)
    disk.transfer(upload["href"], contents, limit=4096)
    metadata = disk.api("/resources", {"path": PUBLIC_FOLDER, "fields": "public_url"}, private=True)
    if not metadata.get("public_url"):
        disk.api("/resources/publish", {"path": PUBLIC_FOLDER}, "PUT", private=True)
        metadata = disk.api("/resources", {"path": PUBLIC_FOLDER, "fields": "public_url"}, private=True)
    public = metadata.get("public_url")
    if not isinstance(public, str) or not public.startswith("https://"):
        raise RuntimeError("Диск ещё не выдал публичную ссылку. Повторите публикацию.")
    return public


def password_for(options):
    if options.password_file:
        private_file(options.password_file)
        return options.password_file.read_text(encoding="utf-8").rstrip("\r\n")
    if CONFIG_PASSWORD:
        return CONFIG_PASSWORD
    if options.non_interactive:
        raise ValueError("Задайте CONFIG_PASSWORD в router_bot.py или укажите --password-file")
    return getpass.getpass("Пароль файла бота: ")


def publish_address(options, address, key, password):
    contents = manifest(address, key)
    require_reachable_relay(address)
    private_file(options.config)
    profile = load_profile(options.config, password)
    token = profile.get("token") if isinstance(profile, dict) else None
    if not isinstance(token, str) or not re.fullmatch(r"[A-Za-z0-9._~+/=-]{1,4096}", token):
        raise ValueError("В файле .sbot нет действительных данных входа в Яндекс")
    disk = Disk(profile)
    public = publish(disk, contents)
    public_key = key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    print(f"Адрес push-сервера: {address}\nПапка на Яндекс Диске: {public}\n"
          f"Открытый ключ проверки: {encoded(public_key)}", flush=True)


def report(error):
    if isinstance(error, urllib.error.HTTPError):
        if error.code == 401:
            message = "Яндекс Диск отклонил токен. Обновите вход в Bot и замените общий .sbot."
        else:
            message = f"Яндекс Диск вернул HTTP {error.code}."
        error.close()
    elif isinstance(error, InvalidTag):
        message = "Не удалось открыть .sbot. Проверьте пароль и файл профиля."
    elif isinstance(error, (ValueError, RuntimeError)) and not isinstance(error, json.JSONDecodeError):
        message = str(error)
    else:
        message = f"Публикация временно недоступна ({type(error).__name__})."
    print(message, file=sys.stderr, flush=True)


def run_tunnel(options, key, password):
    command = [options.cloudflared, "tunnel", "--no-autoupdate", "--protocol", options.protocol, "--url", ORIGIN]
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, bufsize=0) as tunnel:
        try:
            with selectors.DefaultSelector() as selector:
                selector.register(tunnel.stdout, selectors.EVENT_READ)
                address = None
                next_publish = None
                pending = b""
                startup_deadline = time.monotonic() + 90
                while tunnel.poll() is None:
                    for ready, _ in selector.select(timeout=1):
                        chunk = os.read(ready.fileobj.fileno(), 4096)
                        if not chunk:
                            selector.unregister(ready.fileobj)
                            continue
                        *lines, pending = (pending + chunk).split(b"\n")
                        pending = pending[-4096:]
                        for line in lines:
                            found = QUICK_LOG_URL.search(line.decode("utf-8", errors="replace"))
                            if found and found.group() != address:
                                address = found.group()
                                next_publish = time.monotonic()
                    if address is None and time.monotonic() >= startup_deadline:
                        raise RuntimeError("cloudflared не выдал адрес Quick Tunnel за 90 секунд")
                    if next_publish is not None and time.monotonic() >= next_publish:
                        try:
                            publish_address(options, address, key, password)
                        except (OSError, InvalidTag, KeyError, TypeError, ValueError, RuntimeError) as error:
                            report(error)
                            next_publish = time.monotonic() + 60
                        else:
                            next_publish = time.monotonic() + RENEW_SECONDS
            print(f"cloudflared завершился с кодом {tunnel.returncode}", file=sys.stderr)
            return 1
        finally:
            if tunnel.poll() is None:
                tunnel.terminate()
                try:
                    tunnel.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    tunnel.kill()
                    tunnel.wait()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, default=HERE / "submarine-bot-json" / "submarine-bot.sbot")
    parser.add_argument("--password-file", type=Path)
    parser.add_argument("--non-interactive", action="store_true")
    parser.add_argument("--key", type=Path, default=HERE / "submarine-push" / "endpoint-signing.pem")
    parser.add_argument("--url", help="Опубликовать адрес уже запущенного Quick Tunnel и выйти")
    parser.add_argument("--cloudflared", default="cloudflared")
    parser.add_argument("--protocol", choices=("auto", "http2", "quic"), default="auto",
                        help="Протокол cloudflared при запуске Quick Tunnel")
    options = parser.parse_args()
    os.umask(0o077)

    def stop(_signal, _frame):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, stop)
    try:
        private_file(options.config)
        password = password_for(options)
        key = signing_key(options.key)
        if options.url:
            publish_address(options, options.url, key, password)
            return 0
        return run_tunnel(options, key, password)
    except KeyboardInterrupt:
        return 0
    except (OSError, InvalidTag, KeyError, TypeError, ValueError, RuntimeError) as error:
        report(error)
        return 1


if __name__ == "__main__":
    sys.exit(main())

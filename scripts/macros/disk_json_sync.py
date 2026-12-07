#!/usr/bin/env python3
"""Verify and publish a JSON data file to the Submarine OAuth application folder."""

import argparse
import json
import os
import re
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

MAX_BYTES = 128 * 1024
FILE_NAME = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_-]{0,47}\.json")
UPLOAD_URL = "https://cloud-api.yandex.net/v1/disk/resources/upload"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def fail_on_nonfinite(value):
    raise ValueError(f"Недопустимое значение JSON: {value}")


def read_macro_json(path):
    with path.open("rb") as stream:
        raw = stream.read(MAX_BYTES + 1)
    if len(raw) > MAX_BYTES:
        raise ValueError("Размер JSON превышает 128 КиБ")
    data = json.loads(raw.decode("utf-8-sig"), parse_constant=fail_on_nonfinite)
    if not isinstance(data, dict):
        raise ValueError("В корне JSON должен быть объект")
    return raw


def upload_file(token, name, content):
    if not FILE_NAME.fullmatch(name):
        raise ValueError("Имя файла должно соответствовать формату макросов Submarine")
    query = urlencode({"path": f"app:/{name}", "overwrite": "true"})
    link_request = Request(f"{UPLOAD_URL}?{query}", headers={"Authorization": f"OAuth {token}"})
    opener = build_opener(NoRedirect)
    try:
        with opener.open(link_request, timeout=30) as response:
            href = json.load(response)["href"]
        destination = urlsplit(href)
        if destination.scheme != "https" or not destination.hostname or destination.username is not None:
            raise ValueError("Яндекс Диск вернул некорректную ссылку загрузки")
        # The presigned URL needs no OAuth token.
        request = Request(href, data=content, method="PUT", headers={"Content-Type": "application/json"})
        with opener.open(request, timeout=60) as response:
            if response.status not in (200, 201, 204):
                raise RuntimeError(f"Загрузка на Диск вернула HTTP {response.status}")
    except HTTPError as error:
        raise RuntimeError(f"Яндекс Диск вернул HTTP {error.code}") from None
    except (URLError, TimeoutError):
        raise RuntimeError("Не удалось подключиться к Яндекс Диску") from None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path, help="Локальный JSON с данными")
    parser.add_argument("--name", help="Имя файла в папке приложения на Диске")
    parser.add_argument("--check", action="store_true", help="Проверить JSON без отправки")
    args = parser.parse_args()
    name = args.name or args.file.name
    if not FILE_NAME.fullmatch(name):
        parser.error("Допустимое имя файла, например readings.json")
    try:
        content = read_macro_json(args.file)
        if args.check:
            print(f"{name}: корректный JSON ({len(content)} байт)")
            return
        token = os.environ.get("YANDEX_DISK_TOKEN", "").strip()
        if not token:
            parser.error("Задайте YANDEX_DISK_TOKEN в окружении")
        upload_file(token, name, content)
        print(f"Обновлён app:/{name}")
    except (OSError, ValueError, RuntimeError) as error:
        parser.exit(1, f"Ошибка: {error}\n")


if __name__ == "__main__":
    main()

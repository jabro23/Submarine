#!/usr/bin/env python3
"""Mirror Open-Meteo forecasts into the Submarine folder on Yandex Disk."""

import argparse
import json
import math
import os
import re
import sys
import time
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

DISK = "https://cloud-api.yandex.net/v1/disk"
FOLDER = "app:/submarine-weather"
FORECAST = "https://api.open-meteo.com/v1/forecast"
MONTH = "https://seasonal-api.open-meteo.com/v1/seasonal"
LIMIT = 256 * 1024
MONTH_FIELDS = ["temperature_2m_max", "temperature_2m_min", "precipitation_sum"]
REQUEST_NAME = re.compile(r"(cities|[1-9][0-9]{0,17})-([0-9]{13})\.req")


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


OPENER = build_opener(NoRedirect)


def request(service, url, method="GET", headers=None, body=None, allow_conflict=False, expect_json=True):
    req = Request(url, method=method, headers=headers or {}, data=body)
    try:
        with OPENER.open(req, timeout=16) as response:
            if not expect_json:
                return {}
            data = response.read(2 * 1024 * 1024 + 1)
    except HTTPError as error:
        if allow_conflict and error.code == 409:
            return {}
        raise RuntimeError(f"{service}: HTTP {error.code}") from None
    except (OSError, URLError):
        raise RuntimeError(f"{service}: соединение недоступно") from None
    if len(data) > 2 * 1024 * 1024:
        raise ValueError(f"{service}: слишком большой ответ")
    return json.loads(data) if data else {}


def disk(token, endpoint, params, method="GET", allow_conflict=False):
    return request("Яндекс Диск", DISK + endpoint + "?" + urlencode(params), method,
                   {"Authorization": f"OAuth {token}"}, allow_conflict=allow_conflict)


def upload(token, name, payload):
    data = json.dumps(payload, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode("utf-8")
    if len(data) > LIMIT:
        raise ValueError("Файл прогноза превышает 256 КиБ")
    href = disk(token, "/resources/upload", {"path": f"{FOLDER}/{name}", "overwrite": "true"})["href"]
    destination = urlsplit(href)
    host = destination.hostname or ""
    domains = ("yandex.net", "yandex.ru", "yandex.com", "yandexcloud.net")
    if (destination.scheme != "https" or destination.username is not None or destination.port not in (None, 443)
            or not any(host == domain or host.endswith("." + domain) for domain in domains)):
        raise ValueError("Яндекс Диск вернул неподдерживаемый адрес загрузки")
    request("Яндекс Диск", href, "PUT", {"Content-Type": "application/json"}, data, expect_json=False)


def read_cities(path):
    with path.open(encoding="utf-8") as source:
        items = json.load(source)
    if not isinstance(items, list) or not items:
        raise ValueError("Укажите города в файле конфигурации")
    seen = set()
    result = []
    for item in items:
        ident = item["id"]
        name = item["name"]
        latitude, longitude = float(item["latitude"]), float(item["longitude"])
        if (type(ident) is not int or not 0 < ident < 10**18 or ident in seen or not isinstance(name, str)
                or not name.strip() or len(name) > 100 or not -90 <= latitude <= 90 or not -180 <= longitude <= 180):
            raise ValueError("Некорректный город или повторяющийся идентификатор")
        seen.add(ident)
        result.append(dict(id=ident, name=name.strip(), latitude=latitude, longitude=longitude,
                           region=str(item.get("region", ""))[:100], country=str(item.get("country", ""))[:100],
                           timezone=str(item.get("timezone", ""))[:100] or None))
    return result


def forecast(city):
    params = dict(latitude=city["latitude"], longitude=city["longitude"], timezone="auto", forecast_days=7,
                  current="temperature_2m,apparent_temperature,weather_code,relative_humidity_2m,wind_speed_10m,is_day",
                  hourly="temperature_2m,weather_code,precipitation_probability,is_day",
                  daily="temperature_2m_max,temperature_2m_min,weather_code,precipitation_probability_max,precipitation_sum")
    data = request("Open-Meteo", FORECAST + "?" + urlencode(params))
    if not data["hourly"]["time"] or not data["daily"]["time"] or not data["timezone"]:
        raise ValueError("Open-Meteo вернул пустой прогноз")
    return {key: data[key] for key in ("timezone", "current", "hourly", "daily") if key in data}


def reduce_ensemble(data):
    daily = data["daily"]
    dates = daily["time"]
    if not dates:
        raise ValueError("Open-Meteo вернул пустой прогноз на месяц")
    reduced = {"time": dates}
    for field in MONTH_FIELDS:
        series = [value for key, value in daily.items() if key == field or key.startswith(field + "_member")]
        merged = []
        for i in range(len(dates)):
            values = [values[i] for values in series if i < len(values) and type(values[i]) in (int, float)
                      and math.isfinite(values[i])]
            merged.append(round(sum(values) / len(values), 2) if values else None)
        reduced[field] = merged
    if not any(value is not None for value in reduced["temperature_2m_max"]):
        raise ValueError("В прогнозе на месяц нет температур")
    return {"daily": reduced}


def month_for(city, path, now):
    try:
        previous = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        previous = {}
    coordinates = [city["latitude"], city["longitude"]]
    if previous.get("coordinates") != coordinates:
        previous = {}
    if 0 <= now - previous.get("monthUpdatedAt", 0) < 6 * 3600:
        return previous
    params = dict(latitude=coordinates[0], longitude=coordinates[1], timezone="auto", forecast_days=30,
                  models="ecmwf_ec46", daily=",".join(MONTH_FIELDS))
    try:
        result = dict(coordinates=coordinates, monthUpdatedAt=now,
                      month=reduce_ensemble(request("Open-Meteo", MONTH + "?" + urlencode(params))))
    except (OSError, RuntimeError, ValueError, KeyError, TypeError) as error:
        print(f"Open-Meteo: прогноз на месяц для ID {city['id']} пока недоступен ({type(error).__name__})", file=sys.stderr, flush=True)
        return previous if 0 <= now - previous.get("monthUpdatedAt", 0) < 72 * 3600 else {}
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(result, allow_nan=False, separators=(",", ":")), encoding="utf-8")
    tmp.replace(path)
    return result


def sync(token, cities, state):
    history = Path(state) / "served.json"
    try:
        served = json.loads(history.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        served = {}
    city_files = {f"{city['id']}.json": city for city in cities}
    response = disk(token, "/resources", {"path": f"{FOLDER}/requests", "limit": 100,
                    "fields": "_embedded.items.name,_embedded.items.type"})
    requested = response.get("_embedded", {}).get("items", [])
    pending = {}
    discarded = []
    now_ms = int(time.time() * 1000)
    for item in requested:
        name = item.get("name", "")
        match = REQUEST_NAME.fullmatch(name) if item.get("type") == "dir" else None
        if match is None:
            continue
        filename = f"{match.group(1)}.json"
        stamp = int(match.group(2))
        if (filename not in city_files and filename != "cities.json") or not now_ms-86_400_000 <= stamp <= now_ms+300_000:
            discarded.append(name)
            continue
        pending.setdefault(filename, []).append((stamp, name))
    failed = False
    for rejected in discarded:
        try:
            disk(token, "/resources", {"path": f"{FOLDER}/requests/{rejected}", "permanently": "true"}, "DELETE")
        except RuntimeError as error:
            failed = True
            print(str(error), file=sys.stderr, flush=True)
    for name, entries in pending.items():
        stamp = max(entry[0] for entry in entries)
        try:
            if stamp > served.get(name, 0):
                if name == "cities.json":
                    result = dict(version=1, updatedAt=int(time.time()), cities=cities)
                else:
                    city = city_files[name]
                    data = forecast(city)
                    now = int(time.time())
                    result = dict(version=1, cityId=city["id"], updatedAt=now, forecast=data)
                    month = month_for(city, state / f"{city['id']}-month.json", now)
                    if month:
                        result.update(month=month["month"], monthUpdatedAt=month["monthUpdatedAt"])
                upload(token, name, result)
                served[name] = stamp
                tmp = history.with_suffix(".tmp")
                tmp.write_text(json.dumps(served, separators=(",", ":")), encoding="utf-8")
                tmp.replace(history)
                print(f"Выполнен запрос {name}", flush=True)
            for _, entry in entries:
                disk(token, "/resources", {"path": f"{FOLDER}/requests/{entry}", "permanently": "true"}, "DELETE")
        except (OSError, RuntimeError, ValueError, KeyError, TypeError) as error:
            failed = True
            detail = str(error) if isinstance(error, RuntimeError) else type(error).__name__
            print(f"Запрос {name}: {detail}", file=sys.stderr, flush=True)
    return not failed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cities", type=Path, default=Path("/root/weather-cities.json"))
    parser.add_argument("--token-file", type=Path, default=Path("/root/.submarine-weather-token"))
    parser.add_argument("--state", type=Path, default=Path("/root/.submarine-weather-state"))
    parser.add_argument("--poll", type=int, default=20, help="интервал проверки запросов на Диске, в секундах")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--once", action="store_true", help="обновить один раз")
    mode.add_argument("--check", action="store_true", help="проверить список городов без сети")
    args = parser.parse_args()
    if args.poll < 15:
        parser.error("Интервал проверки запросов должен быть не меньше 15 секунд")
    os.umask(0o077)
    cities = read_cities(args.cities)
    if args.check:
        print(f"Городов в конфигурации: {len(cities)}")
        return 0
    token = os.environ.get("YANDEX_DISK_TOKEN", "").strip() or args.token_file.read_text(encoding="utf-8").strip()
    if not token:
        parser.error("Для загрузки нужен OAuth-токен Яндекс Диска")
    args.state.mkdir(parents=True, exist_ok=True)
    prepared = False
    while True:
        try:
            if not prepared:
                disk(token, "/resources", {"path": FOLDER}, "PUT", allow_conflict=True)
                disk(token, "/resources", {"path": f"{FOLDER}/requests"}, "PUT", allow_conflict=True)
                prepared = True
            success = sync(token, cities, args.state)
        except (RuntimeError, ValueError, OSError, KeyError, TypeError) as error:
            success = False
            print(str(error) if isinstance(error, RuntimeError) else type(error).__name__, file=sys.stderr, flush=True)
        if args.once:
            return int(not success)
        time.sleep(args.poll if success else max(args.poll, 90))


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, TypeError) as error:
        print(f"Проверьте конфигурацию: {type(error).__name__}", file=sys.stderr)
        sys.exit(1)

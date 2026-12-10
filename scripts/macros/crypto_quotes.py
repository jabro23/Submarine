#!/usr/bin/env python3
"""Build a Submarine cryptocurrency snapshot and optionally upload it to Yandex Disk."""

import argparse
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from decimal import Decimal, InvalidOperation
import json
import os
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, build_opener

from disk_json_sync import NoRedirect, upload_file

MARKET_URL = "https://data-api.binance.vision/api/v3/ticker/24hr"
ASSETS = ("BTC", "ETH", "BNB", "SOL", "XRP", "TRX", "DOGE", "ADA", "LINK", "TON")
OUTPUT_NAME = "crypto_quotes.json"
MARKET_BYTES = 16_384


@dataclass(frozen=True)
class Quote:
    price: Decimal
    change: Decimal


def parse_decimal(raw, label):
    if not isinstance(raw, str) or not 1 <= len(raw) <= 24:
        raise ValueError(f"Некорректное поле {label}")
    try:
        value = Decimal(raw)
    except InvalidOperation:
        raise ValueError(f"Некорректное поле {label}") from None
    if not value.is_finite():
        raise ValueError(f"Некорректное поле {label}")
    return value


def parse_prices(items):
    if not isinstance(items, list):
        raise ValueError("Binance не вернула список котировок")
    expected = {f"{asset}USDT": asset for asset in ASSETS}
    prices = {}
    for item in items:
        if not isinstance(item, dict):
            raise ValueError("Некорректная запись котировки Binance")
        symbol = item.get("symbol")
        asset = expected.get(symbol) if isinstance(symbol, str) else None
        if asset is None or asset in prices:
            raise ValueError("Неверный или повторный тикер Binance")
        price = parse_decimal(item.get("lastPrice"), f"цена {asset}")
        change = parse_decimal(item.get("priceChangePercent"), f"изменение {asset}")
        if not Decimal("0.00000001") <= price <= Decimal("1e12") or not -100 <= change <= 100_000:
            raise ValueError(f"Котировка {asset} вне допустимого диапазона")
        prices[asset] = Quote(price, change)
    if prices.keys() != set(ASSETS):
        raise ValueError("Binance не вернула все запрошенные пары")
    return prices


def read_prices():
    symbols = [f"{asset}USDT" for asset in ASSETS]
    query = urlencode({"symbols": json.dumps(symbols, separators=(",", ":"))})
    req = Request(f"{MARKET_URL}?{query}", headers={"Accept": "application/json", "User-Agent": "Submarine-Crypto-Macro/1"})
    try:
        with build_opener(NoRedirect).open(req, timeout=15) as result:
            data = result.read(MARKET_BYTES + 1)
    except HTTPError as error:
        hint = " Повторите позже." if error.code == 429 else ""
        raise RuntimeError(f"Binance вернула HTTP {error.code}.{hint}") from None
    except (URLError, TimeoutError):
        raise RuntimeError("С этого устройства не удалось подключиться к Binance") from None
    if len(data) > MARKET_BYTES:
        raise ValueError("Слишком большой ответ Binance")
    return parse_prices(json.loads(data))


def make_snapshot(prices, received_at):
    def display(value):
        decimals = 2 if value >= 1 else 4 if value >= Decimal("0.01") else 8
        return f"{value:,.{decimals}f}".replace(",", " ")

    utc = received_at.astimezone(timezone.utc)
    moscow = utc.astimezone(timezone(timedelta(hours=3)))
    lines = ["Криптовалюты · USDT · за 24 часа"]
    for asset in ASSETS:
        quote = prices[asset]
        trend = "🟢" if quote.change > 0 else "🔴" if quote.change < 0 else "⚪"
        change = f"{quote.change:+.2f}%" if quote.change else "0,00%"
        lines.append(f"{trend} {asset}  {display(quote.price).replace('.', ',')}  ({change.replace('.', ',')})")
    lines.append(f"Binance Spot · {moscow:%d.%m.%Y %H:%M} МСК")
    return {
        "summary": "\n".join(lines),
        "quote_currency": "USDT",
        "source": "Binance Spot",
        "fetched_at": utc.isoformat(timespec="seconds"),
        "prices": {asset: format(quote.price, "f") for asset, quote in prices.items()},
        "change_24h_pct": {asset: format(quote.change, "f") for asset, quote in prices.items()},
    }


def write_snapshot(destination, content):
    with NamedTemporaryFile(dir=destination.parent, prefix=f".{destination.name}.", delete=False) as out:
        temporary = Path(out.name)
        try:
            out.write(content)
            out.close()
            temporary.replace(destination)
        finally:
            temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=Path(OUTPUT_NAME), help="Путь для локального снимка")
    parser.add_argument("--upload", action="store_true", help="Записать снимок в app:/crypto_quotes.json через YANDEX_DISK_TOKEN")
    args = parser.parse_args()
    token = os.environ.get("YANDEX_DISK_TOKEN", "").strip()
    if args.upload and not token:
        parser.error("Для --upload задайте YANDEX_DISK_TOKEN")
    try:
        snapshot = make_snapshot(read_prices(), datetime.now(timezone.utc))
        content = (json.dumps(snapshot, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
        write_snapshot(args.output, content)
        if args.upload:
            upload_file(token, OUTPUT_NAME, content)
            print(f"Обновлён app:/{OUTPUT_NAME}")
        else:
            print(f"Снимок обновлён · {snapshot['fetched_at']}")
    except (ValueError, RuntimeError, OSError) as error:
        parser.exit(1, f"Ошибка: {error}\n")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
import argparse
import hashlib
import json
import os
import sys
import time
from datetime import datetime
from pathlib import Path
from disk_json_sync import MAX_BYTES as MACRO_MAX_BYTES, upload_file
from group_bot.meshcore_data import MSK, radiation, snapshot, weather

# Перед запуском задайте YANDEX_DISK_TOKEN в окружении. См. docs/MACROS.md.
SOURCE_DIR = Path(__file__).resolve().parent  # рабочая папка pingbot
RADIATION_INTERVAL = 300
WEATHER_INTERVAL = 600

def encode(obj):
    return json.dumps(obj, ensure_ascii=False, allow_nan=False, indent=2).encode("utf-8")


def main():
    p=argparse.ArgumentParser(); p.add_argument('--once',action='store_true'); p.add_argument('--source-dir',type=Path,default=SOURCE_DIR); p.add_argument('--radiation-interval',type=int,default=RADIATION_INTERVAL); p.add_argument('--weather-interval',type=int,default=WEATHER_INTERVAL); a=p.parse_args()
    if min(a.radiation_interval,a.weather_interval)<1: p.error('Интервал должен быть положительным')
    token = os.environ.get("YANDEX_DISK_TOKEN", "").strip()
    if not token: p.error('Укажите YANDEX_DISK_TOKEN в окружении')
    jobs=[('rad_history.json','radiation.json',radiation,a.radiation_interval),('weather_cache.json','weather.json',weather,a.weather_interval)]
    due={j[0]:0 for j in jobs}; sent={}; failed=False
    while True:
        for source,target,convert,interval in jobs:
            if time.monotonic()<due[source]: continue
            try:
                raw,data=snapshot(a.source_dir/source)
                outputs={source:raw,target:encode(convert(data))}
                for name,content in outputs.items():
                    digest=hashlib.sha256(content).digest()
                    if sent.get(name)!=digest:
                        if name == target:
                            payload = json.loads(content)
                            payload['updated'] = datetime.now(MSK).strftime('%d.%m.%Y %H:%M:%S МСК')
                            content = encode(payload)
                            if len(content) > MACRO_MAX_BYTES:
                                raise ValueError('JSON для макроса превышает 128 КиБ')
                        upload_file(token, name, content)
                        sent[name] = digest
            except (OSError, ValueError, KeyError, TypeError, IndexError, RuntimeError) as error:
                print(f'{source}: {type(error).__name__}; повтор через {min(interval, 60)} с', file=sys.stderr)
                failed=True
                due[source]=time.monotonic()+min(interval,60)
            else:
                due[source]=time.monotonic()+interval
        if a.once: return int(failed)
        time.sleep(max(0.1,min(5,min(due.values())-time.monotonic())))

if __name__=='__main__':
    try: raise SystemExit(main())
    except KeyboardInterrupt: pass

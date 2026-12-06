"""Read and format the snapshots written by the MeshCore ping bot."""
import json
import math
import time
from datetime import datetime, timezone, timedelta

MAX_BYTES = 2 * 1024 * 1024
MSK = timezone(timedelta(hours=3))
STATES = {0:'Ясно',1:'Малооблачно',2:'Облачно',3:'Пасмурно',45:'Туман',48:'Туман',61:'Дождь',63:'Дождь',71:'Снег',95:'Гроза'}

def snapshot(path):
    for attempt in range(5):
        try:
            before = path.stat()
            with path.open('rb') as f:
                raw = f.read(MAX_BYTES + 1)
            after = path.stat()
            if len(raw) > MAX_BYTES or not raw or (before.st_ino,before.st_size,before.st_mtime_ns) != (after.st_ino,after.st_size,after.st_mtime_ns):
                raise ValueError('Файл изменился или превышает лимит')
            return raw, json.loads(raw)
        except (OSError, ValueError):
            if attempt == 4:
                raise
            time.sleep(0.25)

def stamp(ts):
    return datetime.fromtimestamp(ts, MSK).strftime('%d.%m %H:%M МСК')

def radiation(data):
    if not isinstance(data,list) or not data:
        raise ValueError('Пустая история')
    rows = [(float(t),float(v)) for t,v in data]
    if any(not math.isfinite(t) or not math.isfinite(v) or v<0 for t,v in rows):
        raise ValueError('Некорректное измерение')
    rows.sort()
    t,v = rows[-1]
    return {'dose':round(v,1),'unit':'µR/h','timestamp':t,'text':f'☢️ {v:.1f} мкР/ч\nИзмерение: {stamp(t)}','history_text':'\n'.join(f'{stamp(t)} · {v:.1f} мкР/ч' for t,v in rows[-10:])}

def weather(cache):
    ts=cache['ts']; d=cache['data']; c=d['current_weather']; h=d['hourly']; daily=d['daily']
    now=datetime.now()
    def local(s):
        x=datetime.fromisoformat(s)
        return x.astimezone().replace(tzinfo=None) if x.tzinfo else x
    future=[i for i,t in enumerate(h['time']) if local(t)>now]
    days=[i for i,t in enumerate(daily['time']) if local(t).date()>now.date()]
    temp=c['temperature']; wind=c['windspeed']; state=STATES.get(c['weathercode'],'')
    lines=[f'🌡 {temp:+.1f} °C {state}',f'Ветер: {wind:.1f} м/с']
    if future:
        i=future[0]
        lines += [f'Ближайший прогноз ({local(h["time"][i]):%H:%M}):',f'Влажность: {h["relativehumidity_2m"][i]}%',f'Давление: {h["pressure_msl"][i]*0.750062:.0f} мм рт. ст.']
    lines.append('Данные: '+stamp(ts))
    hourly=[f'{local(h["time"][i]):%d.%m %H:%M} · {h["temperature_2m"][i]:+.1f} °C' for i in future[:5]]
    daylines=[f'{local(daily["time"][i]):%d.%m} · {daily["temperature_2m_min"][i]:+.0f}/{daily["temperature_2m_max"][i]:+.0f} °C' for i in days[:4]]
    return {'temperature':temp,'wind':wind,'timestamp':ts,'text':'\n'.join(lines),'hourly_text':'\n'.join(hourly or ['Нет будущих слотов'])+'\nДанные: '+stamp(ts),'daily_text':'\n'.join(daylines or ['Нет прогноза'])+'\nДанные: '+stamp(ts)}


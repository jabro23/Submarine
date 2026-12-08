"""Read and format the snapshots written by the MeshCore ping bot."""
import json
import math
import time
from datetime import datetime, timezone, timedelta

MAX_BYTES = 2 * 1024 * 1024
MSK = timezone(timedelta(hours=3))
WEEKDAYS = ("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
WIND_ARROWS = ("↑", "↗", "→", "↘", "↓", "↙", "←", "↖")
WIND_DIRECTIONS = ("северный", "северо-восточный", "восточный", "юго-восточный",
                   "южный", "юго-западный", "западный", "северо-западный")
RAD_UNIT = "мкР/ч"
WEATHER_TYPES = (
    ((0,), "Ясно", "☀️"),
    ((1, 2, 3), "Облачно", "🌤️"),
    ((45, 48), "Туман", "🌫️"),
    ((51, 53, 55, 56, 57), "Морось", "🌧️"),
    ((61, 63, 65, 66, 67), "Дождь", "🌧️"),
    ((71, 73, 75, 77), "Снег", "❄️"),
    ((80, 81, 82), "Ливень", "🌧️"),
    ((85, 86), "Снегопад", "❄️"),
    ((95, 96, 99), "Гроза", "⛈️"),
)
STATES = {code: (name, emoji) for codes, name, emoji in WEATHER_TYPES for code in codes}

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
    local = datetime.fromtimestamp(ts, MSK)
    return f"{day_label(local)} {local:%H:%M} МСК"


def day_label(local):
    return f"{WEEKDAYS[local.weekday()]} {local:%d}"


def degrees(value):
    rounded = round(value)
    return f"−{abs(rounded)}°" if rounded < 0 else f"{rounded:+d}°"


def forecast_icon(series, index):
    codes = series.get("weathercode", [])
    return STATES.get(codes[index] if index < len(codes) else None, ("Неизвестно", "❔"))[1]

def radiation(data):
    if not isinstance(data,list) or not data:
        raise ValueError('Пустая история')
    rows = [(float(t),float(v)) for t,v in data]
    if any(not math.isfinite(t) or not math.isfinite(v) or v<0 for t,v in rows):
        raise ValueError('Некорректное измерение')
    rows.sort()
    latest, dose = rows[-1]
    recent = [value for ts, value in rows if ts >= latest - 3600]
    trend = ""
    if len(recent) >= 2:
        delta = recent[-1] - recent[0]
        arrow = "↗" if delta > 0 else "↘" if delta < 0 else "→"
        trend = f" · {arrow} {abs(delta):.1f} {RAD_UNIT} за час"
    values = [value for _, value in rows]
    levels = ((20, "🟩 Норма"), (50, "🟨 Средний"), (100, "🟧 Повышенный"),
              (200, "🟥 Опасный"), (math.inf, "🟥 Критический"))
    level = next(label for limit, label in levels if dose < limit)
    history = [f"{stamp(ts)}  {value:.1f}" for ts, value in rows[-10:]]
    details = [
        f"☢️ {dose:.1f} {RAD_UNIT}{trend}",
        f"Мин {min(values):.1f} · Макс {max(values):.1f} · Среднее {sum(values)/len(values):.1f} {RAD_UNIT}",
        level,
        *(f"{line} {RAD_UNIT}" for line in history[-4:]),
    ]
    return {
        "dose": round(dose, 1), "unit": RAD_UNIT, "timestamp": latest,
        "text": "\n".join(details), "history_text": "\n".join(f"{line} {RAD_UNIT}" for line in history),
    }

def weather(cache):
    ts = cache["ts"]
    data = cache["data"]
    current, hourly, daily = data["current_weather"], data["hourly"], data["daily"]
    now = datetime.now()

    def local(s):
        x = datetime.fromisoformat(s)
        return x.astimezone().replace(tzinfo=None) if x.tzinfo else x

    hours = [local(value) for value in hourly["time"]]
    dates = [local(value) for value in daily["time"]]
    future = [i for i, dt in enumerate(hours) if dt > now]
    days = [i for i, dt in enumerate(dates) if dt.date() > now.date()]
    temp, wind = current["temperature"], current["windspeed"]
    state, icon = STATES.get(current.get("weathercode"), ("Неизвестно", "❔"))
    lines = [f"{icon} {degrees(temp)}C {state}"]
    if future:
        first = future[0]
        lines[0] += f" · 💧 {hourly['relativehumidity_2m'][first]}%"
        next_hour = future[min(1, len(future) - 1)]
        delta = round(hourly["temperature_2m"][next_hour]) - round(temp)
        if delta:
            arrow = "↗️" if delta > 0 else "↘️"
            lines.append(f"{arrow} {degrees(delta)} к {hours[next_hour]:%H:%M}")
        lines.append(f"🌡️ {hourly['pressure_msl'][first]*0.750062:.0f} мм рт. ст.")
    direction = current.get("winddirection")
    arrow = f"{WIND_ARROWS[round(direction / 45) % 8]} " if direction is not None else ""
    lines.append(f"🪁 {arrow}{wind:.1f} м/с")
    hour_lines = [
        f"{day_label(hours[i])} · {hours[i]:%H:%M}  {forecast_icon(hourly, i)} {degrees(hourly['temperature_2m'][i])}"
        for i in future[:5]
    ]
    daily_lines = [
        f"{day_label(dates[i])}  {forecast_icon(daily, i)} "
        f"{degrees(daily['temperature_2m_max'][i])} / {degrees(daily['temperature_2m_min'][i])}"
        for i in days[:4]
    ]
    footer = "\n\nДанные: " + stamp(ts)
    return {
        "temperature": temp, "wind": wind, "timestamp": ts,
        "text": "\n".join(lines) + footer,
        "hourly_text": "\n".join(hour_lines or ["Нет данных прогноза"]) + footer,
        "daily_text": "\n".join(daily_lines or ["Нет данных прогноза"]) + footer,
    }


class PingBotReplies:
    """Format Submarine command replies from the same snapshots as MeshCore."""

    def __init__(self):
        self.pressures = []

    @staticmethod
    def local_time(value):
        when = datetime.fromisoformat(value)
        return when.astimezone(MSK) if when.tzinfo else when.replace(tzinfo=MSK)

    def forecast(self, data, field, now):
        if field == "hourly_text":
            hourly = data["hourly"]
            times = [self.local_time(value) for value in hourly["time"]]
            future = [i for i, when in enumerate(times) if when > now][:5]
            if not future:
                return "Нет данных прогноза."
            return "\n".join(["🕒 Почасовой прогноз (шаг 3 ч)", "", *(
                f"{day_label(times[i])} · {times[i]:%H:%M} {forecast_icon(hourly, i)} {degrees(hourly['temperature_2m'][i])}"
                for i in future
            )])
        daily = data["daily"]
        dates = [self.local_time(value) for value in daily["time"]]
        future = [i for i, when in enumerate(dates) if when.date() > now.date()][:4]
        if not future:
            return "Нет данных прогноза."
        return "\n".join(["📅 Прогноз по дням", "", *(
            f"{day_label(dates[i])} {forecast_icon(daily, i)} "
            f"{degrees(daily['temperature_2m_max'][i])} / {degrees(daily['temperature_2m_min'][i])}"
            for i in future
        )])

    def current_weather(self, data, rad_history, now, observed_at=None):
        current, hourly = data["current_weather"], data["hourly"]
        times = [self.local_time(value) for value in hourly["time"]]
        forecast_hour = next((i for i, when in enumerate(times) if when > now), None)
        current_hour = next((i for i, when in enumerate(times) if when >= now), len(times)-1)
        name, icon = STATES.get(current.get("weathercode", 0), ("Неизвестно", "❔"))
        lines = ["🌊 Погода сейчас", "", f"{icon} {degrees(current['temperature'])}C · {name}"]
        direction = current.get("winddirection")
        wind = WIND_DIRECTIONS[round(direction / 45) % 8] if direction is not None else ""
        lines.append(f"🪁 Ветер: {current['windspeed']:.1f} м/с" + (f", {wind}" if wind else ""))
        if forecast_hour is not None:
            lines.append(f"🕒 Ближайший прогноз ({times[forecast_hour]:%H:%M}): "
                         f"{forecast_icon(hourly, forecast_hour)} {degrees(hourly['temperature_2m'][forecast_hour])}C")
        if not times:
            return "\n".join(lines)
        lines.append(f"💧 Влажность: {hourly['relativehumidity_2m'][current_hour]}%")
        pressure = round(hourly["pressure_msl"][current_hour] * .750062)
        pressure_text = f"🔹 Давление: {pressure} мм рт. ст."
        measured = now.timestamp()
        if not self.pressures or measured-self.pressures[-1][0]>=600 or pressure!=self.pressures[-1][1]:
            self.pressures.append((measured, pressure))
            self.pressures = self.pressures[-50:]
        history = [value for ts, value in self.pressures if ts >= measured - 10800]
        if len(history)>1 and history[-1]!=history[0]:
            change = float(history[-1]-history[0])
            arrow = "↗️" if change > 0 else "↘️"
            pressure_text += f" · {arrow} {change:+.1f} мм за 3 ч"
        lines.append(pressure_text)
        if rad_history:
            _, dose = max(rad_history, key=lambda row: float(row[0]))
            lines.append(f"☢️ Радиация: {float(dose):.1f} {RAD_UNIT}")
        if observed_at is not None:
            lines.append(f"🗓️ Данные: {datetime.fromtimestamp(observed_at, MSK):%d.%m %H:%M} МСК")
        return "\n".join(lines)

    @staticmethod
    def radiation(data, field, now):
        rows = [(float(t), float(v)) for t, v in data]
        if not rows or any(not math.isfinite(t) or not math.isfinite(v) or v<0 for t,v in rows):
            raise ValueError("Некорректная история измерений")
        rows.sort()
        history = [f"{datetime.fromtimestamp(ts, MSK):%d.%m %H:%M} · {value:.1f} {RAD_UNIT}" for ts, value in rows[-10:]]
        if field == "history_text":
            return "\n".join(["☢️ История показаний (МСК)", "", *history])
        timestamp, dose = rows[-1]
        recent = [value for ts, value in rows if ts >= now.timestamp()-3600]
        first = f"☢️ Радиационный фон · {dose:.1f} {RAD_UNIT}"
        if len(recent)>1:
            change = recent[-1]-recent[0]
            arrow = "↗" if change > 0 else "↘" if change < 0 else "→"
            first += f" · {arrow} {abs(change):.1f} {RAD_UNIT} за час"
        age = f"Данные за {datetime.fromtimestamp(timestamp, MSK):%d.%m %H:%M} МСК"
        values = [value for _, value in rows]
        levels = ((20, "🟩 Норма"), (50, "🟨 Средний"), (100, "🟧 Повышенный"),
                  (200, "🟥 Опасный"), (math.inf, "🟥 Критический"))
        level = next(label for limit, label in levels if dose < limit)
        stats = f"Мин. {min(values):.1f} · Макс. {max(values):.1f} · Среднее {sum(values)/len(values):.1f} {RAD_UNIT}"
        return "\n".join([first, level, stats, age, "", "Последние показания (МСК)", *history[-4:]])


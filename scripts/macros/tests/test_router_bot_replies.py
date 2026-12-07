import json
from datetime import datetime
from pathlib import Path
import sqlite3
import sys
import unittest
import uuid

BOT = Path(__file__).resolve().parents[1] / "group_bot"
sys.path.insert(0, str(BOT))
from meshcore_data import MSK, PingBotReplies
from router_bot import HELP_TEXT, millis, process, response_for


class RouterReplies(unittest.TestCase):
    def setUp(self):
        self.now = datetime(2026, 12, 7, 9, tzinfo=MSK)
        self.data = {
            "current_weather": {"weathercode": 73, "temperature": -5, "windspeed": 2.4, "winddirection": 90},
            "hourly": {
                "time": ["2026-12-07T12:00", "2026-12-07T15:00"],
                "weathercode": [73, 0],
                "temperature_2m": [-4, -2],
                "relativehumidity_2m": [82, 70],
                "pressure_msl": [1000, 1002],
            },
            "daily": {
                "time": ["2026-12-07", "2026-12-08"],
                "weathercode": [73, 61],
                "temperature_2m_max": [0, 1],
                "temperature_2m_min": [-5, -3],
            },
        }
        self.rad = [[self.now.timestamp()-600, 12], [self.now.timestamp()-300, 13]]
        self.requests = []

    def source(self, name):
        self.requests.append(name)
        return {"data": self.data} if name == "weather_cache.json" else self.rad

    def test_command_bodies_match_meshcore_format(self):
        expected = {
            "weather": "❄️ -5°C Снег | 💧 82%\n↗️ +3° в ближайшие 3 ч\n🌡️ 750 мм\n🪁 → 2.4 м/с\n☢️ 13.0 µR/h",
            "weather_hourly": "Прогноз (шаг 3ч):\n12:00 ❄️ -4°\n15:00 ☀️ -2°",
            "weather_daily": "Прогноз 4д:\nВт 08 🌧️ +1/-3",
            "radiation": "☢️ 13.0 µR/h | ↗ 1.0 (кэш 5м)\nMin 12.0 Max 13.0 Avg 12.5\n🟩 Норма\n08:50 12.0\n08:55 13.0",
            "radiation_history": "08:50 12.0\n08:55 13.0",
        }
        cache, replies = {}, PingBotReplies()
        for filename, body in expected.items():
            definition = json.loads((BOT / "submarine-bot-json" / (filename + ".json")).read_text(encoding="utf-8"))
            self.assertEqual(body, response_for(self, definition, cache, None, replies, self.now))
        self.assertEqual(self.requests, ["weather_cache.json", "rad_history.json"])

    def test_queued_reply_targets_the_original_group_line(self):
        event_id, line_id = str(uuid.uuid4()), str(uuid.uuid4())
        now = millis()
        profile = {"identity": "bot", "name": "Bot", "status": "", "icon": "", "admin": {"id": "admin"},
                   "group": {"id": "group", "members": ["bot", "peer", "admin"], "version": 1}, "exportedAt": now-1000}
        wire = {"group": "group", "op": "line",
                "line": {"id": line_id, "text": "/h", "author": "peer", "time": now}}
        packet = {"packet": {"event": {"kind": "GROUP", "id": event_id, "text": json.dumps(wire)}}}
        outgoing = {}

        class FakeDisk:
            incoming = "in"

            def listing(self, _):
                return [{"name": event_id+".bin", "modified": datetime.now(MSK).isoformat()}]

            def read_packet(self, _):
                return packet

            def send(self, name, payload):
                outgoing[name] = payload

        class FakeEnvelope:
            decode = staticmethod(lambda payload: payload)
            encode = staticmethod(json.dumps)

        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE received(name TEXT PRIMARY KEY, at INTEGER);"
                             "CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB);"
                             "CREATE TABLE cooldown(command TEXT PRIMARY KEY, at INTEGER);"
                             "CREATE TABLE setting(key TEXT PRIMARY KEY, value TEXT);")
            process(profile, FakeDisk(), FakeEnvelope(), db, {}, {})
            reply_id = str(uuid.uuid5(uuid.UUID(line_id), "bot"))
            event = json.loads(outgoing[reply_id+".bin"])["packet"]["event"]
            command_reply = json.loads(event["text"])
            self.assertEqual(command_reply, {"op": "say", "group": "group", "value": HELP_TEXT, "author": line_id})
            self.assertEqual(json.loads(outgoing["ack-"+event_id+".bin"]), {"ack": event_id})


if __name__ == "__main__":
    unittest.main()

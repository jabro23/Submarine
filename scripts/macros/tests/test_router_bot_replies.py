import json
from datetime import datetime
from pathlib import Path
import sqlite3
import sys
import unittest
import uuid
import urllib.error

BOT = Path(__file__).resolve().parents[1] / "group_bot"
sys.path.insert(0, str(BOT))
from meshcore_data import MSK, PingBotReplies
from router_bot import HELP_TEXT, flush_outbox, millis, process, response_for


class RouterOutbox(unittest.TestCase):
    def test_failed_object_does_not_block_independent_ack(self):
        class Disk:
            sent = []

            def send(self, name, packet):
                if name == "bad.bin":
                    raise urllib.error.HTTPError("", 423, "", {}, None)
                self.sent.append(name)

        disk = Disk()
        with sqlite3.connect(":memory:") as db:
            db.execute("CREATE TABLE outbox (name TEXT PRIMARY KEY, packet BLOB)")
            db.executemany("INSERT INTO outbox VALUES (?,?)", [("bad.bin", b"bad"), ("ack-good.bin", b"ack")])
            flush_outbox(disk, db)
            flush_outbox(disk, db)
            self.assertEqual(disk.sent, ["ack-good.bin"])
            self.assertEqual(db.execute("SELECT name FROM outbox").fetchall(), [("bad.bin",)])
            self.assertEqual(db.execute("SELECT attempts FROM outbox_retry").fetchone(), (1,))

    def test_restart_preserves_reply_order_and_independent_ack(self):
        import tempfile
        class Disk:
            sent = []
            def send(self, name, packet):
                if name == "first.bin" and not self.sent:
                    raise urllib.error.HTTPError("", 423, "", {}, None)
                self.sent.append(name)
        disk = Disk()
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "legacy.sqlite"
            db = sqlite3.connect(path)
            db.execute("CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB)")
            db.executemany("INSERT INTO outbox VALUES (?,?)",
                           [(name, b"x") for name in ("first.bin","second.bin","ack-ok.bin")])
            flush_outbox(disk, db)
            db.close()
            db = sqlite3.connect(path)
            try:
                flush_outbox(disk, db)
                self.assertEqual(disk.sent, ["ack-ok.bin"])
                db.execute("UPDATE outbox_retry SET retry_at=0")
                flush_outbox(disk, db)
                flush_outbox(disk, db)
                self.assertEqual(disk.sent, ["ack-ok.bin","first.bin","second.bin"])
            finally:
                db.close()

    def test_429_pauses_the_whole_outbox(self):
        class Disk:
            attempted = []

            def send(self, name, packet):
                self.attempted.append(name)
                raise urllib.error.HTTPError("", 429, "", {"Retry-After": "120"}, None)

        disk = Disk()
        with sqlite3.connect(":memory:") as db:
            db.execute("CREATE TABLE outbox (name TEXT PRIMARY KEY, packet BLOB)")
            db.executemany("INSERT INTO outbox VALUES (?,?)", [("one.bin", b"1"), ("two.bin", b"2")])
            flush_outbox(disk, db)
            flush_outbox(disk, db)
            self.assertEqual(disk.attempted, ["one.bin"])
            self.assertEqual(db.execute("SELECT COUNT(*) FROM outbox").fetchone(), (2,))
            self.assertGreater(db.execute("SELECT retry_at FROM outbox_retry WHERE name=''").fetchone()[0], millis())


    def test_retry_acknowledges_original_id_and_detects_conflicting_content(self):
        event_id=str(uuid.uuid4())
        retry_id=str(uuid.uuid3(uuid.NAMESPACE_URL,event_id))
        conflict_id=str(uuid.uuid3(uuid.NAMESPACE_URL,retry_id))
        modified=datetime.now(MSK).isoformat()
        packet={"packet":{"event":{"id":event_id,"kind":"MESSAGE","text":"original"}}}

        class Disk:
            incoming="test"
            packets={}
            sent={}

            def listing(self, mailbox):
                return [{"name":name,"modified":modified} for name in self.packets]

            def read_packet(self,name):
                return json.dumps(self.packets[name]).encode()

            def send(self,name,data):
                self.sent[name]=json.loads(data)

        disk=Disk()
        envelope=type("Envelope",(),{"decode":staticmethod(json.loads),
                                    "encode":staticmethod(lambda message:json.dumps(message).encode())})()
        profile={"group":{},"exportedAt":millis()-1000}
        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE received(name TEXT PRIMARY KEY, at INTEGER);"
                             "CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB);")
            disk.packets={event_id+".bin":packet}
            process(profile,disk,envelope,db,{},{})
            conflict={"packet":{"event":dict(packet["packet"]["event"],text="changed")}}
            disk.packets={retry_id+".bin":packet,conflict_id+".bin":conflict}
            process(profile,disk,envelope,db,{},{})
            self.assertEqual(disk.sent,{"ack-"+event_id+".bin":{"ack":event_id},
                                        "ack-"+retry_id+".bin":{"ack":event_id}})
            self.assertEqual(db.execute("SELECT COUNT(*) FROM received_events").fetchone()[0],1)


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
        return {"ts": self.now.timestamp(), "data": self.data} if name == "weather_cache.json" else self.rad

    def test_command_bodies_include_details_and_units(self):
        expected = {
            "weather": "🌊 Погода сейчас\n\n❄️ −5°C · Снег\n🪁 Ветер: 2.4 м/с, восточный\n"
                       "🕒 Ближайший прогноз (12:00): ❄️ −4°C\n💧 Влажность: 82%\n🔹 Давление: 750 мм рт. ст.\n"
                       "☢️ Радиация: 13.0 мкР/ч\n🗓️ Данные: 07.12 09:00 МСК",
            "weather_hourly": "🕒 Почасовой прогноз (шаг 3 ч)\n\nПн 07 · 12:00 ❄️ −4°\nПн 07 · 15:00 ☀️ −2°",
            "weather_daily": "📅 Прогноз по дням\n\nВт 08 🌧️ +1° / −3°",
            "radiation": "☢️ Радиационный фон · 13.0 мкР/ч · ↗ 1.0 мкР/ч за час\n🟩 Норма\n"
                         "Мин. 12.0 · Макс. 13.0 · Среднее 12.5 мкР/ч\nДанные за 07.12 08:55 МСК\n\n"
                         "Последние показания (МСК)\n07.12 08:50 · 12.0 мкР/ч\n07.12 08:55 · 13.0 мкР/ч",
            "radiation_history": "☢️ История показаний (МСК)\n\n07.12 08:50 · 12.0 мкР/ч\n07.12 08:55 · 13.0 мкР/ч",
        }
        cache, replies = {}, PingBotReplies()
        for filename, body in expected.items():
            definition = json.loads((BOT / "submarine-bot-json" / (filename + ".json")).read_text(encoding="utf-8"))
            self.assertEqual(body, response_for(self, definition, cache, None, replies, self.now))
        self.assertEqual(self.requests, ["weather_cache.json", "rad_history.json"])

    def test_legacy_titles_do_not_duplicate_detailed_headings(self):
        cases = {
            "weather": "🌊 Погода сейчас",
            "radiation_history": "☢️ История показаний",
        }
        cache, replies = {}, PingBotReplies()
        for filename, title in cases.items():
            with self.subTest(filename=filename):
                definition = json.loads((BOT / "submarine-bot-json" / (filename + ".json")).read_text(encoding="utf-8"))
                definition["reply"] = f"{title}\n\n{{value}}"
                actual = response_for(self, definition, cache, None, replies, self.now)
                self.assertTrue(actual.startswith(title))
                self.assertEqual(1, actual.count(title))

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
            other_group = dict(profile, group=dict(profile["group"], id="other-group"))
            process(other_group, FakeDisk(), FakeEnvelope(), db, {}, {})
            self.assertEqual(outgoing, {})
            self.assertEqual(db.execute("SELECT COUNT(*) FROM received").fetchone()[0], 0)
            process(profile, FakeDisk(), FakeEnvelope(), db, {}, {})
            reply_id = str(uuid.uuid5(uuid.UUID(line_id), "bot"))
            event = json.loads(outgoing[reply_id+".bin"])["packet"]["event"]
            command_reply = json.loads(event["text"])
            self.assertEqual(command_reply, {"op": "say", "group": "group", "value": HELP_TEXT, "author": line_id})
            self.assertEqual(json.loads(outgoing["ack-"+event_id+".bin"]), {"ack": event_id})


if __name__ == "__main__":
    unittest.main()

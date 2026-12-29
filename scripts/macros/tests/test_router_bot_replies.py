import hashlib
import json
from datetime import datetime
from pathlib import Path
import sqlite3
import sys
import unittest
from unittest.mock import patch
import uuid
import urllib.error

BOT = Path(__file__).resolve().parents[1] / "group_bot"
sys.path.insert(0, str(BOT))
from meshcore_data import MSK, PingBotReplies
from router_bot import Envelope, GroupMesh, HELP_TEXT, exchange_group, flush_outbox, millis, process, response_for


class RouterOutbox(unittest.TestCase):
    def test_compact_listing_preserves_pages_when_api_caps_limit(self):
        from router_bot import Disk
        disk = Disk.__new__(Disk)
        disk.public = "public"
        disk.incoming = "/inbox"
        rows = [{"name": str(i)} for i in range(2101)]
        offsets = []
        def page(endpoint, params):
            start = params["offset"]
            offsets.append(start)
            self.assertEqual(params["limit"], 1000)
            self.assertIn("_embedded.items.type", params["fields"])
            return {"_embedded": {"total": len(rows), "items": rows[start:start+800]}}
        disk.api = page
        self.assertEqual(list(disk.listing(disk.incoming)), rows)
        self.assertEqual(offsets, [0,800,1600])

    def test_old_directories_do_not_hide_fresh_commands(self):
        old = datetime.fromtimestamp((millis()-300_000)/1000, MSK).isoformat()
        new = datetime.now(MSK).isoformat()
        name = str(uuid.uuid4())+".bin"
        class Disk:
            incoming = "/inbox"
            reads = []
            def listing(self, path):
                for _ in range(101):
                    yield {"type":"dir","modified":old,"name":str(uuid.uuid4())+".meta"}
                yield {"type":"file","modified":new,"name":name}
                yield {"type":"file","modified":old,"name":str(uuid.uuid4())+".bin"}
                raise AssertionError("Should stop at the old file")
            def read_packet(self, filename):
                self.reads.append(filename)
        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE received(name TEXT PRIMARY KEY, at INTEGER);"
                             "CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB);")
            process({"group":{}, "exportedAt":millis()-1000}, Disk(), None, db, {}, {})
            self.assertEqual(Disk.reads, [name])

    def test_incomplete_packet_is_retried_without_repeatedly_reading_disk(self):
        packet_id = str(uuid.uuid4())
        name = packet_id + ".meta"
        profile = {"group": {}, "exportedAt": millis() - 1_000}
        modified = datetime.now().astimezone().isoformat()

        class FakeDisk:
            incoming = "/inbox"

            def __init__(self):
                self.reads = 0

            def listing(self, mailbox):
                return [{"name": name, "modified": modified}]

            def read_packet(self, filename):
                self.reads += 1
                return None

        disk = FakeDisk()
        cache = {}
        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE received(name TEXT PRIMARY KEY, at INTEGER);"
                             "CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB);")
            with patch("router_bot.time.monotonic", return_value=100):
                process(profile, disk, None, db, {}, cache)
                process(profile, disk, None, db, {}, cache)
            self.assertEqual(disk.reads, 1)
            with patch("router_bot.time.monotonic", return_value=109):
                process(profile, disk, None, db, {}, cache)
            self.assertEqual(disk.reads, 2)

    def test_incomplete_routes_back_off_and_resume_when_progress_is_made(self):
        profile = {"identity": "bot", "admin": {"id": "admin"}, "directInvitation": "test",
                   "group": {"id": str(uuid.uuid4()), "members": ["admin","bot","a","b"]}}
        with sqlite3.connect(":memory:") as db:
            db.execute("CREATE TABLE setting(key TEXT PRIMARY KEY, value TEXT)")
            mesh = GroupMesh(profile, None, None, db)
            mesh.members = frozenset(mesh.group["members"])
            mesh.state["epoch"] = 1
            with patch.object(mesh, "control") as send, patch("router_bot.millis") as clock:
                for minute in range(60):
                    clock.return_value = 10000000 + minute * 60000
                    mesh.reconcile()
                self.assertEqual(send.call_count, 5)
                mesh.channels["a"] = (None, None)
                mesh.reconcile()
                self.assertEqual(send.call_count, 6)
                mesh.channels["b"] = (None, None)
                mesh.reconcile()
                send.assert_called_with("meshReady", 1)

    def test_large_group_publishes_one_body_with_individual_tickets(self):
        members = ["admin", "bot", "ready1", "ready2"] + [f"waiting{i}" for i in range(6)]
        profile = {"identity": "bot", "admin": {"id": "admin"}, "name": "Bot", "status": "", "icon": "",
                   "group": {"id": str(uuid.uuid4()), "version": 1, "members": members}}

        class FakeEnvelope:
            peer = "bot"
            encode = staticmethod(json.dumps)
            encrypt_bytes = staticmethod(lambda data: data)
            decrypt_bytes = staticmethod(lambda data: data)
            decode_shared = Envelope.decode_shared

            def __init__(self, own):
                self.own = own

        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB);"
                             "CREATE TABLE setting(key TEXT PRIMARY KEY, value TEXT);")
            mesh = GroupMesh(profile, None, FakeEnvelope("admin"), db)
            mesh.members = frozenset(members)
            for name in ("ready1", "ready2"):
                mesh.channels[name] = (None, FakeEnvelope(name))
            mesh.state.update(progressive_peers=["ready1", "ready2"], shared_peers=["ready1", "ready2"])
            command = {"id": str(uuid.uuid4()), "author": "ready1", "text": "/help"}
            immediate = mesh.response(command, HELP_TEXT)
            feed = db.execute("SELECT name,packet FROM outbox WHERE name LIKE '%:feed'").fetchall()
            self.assertEqual(len(feed), 1)
            name, post = feed[0]
            line_id = name.removesuffix(".bin:feed")
            self.assertEqual(len(json.loads(post)["tickets"]), 2)
            for recipient in ("ready1", "ready2"):
                event = FakeEnvelope(recipient).decode_shared(post, line_id)["packet"]["event"]
                self.assertEqual(event["chatId"], recipient)
                self.assertEqual(json.loads(event["text"])["line"]["text"], HELP_TEXT)
            self.assertIsNone(FakeEnvelope("waiting0").decode_shared(post, line_id))
            self.assertEqual(db.execute("SELECT count(*) FROM outbox").fetchone()[0], 2)

            with patch.object(mesh, "send") as send:
                flush_outbox(mesh, db, immediate=immediate)
                send.assert_called_once_with(name, post)

    def test_partial_routes_send_direct_and_relay_only_for_waiting_members(self):
        members = ["admin", "bot", "ready", "waiting"]
        profile = {"identity": "bot", "admin": {"id": "admin"}, "name": "Bot", "status": "", "icon": "",
                   "group": {"id": str(uuid.uuid4()), "version": 1, "members": members}}

        class FakeEnvelope:
            encode = staticmethod(json.dumps)

        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB);"
                             "CREATE TABLE setting(key TEXT PRIMARY KEY, value TEXT);")
            envelope = FakeEnvelope()
            mesh = GroupMesh(profile, None, envelope, db)
            mesh.members = frozenset(members)
            mesh.channels["ready"] = (None, envelope)
            mesh.state["progressive_peers"] = ["ready"]
            command = {"id": str(uuid.uuid4()), "author": "ready", "text": "/help"}
            reply_id = str(uuid.uuid5(uuid.UUID(command["id"]), "bot"))
            mesh.response(command, HELP_TEXT)
            queued = {name: json.loads(packet)["packet"]["event"]
                      for name, packet in db.execute("SELECT name,packet FROM outbox")}
            direct = json.loads(queued[reply_id+".bin:ready"]["text"])
            relay = json.loads(queued[reply_id+".bin"]["text"])
            self.assertEqual(relay["members"], ["relay:admin", "relay:waiting"])
            expected = uuid.UUID(bytes=hashlib.md5(("bot/"+reply_id).encode()).digest(), version=3)
            self.assertEqual(direct["line"]["id"], str(expected))
            self.assertEqual(direct["version"], 1)

    def test_direct_command_reaches_group_when_admin_mailbox_is_unavailable(self):
        now = millis()
        group_id = str(uuid.uuid4())
        line_id = str(uuid.uuid4())
        members = ["admin", "bot", "other", "s22"]
        event_id = str(uuid.uuid4())
        profile = {"identity": "bot", "admin": {"id": "admin"}, "exportedAt": now-1000,
                   "group": {"id": group_id, "version": 1, "members": members},
                   "directInvitation": "bot-link", "name": "Bot", "status": "", "icon": ""}

        class FakeDisk:
            incoming = "/test"
            sent = {}
            def __init__(self, _profile, peer=None):
                self.id = "admin" if peer is None else peer["id"]
                self.messages = {}
            def listing(self, _):
                if self.id == "admin":
                    raise urllib.error.HTTPError("", 404, "", {}, None)
                return [{"name": name, "modified": datetime.now(MSK).isoformat()} for name in self.messages]
            def read_packet(self, name):
                return self.messages[name]
            def send(self, name, payload):
                self.sent[self.id, name] = json.loads(payload)

        class FakeEnvelope:
            def __init__(self, *_): pass
            decode = staticmethod(lambda payload: payload)
            encode = staticmethod(json.dumps)

        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE received(name TEXT PRIMARY KEY, at INTEGER);"
                             "CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB);"
                             "CREATE TABLE setting(key TEXT PRIMARY KEY, value TEXT);")
            with patch("router_bot.Disk", FakeDisk), patch("router_bot.Envelope", FakeEnvelope), \
                    patch("router_bot.peer_from_invitation", side_effect=lambda _link, author: {"id": author}):
                admin_disk, admin_envelope = FakeDisk(profile), FakeEnvelope()
                mesh = GroupMesh(profile, admin_disk, admin_envelope, db)
                with db:
                    mesh.reconcile()
                    for peer in ("s22", "other"):
                        mesh.receive_control({"op": "meshRouteRelay", "members": members, "version": now,
                                              "author": peer, "value": "test-invitation"})
                    mesh.receive_control({"op": "meshRoster", "members": members, "version": 2})
                    mesh.reconcile()
                    self.assertFalse(mesh.active)
                    mesh.receive_control({"op": "meshActive", "members": members, "version": 2})
                # Restart before the administrator disconnects and the direct command is sent.
                mesh = GroupMesh(profile, admin_disk, admin_envelope, db)
                with db:
                    mesh.reconcile()
                self.assertTrue(mesh.active)
                command = {"group": group_id, "op": "meshLine", "version": 2, "line": {
                    "id": line_id, "author": "s22", "name": "S22", "text": "/help", "time": now}}
                mesh.channels["s22"][0].messages[event_id+".bin"] = {"packet": {"event": {
                    "id": event_id, "origin": "s22", "chatId": "bot", "kind": "GROUP", "text": json.dumps(command)}}}
                exchange_group(profile, admin_disk, admin_envelope, db, {}, {}, None, PingBotReplies(), mesh)
                reply_id = str(uuid.uuid5(uuid.UUID(line_id), "bot"))
                for recipient in ("s22", "other"):
                    response = FakeDisk.sent[recipient, reply_id+".bin"]["packet"]["event"]
                    self.assertEqual(response["chatId"], recipient)
                    wire = json.loads(response["text"])
                    self.assertEqual(wire["op"], "meshLine")
                    self.assertEqual(wire["author"], line_id)
                    self.assertEqual(wire["line"]["text"], HELP_TEXT)
                self.assertEqual(FakeDisk.sent["s22", "ack-"+event_id+".bin"], {"ack": event_id})

    def test_immediate_reply_prefers_author_without_overtaking_older_packets(self):
        class Disk:
            def __init__(self):
                self.sent = []
            def send(self, name, packet):
                self.sent.append(name)

        disk = Disk()
        with sqlite3.connect(":memory:") as db:
            db.execute("CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB)")
            for name in ("other.bin:peer", "old.bin:author", "reply.bin:author", "reply.bin:feed"):
                db.execute("INSERT INTO outbox VALUES (?,?)", (name, b"packet"))
            flush_outbox(disk, db, immediate="reply.bin:author")
            self.assertEqual(disk.sent, [])
            flush_outbox(disk, db, immediate="reply.bin:feed")
            self.assertEqual(disk.sent, ["reply.bin:feed"])
            flush_outbox(disk, db)
            self.assertLess(disk.sent.index("old.bin:author"), disk.sent.index("reply.bin:author"))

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

    def test_new_member_command_waits_for_roster_and_has_its_own_cooldown(self):
        now = millis()
        profile = {"identity": "bot", "name": "Bot", "status": "", "icon": "", "admin": {"id": "admin"},
                   "group": {"id": "group", "members": ["bot", "known"], "version": 1}, "exportedAt": now-120*60_000}
        outgoing = {}
        packets = {}

        class FakeDisk:
            incoming = "in"
            def listing(self, _):
                return [{"name": name, "modified": datetime.now(MSK).isoformat()} for name in packets]
            def read_packet(self, name):
                return packets[name]
            def send(self, name, payload):
                outgoing[name] = payload

        class FakeEnvelope:
            decode = staticmethod(lambda payload: payload)
            encode = staticmethod(json.dumps)

        def add(kind, **fields):
            event_id = str(uuid.uuid4())
            wire = {"group": "group", "op": kind, "version": 2, **fields}
            packets[event_id+".bin"] = {"packet": {"event": {"kind": "GROUP", "id": event_id, "text": json.dumps(wire)}}}
            return event_id

        new_line, known_line, expired_line = (str(uuid.uuid4()) for _ in range(3))
        new_event = add("line", line={"id": new_line, "text": "/help.", "author": "new", "time": now-35*60_000})
        add("line", line={"id": expired_line, "text": "/help", "author": "known", "time": now-65*60_000})
        add("line", line={"id": known_line, "text": "/help", "author": "known", "time": now})
        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE received(name TEXT PRIMARY KEY, at INTEGER);"
                             "CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB);"
                             "CREATE TABLE cooldown(command TEXT PRIMARY KEY, at INTEGER);"
                             "CREATE TABLE setting(key TEXT PRIMARY KEY, value TEXT);")
            process(profile, FakeDisk(), FakeEnvelope(), db, {}, {})
            self.assertNotIn("ack-"+new_event+".bin", outgoing)
            self.assertIn(str(uuid.uuid5(uuid.UUID(known_line), "bot"))+".bin", outgoing)
            add("roster", members=["bot", "known", "new"])
            process(profile, FakeDisk(), FakeEnvelope(), db, {}, {})
            process(profile, FakeDisk(), FakeEnvelope(), db, {}, {})
            self.assertIn("ack-"+new_event+".bin", outgoing)
            self.assertIn(str(uuid.uuid5(uuid.UUID(new_line), "bot"))+".bin", outgoing)
            self.assertNotIn(str(uuid.uuid5(uuid.UUID(expired_line), "bot"))+".bin", outgoing)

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

"""Local broker for signed group applications. Run behind HTTPS for remote use."""

import argparse
import hashlib
import hmac
import json
import os
import re
import sqlite3
import time
from contextlib import closing, contextmanager
from http import HTTPStatus
from pathlib import Path
from urllib.parse import urlsplit
from wsgiref.simple_server import WSGIRequestHandler, make_server

from cryptography.exceptions import InvalidSignature

from relay_protocol import hex_id, identity_uid, lines, verify
from relay_transport import b64, unb64

DURATIONS = {"day": 86400, "week": 7 * 86400, "month": 30 * 86400, "unlimited": None}
REQUEST_RETENTION = 30 * 86400
LINK_RETENTION = 60 * 86400
MAX_BODY = 24 * 1024
SCHEMA = """
CREATE TABLE IF NOT EXISTS links (
    id TEXT PRIMARY KEY, owner TEXT NOT NULL, group_id TEXT NOT NULL,
    descriptor TEXT NOT NULL, expires INTEGER, closed INTEGER
);
CREATE UNIQUE INDEX IF NOT EXISTS one_open_link ON links(owner, group_id) WHERE closed IS NULL;
CREATE TABLE IF NOT EXISTS applications (
    link TEXT NOT NULL REFERENCES links(id) ON DELETE CASCADE,
    guest TEXT NOT NULL, request TEXT NOT NULL, envelope TEXT NOT NULL,
    submitted INTEGER NOT NULL, decision TEXT, decision_at INTEGER,
    PRIMARY KEY (link, guest), UNIQUE (link, request)
);
CREATE INDEX IF NOT EXISTS recent_applications ON applications(link, submitted);
"""


class Rejected(Exception):
    def __init__(self, status, code):
        super().__init__(code)
        self.status = HTTPStatus(status)
        self.code = code


def encoded(value, maximum):
    if not isinstance(value, str) or not 1 <= len(value) <= maximum or not re.fullmatch(r"[A-Za-z0-9_-]+", value):
        raise Rejected(400, "invalid_encoding")
    return value


def canonical(value):
    return json.dumps(value, ensure_ascii=True, separators=(",", ":"), sort_keys=True).encode("ascii")


def signed_bytes(action, link, timestamp, payload, contact=False):
    protocol = "submarine-contact-join/v1" if contact else "submarine-group-join/v1"
    return lines(protocol, action, link, timestamp, hashlib.sha256(canonical(payload)).hexdigest())


class GroupJoinBroker:
    def __init__(self, database, provision_key, clock=None, public_origin=None, contact=False):
        if not isinstance(provision_key, str) or len(provision_key) < 32 or not provision_key.isascii():
            raise ValueError("A private provisioning key of at least 32 ASCII characters is required")
        self.database = database
        self.contact = contact
        self.provision_key = provision_key
        self.clock = clock or time.time
        self.public_origin = public_origin.rstrip("/") if public_origin else None
        if self.public_origin:
            origin = urlsplit(self.public_origin)
            if (not origin.hostname or origin.username is not None or origin.path or origin.query or origin.fragment
                    or (origin.scheme != "https" and
                        (origin.scheme != "http" or origin.hostname not in ("localhost", "127.0.0.1")))):
                raise ValueError("Invalid public origin")
        with self.transaction() as db:
            db.executescript(SCHEMA)
            if self.contact:
                db.execute("BEGIN IMMEDIATE")
                if not any(column["name"] == "receipt" for column in db.execute("PRAGMA table_info(applications)")):
                    db.execute("ALTER TABLE applications ADD COLUMN receipt TEXT")

    @contextmanager
    def transaction(self):
        db = sqlite3.connect(self.database, timeout=5)
        db.row_factory = sqlite3.Row
        try:
            db.execute("PRAGMA foreign_keys=ON")
            db.execute("BEGIN IMMEDIATE")
            with db:
                yield db
        finally:
            db.close()

    def remove_old_records(self, db, now):
        db.execute(
            "DELETE FROM applications WHERE COALESCE(decision_at, submitted) <= ?", (now - REQUEST_RETENTION,)
        )
        db.execute(
            "DELETE FROM links WHERE COALESCE(closed, expires) <= ? AND NOT EXISTS "
            "(SELECT 1 FROM applications WHERE applications.link=links.id)", (now - LINK_RETENTION,)
        )

    def link(self, db, link_id):
        if not hex_id(link_id, 32):
            raise Rejected(404, "link_not_found")
        row = db.execute("SELECT * FROM links WHERE id=?", (link_id,)).fetchone()
        if row is None:
            raise Rejected(404, "link_not_found")
        return row

    def require_open(self, row, now):
        if row["closed"] is not None or (row["expires"] is not None and row["expires"] <= now):
            raise Rejected(410, "link_inactive")

    def public_link(self, link_id):
        with closing(sqlite3.connect(self.database, timeout=5)) as db:
            db.row_factory = sqlite3.Row
            row = self.link(db, link_id)
            self.require_open(row, int(self.clock()))
            return {"descriptor": row["descriptor"], "expires": row["expires"]}

    def command(self, link_id, value, authorization=""):
        now = int(self.clock())
        if not hex_id(link_id, 32) or not isinstance(value, dict) or set(value) != {"action", "time", "key", "sig", "data"}:
            raise Rejected(400, "invalid_command")
        action, timestamp, payload = value["action"], value["time"], value["data"]
        if (not isinstance(action, str) or not re.fullmatch(r"[a-z]+", action)
                or type(timestamp) is not int or abs(timestamp - now) > 120 or not isinstance(payload, dict)):
            raise Rejected(400, "invalid_command")
        # Reject unauthorized creation before doing public-key work or opening the database.
        if action == "create":
            expected = "Bearer " + self.provision_key
            if not isinstance(authorization, str) or not authorization.isascii() or not hmac.compare_digest(authorization, expected):
                raise Rejected(403, "provisioning_required")
        try:
            key = unb64(encoded(value["key"], 1400))
            sender = identity_uid(key)
            verify(key, signed_bytes(action, link_id, timestamp, payload, self.contact), unb64(encoded(value["sig"], 2200)))
        except (ValueError, InvalidSignature):
            raise Rejected(403, "invalid_signature") from None
        with self.transaction() as db:
            self.remove_old_records(db, now)
            if action == "create":
                return self.create(db, link_id, sender, payload, now)
            row = self.link(db, link_id)
            if action == "apply":
                return self.apply(db, row, sender, payload, now)
            if action == "status" and not payload:
                return self.status(db, link_id, sender)
            if sender != row["owner"]:
                raise Rejected(403, "owner_required")
            if action == "revoke" and not payload:
                db.execute("UPDATE links SET closed=COALESCE(closed, ?) WHERE id=?", (now, link_id))
                return {"revoked": True}
            if action == "list" and not payload:
                return {"applications": [dict(item) for item in db.execute(
                    "SELECT guest, request, envelope, submitted FROM applications "
                    "WHERE link=? AND decision IS NULL ORDER BY submitted, request", (link_id,)
                )]}
            if action == "decide":
                return self.decide(db, link_id, payload, now)
            raise Rejected(400, "invalid_command")

    def create(self, db, link_id, owner, payload, now):
        if (set(payload) != {"group", "duration", "descriptor"} or not hex_id(payload["group"], 32)
                or not isinstance(payload["duration"], str) or payload["duration"] not in DURATIONS):
            raise Rejected(400, "invalid_link")
        descriptor = encoded(payload["descriptor"], 9000)
        group = payload["group"]
        duration = DURATIONS[payload["duration"]]
        existing = db.execute("SELECT * FROM links WHERE id=?", (link_id,)).fetchone()
        if existing is not None:
            if (existing["owner"], existing["group_id"], existing["descriptor"]) != (owner, group, descriptor):
                raise Rejected(409, "link_conflict")
            self.require_open(existing, now)
            return {"expires": existing["expires"]}
        if db.execute("SELECT COUNT(*) FROM links WHERE owner=?", (owner,)).fetchone()[0] >= 100:
            raise Rejected(429, "link_limit")
        db.execute("UPDATE links SET closed=? WHERE owner=? AND group_id=? AND closed IS NULL", (now, owner, group))
        expires = None if duration is None else now + duration
        db.execute("INSERT INTO links VALUES (?, ?, ?, ?, ?, NULL)", (link_id, owner, group, descriptor, expires))
        return {"expires": expires}

    def apply(self, db, row, guest, payload, now):
        if set(payload) != {"request", "envelope"} or not hex_id(payload["request"], 32):
            raise Rejected(400, "invalid_application")
        envelope = encoded(payload["envelope"], 16000)
        link_id = row["id"]
        previous = db.execute(
            "SELECT request, envelope FROM applications WHERE link=? AND guest=?", (link_id, guest)
        ).fetchone()
        if previous is not None:
            if (previous["request"], previous["envelope"]) == (payload["request"], envelope):
                return self.status(db, link_id, guest)
            raise Rejected(409, "application_exists")
        self.require_open(row, now)
        if guest == row["owner"]:
            raise Rejected(400, "owner_cannot_apply")
        if db.execute(
            "SELECT 1 FROM applications JOIN links ON links.id=applications.link "
            "WHERE links.owner=? AND links.group_id=? AND applications.guest=? AND applications.decision IS NULL",
            (row["owner"], row["group_id"], guest),
        ).fetchone():
            raise Rejected(409, "application_exists")
        if db.execute("SELECT 1 FROM applications WHERE link=? AND request=?", (link_id, payload["request"])).fetchone():
            raise Rejected(409, "request_conflict")
        if db.execute(
            "SELECT COUNT(*) FROM applications WHERE link=? AND (decision IS NULL OR submitted>?)",
            (link_id, now - 3600),
        ).fetchone()[0] >= 30:
            raise Rejected(429, "application_limit")
        db.execute(
            "INSERT INTO applications (link, guest, request, envelope, submitted) VALUES (?, ?, ?, ?, ?)",
            (link_id, guest, payload["request"], envelope, now),
        )
        return self.status(db, link_id, guest)

    def status(self, db, link_id, guest):
        row = db.execute(
            "SELECT * FROM applications WHERE link=? AND guest=?", (link_id, guest)
        ).fetchone()
        if row is None:
            raise Rejected(404, "application_not_found")
        result = {"request": row["request"], "state": row["decision"] or "pending"}
        if self.contact and row["receipt"]:
            result["receipt"] = row["receipt"]
        return result

    def decide(self, db, link_id, payload, now):
        fields = {"request", "decision", "receipt"} if self.contact else {"request", "decision"}
        if (set(payload) != fields or not hex_id(payload["request"], 32)
                or payload["decision"] not in ("approved", "declined")):
            raise Rejected(400, "invalid_decision")
        row = db.execute(
            "SELECT guest, decision FROM applications WHERE link=? AND request=?", (link_id, payload["request"])
        ).fetchone()
        if row is None:
            raise Rejected(404, "application_not_found")
        if row["decision"] is not None and row["decision"] != payload["decision"]:
            raise Rejected(409, "decision_conflict")
        if self.contact:
            receipt = encoded(payload["receipt"], 2200)
            db.execute(
                "UPDATE applications SET decision=?, decision_at=?, receipt=? WHERE link=? AND request=? AND decision IS NULL",
                (payload["decision"], now, receipt, link_id, payload["request"]),
            )
        else:
            db.execute(
                "UPDATE applications SET decision=?, decision_at=? WHERE link=? AND request=? AND decision IS NULL",
                (payload["decision"], now, link_id, payload["request"]),
            )
        return self.status(db, link_id, row["guest"])

    def __call__(self, env, start_response):
        try:
            public_path = "c" if self.contact else "j"
            command_path = "v1/contact-joins" if self.contact else "v1/group-joins"
            health_path = "/contact-health" if self.contact else "/health"
            if env.get("PATH_INFO") == health_path and env["REQUEST_METHOD"] == "GET":
                body = canonical({"service": "submarine-group-join", "version": 1})
                start_response("200 OK", [("Content-Type", "application/json"), ("Cache-Control", "no-store"),
                                          ("Content-Length", str(len(body)))])
                return [body]
            route = re.fullmatch(rf"/({public_path}|{command_path})/([a-f0-9]{{32}})", env.get("PATH_INFO", ""))
            if route is None:
                raise Rejected(404, "not_found")
            kind, link_id = route.groups()
            if kind == public_path and env["REQUEST_METHOD"] == "GET":
                result = self.public_link(link_id)
                if self.public_origin and "text/html" in env.get("HTTP_ACCEPT", ""):
                    link = b64(f"{self.public_origin}/{public_path}/{link_id}".encode("ascii"))
                    host = "contact-join" if self.contact else "group-join"
                    title = "Приглашение в контакты Submarine" if self.contact else "Приглашение в группу Submarine"
                    body = ('<!doctype html><html lang="ru"><meta charset="utf-8">'
                            '<meta name="viewport" content="width=device-width, initial-scale=1">'
                            '<title>Приглашение Submarine</title><body>'
                            f'<h1>{title}</h1>'
                            f'<a href="submarine://{host}/{link}">Открыть в Submarine</a>'
                            '<p>Если ссылка не открылась, скопируйте адрес страницы и вставьте его в раздел «Приглашения и QR».</p>'
                            '</body></html>').encode("utf-8")
                    start_response("200 OK", [("Content-Type", "text/html; charset=utf-8"),
                                               ("Cache-Control", "no-store"), ("Referrer-Policy", "no-referrer"),
                                               ("Content-Length", str(len(body)))])
                    return [body]
            elif kind == command_path and env["REQUEST_METHOD"] == "POST":
                length = env.get("CONTENT_LENGTH", "")
                if not re.fullmatch(r"[0-9]{1,6}", length) or not 1 <= int(length) <= MAX_BODY:
                    raise Rejected(413, "body_size")
                result = self.command(link_id, json.loads(env["wsgi.input"].read(int(length))), env.get("HTTP_AUTHORIZATION", ""))
            else:
                raise Rejected(405, "method_not_allowed")
            status = HTTPStatus.OK
        except Rejected as error:
            status, result = error.status, {"error": error.code}
        except (UnicodeError, ValueError, RecursionError):
            status, result = HTTPStatus.BAD_REQUEST, {"error": "invalid_json"}
        except sqlite3.Error:
            status, result = HTTPStatus.SERVICE_UNAVAILABLE, {"error": "temporarily_unavailable"}
        body = canonical(result)
        start_response(f"{status.value} {status.phrase}", [
            ("Content-Type", "application/json"), ("Cache-Control", "no-store"),
            ("X-Content-Type-Options", "nosniff"), ("Content-Length", str(len(body))),
        ])
        return [body]


class LocalHandler(WSGIRequestHandler):
    def log_request(self, *args):
        pass


def invitation_broker(database, key, origin, clock=None):
    groups = GroupJoinBroker(database, key, clock=clock, public_origin=origin)
    contacts = GroupJoinBroker(f"{database}.contacts", key, clock=clock, public_origin=origin, contact=True)

    def application(env, start_response):
        path = env.get("PATH_INFO", "")
        broker = contacts if path == "/contact-health" or path.startswith(("/c/", "/v1/contact-joins/")) else groups
        return broker(env, start_response)

    return application


def configured_broker(settings):
    database = Path(settings["SUBMARINE_GROUP_JOIN_DB"]).expanduser()
    if not database.is_absolute():
        raise ValueError("The SQLite file must have an absolute path")
    origin = settings["SUBMARINE_GROUP_JOIN_PUBLIC_ORIGIN"]
    if not origin.startswith("https://"):
        raise ValueError("The public origin must use HTTPS")
    return invitation_broker(database, settings["SUBMARINE_GROUP_JOIN_PROVISION_KEY"], origin)


def main():
    parser = argparse.ArgumentParser(description="Run the local Submarine group application broker")
    storage = parser.add_mutually_exclusive_group(required=True)
    storage.add_argument("--db", help="Local SQLite database file")
    storage.add_argument("--config", type=Path, help="Private JSON settings for a server behind an HTTPS proxy")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--public-origin", help="Canonical HTTPS origin for browser invitations")
    args = parser.parse_args()
    if args.config:
        if args.public_origin:
            parser.error("Set the public origin in the JSON file when using --config")
        try:
            broker = configured_broker(json.loads(args.config.read_text(encoding="utf-8")))
        except (AttributeError, KeyError, TypeError, OSError, ValueError, sqlite3.Error):
            parser.error("Check the private JSON settings and SQLite directory")
    else:
        broker = invitation_broker(args.db, os.environ.get("SUBMARINE_GROUP_JOIN_PROVISION_KEY", ""),
                                   args.public_origin or f"http://127.0.0.1:{args.port}")
    with make_server("127.0.0.1", args.port, broker, handler_class=LocalHandler) as server:
        server.serve_forever()


if __name__ == "__main__":
    main()

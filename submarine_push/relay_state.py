"""SQLite state and the bounded RTDB stream projection."""

import hashlib
import sqlite3
from contextlib import contextmanager

from relay_protocol import BAD_REQUEST, COOLDOWN, KINDS, MAX_MEMBERS, hex_id, millis, validate_request
from relay_transport import RemoteError, slot_hash

SCHEMA = """
CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS members (
    uid TEXT PRIMARY KEY, spki BLOB NOT NULL, epoch TEXT NOT NULL, active INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS grants (
    sender TEXT NOT NULL, target TEXT NOT NULL, kind TEXT NOT NULL,
    PRIMARY KEY (sender, target, kind)
);
CREATE TABLE IF NOT EXISTS challenges (
    uid TEXT PRIMARY KEY, nonce TEXT NOT NULL, expires INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS devices (
    uid TEXT PRIMARY KEY, token TEXT UNIQUE, issued INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS jobs (
    uid TEXT NOT NULL, kind TEXT NOT NULL, fingerprint TEXT NOT NULL,
    event_id TEXT, target TEXT, expires INTEGER NOT NULL, due INTEGER NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0, terminal INTEGER NOT NULL DEFAULT 1,
    PRIMARY KEY (uid, kind)
);
CREATE INDEX IF NOT EXISTS jobs_due ON jobs(terminal, due);
CREATE TABLE IF NOT EXISTS seen (
    uid TEXT NOT NULL, epoch TEXT NOT NULL, id TEXT NOT NULL, expires INTEGER NOT NULL,
    PRIMARY KEY (uid, epoch, id)
);
CREATE TABLE IF NOT EXISTS rates (
    uid TEXT NOT NULL, bucket TEXT NOT NULL, until INTEGER NOT NULL, event_id TEXT NOT NULL,
    PRIMARY KEY (uid, bucket)
);
CREATE TABLE IF NOT EXISTS signal_budget (
    event_id TEXT PRIMARY KEY, kind TEXT NOT NULL, sender TEXT NOT NULL, target TEXT NOT NULL, at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS signal_budget_window ON signal_budget(target, kind, at);
"""


@contextmanager
def transaction(db):
    db.execute("BEGIN IMMEDIATE")
    try:
        yield
    except BaseException:
        db.rollback()
        raise
    else:
        db.commit()


def connect(path):
    db = sqlite3.connect(path, timeout=5, isolation_level=None)
    db.row_factory = sqlite3.Row
    db.execute("PRAGMA busy_timeout = 5000")
    db.execute("PRAGMA secure_delete = ON")
    return db


def setup(db, config):
    db.execute("PRAGMA journal_mode = WAL")
    db.executescript(SCHEMA)
    binding = "|".join((config.relay_id, config.database_url, config.auth_project_id,
                        config.fcm_project_id, config.android_package))
    with transaction(db):
        db.execute("INSERT OR IGNORE INTO settings VALUES ('binding', ?)", (binding,))
        if db.execute("SELECT value FROM settings WHERE key='binding'").fetchone()[0] != binding:
            raise ValueError("state binding")


def authorized(db, sender, target, kind):
    return db.execute("""
        SELECT 1 FROM grants g JOIN members s ON s.uid=g.sender JOIN members t ON t.uid=g.target
        WHERE g.sender=? AND g.target=? AND g.kind=? AND s.active=1 AND t.active=1
        """, (sender, target, kind)).fetchone() is not None


def rate(db, uid, bucket, event_id, now, period):
    row = db.execute("SELECT until, event_id FROM rates WHERE uid=? AND bucket=?", (uid, bucket)).fetchone()
    if row and row["event_id"] == event_id:
        return True
    if row and row["until"] > now:
        return False
    db.execute("INSERT OR REPLACE INTO rates VALUES (?, ?, ?, ?)", (uid, bucket, now + period, event_id))
    return True


def reserve_signal(db, job, now):
    kind, target, event_id = job["kind"], job["target"], job["event_id"]
    if db.execute("SELECT 1 FROM signal_budget WHERE event_id=?", (event_id,)).fetchone():
        return True
    counts = db.execute("""
        SELECT count(*), count(CASE WHEN at>? THEN 1 END),
               count(CASE WHEN sender=? THEN 1 END),
               count(CASE WHEN sender=? AND at>? THEN 1 END)
        FROM signal_budget WHERE target=? AND kind=? AND at>?
        """, (now - 60_000, job["uid"], job["uid"], now - 60_000, target, kind, now - 3_600_000)).fetchone()
    limits = (30, 8, 12, 3) if kind == "call" else (90, 10, 45, 6)
    if any(count >= limit for count, limit in zip(counts, limits)):
        return False
    if not rate(db, target, "target:" + kind, event_id, now, 5_000):
        return False
    db.execute("INSERT INTO signal_budget VALUES (?, ?, ?, ?, ?)", (event_id, kind, job["uid"], target, now))
    return True


def ingest(db, relay, key, uid, kind, slot, now=None):
    if not hex_id(uid, 64) or kind not in KINDS:
        return
    fingerprint = slot_hash(slot)
    if not fingerprint:
        return
    now = millis() if now is None else now
    with transaction(db):
        old = db.execute("SELECT fingerprint FROM jobs WHERE uid=? AND kind=?", (uid, kind)).fetchone()
        if old and old[0] == fingerprint:
            return
        if not old and db.execute("SELECT count(*) FROM jobs").fetchone()[0] >= MAX_MEMBERS * len(KINDS):
            raise RemoteError("local slot limit")
        db.execute("""
            INSERT OR REPLACE INTO jobs(uid,kind,fingerprint,expires,due) VALUES (?, ?, ?, ?, ?)
            """, (uid, kind, fingerprint, now, now))
        value = slot["request"]
        member = db.execute("SELECT * FROM members WHERE uid=?", (uid,)).fetchone()
        try:
            token = validate_request(relay, key, uid, kind, value, member, now)
        except BAD_REQUEST:
            return
        event_id = hashlib.sha256(f"{uid}:{member['epoch']}:{kind}:{value['id']}".encode()).hexdigest()[:32]
        inserted = db.execute("INSERT OR IGNORE INTO seen VALUES (?, ?, ?, ?)",
                              (uid, member["epoch"], value["id"], value["exp"] + 120_000))
        if not inserted.rowcount or not rate(db, uid, "source:" + kind, event_id, now, COOLDOWN[kind]):
            return
        if kind == "register":
            # Keep the timestamp on revocation and on FCM invalidation.
            if token and db.execute("SELECT 1 FROM devices WHERE token=? AND uid<>?", (token, uid)).fetchone():
                return
            db.execute("""
                INSERT INTO devices VALUES (?, ?, ?)
                ON CONFLICT(uid) DO UPDATE SET token=excluded.token, issued=excluded.issued
                WHERE excluded.issued > devices.issued
                """, (uid, token, value["iat"]))
        elif authorized(db, uid, value["target"], kind):
            due = now + (1_500 if kind == "wake" else 0)
            db.execute("""
                UPDATE jobs SET event_id=?,target=?,expires=?,due=?,terminal=0 WHERE uid=? AND kind=?
                """, (event_id, value["target"], value["exp"], due, uid, kind))


class Projection:
    def __init__(self):
        self.tree = {}
        self.initialized = False

    def apply(self, event, message):
        if not isinstance(message, dict) or set(message) != {"path", "data"}:
            raise RemoteError("stream envelope")
        path, value = message["path"], message["data"]
        if not isinstance(path, str) or not path.startswith("/"):
            raise RemoteError("stream path")
        if not self.initialized:
            if event != "put" or path != "/":
                raise RemoteError("missing stream snapshot")
            self.initialized = True
        base = path.strip("/").split("/") if path != "/" else []
        if event == "put":
            changes = [(base, value)]
        else:
            if not isinstance(value, dict):
                raise RemoteError("stream patch")
            changes = [(base + key.split("/"), node) for key, node in value.items()]
        touched = set()
        for parts, node in changes:
            if len(parts) > 4 or (parts and not hex_id(parts[0], 64)):
                raise RemoteError("stream path limit")
            if len(parts) >= 2 and parts[1] not in KINDS:
                raise RemoteError("stream slot unknown")
            self.replace(parts, node)
            touched.add(tuple(parts[:2]))
        if len(self.tree) > MAX_MEMBERS:
            raise RemoteError("stream member limit")
        slots = set()
        for parts in touched:
            if len(parts) == 2:
                slots.add(parts)
            else:
                uids = parts if parts else self.tree
                slots.update((uid, kind) for uid in uids for kind in KINDS)
        for uid, kind in sorted(slots, key=lambda slot: KINDS.index(slot[1])):
            user = self.tree.get(uid)
            if isinstance(user, dict) and kind in user:
                yield uid, kind, user[kind]

    def replace(self, parts, value):
        if not parts:
            if value is not None and not isinstance(value, dict):
                raise RemoteError("stream snapshot")
            self.tree = value or {}
            return
        node = self.tree
        parents = []
        for part in parts[:-1]:
            if not isinstance(node.get(part), dict):
                if value is None:
                    return
                node[part] = {}
            parents.append((node, part))
            node = node[part]
        if value is not None:
            node[parts[-1]] = value
            return
        node.pop(parts[-1], None)
        for parent, key in reversed(parents):
            if parent[key]:
                break
            del parent[key]

#!/usr/bin/env python3
"""Submarine outbound Firebase Push Relay and local operator commands."""

import argparse
import json
import logging
import os
from pathlib import Path
import re
import secrets
import signal
import sqlite3
import threading
import time
from contextlib import closing, contextmanager

import requests
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import x25519

from relay_protocol import (
    BAD_REQUEST, MAX_MEMBERS, enrollment_context, hex_id, identity_uid, millis, verify,
)
from relay_state import Projection, authorized, connect, ingest, reserve_signal, setup, transaction
from relay_transport import (
    Account, DB_SCOPES, FCM_SCOPES, Database, Messaging, OAuth, RemoteError,
    b64, backoff, db_url_is_safe, json_bytes, unb64,
)

LOG = logging.getLogger("submarine_push")
REMOTE_FAILURE = (requests.RequestException, RemoteError, ValueError, KeyError, TypeError)
OPERATION_FAILURE = (OSError, sqlite3.Error) + BAD_REQUEST + REMOTE_FAILURE


class Config:
    def __init__(self, path):
        data = json.loads(Path(path).read_text(encoding="utf-8"))
        self.relay_id = data["relay_id"]
        self.database_url = data["database_url"].rstrip("/")
        self.auth_project_id = data["auth_project_id"]
        self.fcm_project_id = data["fcm_project_id"]
        self.android_package = data["android_package"]
        self.service_account = Path(data["service_account"])
        self.fcm_service_account = Path(data["fcm_service_account"])
        self.relay_key = Path(data["relay_key"])
        self.state_db = Path(data["state_db"])
        if not hex_id(self.relay_id, 32) or not db_url_is_safe(self.database_url):
            raise ValueError("relay config")
        for project in (self.auth_project_id, self.fcm_project_id):
            if not re.fullmatch(r"[a-z][a-z0-9-]{4,28}[a-z0-9]", project):
                raise ValueError("Firebase project")
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+", self.android_package):
            raise ValueError("Android package")

    def accounts(self):
        auth = Account(self.service_account)
        if self.auth_project_id != auth.project:
            raise ValueError("auth account project")
        fcm = auth if self.fcm_service_account == self.service_account else Account(self.fcm_service_account)
        return auth, fcm

    def key(self):
        key = serialization.load_pem_private_key(self.relay_key.read_bytes(), password=None)
        if not isinstance(key, x25519.X25519PrivateKey):
            raise ValueError("relay encryption key")
        return key


def create_private(path, data):
    with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "wb") as file:
        file.write(data)


@contextmanager
def process_lock(config, suffix):
    # OpenWrt and Linux use an advisory lock released automatically after a crash.
    import fcntl
    with open(str(config.state_db) + suffix, "ab") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def listen(config, key, oauth, stop, wake):
    failures = 0
    transport = Database(config, oauth)
    with closing(connect(config.state_db)) as db, closing(transport.client):
        while not stop.is_set():
            started = time.monotonic()
            projection = Projection()
            try:
                for event, message in transport.events(stop):
                    if stop.is_set():
                        return
                    for uid, kind, slot in projection.apply(event, message):
                        if stop.is_set():
                            return
                        ingest(db, config.relay_id, key, uid, kind, slot)
                    wake.set()
            except REMOTE_FAILURE:
                if not stop.is_set():
                    LOG.warning("RTDB stream interrupted")
            if time.monotonic() - started > 60:
                failures = 0
            stop.wait(backoff(failures, ceiling=120))
            failures += 1


def cleanup(config, oauth, stop):
    transport = Database(config, oauth)
    with closing(connect(config.state_db)) as db, closing(transport.client):
        while not stop.is_set():
            now = millis()
            job = db.execute("SELECT * FROM jobs WHERE terminal=1 AND due<=? ORDER BY due LIMIT 1",
                             (now,)).fetchone()
            if not job:
                stop.wait(0.35)
                continue
            identity = (job["uid"], job["kind"], job["fingerprint"])
            try:
                cleared = transport.clear(f"queue/{job['uid']}/{job['kind']}", job["fingerprint"])
            except REMOTE_FAILURE:
                cleared = False
                if job["attempts"] % 5 == 0:
                    LOG.warning("RTDB cleanup delayed")
            if cleared:
                db.execute("DELETE FROM jobs WHERE uid=? AND kind=? AND fingerprint=? AND terminal=1", identity)
            else:
                due = millis() + int(backoff(job["attempts"], base=2) * 1000)
                db.execute("""
                    UPDATE jobs SET due=?,attempts=attempts+1 WHERE uid=? AND kind=? AND fingerprint=? AND terminal=1
                    """, (due, *identity))


def finish(db, identity, now):
    db.execute("""
        UPDATE jobs SET terminal=1,due=?,attempts=0 WHERE uid=? AND kind=? AND fingerprint=?
        """, (now, *identity))


def dispatch(db, messaging, now=None):
    """Process at most one due FCM operation. Return whether FCM was attempted."""
    now = millis() if now is None else now
    with transaction(db):
        db.execute("UPDATE jobs SET terminal=1,due=?,attempts=0 WHERE terminal=0 AND expires<=?", (now, now))
        quota = db.execute("SELECT value FROM settings WHERE key='fcm_pause'").fetchone()
        if quota and int(quota[0]) > now:
            return False
        job = db.execute("""
            SELECT * FROM jobs WHERE terminal=0 AND due<=?
            ORDER BY (kind='call') DESC,due LIMIT 1
            """, (now,)).fetchone()
        if not job:
            return False
        uid, kind, target = job["uid"], job["kind"], job["target"]
        identity = (uid, kind, job["fingerprint"])
        device = db.execute("SELECT token FROM devices WHERE uid=?", (target,)).fetchone()
        token = device[0] if device else None
        if (not token or not authorized(db, uid, target, kind)
                or not reserve_signal(db, job, now)):
            finish(db, identity, now)
            return False
    try:
        outcome, delay = messaging.send(token, kind, job["event_id"], (job["expires"] - now) / 1000,
                                        expires_at=job["expires"])
    except REMOTE_FAILURE:
        outcome, delay = "retry", 10
    completed = max(millis(), now)
    with transaction(db):
        if outcome == "quota":
            db.execute("INSERT OR REPLACE INTO settings VALUES ('fcm_pause', ?)",
                       (str(completed + int(delay * 1000)),))
        if outcome == "unregistered":
            db.execute("UPDATE devices SET token=NULL WHERE uid=? AND token=?", (target, token))
        if outcome in ("retry", "quota"):
            due = completed + int(max(delay, backoff(job["attempts"], base=10)) * 1000)
            if due < job["expires"]:
                db.execute("""
                    UPDATE jobs SET due=?,attempts=attempts+1
                    WHERE uid=? AND kind=? AND fingerprint=? AND terminal=0
                    """, (due, *identity))
                return True
        if outcome == "rejected":
            LOG.warning("FCM rejected a signal; check project, package and IAM")
        finish(db, identity, completed)
    return True


def run(config, db, auth, fcm, key):
    stop, wake, broken = threading.Event(), threading.Event(), threading.Event()

    def shutdown(_sig, _frame):
        stop.set()
        wake.set()

    def guarded(target, *arguments):
        try:
            target(*arguments)
        except Exception:
            LOG.error("Background worker failed")
            broken.set()
            shutdown(None, None)

    for sig in (signal.SIGTERM, signal.SIGINT):
        signal.signal(sig, shutdown)
    db_oauth, fcm_oauth = OAuth(auth, DB_SCOPES), OAuth(fcm, FCM_SCOPES)
    workers = [
        threading.Thread(target=guarded, args=(listen, config, key, db_oauth, stop, wake), daemon=True),
        threading.Thread(target=guarded, args=(cleanup, config, db_oauth, stop), daemon=True),
    ]
    for worker in workers:
        worker.start()
    messaging = Messaging(config, fcm_oauth)
    LOG.info("Relay started")
    maintenance = 0
    try:
        with closing(messaging.client):
            while not stop.is_set():
                now = millis()
                if now >= maintenance:
                    db.execute("DELETE FROM seen WHERE expires<=?", (now,))
                    db.execute("DELETE FROM challenges WHERE expires<=?", (now,))
                    db.execute("DELETE FROM signal_budget WHERE at<=?", (now - 3_600_000,))
                    maintenance = now + 60_000
                if dispatch(db, messaging, now):
                    stop.wait(0.25)
                else:
                    wake.wait(0.2)
                    wake.clear()
    finally:
        shutdown(None, None)
        deadline = time.monotonic() + 55
        for worker in workers:
            worker.join(max(0, deadline - time.monotonic()))
        LOG.info("Relay stopped")
    return int(broken.is_set())


def sync_access(db, transport):
    members = {row["uid"]: row["epoch"] for row in db.execute("SELECT * FROM members WHERE active=1")}
    grants = {}
    for row in db.execute("SELECT * FROM grants"):
        if row["sender"] in members and row["target"] in members:
            grants.setdefault(row["sender"], {}).setdefault(row["target"], {})[row["kind"]] = True
    transport.change("PATCH", "", {"members": members or None, "grants": grants or None})


def admin(config, db, args):
    command = args.command
    if command == "init":
        if not config.relay_key.exists():
            key = x25519.X25519PrivateKey.generate()
            create_private(config.relay_key, key.private_bytes(
                serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption(),
            ))
        print(json_bytes({
            "version": 1, "relayId": config.relay_id, "databaseUrl": config.database_url,
            "authProjectId": config.auth_project_id, "fcmProjectId": config.fcm_project_id,
            "androidPackage": config.android_package,
            "relayPublicKey": b64(config.key().public_key().public_bytes(
                serialization.Encoding.Raw, serialization.PublicFormat.Raw,
            )),
        }).decode())
        return
    if command == "challenge":
        now = millis()
        nonce = secrets.token_hex(32)
        with transaction(db):
            count = db.execute("SELECT count(*) FROM challenges WHERE expires>?", (now,)).fetchone()[0]
            if count >= MAX_MEMBERS:
                raise ValueError("challenge limit")
            db.execute("INSERT OR REPLACE INTO challenges VALUES (?, ?, ?)", (args.uid, nonce, now + 600_000))
        print(nonce)
        return
    auth, _ = config.accounts()
    transport = Database(config, OAuth(auth, DB_SCOPES))
    with closing(transport.client):
        if command == "enroll":
            spki = unb64(Path(args.spki_file).read_text(encoding="ascii").strip())
            proof = unb64(Path(args.proof_file).read_text(encoding="ascii").strip())
            uid = identity_uid(spki)
            if Path(args.token_file).exists():
                raise ValueError("output exists")
            with transaction(db):
                challenge = db.execute("SELECT * FROM challenges WHERE uid=?", (uid,)).fetchone()
                if not challenge or challenge["expires"] <= millis():
                    raise ValueError("missing challenge")
                verify(spki, enrollment_context(config.relay_id, uid, challenge["nonce"]), proof)
                old = db.execute("SELECT * FROM members WHERE uid=?", (uid,)).fetchone()
                epoch = old["epoch"] if old and old["active"] else secrets.token_hex(16)
                if not old and db.execute("SELECT count(*) FROM members").fetchone()[0] >= MAX_MEMBERS:
                    raise ValueError("member limit")
                db.execute("INSERT OR REPLACE INTO members VALUES (?, ?, ?, 1)", (uid, spki, epoch))
                db.execute("DELETE FROM challenges WHERE uid=?", (uid,))
            sync_access(db, transport)
            create_private(args.token_file, (auth.custom_token(uid, config.relay_id, epoch) + "\n").encode())
        elif command == "member-off":
            with transaction(db):
                db.execute("UPDATE members SET active=0 WHERE uid=?", (args.uid,))
                db.execute("DELETE FROM devices WHERE uid=?", (args.uid,))
                db.execute("DELETE FROM challenges WHERE uid=?", (args.uid,))
                db.execute("DELETE FROM grants WHERE sender=? OR target=?", (args.uid, args.uid))
                db.execute("""
                    UPDATE jobs SET terminal=1,due=?,attempts=0
                    WHERE terminal=0 AND (uid=? OR target=?)
                    """, (millis(), args.uid, args.uid))
            sync_access(db, transport)
        elif command in ("allow", "deny"):
            with transaction(db):
                if command == "allow":
                    if db.execute("SELECT count(*) FROM members WHERE active=1 AND uid IN (?,?)",
                                  (args.sender, args.target)).fetchone()[0] != 2:
                        raise ValueError("members required")
                    db.execute("INSERT OR IGNORE INTO grants VALUES (?, ?, ?)", (args.sender, args.target, args.kind))
                else:
                    db.execute("DELETE FROM grants WHERE sender=? AND target=? AND kind=?",
                               (args.sender, args.target, args.kind))
                    db.execute("""
                        UPDATE jobs SET terminal=1,due=?,attempts=0
                        WHERE terminal=0 AND uid=? AND target=? AND kind=?
                        """, (millis(), args.sender, args.target, args.kind))
            sync_access(db, transport)
        elif command == "sync":
            sync_access(db, transport)


def uid_arg(value):
    if not hex_id(value, 64):
        raise argparse.ArgumentTypeError("expected a 64-digit lowercase hex fingerprint")
    return value


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", default="/root/submarine_push/config.json")
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("run", "init", "sync"):
        commands.add_parser(name)
    for name in ("challenge", "member-off"):
        commands.add_parser(name).add_argument("uid", type=uid_arg)
    enroll = commands.add_parser("enroll")
    for name in ("spki_file", "proof_file", "token_file"):
        enroll.add_argument(name)
    for name in ("allow", "deny"):
        grant = commands.add_parser(name)
        grant.add_argument("sender", type=uid_arg)
        grant.add_argument("target", type=uid_arg)
        grant.add_argument("kind", choices=("wake", "call"))
    args = parser.parse_args()
    os.umask(0o077)
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(message)s")
    try:
        config = Config(args.config)
        if args.command == "init":
            config.state_db.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        suffix = ".run.lock" if args.command == "run" else ".admin.lock"
        with process_lock(config, suffix), closing(connect(config.state_db)) as db:
            setup(db, config)
            if args.command == "run":
                auth, fcm = config.accounts()
                return run(config, db, auth, fcm, config.key())
            admin(config, db, args)
        return 0
    except OPERATION_FAILURE:
        LOG.error("Operation failed; check command inputs, configuration, local state and Firebase access")
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

#!/usr/bin/env python3
"""Outbound-only RTDB relay. Reuses the existing Firebase and ECDSA adapters."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import hashlib
import json
import logging
import os
from pathlib import Path
import queue
import re
import secrets
import signal
import sqlite3
import threading
import time

import web_push

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ed25519, x25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from push_relay import Config, OPERATION_FAILURE, REMOTE_FAILURE, create_private, process_lock
from relay_protocol import TTL, COOLDOWN, BAD_REQUEST, hex_id, identity_uid, lines, millis, verify
from relay_state import Projection, connect, transaction
from relay_transport import Database, OAuth, Messaging, DB_SCOPES, FCM_SCOPES, b64, unb64, backoff, json_bytes, slot_hash

MAX_DEVICES = 64
MAX_GRANTS = 100
MAX_BOX = 20_000
# Wire sentinel for an indefinite registration. Older clients and RTDB rules
# require a positive millisecond timestamp within the JSON safe integer range.
PERMANENT = 253402300799000
TICKET = 50 * 60_000
PAIRING_TICKET = 5 * 60_000
AUTO_PAIRING_TICKET = 55 * 60_000
PAIRING_REQUEST_TTL = 7 * 24 * 60 * 60_000
DAILY_SLOTS = {"register":24,"call":120,"wake":600}
FIELDS = ("epoch", "id", "op", "iat", "exp", "box", "sig")
LOG = logging.getLogger("submarine_push")
SCHEMA = """
CREATE TABLE IF NOT EXISTS v2_devices (
 device TEXT PRIMARY KEY,epoch TEXT NOT NULL,deadline INTEGER NOT NULL,
 profile TEXT,spki BLOB,token TEXT UNIQUE,allow TEXT NOT NULL DEFAULT '{}'
);
CREATE INDEX IF NOT EXISTS v2_profile ON v2_devices(profile);
CREATE TABLE IF NOT EXISTS v2_web_badges (device TEXT PRIMARY KEY, issued INTEGER NOT NULL, count INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS v2_device_statistics (device TEXT PRIMARY KEY,name TEXT NOT NULL,model TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS v2_profile_labels (profile TEXT PRIMARY KEY,label TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS v2_seen (device TEXT,id TEXT,until INTEGER NOT NULL,PRIMARY KEY(device,id));
CREATE TABLE IF NOT EXISTS v2_slots (
 device TEXT,kind TEXT,fingerprint TEXT,ack TEXT,deadline INTEGER,due INTEGER,attempts INTEGER DEFAULT 0,
 PRIMARY KEY(device,kind)
);
CREATE TABLE IF NOT EXISTS v2_push (
 device TEXT,kind TEXT,origin TEXT NOT NULL,event TEXT NOT NULL,expires INTEGER NOT NULL,
 due INTEGER NOT NULL,attempts INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(device,kind)
);
CREATE TABLE IF NOT EXISTS v2_rate(device TEXT,kind TEXT,until INTEGER,PRIMARY KEY(device,kind));
CREATE TABLE IF NOT EXISTS v2_budget(device TEXT,kind TEXT,day INTEGER,count INTEGER,PRIMARY KEY(device,kind,day));
CREATE TABLE IF NOT EXISTS v2_meta(key TEXT PRIMARY KEY,value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS v2_delivery_totals(
 device TEXT,kind TEXT,count INTEGER NOT NULL,PRIMARY KEY(device,kind)
);
CREATE TABLE IF NOT EXISTS v2_blocked_profiles(profile TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS v2_enrollment_allow(profile TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS v2_enrollment_withdrawn(profile TEXT PRIMARY KEY);
CREATE TABLE IF NOT EXISTS v2_enrolled_profiles(profile TEXT PRIMARY KEY, first_auto_at INTEGER);
INSERT OR IGNORE INTO v2_enrolled_profiles(profile) SELECT profile FROM v2_devices WHERE profile IS NOT NULL;
CREATE TABLE IF NOT EXISTS v2_enrollment (
 nonce TEXT PRIMARY KEY,profile TEXT NOT NULL,origin TEXT NOT NULL,expires INTEGER NOT NULL,
 request TEXT NOT NULL,decision TEXT NOT NULL DEFAULT 'pending',result TEXT,published INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS v2_pairing_approvals (
 profile TEXT NOT NULL,nonce TEXT NOT NULL,deadline INTEGER NOT NULL,PRIMARY KEY(profile,nonce)
);
"""

AUTO_ENROLLMENT_SQL = """
    NOT EXISTS (SELECT 1 FROM v2_enrollment_withdrawn w WHERE w.profile=q.profile)
    AND NOT EXISTS (SELECT 1 FROM v2_blocked_profiles b WHERE b.profile=q.profile)
    AND ((SELECT value FROM v2_meta WHERE key='enrollment-mode') IN ('automatic','first-time')
         AND EXISTS (SELECT 1 FROM v2_enrollment_allow a WHERE a.profile=q.profile)
      OR (SELECT value FROM v2_meta WHERE key='enrollment-mode')='first-time'
         AND (q.origin IN ('local-admin','direct') OR q.origin=(SELECT value FROM v2_meta WHERE key='pairing-operator')))
"""


class Realtime(Database):
    def __init__(self, config, oauth):
        super().__init__(config, oauth)
        self.url = f"{config.database_url}/spr_v2/{config.relay_id}"
        self.frame_limit = 2 * 1024 * 1024


class Fcm(Messaging):
    def send_signal(self, token, data, ttl):
        kind = data["kind"]
        if token.startswith(web_push.PREFIX):
            return web_push.send_signal(self.client, token, data, ttl)
        if token.startswith("ios|"):
            headers = {"apns-push-type": "background", "apns-priority": "5",
                       "apns-expiration": str(int(time.time()) + ttl)}
            if kind == "wake":
                headers["apns-collapse-id"] = "spr_wake"
            message = {"token": token.removeprefix("ios|"), "data": data,
                       "apns": {"headers": headers, "payload": {"aps": {"content-available": 1}}}}
        else:
            message = {"token": token, "data": data, "android": {
                "restricted_package_name": self.package, "ttl": f"{ttl}s",
                "priority": "HIGH" if kind in ("call", "test") else "NORMAL",
            }}
            if kind == "wake":
                message["android"]["collapse_key"] = "spr_wake"
        credential, _ = self.oauth.get()
        with self.client.post(self.url, json={"message": message}, timeout=(5, 12), allow_redirects=False,
                              headers={"Authorization": f"Bearer {credential}"}) as response:
            from relay_transport import retry_after
            delay = retry_after(response.headers.get("Retry-After"), time.time())
            if response.status_code == 200:
                return "accepted", 0
            if response.status_code == 401:
                self.oauth.invalidate(credential)
            if response.status_code == 429:
                return "quota", max(delay, 60)
            if response.status_code in (401, 408) or response.status_code >= 500:
                return "retry", max(delay, 5)
            if response.status_code == 404:
                try:
                    details = response.json().get("error", {}).get("details", [])
                    if any(isinstance(item, dict) and item.get("errorCode") == "UNREGISTERED" for item in details):
                        return "unregistered", 0
                except (ValueError, AttributeError):
                    pass
            return "rejected", 0


def key_file(path, cls, create=False):
    if create and not path.exists():
        create_private(path, cls.generate().private_bytes(serialization.Encoding.PEM,
                       serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    key = serialization.load_pem_private_key(path.read_bytes(), password=None)
    if not isinstance(key, cls):
        raise ValueError("key type")
    return key


def descriptor(config, enc, signer):
    return {"version": 2, "relayId": config.relay_id, "databaseUrl": config.database_url,
            "authProjectId": config.auth_project_id, "fcmProjectId": config.fcm_project_id,
            "androidPackage": config.android_package, "relayPublicKey": b64(enc.public_key().public_bytes_raw()),
            "relaySigningKey": b64(signer.public_key().public_bytes_raw())}


def signed(key, obj):
    data = b64(json_bytes(obj))
    return {"data": data, "signature": b64(key.sign(lines("submarine-push/record/v2", data)))}


def fingerprints(value, maximum):
    if not isinstance(value, list) or len(value) > maximum or not all(hex_id(v, 64) for v in value):
        raise ValueError("fingerprints")
    return sorted(set(value))


def decode_request(relay, enc, device, kind, value, lease, now):
    if (kind not in TTL or not lease or now >= lease["deadline"] or not isinstance(value, dict)
            or set(value) != set(FIELDS) or not hex_id(value["id"], 32) or value["epoch"] != lease["epoch"]):
        raise ValueError("request binding")
    iat, exp = value["iat"], value["exp"]
    if (type(iat) is not int or type(exp) is not int or not now - TTL[kind] <= iat <= now + 5_000
            or not now < exp <= iat + TTL[kind] or exp <= iat):
        raise ValueError("request expired")
    op = value["op"]
    if op not in (("register", "revoke") if kind == "register" else (kind,)) or len(value["box"]) > MAX_BOX or len(value["sig"]) > 2200:
        raise ValueError("request shape")
    context = lines("submarine-push/request/v2", relay, device, kind, *(value[field] for field in FIELDS[:5]))
    proof = unb64(value["sig"])
    if lease["spki"]:
        verify(lease["spki"], context + b"\n" + value["box"].encode("ascii"), proof)
    elif op != "register":
        raise ValueError("not enrolled")
    box = unb64(value["box"])
    if len(box) < 61:
        raise ValueError("encrypted request")
    peer = x25519.X25519PublicKey.from_public_bytes(box[:32])
    key = HKDF(algorithm=hashes.SHA256(), length=32, salt=None,
               info=b"submarine-push/token/v2").derive(enc.exchange(peer))
    body = json.loads(AESGCM(key).decrypt(box[32:44], box[44:], context))
    if not isinstance(body, dict) or not hex_id(body.get("profile"), 64):
        raise ValueError("profile")
    if lease["profile"] and body["profile"] != lease["profile"]:
        raise ValueError("profile mismatch")
    if op == "register":
        fields = {"profile", "spki", "token", "allow"}
        if not fields <= set(body) <= fields | {"statistics", "platform"}:
            raise ValueError("register body")
        platform = body.get("platform", "android")
        if platform not in ("android", "ios", "web"):
            raise ValueError("platform")
        if "statistics" in body:
            stats = body["statistics"]
            if not isinstance(stats, dict) or set(stats) != {"name", "model"}:
                raise ValueError("statistics")
            for field, limit in (("name", 80), ("model", 64)):
                text = stats[field]
                if (not isinstance(text, str) or len(text) > limit or any(
                        ord(c) < 32 or 127 <= ord(c) <= 159 or 0xD800 <= ord(c) <= 0xDFFF for c in text)):
                    raise ValueError("statistics value")
        spki = unb64(body["spki"])
        if identity_uid(spki) != body["profile"] or (lease["spki"] and lease["spki"] != spki):
            raise ValueError("profile key")
        if not lease["spki"]:
            verify(spki, context + b"\n" + value["box"].encode("ascii"), proof)
        if platform == "web":
            body["token"] = web_push.normalize_token(body["token"])
        else:
            if not isinstance(body["token"], str) or not re.fullmatch(r"[A-Za-z0-9_:.-]{20,1024}", body["token"]):
                raise ValueError("token format")
            if platform == "ios":
                body["token"] = "ios|" + body["token"]
        if set(body["allow"]) != {"wake", "call"}:
            raise ValueError("permissions")
        for signal_kind in ("wake", "call"):
            body["allow"][signal_kind] = fingerprints(body["allow"][signal_kind], MAX_GRANTS)
        body["spki"] = spki
    elif op == "revoke":
        if set(body) != {"profile"}:
            raise ValueError("revoke body")
    else:
        fields = {"profile", "targets"}
        if kind == "wake" and "badge" in body:
            fields.add("badge")
            if (not lease["token"] or not lease["token"].startswith(web_push.PREFIX)
                    or type(body["badge"]) is not int or not 0 <= body["badge"] <= 9999):
                raise ValueError("web badge")
        if set(body) != fields:
            raise ValueError("signal body")
        body["targets"] = fingerprints(body["targets"], 32)
        if (not body["targets"] and "badge" not in body) or body["profile"] in body["targets"]:
            raise ValueError("targets")
    return body


def accepts(device, sender, kind, now):
    return (device["deadline"] > now and device["token"]
            and sender in json.loads(device["allow"]).get(kind, ()))


def ingest_slot(db, relay, enc, device, kind, slot, now=None):
    digest = slot_hash(slot)
    if not digest or not hex_id(device, 64) or kind not in TTL:
        return
    now = millis() if now is None else now
    with transaction(db):
        previous = db.execute("SELECT fingerprint FROM v2_slots WHERE device=? AND kind=?", (device, kind)).fetchone()
        if previous and previous[0] == digest:
            return
        db.execute("INSERT OR REPLACE INTO v2_slots VALUES (?,?,?,NULL,NULL,?,0)", (device, kind, digest, now))
        day=now//86400_000
        db.execute("""INSERT INTO v2_budget VALUES (?,?,?,1) ON CONFLICT(device,kind,day)
                      DO UPDATE SET count=count+1""",(device,kind,day))
        count=db.execute("SELECT count FROM v2_budget WHERE device=? AND kind=? AND day=?",(device,kind,day)).fetchone()[0]
        if count>DAILY_SLOTS[kind]:
            db.execute("UPDATE v2_slots SET due=? WHERE device=? AND kind=?",((day+1)*86400_000,device,kind))
            return
        lease = db.execute("SELECT * FROM v2_devices WHERE device=?", (device,)).fetchone()
        value = slot["request"]
        try:
            body = decode_request(relay, enc, device, kind, value, lease, now)
        except BAD_REQUEST + (KeyError, TypeError, UnicodeError):
            return
        if not db.execute("INSERT OR IGNORE INTO v2_seen VALUES (?,?,?)",
                          (device, value["id"], value["exp"] + 120_000)).rowcount:
            return
        profile = body["profile"]
        if db.execute("SELECT 1 FROM v2_blocked_profiles WHERE profile=?", (profile,)).fetchone():
            return
        if kind == "register":
            op = value["op"]
            result, deadline = "registered", PERMANENT
            if op == "revoke":
                result, deadline = "revoked", now
                db.execute("UPDATE v2_devices SET token=NULL,allow='{}',deadline=? WHERE device=?", (deadline, device))
                db.execute("DELETE FROM v2_push WHERE device=?", (device,))
                db.execute("DELETE FROM v2_web_badges WHERE device=?", (device,))
                db.execute("DELETE FROM v2_device_statistics WHERE device=?", (device,))
            elif db.execute("SELECT 1 FROM v2_devices WHERE token=? AND device<>?", (body["token"], device)).fetchone():
                result, deadline = "conflict", lease["deadline"]
            else:
                if lease["token"] != body["token"]:
                    db.execute("DELETE FROM v2_web_badges WHERE device=?", (device,))
                    db.execute("DELETE FROM v2_push WHERE device=? AND kind='badge'", (device,))
                db.execute("UPDATE v2_devices SET profile=?,spki=?,token=?,allow=?,deadline=? WHERE device=?",
                           (profile,body["spki"],body["token"],json_bytes(body["allow"]).decode(),deadline,device))
                db.execute("INSERT OR IGNORE INTO v2_enrolled_profiles(profile) VALUES (?)",(profile,))
                stats = body.get("statistics")
                if stats is None:
                    db.execute("DELETE FROM v2_device_statistics WHERE device=?", (device,))
                else:
                    db.execute("INSERT OR REPLACE INTO v2_device_statistics VALUES (?,?,?)",
                               (device,stats["name"],stats["model"]))
            ack = {"relayId": relay, "device": device, "profile": profile, "request": value["id"],
                   "result": result, "until": deadline, "issuedAt": now, "deviceStatistics": True}
            db.execute("UPDATE v2_slots SET ack=?,deadline=? WHERE device=? AND kind=?",
                       (json_bytes(ack).decode(), deadline if result != "conflict" else None, device, kind))
            return
        if not lease["token"]:
            return
        if "badge" in body:
            previous_badge = db.execute("SELECT issued FROM v2_web_badges WHERE device=?", (device,)).fetchone()
            if not previous_badge or value["iat"] >= previous_badge["issued"]:
                db.execute("INSERT OR REPLACE INTO v2_web_badges VALUES (?,?,?)",
                           (device, value["iat"], body["badge"]))
                gate = db.execute("SELECT until FROM v2_rate WHERE device=? AND kind='badge'", (device,)).fetchone()
                due = max(gate[0] if gate else 0, now + 1000)
                if due < value["exp"]:
                    event = f'{value["id"]}:{body["badge"]}:{value["iat"]}'
                    db.execute("INSERT OR REPLACE INTO v2_push VALUES (?,?,?,?,?,?,0)",
                               (device, "badge", profile, event, value["exp"], due))
        for target in body["targets"]:
            for dest in db.execute("SELECT * FROM v2_devices WHERE profile=?", (target,)).fetchall():
                if not accepts(dest, profile, kind, now):
                    continue
                gate = db.execute("SELECT until FROM v2_rate WHERE device=? AND kind=?", (dest["device"], kind)).fetchone()
                due = max(gate[0] if gate else 0, now + (1600 if kind == "wake" else 0))
                if due < value["exp"]:
                    db.execute("""INSERT INTO v2_push VALUES (?,?,?,?,?,?,0) ON CONFLICT(device,kind) DO UPDATE
                                  SET origin=excluded.origin,expires=max(expires,excluded.expires)""",
                               (dest["device"],kind,profile,secrets.token_hex(16),value["exp"],due))


def ready_pushes(db, now, active_devices=()):
    db.execute("DELETE FROM v2_push WHERE expires<=?", (now,))
    pause = db.execute("SELECT value FROM v2_meta WHERE key='fcm_pause'").fetchone()
    excluded = ""
    if pause and int(pause[0]) > now:
        excluded = " AND device IN (SELECT device FROM v2_devices WHERE token LIKE 'web|%')"
    if active_devices:
        excluded += " AND device NOT IN (" + ",".join("?" for _ in active_devices) + ")"
    rows = []
    for condition in ("kind='call'","kind!='call'"):
        rows.extend(db.execute("SELECT * FROM v2_push WHERE due<=? AND "+condition+excluded+
                               " ORDER BY due LIMIT 8",(now,*active_devices)).fetchall())
    return rows


def prepare_push(db, job, now):
    lease = db.execute("SELECT * FROM v2_devices WHERE device=?", (job["device"],)).fetchone()
    if job["kind"] == "badge":
        allowed = (lease and lease["deadline"] > now and lease["profile"] == job["origin"]
                   and lease["token"] and lease["token"].startswith(web_push.PREFIX))
    else:
        allowed = lease and accepts(lease, job["origin"], job["kind"], now)
    if not allowed:
        db.execute("DELETE FROM v2_push WHERE device=? AND kind=? AND event=?",
                   (job["device"],job["kind"],job["event"]))
        return None
    return lease["token"]


def send_push(config, sender, job, token, now):
    if job["expires"]<=now:
        return "expired", 0
    data = {"spr_v": "2", "relay": config.relay_id, "device": job["device"], "kind": job["kind"],
            "event_id": job["event"], "expires": str(job["expires"])}
    if job["kind"] == "badge":
        event, count, issued = job["event"].split(":")
        data.update(event_id=event, badge=count, badge_at=issued)
    try:
        return sender.send_signal(token, data, max(1, (job["expires"]-now)//1000))
    except REMOTE_FAILURE:
        return "retry", 5


def finish_push(db, job, token, outcome, now):
    result, delay = outcome
    key = (job["device"],job["kind"])
    if result == "quota" and not token.startswith(web_push.PREFIX):
        pause = db.execute("SELECT value FROM v2_meta WHERE key='fcm_pause'").fetchone()
        until = max(int(pause[0]) if pause else 0,now+int(delay*1000))
        db.execute("INSERT OR REPLACE INTO v2_meta VALUES ('fcm_pause',?)",(str(until),))
    current = db.execute("SELECT * FROM v2_push WHERE device=? AND kind=?", key).fetchone()
    if not current or current["event"]!=job["event"]:
        return
    lease = db.execute("SELECT token FROM v2_devices WHERE device=?", (key[0],)).fetchone()
    if lease is None or lease[0]!=token:
        return
    if result in ("retry", "quota") and current["attempts"] < 4:
        due = now + int(max(delay, backoff(current["attempts"], base=5))*1000)
        if due < current["expires"]:
            db.execute("UPDATE v2_push SET due=?,attempts=attempts+1 WHERE device=? AND kind=?", (due,*key))
            return
    with transaction(db):
        if result == "unregistered":
            db.execute("UPDATE v2_devices SET token=NULL WHERE device=? AND token=?", (key[0],token))
        if result == "accepted":
            db.execute("INSERT OR REPLACE INTO v2_rate VALUES (?,?,?)", (*key,now+(4000 if key[1]=="call" else 12000)))
            db.execute("INSERT OR IGNORE INTO v2_delivery_totals VALUES (?,?,0)", key)
            db.execute("UPDATE v2_delivery_totals SET count=count+1 WHERE device=? AND kind=?", key)
        db.execute("DELETE FROM v2_push WHERE device=? AND kind=?", key)


def dispatch(db, config, sender, now=None):
    now = millis() if now is None else now
    jobs = ready_pushes(db,now)
    if not jobs:
        return False
    job = jobs[0]
    token = prepare_push(db,job,now)
    if not token:
        return False
    finish_push(db,job,token,send_push(config,sender,job,token,now),now)
    return True


class FcmDispatch:
    workers = 2

    def __init__(self, config, oauth):
        self.config = config
        self.oauth = oauth
        self.local = threading.local()
        self.clients = []
        self.pending = {}
        self.next_admission = 0
        self.executor = ThreadPoolExecutor(max_workers=self.workers, initializer=self.start_worker)

    def start_worker(self):
        self.local.fcm = Fcm(self.config,self.oauth)
        self.clients.append(self.local.fcm.client)

    def send(self, job, token):
        return send_push(self.config,self.local.fcm,job,token,millis())

    def poll(self, db, now):
        for device,(future,job,token) in list(self.pending.items()):
            if future.done():
                finish_push(db,job,token,future.result(),now)
                del self.pending[device]
        if len(self.pending)>=self.workers or now<self.next_admission:
            return
        ready=ready_pushes(db,now,tuple(self.pending))
        while ready and len(self.pending)<self.workers:
            call_active=any(job["kind"]=="call" for _,job,_ in self.pending.values())
            preferred=next((i for i,job in enumerate(ready) if (job["kind"]=="call")!=call_active),0)
            job=ready.pop(preferred)
            device=job["device"]
            # Keep capacity for a call arriving after a slow wake has started.
            if job["kind"] != "call" and any(active["kind"] != "call" for _,active,_ in self.pending.values()):
                continue
            if device in self.pending:
                continue
            token=prepare_push(db,job,now)
            if token:
                self.pending[device]=(self.executor.submit(self.send,job,token),job,token)
                self.next_admission=now+250

    def close(self, db):
        self.executor.shutdown(wait=True, cancel_futures=True)
        try:
            for future,job,token in self.pending.values():
                if not future.cancelled():
                    finish_push(db,job,token,future.result(),millis())
        finally:
            for client in self.clients:
                client.close()


def flush_slot(db, remote, signer, now):
    slot = db.execute("SELECT * FROM v2_slots WHERE due<=? ORDER BY due LIMIT 1", (now,)).fetchone()
    if not slot:
        return
    device, kind = slot["device"], slot["kind"]
    key = (device, kind, slot["fingerprint"])
    try:
        if slot["ack"]:
            ack = json.loads(slot["ack"])
            if slot["deadline"]:
                lease = db.execute("SELECT * FROM v2_devices WHERE device=?", (device,)).fetchone()
                access = {"epoch":lease["epoch"],"until":lease["deadline"]} if lease and lease["deadline"] > now else None
                remote.change("PUT",f"access/{device}",access)
            remote.change("PATCH",f"status/{device}",signed(signer,ack))
        if remote.clear(f"queue/{device}/{kind}",slot["fingerprint"]):
            db.execute("DELETE FROM v2_slots WHERE device=? AND kind=? AND fingerprint=?",key)
            return
    except REMOTE_FAILURE:
        if slot["attempts"] in (0,4):
            LOG.warning("RTDB acknowledgement delayed")
    db.execute("UPDATE v2_slots SET attempts=attempts+1,due=? WHERE device=? AND kind=? AND fingerprint=?",
               (now+int(backoff(slot["attempts"],base=2,ceiling=300)*1000),*key))


def migrate_registrations(db, remote, signer, relay, now):
    # Only migrate live, confirmed subscriptions. Never revive revoked devices.
    rows = db.execute("""SELECT device, epoch, profile FROM v2_devices
        WHERE deadline>? AND deadline<>? AND token IS NOT NULL
        AND profile IS NOT NULL AND spki IS NOT NULL""", (now, PERMANENT)).fetchall()
    for row in rows:
        device = row["device"]
        receipt = signed(signer, {"relayId": relay, "device": device, "profile": row["profile"],
            "request": "migration", "result": "registered", "issuedAt": now,
            "until": PERMANENT, "deviceStatistics": True})
        remote.change("PATCH", "", {
            f"access/{device}": {"epoch": row["epoch"], "until": PERMANENT},
            f"status/{device}": receipt,
        })
        db.execute("UPDATE v2_devices SET deadline=? WHERE device=?", (PERMANENT, device))


def run(config, db, remote, fcm, enc, signer, info, account):
    migrate_registrations(db, remote, signer, config.relay_id, millis())
    stop = threading.Event()
    inbox = queue.Queue(maxsize=MAX_DEVICES*len(TTL))

    def listen():
        feed = Realtime(config,remote.oauth)
        failures = 0
        with closing(feed.client):
            while not stop.is_set():
                started = time.monotonic()
                try:
                    projection = Projection()
                    for event,value in feed.events(stop):
                        for item in projection.apply(event,value):
                            while not stop.is_set():
                                try:
                                    inbox.put(item,timeout=.5)
                                    break
                                except queue.Full:
                                    pass
                except REMOTE_FAILURE:
                    if not stop.is_set():
                        LOG.warning("RTDB stream disconnected")
                if time.monotonic()-started>60:
                    failures=0
                stop.wait(backoff(failures,ceiling=120))
                failures+=1

    def pair():
        from pairing_lab import prepare_enrollment, publish_enrollment_summary, serve_operator, serve_direct
        pairing=Realtime(config,remote.oauth)
        summary=None
        with closing(connect(config.state_db)) as pairing_db, closing(pairing.client):
            while not stop.is_set():
                delay=15
                try:
                    now=millis()
                    serve_direct(config,pairing_db,pairing,signer,now)
                    prepared=prepare_enrollment(config,pairing_db,pairing,account,info,signer,now)
                    if serve_operator(config,pairing_db,pairing,account,info,signer,millis()):
                        summary=publish_enrollment_summary(pairing_db,pairing,signer,millis(),summary)
                    else:
                        summary=None
                        delay=5 if prepared else 10
                except REMOTE_FAILURE + (sqlite3.Error,):
                    delay=30
                stop.wait(delay)

    for event in (signal.SIGTERM,signal.SIGINT):
        signal.signal(event,lambda *_:stop.set())
    worker = threading.Thread(target=listen,daemon=True)
    worker.start()
    pairing_worker=threading.Thread(target=pair,daemon=True)
    pairing_worker.start()
    next_heartbeat = next_maintenance = 0
    delivery=FcmDispatch(config,fcm.oauth)
    heartbeat_failures = 0
    LOG.info("RTDB Relay v2 started")
    try:
        while not stop.is_set():
            if not worker.is_alive():
                raise OSError("stream worker stopped")
            try:
                slot=inbox.get(timeout=.15)
            except queue.Empty:
                slot=None
            if slot:
                ingest_slot(db,config.relay_id,enc,*slot)
            now=millis()
            delivery.poll(db,now)
            flush_slot(db,remote,signer,now)
            if now>=next_heartbeat:
                try:
                    remote.change("PUT","info",signed(signer,{"descriptor":info,"issuedAt":now,"until":now+180_000,
                                                              "pairingQueue":True,"iosPush":True}))
                    next_heartbeat,heartbeat_failures=now+60_000,0
                except REMOTE_FAILURE:
                    next_heartbeat=now+int(backoff(heartbeat_failures,base=5,ceiling=120)*1000)
                    heartbeat_failures+=1
            if now>=next_maintenance:
                db.execute("DELETE FROM v2_seen WHERE until<=?",(now,))
                db.execute("DELETE FROM v2_rate WHERE until<=?",(now,))
                db.execute("DELETE FROM v2_budget WHERE day<?",(now//86400_000,))
                expired=db.execute("SELECT device FROM v2_devices WHERE deadline<? OR (deadline<=? AND token IS NULL AND spki IS NULL AND profile IS NOT NULL) LIMIT 1",(now-600_000,now)).fetchone()
                if expired:
                    identifier=expired[0]
                    try:
                        remote.change("PATCH","",{f"{path}/{identifier}":None for path in ("access","status","queue")})
                        with transaction(db):
                            for table in ("v2_devices","v2_slots","v2_push","v2_rate","v2_seen","v2_budget","v2_delivery_totals","v2_device_statistics","v2_web_badges"):
                                db.execute(f"DELETE FROM {table} WHERE device=?",(identifier,))
                    except REMOTE_FAILURE:
                        pass
                next_maintenance=now+15_000
    finally:
        stop.set()
        worker.join(timeout=48)
        pairing_worker.join(timeout=10)
        delivery.close(db)
    return 0


class EnrollmentPolicyChanged(Exception):
    """The queued request must go through policy evaluation again."""


def reserve_tickets(config, db, remote, account, info, count, *, approval=None, now=None, defer=None, automatic=False):
    if not 1<=count<=MAX_DEVICES:
        raise ValueError("ticket quantity")
    now=millis() if now is None else now
    profile, deadline = None, now+TICKET
    from relay_transport import AUTH_AUDIENCE
    result=[]
    with transaction(db):
        if count+db.execute("SELECT count(*) FROM v2_devices").fetchone()[0]>MAX_DEVICES:
            raise ValueError("lease limit")
        if approval is not None:
            profile, nonce, approval_until = approval
            if (count!=1 or not hex_id(profile,64) or not hex_id(nonce,32)
                    or not now<approval_until<=now+PAIRING_REQUEST_TTL+5_000):
                raise ValueError("pairing approval")
            deadline=min(approval_until,now+(AUTO_PAIRING_TICKET if automatic else PAIRING_TICKET))
            if automatic and not db.execute(f"""SELECT 1 FROM v2_enrollment q
                WHERE q.nonce=? AND q.profile=? AND q.decision='pending' AND q.result IS NULL
                AND {AUTO_ENROLLMENT_SQL}""",
                (nonce,profile)).fetchone():
                raise EnrollmentPolicyChanged()
            first_auto = automatic and not db.execute("""SELECT 1 FROM v2_enrollment_allow WHERE profile=?
                UNION SELECT 1 FROM v2_enrolled_profiles WHERE profile=?""",(profile,profile)).fetchone()
            if first_auto and db.execute("SELECT count(*) FROM v2_enrolled_profiles WHERE first_auto_at>?",
                                         (now-86_400_000,)).fetchone()[0]>=8:
                raise EnrollmentPolicyChanged()
            if db.execute("SELECT 1 FROM v2_blocked_profiles WHERE profile=?", (profile,)).fetchone():
                raise ValueError("pairing profile blocked")
            if db.execute("SELECT count(*) FROM v2_devices WHERE profile=? AND deadline>?", (profile,now)).fetchone()[0]>=4:
                raise ValueError("profile device limit")
            db.execute("DELETE FROM v2_pairing_approvals WHERE deadline<=?", (now,))
            if not db.execute("INSERT OR IGNORE INTO v2_pairing_approvals VALUES (?,?,?)",
                              (profile,nonce,approval_until)).rowcount:
                raise ValueError("pairing request already approved")
            db.execute("INSERT OR IGNORE INTO v2_enrolled_profiles VALUES (?,?)",(profile,now if first_auto else None))
        tickets=[(secrets.token_hex(32),secrets.token_hex(16)) for _ in range(count)]
        for device,epoch in tickets:
            db.execute("INSERT INTO v2_devices(device,epoch,deadline,profile) VALUES (?,?,?,?)",(device,epoch,deadline,profile))
            issued=now//1000
            token=account.jwt({"sub":account.email,"aud":AUTH_AUDIENCE,"iat":issued,
                               "exp":min(issued+3600,(deadline+999)//1000) if approval is not None else issued+3600,
                               "uid":device,"claims":{"spr_relay":config.relay_id,"spr_epoch":epoch}})
            result.append({"descriptor":info,"device":device,"epoch":epoch,"until":deadline,"customToken":token})
        if defer is not None:
            defer(result[0])
    if defer is not None:
        return result
    try:
        remote.change("PATCH","access",{device:{"epoch":epoch,"until":deadline} for device,epoch in tickets})
    except REMOTE_FAILURE:
        db.executemany("UPDATE v2_devices SET deadline=0 WHERE device=?",((device,) for device,_ in tickets))
        raise
    return result


def issue_tickets(config, db, remote, account, info, folder, count):
    if not 1<=count<=MAX_DEVICES:
        raise ValueError("ticket quantity")
    folder.mkdir(mode=0o700,parents=True,exist_ok=True)
    for ticket in reserve_tickets(config,db,remote,account,info,count):
        device=ticket["device"]
        create_private(folder/f"ticket-{device}.json",json_bytes(ticket)+b"\n")
    print(f"Created {count} private connection ticket(s).")


def admin_devices(db, now):
    rows = db.execute("""
        SELECT d.device,d.profile,d.deadline,d.token IS NOT NULL AS registered,
               CASE WHEN d.token LIKE 'web|%' THEN 'web' WHEN d.token LIKE 'ios|%' THEN 'ios' ELSE 'android' END AS platform,
               wake.count AS wake,call.count AS call,stats.name,stats.model
        FROM v2_devices d
        LEFT JOIN v2_delivery_totals wake ON wake.device=d.device AND wake.kind='wake'
        LEFT JOIN v2_delivery_totals call ON call.device=d.device AND call.kind='call'
        LEFT JOIN v2_device_statistics stats ON stats.device=d.device
        WHERE d.deadline>? OR d.token IS NOT NULL OR d.spki IS NOT NULL OR d.profile IS NULL
        ORDER BY d.deadline DESC,d.device
    """,(now,))
    return [{"id": row["device"], "until": row["deadline"],
             **({"platform":row["platform"]} if row["platform"] != "android" else {}),
             "status": ("expired" if row["deadline"] <= now else
                        "registered" if row["registered"] else "pending"),
             "wake": row["wake"] or 0, "call": row["call"] or 0,
             **({"profile":row["profile"]} if row["profile"] else {}),
             **({"name":row["name"],"model":row["model"]} if row["name"] is not None and row["deadline"] > now else {})}
            for row in rows]


def admin_device_signal(db, config, sender, device, now, kind="test"):
    if not hex_id(device,64) or kind not in ("test","info"):
        raise ValueError("device signal")
    with transaction(db):
        lease = db.execute("SELECT token FROM v2_devices WHERE device=? AND deadline>?", (device,now)).fetchone()
        if not lease or not lease["token"]:
            return "inactive"
        gate = db.execute("SELECT max(until) FROM v2_rate WHERE device IN (?, '') AND kind=?", (device,kind)).fetchone()[0]
        if gate is not None and gate > now:
            return "limited"
        db.executemany("INSERT OR REPLACE INTO v2_rate VALUES (?,?,?)",
                       ((device,kind,now+60_000),("",kind,now+10_000)))
    result, delay = sender.send_signal(lease["token"],{
        "spr_v":"2","relay":config.relay_id,"device":device,"kind":kind,
        "event_id":secrets.token_hex(16),"expires":str(now+60_000),
    },60)
    if result == "unregistered":
        db.execute("UPDATE v2_devices SET token=NULL WHERE device=? AND token=?", (device,lease["token"]))
    elif result in ("quota", "retry"):
        db.execute("UPDATE v2_rate SET until=max(until,?) WHERE device='' AND kind=?", (now+delay*1000,kind))
    return result


def admin_enrollment_requests(db, now):
    return [{key:value for key,value in dict(row).items() if value is not None} for row in db.execute("""SELECT
                     q.nonce,q.profile,q.expires,q.decision,q.result IS NOT NULL AS ready,l.label
                     FROM v2_enrollment q LEFT JOIN v2_profile_labels l ON l.profile=q.profile
                     WHERE q.expires>? ORDER BY q.expires""",(now,))]


def admin_enrollment_profiles(db):
    rows=db.execute("""WITH known(profile) AS (
        SELECT profile FROM v2_enrollment_allow UNION SELECT profile FROM v2_enrollment_withdrawn
        UNION SELECT profile FROM v2_blocked_profiles UNION SELECT profile FROM v2_devices WHERE profile IS NOT NULL
        UNION SELECT profile FROM v2_enrolled_profiles
    )
    SELECT profile,
        (profile IN (SELECT profile FROM v2_enrollment_allow) OR (
            (SELECT value FROM v2_meta WHERE key='enrollment-mode')='first-time' AND
            profile IN (SELECT profile FROM v2_enrolled_profiles))) AND
            profile NOT IN (SELECT profile FROM v2_enrollment_withdrawn) AND
            profile NOT IN (SELECT profile FROM v2_blocked_profiles) AS allowed,
        profile IN (SELECT profile FROM v2_enrollment_withdrawn) AS withdrawn,
        profile IN (SELECT profile FROM v2_blocked_profiles) AS blocked,
        (SELECT label FROM v2_profile_labels WHERE v2_profile_labels.profile=known.profile) AS label
    FROM known ORDER BY blocked DESC,withdrawn DESC,allowed DESC,profile LIMIT 128""")
    return [{"profile":row["profile"],"allowed":bool(row["allowed"]),
             "withdrawn":bool(row["withdrawn"]),"blocked":bool(row["blocked"]),
             **({"label":row["label"]} if row["label"] else {})} for row in rows]


def admin_enrollment_permission(db, profile, allowed):
    if not hex_id(profile,64):
        raise ValueError("profile identifier")
    with transaction(db):
        if allowed:
            if db.execute("SELECT 1 FROM v2_blocked_profiles WHERE profile=?",(profile,)).fetchone():
                raise ValueError("profile blocked")
            db.execute("INSERT OR IGNORE INTO v2_enrollment_allow VALUES (?)",(profile,))
            db.execute("DELETE FROM v2_enrollment_withdrawn WHERE profile=?",(profile,))
        else:
            db.execute("DELETE FROM v2_enrollment_allow WHERE profile=?",(profile,))
            db.execute("INSERT OR IGNORE INTO v2_enrollment_withdrawn VALUES (?)",(profile,))


def admin_profile(db, remote, profile, blocked):
    if not hex_id(profile,64):
        raise ValueError("profile identifier")
    with transaction(db):
        if not blocked:
            db.execute("DELETE FROM v2_blocked_profiles WHERE profile=?", (profile,))
            return
        db.execute("INSERT OR IGNORE INTO v2_blocked_profiles VALUES (?)", (profile,))
        db.execute("DELETE FROM v2_enrollment_allow WHERE profile=?",(profile,))
        db.execute("INSERT OR IGNORE INTO v2_enrollment_withdrawn VALUES (?)",(profile,))
        ids=[row["device"] for row in db.execute("SELECT device FROM v2_devices WHERE profile=?", (profile,))]
        db.execute("UPDATE v2_devices SET deadline=0,token=NULL,allow='{}' WHERE profile=?", (profile,))
        db.execute("DELETE FROM v2_device_statistics WHERE device IN (SELECT device FROM v2_devices WHERE profile=?)",
                   (profile,))
        db.execute("DELETE FROM v2_push WHERE origin=? OR device IN "
                   "(SELECT device FROM v2_devices WHERE profile=?)", (profile,profile))
        db.execute("DELETE FROM v2_slots WHERE device IN "
                   "(SELECT device FROM v2_devices WHERE profile=?)", (profile,))
    if ids:
        remote.change("PATCH","",{f"{path}/{device}":None for device in ids for path in ("access","status")})


def admin_revoke_device(db, remote, device):
    if not hex_id(device,64):
        raise ValueError("device identifier")
    with transaction(db):
        db.execute("INSERT OR IGNORE INTO v2_enrollment_withdrawn SELECT profile FROM v2_devices WHERE device=? AND profile IS NOT NULL",(device,))
        db.execute("DELETE FROM v2_enrollment_allow WHERE profile=(SELECT profile FROM v2_devices WHERE device=?)",(device,))
        db.execute("UPDATE v2_devices SET deadline=0,token=NULL,allow='{}' WHERE device=?",(device,))
        db.execute("DELETE FROM v2_push WHERE device=?",(device,))
        db.execute("DELETE FROM v2_slots WHERE device=?",(device,))
        db.execute("DELETE FROM v2_device_statistics WHERE device=?",(device,))
    remote.change("PATCH","",{f"access/{device}":None,f"status/{device}":None})


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config",default="/root/submarine_push/config.json")
    parser.add_argument("--quiet",action="store_true")
    commands=parser.add_subparsers(dest="command",required=True)
    for name in ("run","init"):
        commands.add_parser(name)
    commands.add_parser("devices", help="List push registrations and FCM acceptance counts as JSON")
    commands.add_parser("status", help="Report the configured registration path and device status")
    issue=commands.add_parser("tickets")
    issue.add_argument("directory",type=Path)
    issue.add_argument("--count",type=int,default=1)
    commands.add_parser("revoke").add_argument("device")
    commands.add_parser("test-push").add_argument("device")
    commands.add_parser("device-info").add_argument("device")
    for mode in ("block","unblock"):
        commands.add_parser(mode).add_argument("profile")
    commands.add_parser("pairing-operator").add_argument("device",help="Registered device ID or 'off'")
    commands.add_parser("mode").add_argument("value",nargs="?",choices=("manual","automatic","first-time"))
    commands.add_parser("pending")
    for action in ("approve","reject","enrollment-result"):
        commands.add_parser(action).add_argument("request")
    commands.add_parser("approve-batch").add_argument("requests",nargs="+")
    for action in ("allow-enrollment","deny-enrollment"):
        commands.add_parser(action).add_argument("profile")
    commands.add_parser("enqueue-enrollment").add_argument("file",type=Path)
    args=parser.parse_args()
    os.umask(0o077)
    logging.basicConfig(level=logging.ERROR if args.quiet else logging.INFO,format="%(levelname)s %(message)s")
    try:
        config=Config(args.config)
        config.state_db.parent.mkdir(mode=0o700,parents=True,exist_ok=True)
        with process_lock(config,".v2-run.lock" if args.command=="run" else ".v2-admin.lock"), closing(connect(config.state_db)) as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript(SCHEMA)
            db.execute("INSERT OR IGNORE INTO v2_meta VALUES ('enrollment-mode','first-time')")
            enc=key_file(config.relay_key,x25519.X25519PrivateKey,args.command=="init")
            key=key_file(config.relay_key.with_suffix(".signing.pem"),ed25519.Ed25519PrivateKey,args.command=="init")
            info=descriptor(config,enc,key)
            binding=hashlib.sha256(json_bytes(info)).hexdigest()
            db.execute("INSERT OR IGNORE INTO v2_meta VALUES ('binding',?)",(binding,))
            if db.execute("SELECT value FROM v2_meta WHERE key='binding'").fetchone()[0]!=binding:
                raise ValueError("relay binding")
            if args.command=="init":
                print(json_bytes(info).decode())
                return 0
            from pairing_lab import approve_requests, decide_request, enqueue_request, enrollment_mode, publish_enrollment
            if args.command=="mode":
                if args.value:
                    db.execute("INSERT OR REPLACE INTO v2_meta VALUES ('enrollment-mode',?)",(args.value,))
                print(enrollment_mode(db))
                return 0
            if args.command=="pending":
                print(json.dumps(admin_enrollment_requests(db,millis())))
                return 0
            if args.command in ("approve","reject"):
                decide_request(db,args.request,args.command,millis())
                return 0
            if args.command=="approve-batch":
                approve_requests(db,args.requests,millis())
                return 0
            if args.command in ("allow-enrollment","deny-enrollment"):
                admin_enrollment_permission(db,args.profile,args.command=="allow-enrollment")
                return 0
            if args.command=="enqueue-enrollment":
                with args.file.open("rb") as source:
                    data=source.read(4097)
                if len(data)>4096:
                    raise ValueError("pairing request size")
                print(enqueue_request(config,db,json.loads(data),"local-admin",millis()))
                return 0
            if args.command in ("devices","status"):
                devices=admin_devices(db,millis())
                if args.command=="devices":
                    print(json.dumps(devices,ensure_ascii=True))
                else:
                    operator=db.execute("SELECT value FROM v2_meta WHERE key='pairing-operator'").fetchone()
                    print(json.dumps({"devices":devices,"operatorConfigured":bool(operator and operator[0]),"testPush":True,"requestDeviceInfo":True,
                                      "enrollmentMode":enrollment_mode(db),"batchApproval":True,
                                      "enrollmentRequests":admin_enrollment_requests(db,millis()),
                                      "enrollmentProfiles":admin_enrollment_profiles(db)},ensure_ascii=True))
                return 0
            account,fcm_account=config.accounts()
            remote=Realtime(config,OAuth(account,DB_SCOPES))
            fcm=Fcm(config,OAuth(fcm_account,FCM_SCOPES))
            with closing(remote.client),closing(fcm.client):
                if args.command=="run":
                    return run(config,db,remote,fcm,enc,key,info,account)
                if args.command=="tickets":
                    issue_tickets(config,db,remote,account,info,args.directory,args.count)
                elif args.command=="pairing-operator":
                    from pairing_lab import set_operator
                    set_operator(db,remote,args.device,millis())
                elif args.command=="enrollment-result":
                    if not hex_id(args.request,32):
                        raise ValueError("pairing request identifier")
                    now=millis()
                    item=db.execute("SELECT * FROM v2_enrollment WHERE nonce=? AND origin='' AND expires>? AND result IS NOT NULL",
                                    (args.request,now)).fetchone()
                    if item is None:
                        raise ValueError("pairing result is unavailable")
                    print(json.dumps(publish_enrollment(db,remote,key,item,now)))
                elif args.command in ("block","unblock"):
                    admin_profile(db,remote,args.profile,args.command=="block")
                elif args.command in ("test-push","device-info"):
                    print(admin_device_signal(db,config,fcm,args.device,millis(),"test" if args.command=="test-push" else "info"))
                else:
                    admin_revoke_device(db,remote,args.device)
        return 0
    except OPERATION_FAILURE:
        LOG.error("Operation failed; check the configuration, local state and Firebase permissions")
        return 1


if __name__=="__main__":
    raise SystemExit(main())

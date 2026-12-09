#!/usr/bin/env python3
"""Outbound-only RTDB relay. Reuses the existing Firebase and ECDSA adapters."""

import argparse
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
LEASE = 7 * 86400_000
TICKET = 50 * 60_000
DAILY_SLOTS = {"register":24,"call":120,"wake":600}
FIELDS = ("epoch", "id", "op", "iat", "exp", "box", "sig")
LOG = logging.getLogger("submarine_push")
SCHEMA = """
CREATE TABLE IF NOT EXISTS v2_devices (
 device TEXT PRIMARY KEY,epoch TEXT NOT NULL,deadline INTEGER NOT NULL,
 profile TEXT,spki BLOB,token TEXT UNIQUE,allow TEXT NOT NULL DEFAULT '{}'
);
CREATE INDEX IF NOT EXISTS v2_profile ON v2_devices(profile);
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
CREATE TABLE IF NOT EXISTS v2_pairing_approvals (
 profile TEXT NOT NULL,nonce TEXT NOT NULL,deadline INTEGER NOT NULL,PRIMARY KEY(profile,nonce)
);
"""


class Realtime(Database):
    def __init__(self, config, oauth):
        super().__init__(config, oauth)
        self.url = f"{config.database_url}/spr_v2/{config.relay_id}"
        self.frame_limit = 2 * 1024 * 1024


class Fcm(Messaging):
    def send_signal(self, token, data, ttl):
        kind = data["kind"]
        message = {"token": token, "data": data, "android": {
            "restricted_package_name": self.package, "ttl": f"{ttl}s",
            "priority": "HIGH" if kind == "call" else "NORMAL",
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
        if set(body) != {"profile", "spki", "token", "allow"}:
            raise ValueError("register body")
        spki = unb64(body["spki"])
        if identity_uid(spki) != body["profile"] or (lease["spki"] and lease["spki"] != spki):
            raise ValueError("profile key")
        if not lease["spki"]:
            verify(spki, context + b"\n" + value["box"].encode("ascii"), proof)
        if not re.fullmatch(r"[A-Za-z0-9_:.-]{20,1024}", body["token"]):
            raise ValueError("token format")
        if set(body["allow"]) != {"wake", "call"}:
            raise ValueError("permissions")
        for signal_kind in ("wake", "call"):
            body["allow"][signal_kind] = fingerprints(body["allow"][signal_kind], MAX_GRANTS)
        body["spki"] = spki
    elif op == "revoke":
        if set(body) != {"profile"}:
            raise ValueError("revoke body")
    else:
        if set(body) != {"profile", "targets"}:
            raise ValueError("signal body")
        body["targets"] = fingerprints(body["targets"], 32)
        if not body["targets"] or body["profile"] in body["targets"]:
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
        if kind == "register":
            op = value["op"]
            result, deadline = "registered", now + LEASE
            if op == "revoke":
                result, deadline = "revoked", now
                db.execute("UPDATE v2_devices SET token=NULL,allow='{}',deadline=? WHERE device=?", (deadline, device))
                db.execute("DELETE FROM v2_push WHERE device=?", (device,))
            elif db.execute("SELECT 1 FROM v2_devices WHERE token=? AND device<>?", (body["token"], device)).fetchone():
                result, deadline = "conflict", lease["deadline"]
            else:
                db.execute("UPDATE v2_devices SET profile=?,spki=?,token=?,allow=?,deadline=? WHERE device=?",
                           (profile,body["spki"],body["token"],json_bytes(body["allow"]).decode(),deadline,device))
            ack = {"relayId": relay, "device": device, "profile": profile, "request": value["id"],
                   "result": result, "until": deadline, "issuedAt": now}
            db.execute("UPDATE v2_slots SET ack=?,deadline=? WHERE device=? AND kind=?",
                       (json_bytes(ack).decode(), deadline if result != "conflict" else None, device, kind))
            return
        if not lease["token"]:
            return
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


def dispatch(db, config, sender, now=None):
    now = millis() if now is None else now
    db.execute("DELETE FROM v2_push WHERE expires<=?", (now,))
    pause = db.execute("SELECT value FROM v2_meta WHERE key='fcm_pause'").fetchone()
    if pause and int(pause[0]) > now:
        return False
    job = db.execute("SELECT * FROM v2_push WHERE due<=? ORDER BY (kind='call') DESC,due LIMIT 1", (now,)).fetchone()
    if not job:
        return False
    device, kind = job["device"], job["kind"]
    lease = db.execute("SELECT * FROM v2_devices WHERE device=?", (device,)).fetchone()
    key = (device, kind)
    if not lease or not accepts(lease, job["origin"], kind, now):
        db.execute("DELETE FROM v2_push WHERE device=? AND kind=?", key)
        return False
    data = {"spr_v": "2", "relay": config.relay_id, "device": device, "kind": kind,
            "event_id": job["event"], "expires": str(job["expires"])}
    try:
        result, delay = sender.send_signal(lease["token"], data, max(1, (job["expires"]-now)//1000))
    except REMOTE_FAILURE:
        result, delay = "retry", 5
    if result == "quota":
        db.execute("INSERT OR REPLACE INTO v2_meta VALUES ('fcm_pause',?)", (str(now+int(delay*1000)),))
    if result in ("retry", "quota") and job["attempts"] < 4:
        due = now + int(max(delay, backoff(job["attempts"], base=5))*1000)
        if due < job["expires"]:
            db.execute("UPDATE v2_push SET due=?,attempts=attempts+1 WHERE device=? AND kind=?", (due,*key))
            return True
    with transaction(db):
        if result == "unregistered":
            db.execute("UPDATE v2_devices SET token=NULL WHERE device=? AND token=?", (device, lease["token"]))
        if result == "accepted":
            db.execute("INSERT OR REPLACE INTO v2_rate VALUES (?,?,?)", (device,kind,now+(4000 if kind=="call" else 12000)))
        db.execute("DELETE FROM v2_push WHERE device=? AND kind=?", key)
    return True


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
            remote.change("PUT",f"status/{device}",signed(signer,ack))
        if remote.clear(f"queue/{device}/{kind}",slot["fingerprint"]):
            db.execute("DELETE FROM v2_slots WHERE device=? AND kind=? AND fingerprint=?",key)
            return
    except REMOTE_FAILURE:
        if slot["attempts"] in (0,4):
            LOG.warning("RTDB acknowledgement delayed")
    db.execute("UPDATE v2_slots SET attempts=attempts+1,due=? WHERE device=? AND kind=? AND fingerprint=?",
               (now+int(backoff(slot["attempts"],base=2,ceiling=300)*1000),*key))


def run(config, db, remote, fcm, enc, signer, info, account):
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
        from pairing_lab import serve_operator
        pairing=Realtime(config,remote.oauth)
        with closing(connect(config.state_db)) as pairing_db, closing(pairing.client):
            while not stop.is_set():
                delay=15
                try:
                    if not serve_operator(config,pairing_db,pairing,account,info,signer,millis()):
                        delay=30
                except REMOTE_FAILURE + (sqlite3.Error,):
                    delay=30
                stop.wait(delay)

    for event in (signal.SIGTERM,signal.SIGINT):
        signal.signal(event,lambda *_:stop.set())
    worker = threading.Thread(target=listen,daemon=True)
    worker.start()
    pairing_worker=threading.Thread(target=pair,daemon=True)
    pairing_worker.start()
    next_heartbeat = next_maintenance = next_send = 0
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
            if now>=next_send and dispatch(db,config,fcm,now):
                next_send=now+250
            flush_slot(db,remote,signer,now)
            if now>=next_heartbeat:
                try:
                    remote.change("PUT","info",signed(signer,{"descriptor":info,"issuedAt":now,"until":now+180_000}))
                    next_heartbeat,heartbeat_failures=now+60_000,0
                except REMOTE_FAILURE:
                    next_heartbeat=now+int(backoff(heartbeat_failures,base=5,ceiling=120)*1000)
                    heartbeat_failures+=1
            if now>=next_maintenance:
                db.execute("DELETE FROM v2_seen WHERE until<=?",(now,))
                db.execute("DELETE FROM v2_rate WHERE until<=?",(now,))
                db.execute("DELETE FROM v2_budget WHERE day<?",(now//86400_000,))
                expired=db.execute("SELECT device FROM v2_devices WHERE deadline<? LIMIT 1",(now-600_000,)).fetchone()
                if expired:
                    identifier=expired[0]
                    try:
                        remote.change("PATCH","",{f"{path}/{identifier}":None for path in ("access","status","queue")})
                        with transaction(db):
                            for table in ("v2_devices","v2_slots","v2_push","v2_rate","v2_seen","v2_budget"):
                                db.execute(f"DELETE FROM {table} WHERE device=?",(identifier,))
                    except REMOTE_FAILURE:
                        pass
                next_maintenance=now+15_000
    finally:
        stop.set()
        worker.join(timeout=48)
        pairing_worker.join(timeout=10)
    return 0


def reserve_tickets(config, db, remote, account, info, count, *, approval=None, now=None, defer=None):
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
            profile, nonce, deadline = approval
            if count!=1 or not hex_id(profile,64) or not hex_id(nonce,32) or not now<deadline<=now+TICKET:
                raise ValueError("pairing approval")
            db.execute("DELETE FROM v2_pairing_approvals WHERE deadline<=?", (now,))
            if not db.execute("INSERT OR IGNORE INTO v2_pairing_approvals VALUES (?,?,?)",
                              (profile,nonce,deadline)).rowcount:
                raise ValueError("pairing request already approved")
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


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config",default="/root/submarine_push/config.json")
    parser.add_argument("--quiet",action="store_true")
    commands=parser.add_subparsers(dest="command",required=True)
    for name in ("run","init"):
        commands.add_parser(name)
    issue=commands.add_parser("tickets")
    issue.add_argument("directory",type=Path)
    issue.add_argument("--count",type=int,default=1)
    commands.add_parser("revoke").add_argument("device")
    commands.add_parser("pairing-operator").add_argument("device",help="Registered device ID or 'off'")
    args=parser.parse_args()
    os.umask(0o077)
    logging.basicConfig(level=logging.ERROR if args.quiet else logging.INFO,format="%(levelname)s %(message)s")
    try:
        config=Config(args.config)
        config.state_db.parent.mkdir(mode=0o700,parents=True,exist_ok=True)
        with process_lock(config,".v2-run.lock" if args.command=="run" else ".v2-admin.lock"), closing(connect(config.state_db)) as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript(SCHEMA)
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
                else:
                    if not hex_id(args.device,64):
                        raise ValueError("device identifier")
                    with transaction(db):
                        db.execute("UPDATE v2_devices SET deadline=0,token=NULL,allow='{}' WHERE device=?",(args.device,))
                        db.execute("DELETE FROM v2_push WHERE device=?",(args.device,))
                    remote.change("PUT",f"access/{args.device}",None)
        return 0
    except OPERATION_FAILURE:
        LOG.error("Operation failed; check the configuration, local state and Firebase permissions")
        return 1


if __name__=="__main__":
    raise SystemExit(main())

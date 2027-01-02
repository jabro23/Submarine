"""Signed Push Relay enrollment through direct and operator mailboxes."""

import hashlib
import json
import secrets

from cryptography.hazmat.primitives import hashes
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric import x25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from relay_protocol import hex_id, identity_uid, lines, verify
from relay_state import transaction
from relay_transport import RemoteError, b64, json_bytes, unb64
from relay_v2 import AUTO_ENROLLMENT_SQL, EnrollmentPolicyChanged, PAIRING_REQUEST_TTL, PAIRING_TICKET, reserve_tickets, signed

REQUEST_TTL = PAIRING_REQUEST_TTL
MAX_PENDING = 8
REQUEST_FIELDS = {"relay", "profile", "nonce", "expires", "replyKey"}


def make_request(relay, profile_spki, sign, reply_private, now):
    request = {
        "relay": relay, "profile": identity_uid(profile_spki),
        "nonce": secrets.token_hex(16), "expires": now + REQUEST_TTL,
        "replyKey": b64(reply_private.public_key().public_bytes_raw()),
    }
    return {**request, "signature": b64(sign(lines("submarine-push/pair/request/v1", b64(json_bytes(request)))))}


def _reply_cipher(private_key, public_key, context):
    secret = private_key.exchange(public_key)
    key = HKDF(algorithm=hashes.SHA256(), length=32, salt=None, info=context).derive(secret)
    return AESGCM(key)


def verify_request(config, request, trusted_spki, now):
    if not isinstance(request, dict) or set(request) != REQUEST_FIELDS | {"signature"}:
        raise ValueError("pairing request shape")
    if (request["relay"] != config.relay_id or request["profile"] != identity_uid(trusted_spki)
            or not hex_id(request["nonce"], 32) or type(request["expires"]) is not int
            or not now < request["expires"] <= now + REQUEST_TTL + 5_000
            or not isinstance(request["replyKey"], str) or len(request["replyKey"]) != 43
            or not isinstance(request["signature"], str) or len(request["signature"]) > 2200):
        raise ValueError("pairing request binding")
    body = {key: request[key] for key in REQUEST_FIELDS}
    encoded = b64(json_bytes(body))
    verify(trusted_spki, lines("submarine-push/pair/request/v1", encoded), unb64(request["signature"]))
    reply_key=x25519.X25519PublicKey.from_public_bytes(unb64(request["replyKey"]))
    return encoded,reply_key


def approve_request(config, db, remote, account, descriptor, relay_signer, request, trusted_spki, now, store=None,
                    automatic=False):
    """Call only for a trusted, explicitly authorized identity."""
    encoded,reply_key=verify_request(config,request,trusted_spki,now)
    context = lines("submarine-push/pair/response/v1", encoded)
    ephemeral = x25519.X25519PrivateKey.generate()
    cipher = _reply_cipher(ephemeral,reply_key,context)
    def seal(ticket):
        nonce = secrets.token_bytes(12)
        box = ephemeral.public_key().public_bytes_raw() + nonce + cipher.encrypt(nonce, json_bytes(ticket), context)
        return signed(relay_signer, {"request": request["nonce"], "box": b64(box)})

    def remember(ticket):
        store({"answer":seal(ticket),"device":ticket["device"],"epoch":ticket["epoch"],"until":ticket["until"]})

    (ticket,) = reserve_tickets(config, db, remote, account, descriptor, 1,
                                approval=(request["profile"], request["nonce"], request["expires"]), now=now,
                                defer=remember if store is not None else None,automatic=automatic)
    if store is None:
        return seal(ticket)


def open_response(expected_descriptor, relay_public_key, request, reply_private, response, now):
    """Simulates retrieval from the private mailbox and hands off a normal v2 ticket."""
    relay_public_key.verify(unb64(response["signature"]), lines("submarine-push/record/v2", response["data"]))
    body = json.loads(unb64(response["data"]))
    if body["request"] != request["nonce"] or now >= request["expires"]:
        raise ValueError("pairing response binding")
    encoded = b64(json_bytes({key: request[key] for key in REQUEST_FIELDS}))
    context = lines("submarine-push/pair/response/v1", encoded)
    box = unb64(body["box"])
    cipher = _reply_cipher(reply_private, x25519.X25519PublicKey.from_public_bytes(box[:32]), context)
    ticket = json.loads(cipher.decrypt(box[32:44], box[44:], context))
    if ticket["descriptor"] != expected_descriptor or not now < ticket["until"] <= request["expires"]:
        raise ValueError("pairing ticket binding")
    return ticket


def enrollment_mode(db):
    row=db.execute("SELECT value FROM v2_meta WHERE key='enrollment-mode'").fetchone()
    return row["value"] if row else "manual"


def prune_enrollment(db, now):
    db.execute("DELETE FROM v2_enrollment WHERE expires<=?",(now,))
    db.execute("DELETE FROM v2_pairing_approvals WHERE deadline<=?",(now,))
    for item in db.execute("SELECT nonce,profile,expires,result FROM v2_enrollment WHERE result IS NOT NULL").fetchall():
        if json.loads(item["result"])["until"]<=now:
            db.execute("INSERT OR IGNORE INTO v2_pairing_approvals VALUES (?,?,?)",
                       (item["profile"],item["nonce"],item["expires"]))
            db.execute("DELETE FROM v2_enrollment WHERE nonce=?",(item["nonce"],))


def enqueue_request(config, db, envelope, origin, now):
    if not isinstance(envelope,dict) or set(envelope)!={"request","spki"}:
        raise ValueError("pairing envelope")
    request=envelope["request"]
    spki=envelope["spki"]
    if not isinstance(spki,str) or len(spki)>256:
        raise ValueError("pairing public key")
    verify_request(config,request,unb64(spki),now)
    canonical=json_bytes({"request":request,"spki":spki}).decode()
    nonce, profile, expiry=request["nonce"], request["profile"], request["expires"]
    with transaction(db):
        prune_enrollment(db,now)
        previous=db.execute("SELECT request,origin FROM v2_enrollment WHERE nonce=?",(nonce,)).fetchone()
        if previous:
            if previous["request"]!=canonical or previous["origin"]!=origin:
                raise ValueError("pairing request conflict")
            return nonce
        old=db.execute("SELECT nonce,origin,expires FROM v2_enrollment WHERE profile=?",(profile,)).fetchone()
        if old and origin and old["origin"]==origin and old["expires"]<expiry:
            db.execute("INSERT OR IGNORE INTO v2_pairing_approvals VALUES (?,?,?)",
                       (profile,old["nonce"],old["expires"]))
            db.execute("DELETE FROM v2_enrollment WHERE nonce=?",(old["nonce"],))
        if (db.execute("SELECT 1 FROM v2_pairing_approvals WHERE profile=? AND nonce=?",(profile,nonce)).fetchone() or
                db.execute("SELECT count(*) FROM v2_enrollment").fetchone()[0]>=MAX_PENDING or
                db.execute("SELECT 1 FROM v2_enrollment WHERE profile=?",(profile,)).fetchone() or
                db.execute("SELECT 1 FROM v2_blocked_profiles WHERE profile=?",(profile,)).fetchone()):
            raise ValueError("pairing quota or access")
        db.execute("INSERT INTO v2_enrollment(nonce,profile,origin,expires,request) VALUES (?,?,?,?,?)",
                   (nonce,profile,origin,expiry,canonical))
    return nonce


def decide_request(db, nonce, decision, now, origin=None):
    if not hex_id(nonce,32) or decision not in ("approve","reject"):
        raise ValueError("pairing decision")
    with transaction(db):
        item=db.execute("SELECT origin,decision,expires FROM v2_enrollment WHERE nonce=?",(nonce,)).fetchone()
        if (not item or item["expires"]<=now or origin is not None and item["origin"]!=origin or
                item["decision"] not in ("pending",decision)):
            raise ValueError("pairing decision conflict")
        db.execute("UPDATE v2_enrollment SET decision=? WHERE nonce=?",(decision,nonce))


def approve_requests(db, nonces, now):
    if (not 2 <= len(nonces) <= MAX_PENDING or len(set(nonces)) != len(nonces)
            or any(not hex_id(nonce,32) for nonce in nonces)):
        raise ValueError("pairing batch")
    with transaction(db):
        for nonce in nonces:
            row=db.execute("SELECT decision,expires FROM v2_enrollment WHERE nonce=?",(nonce,)).fetchone()
            if not row or row["expires"]<=now or row["decision"] not in ("pending","approve"):
                raise ValueError("pairing decision conflict")
        db.executemany("UPDATE v2_enrollment SET decision='approve' WHERE nonce=?",((nonce,) for nonce in nonces))


def prepare_enrollment(config, db, remote, account, info, signer, now):
    with transaction(db):
        prune_enrollment(db,now)
    item=db.execute(f"""SELECT q.* FROM v2_enrollment q WHERE q.result IS NULL AND q.expires>?
        AND (q.decision<>'pending' OR ({AUTO_ENROLLMENT_SQL} AND
             (EXISTS (SELECT 1 FROM v2_enrollment_allow a WHERE a.profile=q.profile) OR
              EXISTS (SELECT 1 FROM v2_enrolled_profiles h WHERE h.profile=q.profile) OR
              (SELECT count(*) FROM v2_enrolled_profiles WHERE first_auto_at>?)<8)))
        ORDER BY q.expires LIMIT 1""",(now,now-86_400_000)).fetchone()
    if not item:
        return False
    nonce=item["nonce"]
    def store(prepared):
        db.execute("""UPDATE v2_enrollment SET result=?,decision=CASE WHEN decision='pending'
                     THEN 'approve' ELSE decision END WHERE nonce=? AND result IS NULL""",
                   (json_bytes(prepared).decode(),nonce))
    automatic=item["decision"]=="pending"
    if automatic or item["decision"]=="approve":
        try:
            envelope=json.loads(item["request"])
            approve_request(config,db,remote,account,info,signer,envelope["request"],unb64(envelope["spki"]),now,
                            store=store,automatic=automatic)
            return True
        except EnrollmentPolicyChanged:
            return False
        except (ValueError,TypeError,KeyError,InvalidSignature):
            pass
    reason="declined" if item["decision"]=="reject" else "not-approved"
    store({"answer":signed(signer,{"request":nonce,"error":reason}),"until":min(item["expires"],now+PAIRING_TICKET)})
    return True


def publish_enrollment(db, remote, signer, item, now):
    prepared=json.loads(item["result"])
    deadline = item["expires"] if item["origin"] == "direct" else min(item["expires"], now + PAIRING_TICKET)
    if "device" in prepared:
        device=prepared["device"]
        lease=db.execute("SELECT epoch,deadline FROM v2_devices WHERE device=?",(device,)).fetchone()
        if lease and lease["epoch"]==prepared["epoch"] and lease["deadline"]>=prepared["until"]>now:
            remote.change("PUT",f"access/{device}",{"epoch":lease["epoch"],"until":lease["deadline"]})
            deadline=min(deadline,prepared["until"])
        else:
            prepared["answer"]=signed(signer,{"request":item["nonce"],"error":"not-approved"})
    else:
        deadline=min(deadline,prepared["until"])
    return {"nonce":item["nonce"],"until":deadline,"data":json_bytes(prepared["answer"]).decode()}


def set_operator(db, remote, device, now):
    if device != "off":
        if not hex_id(device,64):
            raise ValueError("invalid operator device")
        lease = db.execute("SELECT deadline,token FROM v2_devices WHERE device=?",(device,)).fetchone()
        if not lease or not lease["token"] or lease["deadline"]<=now:
            raise ValueError("operator must already be registered")
    old = db.execute("SELECT value FROM v2_meta WHERE key='pairing-operator'").fetchone()
    changes = {"pairingOperator": None if device=="off" else device}
    if old and old["value"]!=device:
        changes[f"pairingBox/{old['value']}"]=None
        changes[f"status/{old['value']}/enrollment"]=None
    remote.change("PATCH","",changes)
    if device == "off":
        db.execute("DELETE FROM v2_meta WHERE key='pairing-operator'")
    else:
        db.execute("INSERT OR REPLACE INTO v2_meta VALUES ('pairing-operator',?)",(device,))


def known_label_profiles(db):
    return {row[0] for row in db.execute("""SELECT profile FROM v2_enrollment
        UNION SELECT profile FROM v2_enrollment_allow UNION SELECT profile FROM v2_enrolled_profiles
        UNION SELECT profile FROM v2_devices WHERE profile IS NOT NULL
        UNION SELECT profile FROM v2_enrollment_withdrawn UNION SELECT profile FROM v2_blocked_profiles""")}


def store_profile_labels(db, labels):
    if not isinstance(labels,dict) or not 1<=len(labels)<=8:
        raise ValueError("profile labels")
    known=known_label_profiles(db)
    for profile,label in labels.items():
        if not hex_id(profile,64) or profile not in known or not isinstance(label,str) or not 1<=len(label)<=80:
            raise ValueError("profile label")
        if not label.strip() or any(ord(char)<32 or ord(char)==127 for char in label):
            raise ValueError("profile label")
    with transaction(db):
        db.executemany("INSERT OR REPLACE INTO v2_profile_labels VALUES (?,?)",labels.items())


def publish_enrollment_summary(db, remote, signer, now, previous):
    operator=db.execute("""SELECT device,epoch FROM v2_devices JOIN v2_meta ON value=device
                           WHERE key='pairing-operator' AND deadline>? AND token IS NOT NULL""",(now,)).fetchone()
    if not operator:
        return None
    pending=db.execute(f"""SELECT q.nonce, ({AUTO_ENROLLMENT_SQL} AND
        (EXISTS (SELECT 1 FROM v2_enrollment_allow a WHERE a.profile=q.profile) OR
         EXISTS (SELECT 1 FROM v2_enrolled_profiles h WHERE h.profile=q.profile) OR
         (SELECT count(*) FROM v2_enrolled_profiles WHERE first_auto_at>?)<8)) AS automatic
        FROM v2_enrollment q WHERE q.decision='pending' AND q.expires>? ORDER BY q.nonce""",
        (now-86_400_000,now)).fetchall()
    review=[row["nonce"] for row in pending if not row["automatic"]]
    count=len(review)
    device,epoch=operator["device"],operator["epoch"]
    labelled={row[0] for row in db.execute("SELECT profile FROM v2_profile_labels")}
    missing=sorted(known_label_profiles(db)-labelled)[:64]
    key=(device,epoch,tuple(review),tuple(missing))
    if previous and previous[0]==key and now-previous[1]<60_000:
        return previous
    remote.change("PUT",f"status/{device}/enrollment",signed(signer,
        {"device":device,"epoch":epoch,"pending":count,"review":review,"issuedAt":now,"until":now+90_000,
         "missingLabels":missing}))
    return key,now


def serve_direct(config, db, remote, signer, now):
    """Process signed enrollment envelopes without an operator device."""
    if not getattr(remote, "direct_enabled", False):
        remote.change("PUT", "directEnabled", True)
        remote.direct_enabled = True
    # Rotate through bounded pages so outstanding requests cannot hide newer ones.
    cursor = getattr(remote, "direct_cursor", None)
    params = {"orderBy": '"$key"', "limitToFirst": 32}
    if cursor:
        params["startAt"] = json.dumps(cursor)
    response, _, _ = remote.request("GET", "direct", params=params, timeout=(4, 4))
    with response:
        if response.status_code != 200:
            raise RemoteError("direct enrollment read")
        slots = response.json() or {}
    if not isinstance(slots, dict):
        raise RemoteError("direct enrollment format")
    remote.direct_cursor = max(slots) if len(slots) == 32 else None
    for nonce, slot in slots.items():
        if not hex_id(nonce, 32) or not isinstance(slot, dict):
            continue
        path = f"direct/{nonce}"
        if "reply" in slot:
            reply = slot["reply"]
            if not isinstance(reply, dict) or type(reply.get("until")) is not int or reply["until"] <= now:
                remote.change("PUT", path, None)
            continue
        try:
            envelope = json.loads(slot["request"])
            request = envelope["request"]
            if request["nonce"] != nonce:
                raise ValueError("direct enrollment nonce")
            if db.execute("SELECT 1 FROM v2_enrollment_withdrawn WHERE profile=?", (request["profile"],)).fetchone():
                raise ValueError("direct enrollment withdrawn")
            enqueue_request(config, db, envelope, "direct", now)
            item = db.execute("SELECT * FROM v2_enrollment WHERE nonce=? AND origin='direct'", (nonce,)).fetchone()
            if not item or item["result"] is None:
                continue
            # Serialize access publication with a concurrent administrator revocation.
            with transaction(db):
                reply = publish_enrollment(db, remote, signer, item, now)
        except (ValueError, KeyError, TypeError, InvalidSignature, UnicodeError):
            reply = {"nonce": nonce, "until": now + PAIRING_TICKET,
                     "data": json_bytes(signed(signer, {"request": nonce, "error": "not-approved"})).decode()}
        remote.change("PUT", path, {"reply": reply})


def serve_operator(config, db, remote, account, info, signer, now):
    operator=db.execute("SELECT value FROM v2_meta WHERE key='pairing-operator'").fetchone()
    if not operator:
        return False
    device=operator["value"]
    lease=db.execute("SELECT deadline,token FROM v2_devices WHERE device=?",(device,)).fetchone()
    if not lease or not lease["token"] or lease["deadline"]<=now:
        set_operator(db,remote,"off",now)
        return False
    path=f"pairingBox/{device}"
    result,_,_=remote.request("GET",path,timeout=(4,4))
    with result:
        if result.status_code!=200:
            raise RemoteError("pairing read")
        box=result.json()
    if not isinstance(box,dict):
        box={}
    request=box.get("request")
    reply=box.get("reply")
    if reply is not None and (not isinstance(reply,dict) or type(reply.get("until")) is not int or reply["until"]<=now):
        remote.change("PUT",f"{path}/reply",None)
        reply=None
    if reply and reply["until"]>now:
        db.execute("""UPDATE v2_enrollment SET published=1 WHERE nonce=? AND origin=?
                      AND result IS NOT NULL""",(reply.get("nonce"),device))
        return True
    if not request:
        item=db.execute("""SELECT * FROM v2_enrollment WHERE origin=? AND result IS NOT NULL AND published=0
                           AND expires>? ORDER BY expires LIMIT 1""",(device,now)).fetchone()
        if item:
            response=publish_enrollment(db,remote,signer,item,now)
            remote.change("PUT",f"{path}/reply",response)
            db.execute("UPDATE v2_enrollment SET published=1 WHERE nonce=?",(item["nonce"],))
        return True
    intent=None
    try:
        approval=json.loads(request["data"])
        intent=approval.get("intent") if isinstance(approval,dict) else None
        if intent=="queue":
            enqueue_request(config,db,approval["envelope"],device,now)
            label=approval.get("label")
            if label:
                try:
                    store_profile_labels(db,{approval["envelope"]["request"]["profile"]:label})
                except ValueError:
                    pass  # An invalid optional contact label must not reject an enrollment.
            remote.change("PUT",f"{path}/request",None)
            return True
        if intent=="labels":
            store_profile_labels(db,approval["labels"])
            remote.change("PUT",f"{path}/request",None)
            return True
        if intent in ("approve","reject"):
            decide_request(db,approval["nonce"],intent,now,origin=device)
            remote.change("PUT",f"{path}/request",None)
            return True
        nonce=approval["request"]["nonce"]
        expiry=approval["request"]["expires"]
        if not hex_id(nonce,32) or type(expiry) is not int or not now<expiry<=now+REQUEST_TTL+5_000:
            raise ValueError("pairing correlation")
    except (ValueError,TypeError,KeyError,InvalidSignature):
        envelope=approval.get("envelope") if intent=="queue" else None
        queued=envelope.get("request") if isinstance(envelope,dict) else None
        if isinstance(queued,dict):
            nonce=queued.get("nonce")
            expiry=queued.get("expires")
            if hex_id(nonce,32) and type(expiry) is int and now<expiry<=now+REQUEST_TTL+5_000:
                answer=signed(signer,{"request":nonce,"error":"not-approved"})
                remote.change("PATCH",path,{"request":None,
                              "reply":{"nonce":nonce,"until":min(expiry,now+PAIRING_TICKET),"data":json_bytes(answer).decode()}})
                return True
        remote.change("PUT",f"{path}/request",None)
        return True
    cell=f"pairing-reply:{device}:{nonce}"
    fingerprint=hashlib.sha256(json_bytes(approval)).hexdigest()
    cached=db.execute("SELECT value FROM v2_meta WHERE key=?",(cell,)).fetchone()

    def store(prepared):
        prepared["fingerprint"]=fingerprint
        db.execute("DELETE FROM v2_meta WHERE key LIKE 'pairing-reply:%'")
        db.execute("INSERT INTO v2_meta VALUES (?,?)",(cell,json_bytes(prepared).decode()))

    if not cached:
        try:
            if not isinstance(approval["spki"],str) or len(approval["spki"])>256:
                raise ValueError("pairing public key")
            approve_request(config,db,remote,account,info,signer,approval["request"],unb64(approval["spki"]),now,store=store)
        except (ValueError,TypeError,KeyError,InvalidSignature):
            store({"answer":signed(signer,{"request":nonce,"error":"not-approved"}),"until":min(expiry,now+PAIRING_TICKET)})
        cached=db.execute("SELECT value FROM v2_meta WHERE key=?",(cell,)).fetchone()
    prepared=json.loads(cached["value"])
    if prepared.get("fingerprint")!=fingerprint:
        remote.change("PUT",f"{path}/request",None)
        return True
    if "device" in prepared:
        lease=db.execute("SELECT epoch,deadline,spki FROM v2_devices WHERE device=?",(prepared["device"],)).fetchone()
        if (lease and lease["epoch"]==prepared["epoch"] and lease["spki"] is None
                and lease["deadline"]==prepared["until"] and lease["deadline"]>now):
            remote.change("PUT",f"access/{prepared['device']}",{"epoch":prepared["epoch"],"until":prepared["until"]})
        else:
            prepared["answer"]=signed(signer,{"request":nonce,"error":"not-approved"})
    remote.change("PATCH",path,{"request":None,
                                "reply":{"nonce":nonce,"until":prepared["until"],"data":json_bytes(prepared["answer"]).decode()}})
    return True

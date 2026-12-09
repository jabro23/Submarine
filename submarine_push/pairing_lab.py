"""Offline prototype for operator-approved Push Relay enrollment over a private mailbox."""

import hashlib
import json
import secrets

from cryptography.hazmat.primitives import hashes
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric import x25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from relay_protocol import hex_id, identity_uid, lines, verify
from relay_transport import RemoteError, b64, json_bytes, unb64
from relay_v2 import reserve_tickets, signed

REQUEST_TTL = 300_000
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


def approve_request(config, db, remote, account, descriptor, relay_signer, request, trusted_spki, now, store=None):
    """Call only after the operator has selected a previously verified contact."""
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
    context = lines("submarine-push/pair/response/v1", encoded)
    ephemeral = x25519.X25519PrivateKey.generate()
    cipher = _reply_cipher(ephemeral, x25519.X25519PublicKey.from_public_bytes(unb64(request["replyKey"])), context)
    def seal(ticket):
        nonce = secrets.token_bytes(12)
        box = ephemeral.public_key().public_bytes_raw() + nonce + cipher.encrypt(nonce, json_bytes(ticket), context)
        return signed(relay_signer, {"request": request["nonce"], "box": b64(box)})

    def remember(ticket):
        store({"answer":seal(ticket),"device":ticket["device"],"epoch":ticket["epoch"],"until":ticket["until"]})

    (ticket,) = reserve_tickets(config, db, remote, account, descriptor, 1,
                                approval=(request["profile"], request["nonce"], request["expires"]), now=now,
                                defer=remember if store is not None else None)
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
    remote.change("PATCH","",changes)
    if device == "off":
        db.execute("DELETE FROM v2_meta WHERE key='pairing-operator'")
    else:
        db.execute("INSERT OR REPLACE INTO v2_meta VALUES ('pairing-operator',?)",(device,))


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
        return True
    request=box.get("request")
    reply=box.get("reply")
    if reply is not None and (not isinstance(reply,dict) or type(reply.get("until")) is not int or reply["until"]<=now):
        remote.change("PUT",f"{path}/reply",None)
        reply=None
    if not request:
        return True
    if reply and reply["until"]>now:
        return True
    try:
        approval=json.loads(request["data"])
        nonce=approval["request"]["nonce"]
        expiry=approval["request"]["expires"]
        if not hex_id(nonce,32) or type(expiry) is not int or not now<expiry<=now+REQUEST_TTL+5_000:
            raise ValueError("pairing correlation")
    except (ValueError,TypeError,KeyError):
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
            store({"answer":signed(signer,{"request":nonce,"error":"not-approved"}),"until":expiry})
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

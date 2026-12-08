"""Client request validation and Submarine identity verification."""

import hashlib
import re
import time
from datetime import datetime, timezone

from cryptography import x509
from cryptography.exceptions import InvalidSignature, InvalidTag
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, x25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.x509.oid import NameOID

from relay_transport import unb64

KINDS = ("register", "call", "wake")
TTL = {"register": 120_000, "call": 25_000, "wake": 120_000}
COOLDOWN = {"register": 10_000, "call": 5_000, "wake": 3_000}
MAX_MEMBERS = 64
FIELDS = ("epoch", "id", "op", "target", "iat", "exp", "box", "sig")


def millis():
    return time.time_ns() // 1_000_000


def hex_id(value, size):
    return isinstance(value, str) and re.fullmatch(r"[a-f0-9]{%d}" % size, value) is not None


def public_key(spki):
    key = serialization.load_der_public_key(spki)
    if not isinstance(key, ec.EllipticCurvePublicKey) or not isinstance(key.curve, ec.SECP256R1):
        raise ValueError("identity key")
    if key.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo) != spki:
        raise ValueError("identity encoding")
    return key


def identity_uid(spki):
    public_key(spki)
    return hashlib.sha256(spki).hexdigest()


def verify(spki, message, proof):
    key = public_key(spki)
    if proof.startswith(b"SMT1"):
        length = int.from_bytes(proof[4:6], "big")
        if not 1 <= length <= 1536 or not 8 <= len(proof) - 6 - length <= 72:
            raise ValueError("delegate proof")
        cert = x509.load_der_x509_certificate(proof[6:6 + length])
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Submarine Profile Transfer v1")])
        now = datetime.now(timezone.utc)
        if (cert.subject != subject or not cert.not_valid_before_utc <= now <= cert.not_valid_after_utc
                or not isinstance(cert.signature_hash_algorithm, hashes.SHA256)):
            raise ValueError("delegate certificate")
        key.verify(cert.signature, cert.tbs_certificate_bytes, ec.ECDSA(hashes.SHA256()))
        leaf = cert.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        key, proof = public_key(leaf), proof[6 + length:]
    if not 8 <= len(proof) <= 72:
        raise ValueError("signature length")
    key.verify(proof, message, ec.ECDSA(hashes.SHA256()))


def lines(*values):
    return "\n".join(map(str, values)).encode("ascii")


def request_context(relay, uid, kind, value):
    return lines("submarine-push/request/v1", relay, uid, kind, *(value[field] for field in FIELDS[:6]))


def enrollment_context(relay, uid, challenge):
    return lines("submarine-push/enroll/v1", relay, uid, challenge)


def validate_request(relay, secret, uid, kind, value, member, now):
    if not isinstance(value, dict) or set(value) != set(FIELDS) or not member or not member["active"]:
        raise ValueError("request structure")
    if not hex_id(value["id"], 32) or not hex_id(value["target"], 64) or value["epoch"] != member["epoch"]:
        raise ValueError("binding")
    iat, exp = value["iat"], value["exp"]
    if type(iat) is not int or type(exp) is not int or not now - TTL[kind] <= iat <= now + 5_000:
        raise ValueError("issued time")
    if not now < exp <= iat + TTL[kind] or exp <= iat:
        raise ValueError("expiration")
    op, box, proof = value["op"], value["box"], value["sig"]
    if not isinstance(box, str) or len(box) > 1500 or not isinstance(proof, str) or len(proof) > 2200:
        raise ValueError("size")
    if kind == "register":
        if value["target"] != uid or op not in ("register", "revoke") or bool(box) != (op == "register"):
            raise ValueError("registration")
    elif op != kind or box or value["target"] == uid:
        raise ValueError("signal")
    context = request_context(relay, uid, kind, value)
    verify(member["spki"], context + b"\n" + box.encode("ascii"), unb64(proof))
    if op != "register":
        return None
    data = unb64(box)
    if len(data) < 61:
        raise ValueError("encrypted token")
    public = x25519.X25519PublicKey.from_public_bytes(data[:32])
    key = HKDF(algorithm=hashes.SHA256(), length=32, salt=None,
               info=b"submarine-push/token/v1").derive(secret.exchange(public))
    token = AESGCM(key).decrypt(data[32:44], data[44:], context).decode("ascii")
    if not re.fullmatch(r"[A-Za-z0-9_:.\-]{20,1024}", token):
        raise ValueError("token format")
    return token


BAD_REQUEST = (ValueError, InvalidSignature, InvalidTag)

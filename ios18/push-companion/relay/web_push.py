"""Apple Web Push (RFC 8291 and RFC 8292) using the Relay's cryptography dependency."""

import json
import os
import struct
import threading
import time
from urllib.parse import urlsplit

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from relay_transport import b64, unb64, retry_after

PREFIX = "web|"
_jwt_lock = threading.Lock()
_jwt_cache = {}


def validate_token(encoded):
    if not isinstance(encoded, str) or len(encoded) > 8192:
        raise ValueError("web token size")
    registration = json.loads(unb64(encoded))
    if not isinstance(registration, dict) or set(registration) != {"endpoint", "p256dh", "auth", "vapid", "subject"}:
        raise ValueError("web subscription fields")
    if not all(isinstance(value, str) for value in registration.values()):
        raise ValueError("web subscription values")
    endpoint = registration["endpoint"]
    parts = urlsplit(endpoint)
    host = parts.hostname or ""
    if (len(endpoint) > 2048 or not endpoint.isascii() or parts.scheme != "https" or
            not host.endswith(".push.apple.com") or parts.netloc != host or not parts.path.startswith("/") or
            bool(parts.fragment) or any(ord(ch) <= 32 for ch in endpoint)):
        raise ValueError("Apple Web Push endpoint")
    subject = urlsplit(registration["subject"])
    if (len(registration["subject"]) > 512 or not registration["subject"].isascii() or
            subject.scheme != "https" or not subject.hostname or subject.username or subject.password or subject.fragment):
        raise ValueError("VAPID subject")
    public = unb64(registration["p256dh"])
    auth, vapid = unb64(registration["auth"]), unb64(registration["vapid"])
    if len(public) != 65 or public[0] != 4 or len(auth) != 16 or len(vapid) != 32:
        raise ValueError("web subscription keys")
    ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), public)
    ec.derive_private_key(int.from_bytes(vapid, "big"), ec.SECP256R1())
    return registration


def normalize_token(encoded):
    return PREFIX + b64(json.dumps(validate_token(encoded), sort_keys=True, separators=(",", ":")).encode())


def public_bytes(key):
    return key.public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)


def hkdf(secret, salt, info, length):
    return HKDF(algorithm=hashes.SHA256(), length=length, salt=salt, info=info).derive(secret)


def encrypt_payload(payload, public, auth, *, ephemeral=None, salt=None):
    """Single aes128gcm record as required by RFC 8291 section 4."""
    if len(payload) > 3993:
        raise ValueError("web push payload size")
    user_key = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), public)
    ephemeral = ephemeral if ephemeral is not None else ec.generate_private_key(ec.SECP256R1())
    server_public = public_bytes(ephemeral.public_key())
    salt = salt if salt is not None else os.urandom(16)
    shared = ephemeral.exchange(ec.ECDH(), user_key)
    ikm = hkdf(shared, auth, b"WebPush: info\x00" + public + server_public, 32)
    cek = hkdf(ikm, salt, b"Content-Encoding: aes128gcm\x00", 16)
    nonce = hkdf(ikm, salt, b"Content-Encoding: nonce\x00", 12)
    encrypted = AESGCM(cek).encrypt(nonce, payload + b"\x02", None)
    return salt + struct.pack("!IB", 4096, len(server_public)) + server_public + encrypted


def vapid_authorization(private, audience, subject, now):
    cache_key = (private, audience, subject)
    with _jwt_lock:
        cached = _jwt_cache.get(cache_key)
        if cached and now < cached[0] + 6 * 3600:
            return cached[1]
        key = ec.derive_private_key(int.from_bytes(unb64(private), "big"), ec.SECP256R1())
        header = b64(b'{"typ":"JWT","alg":"ES256"}')
        claims = b64(json.dumps({"aud": audience, "exp": now + 12 * 3600, "sub": subject}, separators=(",", ":")).encode())
        signed = (header + "." + claims).encode("ascii")
        r, s = decode_dss_signature(key.sign(signed, ec.ECDSA(hashes.SHA256())))
        signature = b64(r.to_bytes(32, "big") + s.to_bytes(32, "big"))
        value = f"vapid t={header}.{claims}.{signature}, k={b64(public_bytes(key.public_key()))}"
        if len(_jwt_cache) >= 128:
            _jwt_cache.pop(next(iter(_jwt_cache)))
        _jwt_cache[cache_key] = (now, value)
        return value


def send_signal(client, token, data, ttl):
    try:
        registration = validate_token(token.removeprefix(PREFIX))
        kind = data["kind"]
        message = {"kind": kind, "event": data["event_id"], "expires": int(data["expires"])}
        if kind == "badge":
            message.update(badge=int(data["badge"]), badgeAt=int(data["badge_at"]))
        payload = json.dumps(message, separators=(",", ":")).encode()
        encrypted = encrypt_payload(payload, unb64(registration["p256dh"]), unb64(registration["auth"]))
        endpoint = registration["endpoint"]
        audience = "https://" + urlsplit(endpoint).hostname
        # Apple's service expects the authentication token to be reused for at least an hour.
        auth = vapid_authorization(registration["vapid"], audience, registration["subject"], int(time.time()))
    except (ValueError, KeyError, TypeError):
        return "rejected", 0
    headers = {"Authorization": auth, "Content-Encoding": "aes128gcm", "Content-Type": "application/octet-stream",
               "TTL": str(max(0, ttl)), "Urgency": "high" if kind in ("call", "test") else "normal"}
    if kind in ("wake", "badge"):
        headers["Topic"] = "submarine-" + kind
    with client.post(endpoint, data=encrypted, headers=headers, timeout=(5, 12), allow_redirects=False) as response:
        code = response.status_code
        delay = retry_after(response.headers.get("Retry-After"), time.time())
        if 200 <= code < 300:
            return "accepted", 0
        if code in (404, 410):
            return "unregistered", 0
        if code == 429:
            return "quota", max(delay, 60)
        if code == 408 or code >= 500:
            return "retry", max(delay, 5)
        return "rejected", 0

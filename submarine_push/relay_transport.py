"""Outbound Firebase transports. Exceptions carry no remote response data."""

import base64
import email.utils
import hashlib
import json
import random
import re
import threading
import time
from urllib.parse import urljoin, urlsplit

import requests
from urllib3.exceptions import HTTPError
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa

OAUTH = "https://oauth2.googleapis.com/token"
DB_SCOPES = (
    "https://www.googleapis.com/auth/firebase.database",
    "https://www.googleapis.com/auth/userinfo.email",
)
FCM_SCOPES = ("https://www.googleapis.com/auth/firebase.messaging",)
AUTH_AUDIENCE = (
    "https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit"
)
FRAME_LIMIT = 1024 * 1024
TIMEOUT = (5, 12)


class RemoteError(Exception):
    pass


class AuthRevoked(RemoteError):
    pass


def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def unb64(value):
    if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_-]+", value):
        raise ValueError("base64url")
    data = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
    if b64(data) != value:
        raise ValueError("base64url")
    return data


def json_bytes(value):
    return json.dumps(value, separators=(",", ":"), sort_keys=True, ensure_ascii=True).encode()


def session():
    client = requests.Session()
    client.trust_env = False
    return client


def db_url_is_safe(url, redirect=False):
    try:
        parts = urlsplit(url)
        return (
            parts.scheme == "https"
            and parts.username is None
            and parts.port is None
            and not parts.fragment
            and re.fullmatch(r"[a-z0-9.-]+\.(?:firebaseio\.com|firebasedatabase\.app)", parts.hostname or "")
            and (redirect or (parts.path in ("", "/") and not parts.query))
        )
    except ValueError:
        return False


def backoff(attempt, base=1, ceiling=300):
    upper = min(ceiling, base * 2 ** min(attempt, 12))
    return random.uniform(upper / 2, upper)


class Account:
    def __init__(self, path):
        with open(path, encoding="utf-8") as file:
            data = json.load(file)
        self.email = data["client_email"]
        self.project = data["project_id"]
        self.key = serialization.load_pem_private_key(data["private_key"].encode(), password=None)
        if data.get("type") != "service_account" or not isinstance(self.key, rsa.RSAPrivateKey):
            raise ValueError("service account")

    def jwt(self, claims):
        header = b64(json_bytes({"alg": "RS256", "typ": "JWT"}))
        body = b64(json_bytes({"iss": self.email, **claims}))
        message = f"{header}.{body}".encode()
        signature = self.key.sign(message, padding.PKCS1v15(), hashes.SHA256())
        return f"{header}.{body}.{b64(signature)}"

    def custom_token(self, uid, relay, epoch):
        now = int(time.time())
        return self.jwt({
            "sub": self.email, "aud": AUTH_AUDIENCE, "iat": now, "exp": now + 300,
            "uid": uid, "claims": {"spr_relay": relay, "spr_epoch": epoch},
        })


class OAuth:
    def __init__(self, account, scopes):
        self.account = account
        self.scopes = scopes
        self.lock = threading.Lock()
        self.value = None
        self.refresh_at = 0

    def get(self):
        with self.lock:
            start = time.monotonic()
            if self.value and start < self.refresh_at:
                return self.value, self.refresh_at
            now = int(time.time())
            assertion = self.account.jwt({
                "aud": OAUTH, "scope": " ".join(self.scopes), "iat": now, "exp": now + 3600,
            })
            with session() as client, client.post(OAUTH, data={
                "grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion": assertion,
            }, timeout=TIMEOUT, allow_redirects=False) as response:
                if response.status_code != 200:
                    raise RemoteError("oauth")
                data = response.json()
                token = data["access_token"]
                ttl = int(data["expires_in"])
                if not isinstance(token, str) or not token or ttl <= 0:
                    raise RemoteError("oauth format")
                self.value = token
                self.refresh_at = start + ttl - min(120, ttl / 3)
                return self.value, self.refresh_at

    def invalidate(self, token):
        with self.lock:
            if self.value == token:
                self.refresh_at = 0


class Database:
    def __init__(self, config, oauth):
        self.url = f"{config.database_url}/spr_v1/{config.relay_id}"
        self.oauth = oauth
        self.client = session()

    def request(self, method, path, *, timeout=TIMEOUT, headers=None, stream=False, **kwargs):
        token, deadline = self.oauth.get()
        url = f"{self.url}/{path}.json" if path else f"{self.url}.json"
        request_headers = {"Authorization": f"Bearer {token}", **(headers or {})}
        for _ in range(4):
            response = self.client.request(
                method, url, headers=request_headers, timeout=timeout, allow_redirects=False,
                stream=stream, **kwargs,
            )
            if response.status_code in (307, 308):
                location = urljoin(url, response.headers.get("Location", ""))
                response.close()
                if not db_url_is_safe(location, redirect=True):
                    raise RemoteError("database redirect")
                url = location
                continue
            if response.status_code == 401:
                self.oauth.invalidate(token)
            return response, token, deadline
        raise RemoteError("database redirects")

    def change(self, method, path, value):
        if method == "PUT" and value is None:
            response, _, _ = self.request("DELETE", path)
        else:
            response, _, _ = self.request(method, path, json=value)
        with response:
            if response.status_code != 200:
                raise RemoteError("database write")

    def clear(self, path, fingerprint):
        response, _, _ = self.request("GET", path, headers={"X-Firebase-ETag": "true"})
        with response:
            if response.status_code != 200:
                raise RemoteError("database read")
            value = response.json()
            etag = response.headers.get("ETag")
        # Ignore a stale retry after the slot already advanced.
        if slot_hash(value) != fingerprint:
            return True
        if not etag:
            raise RemoteError("missing etag")
        response, _, _ = self.request(
            "PUT", path, headers={"If-Match": etag}, json={"handledAt": {".sv": "timestamp"}},
        )
        with response:
            if response.status_code not in (200, 412):
                raise RemoteError("database cleanup")
            return response.status_code == 200

    def events(self, stop, path="queue"):
        response, token, deadline = self.request(
            "GET", path, headers={"Accept": "text/event-stream", "Accept-Encoding": "identity"},
            stream=True, timeout=(5, 45),
        )
        with response:
            if response.status_code != 200 or not response.headers.get("Content-Type", "").startswith("text/event-stream"):
                raise RemoteError("stream status")
            for event, data in parse_sse(sse_chunks(response), stop, deadline, getattr(self, "frame_limit", FRAME_LIMIT)):
                if event == "auth_revoked":
                    self.oauth.invalidate(token)
                    raise AuthRevoked("stream authorization")
                if event == "cancel":
                    raise RemoteError("stream cancelled")
                if event in ("put", "patch"):
                    yield event, json.loads(data)


def sse_chunks(response):
    # Do not wait for a full buffer when the server flushes a small event.
    read = getattr(response.raw, "read1", None)
    if read is None:
        yield from response.iter_content(chunk_size=1)
        return
    try:
        yield from iter(lambda: read(4096, decode_content=True), b"")
    except (HTTPError, OSError):
        raise RemoteError("stream read") from None


def slot_hash(slot):
    if not isinstance(slot, dict) or "request" not in slot:
        return None
    return hashlib.sha256(json_bytes(slot["request"])).hexdigest()


def parse_sse(chunks, stop, deadline, limit=FRAME_LIMIT):
    buffer = bytearray()
    fields = []
    size = 0
    event = "message"
    for chunk in chunks:
        if stop.is_set() or time.monotonic() >= deadline:
            return
        buffer.extend(chunk)
        while True:
            newline = buffer.find(b"\n")
            if newline < 0:
                break
            line = bytes(buffer[:newline]).rstrip(b"\r")
            del buffer[:newline + 1]
            size += newline + 1
            if size > limit:
                raise RemoteError("stream frame limit")
            if not line:
                if fields:
                    yield event, b"\n".join(fields)
                event, fields, size = "message", [], 0
            elif line.startswith(b"event:"):
                event = line[6:].lstrip(b" ").decode("ascii")
            elif line.startswith(b"data:"):
                fields.append(line[5:].removeprefix(b" "))
        if size + len(buffer) > limit:
            raise RemoteError("stream frame limit")


def retry_after(value, now):
    if not value:
        return 0
    try:
        return max(0, min(86400 * 365, int(value)))
    except ValueError:
        try:
            return max(0, email.utils.parsedate_to_datetime(value).timestamp() - now)
        except (ValueError, TypeError, OverflowError):
            return 0


class Messaging:
    def __init__(self, config, oauth):
        self.url = f"https://fcm.googleapis.com/v1/projects/{config.fcm_project_id}/messages:send"
        self.package = config.android_package
        self.oauth = oauth
        self.client = session()

    def send(self, token, kind, event_id, ttl, validate_only=False, expires_at=None):
        credential, _ = self.oauth.get()
        if expires_at is not None:
            ttl = min(ttl, (expires_at - time.time_ns() // 1_000_000) / 1000)
            if ttl <= 0:
                return "expired", 0
        android = {
            "restricted_package_name": self.package,
            "ttl": f"{max(0, int(ttl))}s",
            "priority": "HIGH" if kind == "call" else "NORMAL",
        }
        if kind == "wake":
            android["collapse_key"] = "spr_wake"
        payload = {
            "validate_only": validate_only,
            "message": {"token": token, "android": android, "data": {
                "spr_v": "1", "kind": kind, "event_id": event_id,
            }},
        }
        with self.client.post(
            self.url, headers={"Authorization": f"Bearer {credential}"},
            json=payload, timeout=TIMEOUT, allow_redirects=False,
        ) as response:
            status = response.status_code
            delay = retry_after(response.headers.get("Retry-After"), time.time())
            if status == 200:
                return "accepted", 0
            if status == 401:
                self.oauth.invalidate(credential)
                return "retry", max(delay, 10)
            if status == 429:
                return "quota", max(delay, 60)
            if status in (408, 500, 502, 503, 504) or 500 <= status < 600:
                return "retry", max(delay, 10)
            if status == 404:
                details = response.json().get("error", {}).get("details", [])
                if any(isinstance(item, dict)
                       and item.get("@type") == "type.googleapis.com/google.firebase.fcm.v1.FcmError"
                       and item.get("errorCode") == "UNREGISTERED" for item in details):
                    return "unregistered", 0
            return "rejected", 0

import json
import tempfile
import threading
import time
import unittest
from contextlib import closing
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa, x25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from push_relay import dispatch
from relay_protocol import identity_uid, millis, request_context
from relay_state import Projection, connect, ingest, setup
from relay_transport import (
    Account, AuthRevoked, Database, Messaging, OAuth, RemoteError, b64, parse_sse, slot_hash, unb64,
)


def serialized(key):
    return key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)


class StateTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "state.sqlite"
        self.db = connect(self.path)
        self.addCleanup(lambda: self.db.close())
        self.relay = "a" * 32
        setup(self.db, SimpleNamespace(relay_id=self.relay, database_url="db", auth_project_id="auth",
                                      fcm_project_id="fcm", android_package="app.submarine"))
        self.sender_key = ec.generate_private_key(ec.SECP256R1())
        self.target_key = ec.generate_private_key(ec.SECP256R1())
        self.alt_key = ec.generate_private_key(ec.SECP256R1())
        self.epoch = "b" * 32
        self.sender, self.target, self.alt = [identity_uid(serialized(key))
                                             for key in (self.sender_key, self.target_key, self.alt_key)]
        for uid, key in ((self.sender, self.sender_key), (self.target, self.target_key), (self.alt, self.alt_key)):
            self.db.execute("INSERT INTO members VALUES (?, ?, ?, 1)", (uid, serialized(key), self.epoch))
        for sender in (self.sender, self.alt):
            for kind in ("call", "wake"):
                self.db.execute("INSERT INTO grants VALUES (?, ?, ?)", (sender, self.target, kind))
        self.secret = x25519.X25519PrivateKey.generate()
        self.now = millis()
        self.msg = Mock()
        self.msg.send.return_value = ("accepted", 0)

    def request(self, kind, event="1", *, signer=None, uid=None, op=None, now=None, token=None):
        signer = signer or self.sender_key
        uid = uid or self.sender
        now = self.now if now is None else now
        data = {"epoch": self.epoch, "id": event * 32, "op": op or kind, "target": self.target,
                "iat": now, "exp": now + (25_000 if kind == "call" else 120_000), "box": ""}
        context = request_context(self.relay, uid, kind, data)
        if token:
            ephemeral = x25519.X25519PrivateKey.generate()
            key = HKDF(algorithm=hashes.SHA256(), length=32, salt=None,
                       info=b"submarine-push/token/v1").derive(ephemeral.exchange(self.secret.public_key()))
            nonce = b"\x01" * 12
            data["box"] = b64(ephemeral.public_key().public_bytes_raw() + nonce
                              + AESGCM(key).encrypt(nonce, token.encode(), context))
        data["sig"] = b64(signer.sign(context + b"\n" + data["box"].encode(), ec.ECDSA(hashes.SHA256())))
        return {"request": data}

    def receive(self, uid, kind, slot, time_offset=0):
        ingest(self.db, self.relay, self.secret, uid, kind, slot, self.now + time_offset)

    def register(self, token="test_registration_token_123"):
        slot = self.request("register", signer=self.target_key, uid=self.target, token=token)
        self.receive(self.target, "register", slot)

    def test_registration_rotation_and_revoke(self):
        self.register()
        fresh = self.now + 11_000
        new = self.request("register", "2", signer=self.target_key, uid=self.target,
                           now=fresh, token="replacement_registration_token_123")
        self.receive(self.target, "register", new, 11_000)
        self.assertEqual(self.db.execute("SELECT token FROM devices").fetchone()[0],
                         "replacement_registration_token_123")
        revoke = self.request("register", "3", signer=self.target_key, uid=self.target,
                              op="revoke", now=fresh + 11_000)
        self.receive(self.target, "register", revoke, 22_000)
        self.assertIsNone(self.db.execute("SELECT token FROM devices").fetchone()[0])

    def test_signature_acl_and_expiration(self):
        self.register()
        bad = self.request("call", signer=self.alt_key)
        self.receive(self.sender, "call", bad)
        self.assertFalse(dispatch(self.db, self.msg, self.now))
        self.db.execute("DELETE FROM grants WHERE sender=? AND kind='call'", (self.sender,))
        self.receive(self.sender, "call", self.request("call", "2"))
        self.assertFalse(dispatch(self.db, self.msg, self.now))
        expired = self.request("wake", "3", now=self.now - 130_000)
        self.receive(self.sender, "wake", expired)
        self.assertFalse(dispatch(self.db, self.msg, self.now))
        self.msg.send.assert_not_called()

    def test_restart_duplicate_priority_and_coalescing(self):
        self.register()
        wake = self.request("wake")
        self.receive(self.sender, "wake", wake)
        self.receive(self.alt, "wake", self.request("wake", "3", signer=self.alt_key, uid=self.alt))
        self.receive(self.sender, "call", self.request("call", "2"))
        with closing(connect(self.path)) as restarted:
            for _ in range(3):
                dispatch(restarted, self.msg, self.now + 2_000)
        self.assertEqual([call.args[1] for call in self.msg.send.call_args_list], ["call", "wake"])
        self.db.execute("DELETE FROM jobs")
        self.receive(self.sender, "wake", wake, 6_000)
        # A fresh ECDSA signature over the same request ID is a replay too.
        self.receive(self.sender, "wake", self.request("wake"), 6_000)
        self.assertFalse(dispatch(self.db, self.msg, self.now + 8_000))

    def test_retry_uses_same_id_and_unregistered_clears_token(self):
        self.register()
        self.receive(self.sender, "wake", self.request("wake"))
        self.msg.send.side_effect = [("retry", 10), ("unregistered", 0)]
        self.assertTrue(dispatch(self.db, self.msg, self.now + 2_000))
        job = self.db.execute("SELECT due, terminal FROM jobs WHERE kind='wake'").fetchone()
        self.assertEqual(job["terminal"], 0)
        self.assertGreaterEqual(job["due"], self.now + 12_000)
        self.assertTrue(dispatch(self.db, self.msg, job["due"]))
        self.assertEqual(self.msg.send.call_args_list[0].args[2], self.msg.send.call_args_list[1].args[2])
        self.assertIsNone(self.db.execute("SELECT token FROM devices").fetchone()[0])

    def test_quota_pause_and_call_expiry(self):
        self.register()
        self.receive(self.sender, "call", self.request("call"))
        self.msg.send.return_value = ("quota", 70)
        self.assertTrue(dispatch(self.db, self.msg, self.now))
        self.receive(self.sender, "wake", self.request("wake", "2"), 100)
        self.assertFalse(dispatch(self.db, self.msg, self.now + 60_000))
        self.assertTrue(dispatch(self.db, self.msg, self.now + 71_000))
        self.assertEqual(self.msg.send.call_args_list[1].args[1], "wake")

    def test_call_budget_is_durable_and_isolated_by_sender(self):
        self.register()
        for index in range(4):
            now = self.now + index * 6_000
            self.receive(self.sender, "call", self.request("call", str(index + 1), now=now), index * 6_000)
            with closing(connect(self.path)) as restarted:
                self.assertEqual(dispatch(restarted, self.msg, now), index < 3)
        slot = self.request("call", "a", signer=self.alt_key, uid=self.alt, now=self.now + 24_000)
        self.receive(self.alt, "call", slot, 24_000)
        self.assertTrue(dispatch(self.db, self.msg, self.now + 24_000))
        self.assertEqual(self.msg.send.call_count, 4)

    def test_aggregate_wake_budget(self):
        self.register()
        self.db.executemany("INSERT INTO signal_budget VALUES (?, 'wake', ?, ?, ?)",
                            [(str(index), f"other{index}", self.target, self.now - 10_000)
                             for index in range(10)])
        self.receive(self.sender, "wake", self.request("wake"))
        self.assertFalse(dispatch(self.db, self.msg, self.now + 2_000))
        self.receive(self.sender, "call", self.request("call", "2"))
        self.assertTrue(dispatch(self.db, self.msg, self.now + 2_000))
        self.assertEqual(self.msg.send.call_args.args[1], "call")


class TransportTests(unittest.TestCase):
    def test_put_null_deletes_firebase_field(self):
        config = SimpleNamespace(database_url="https://test.firebaseio.com", relay_id="a" * 32)
        db = Database(config, Mock())
        response = Mock(status_code=200)
        response.__enter__ = Mock(return_value=response)
        response.__exit__ = Mock(return_value=False)
        with closing(db.client), patch.object(db, "request", return_value=(response, None, 0)) as request:
            db.change("PUT", "access/test", None)
            request.assert_called_once_with("DELETE", "access/test")

    def test_fragmented_sse_and_projection_patch(self):
        uid = "a" * 64
        data = (b"event: keep-alive\r\ndata: null\r\n\r\n"
                b"event: put\ndata: {\"path\":\"/\",\ndata: \"data\":null}\n\n")
        events = list(parse_sse((data[i:i+7] for i in range(0, len(data), 7)),
                                threading.Event(), time.monotonic() + 10))
        self.assertEqual([event for event, _ in events], ["keep-alive", "put"])
        projection = Projection()
        self.assertEqual(list(projection.apply("put", json.loads(events[1][1]))), [])
        slots = list(projection.apply("patch", {"path": "/", "data": {
            f"{uid}/call/request": {"id": 1}, f"{uid}/wake": {"readyAt": 99},
        }}))
        self.assertEqual(slots, [(uid, "call", {"request": {"id": 1}}), (uid, "wake", {"readyAt": 99})])
        list(projection.apply("put", {"path": f"/{uid}/call", "data": None}))
        self.assertNotIn("call", projection.tree[uid])

    def test_sse_control_events(self):
        config = SimpleNamespace(database_url="https://test.firebaseio.com", relay_id="a" * 32)
        oauth = Mock()
        db = Database(config, oauth)
        with closing(db.client):
            for event, error in (("cancel", RemoteError), ("auth_revoked", AuthRevoked)):
                response = Mock(status_code=200, headers={"Content-Type": "text/event-stream"})
                response.__enter__ = Mock(return_value=response)
                response.__exit__ = Mock(return_value=False)
                response.raw.read1.side_effect = [f"event: {event}\ndata: null\n\n".encode(), b""]
                with patch.object(db, "request", return_value=(response, "dummy", time.monotonic() + 5)):
                    with self.assertRaises(error):
                        list(db.events(threading.Event()))
        oauth.invalidate.assert_called_once_with("dummy")

    def test_cleanup_etag_and_stale_request(self):
        config = SimpleNamespace(database_url="https://test.firebaseio.com", relay_id="a" * 32)
        db = Database(config, Mock())
        slot = {"request": {"id": "test"}}
        response = Mock(status_code=200, headers={"ETag": '"etag"'})
        response.json.return_value = slot
        response.__enter__ = Mock(return_value=response)
        response.__exit__ = Mock()
        conflict = Mock(status_code=412)
        conflict.__enter__ = Mock(return_value=conflict)
        conflict.__exit__ = Mock()
        with closing(db.client), patch.object(db, "request", side_effect=[(response, None, 0), (conflict, None, 0),
                                                                         (response, None, 0)]) as request:
            self.assertFalse(db.clear("queue/test", slot_hash(slot)))
            self.assertEqual(request.call_args.kwargs["headers"], {"If-Match": '"etag"'})
            self.assertTrue(db.clear("queue/test", "old"))
            self.assertEqual(request.call_count, 3)

    def test_oauth_refresh_and_custom_claims(self):
        account = Account.__new__(Account)
        account.key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        account.email = "test@example.invalid"
        token = account.custom_token("uid", "relay", "epoch")
        claims = json.loads(unb64(token.split(".")[1]))
        self.assertEqual(claims["claims"], {"spr_relay": "relay", "spr_epoch": "epoch"})
        self.assertEqual(claims["exp"] - claims["iat"], 300)
        oauth = OAuth(account, ("scope",))
        response = Mock(status_code=200)
        response.json.return_value = {"access_token": "fixture", "expires_in": 3600}
        with patch("relay_transport.session") as factory:
            post = factory.return_value.__enter__.return_value.post
            post.return_value.__enter__.return_value = response
            oauth.get()
            oauth.get()
            oauth.invalidate("old")
            oauth.get()
            oauth.invalidate("fixture")
            oauth.get()
            self.assertEqual(post.call_count, 2)

    def test_fcm_errors_and_body(self):
        oauth = Mock()
        oauth.get.return_value = ("credential", 0)
        config = SimpleNamespace(fcm_project_id="target-project", android_package="app.submarine")
        messaging = Messaging(config, oauth)
        with closing(messaging.client), patch.object(messaging.client, "post") as post:
            response = post.return_value.__enter__.return_value
            response.status_code, response.headers = 429, {"Retry-After": "75"}
            self.assertEqual(messaging.send("token", "call", "id", 5), ("quota", 75))
            body = post.call_args.kwargs["json"]["message"]
            self.assertEqual(body["android"]["priority"], "HIGH")
            self.assertEqual(body["android"]["restricted_package_name"], "app.submarine")
            self.assertEqual(body["data"], {"spr_v": "1", "kind": "call", "event_id": "id"})
            response.status_code, response.headers = 503, {"Retry-After": "22"}
            self.assertEqual(messaging.send("token", "wake", "id", 5), ("retry", 22))
            response.status_code, response.headers = 404, {}
            response.json.return_value = {"error": {"details": [{
                "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError", "errorCode": "UNREGISTERED",
            }]}}
            self.assertEqual(messaging.send("token", "wake", "id", 5), ("unregistered", 0))


if __name__ == "__main__":
    unittest.main()

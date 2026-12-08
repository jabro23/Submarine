"""Exercise deployable rules against a local Realtime Database Emulator."""

import json
import os
import threading
from contextlib import closing
from pathlib import Path
import time
from types import SimpleNamespace
import unittest
from unittest.mock import Mock

from relay_transport import Database, b64, json_bytes, session, slot_hash


@unittest.skipUnless(os.environ.get("SPR_RULES_EMULATOR") == "1", "requires local RTDB emulator on port 9000")
class RulesTests(unittest.TestCase):
    def setUp(self):
        self.client = session()
        self.addCleanup(self.client.close)
        self.relay = "a" * 32
        self.other_relay = "b" * 32
        self.sender, self.target, self.epoch = "1" * 64, "2" * 64, "e" * 32
        self.namespace = "demo-submarine"
        self.root = f"spr_v1/{self.relay}"
        self.path = f"{self.root}/queue/{self.sender}/wake"
        rules = json.loads((Path(__file__).resolve().parents[1] / "database.rules.json").read_text())
        self.assertEqual(self.request("PUT", ".settings/rules", rules, "owner").status_code, 200)
        response = self.request("PUT", "", {"spr_v1": {self.relay: {
            "members": {self.sender: self.epoch, self.target: self.epoch},
            "grants": {self.sender: {self.target: {"wake": True, "call": True}}},
        }}}, "owner")
        self.assertEqual(response.status_code, 200)

    def request(self, method, path, body=None, token=None):
        headers = {"Authorization": "Bearer owner"} if token == "owner" else {}
        params = {"ns": self.namespace}
        if token and token != "owner":
            params["auth"] = token
        return self.client.request(method, f"http://127.0.0.1:9000/{path}.json",
                                   params=params, json=body, headers=headers,
                                   timeout=5, allow_redirects=False)

    def credential(self, uid=None, relay=None, epoch=None, provider="custom"):
        uid = uid or self.sender
        now = int(time.time())
        claims = {
            "iss": f"https://securetoken.google.com/{self.namespace}", "aud": self.namespace,
            "iat": now, "exp": now + 3600, "sub": uid, "user_id": uid,
            "firebase": {"identities": {}, "sign_in_provider": provider},
            "spr_relay": relay or self.relay, "spr_epoch": epoch or self.epoch,
        }
        return f"{b64(json_bytes({'alg': 'none', 'typ': 'JWT'}))}.{b64(json_bytes(claims))}."

    def payload(self, **overrides):
        now = time.time_ns() // 1_000_000
        return {"request": {
            "id": "1" * 32, "epoch": self.epoch, "op": "wake", "target": self.target,
            "iat": now, "exp": now + 20_000, "box": "", "sig": "A" * 16, **overrides,
        }}

    def denied(self, method, path, body=None, token=None):
        self.assertIn(self.request(method, path, body, token).status_code, (401, 403))

    def test_isolation_and_binding(self):
        self.denied("PUT", self.path, self.payload())
        self.denied("PUT", self.path, self.payload(), self.credential(provider="anonymous"))
        self.denied("PUT", self.path, self.payload(), self.credential(uid=self.target))
        self.denied("PUT", self.path, self.payload(), self.credential(relay=self.other_relay))
        self.denied("PUT", self.path, self.payload(), self.credential(epoch="f" * 32))
        for path in ("", f"{self.root}/members", f"{self.root}/queue", self.path):
            self.denied("GET", path, token=self.credential())
        self.denied("PUT", f"{self.root}/grants", {}, self.credential())
        self.assertEqual(self.request("PUT", self.path, self.payload(), self.credential()).status_code, 200)

    def test_schema_overwrite_delete_and_cooldown(self):
        token = self.credential()
        variants = [
            {"message": "forbidden"}, {"sig": "A" * 2201}, {"box": "plaintext"},
            {"iat": 1.5}, {"exp": 1}, {"target": "invalid"}, {"id": "z" * 32},
        ]
        for overrides in variants:
            with self.subTest(overrides=list(overrides)):
                self.denied("PUT", self.path, self.payload(**overrides), token)
        for operation, box in (("register", "A" * 100), ("revoke", "")):
            path = f"{self.root}/queue/{self.sender}/register"
            body = self.payload(op=operation, target=self.sender, box=box)
            self.assertEqual(self.request("PUT", path, body, token).status_code, 200)
            self.assertEqual(self.request("DELETE", path, token="owner").status_code, 200)
        self.assertEqual(self.request("PUT", self.path, self.payload(), token).status_code, 200)
        self.denied("PUT", self.path, self.payload(), token)
        self.denied("DELETE", self.path, token=token)
        self.denied("PATCH", self.path, {"request": {"sig": "A" * 16}}, token)
        now = time.time_ns() // 1_000_000
        self.assertEqual(self.request("PUT", self.path, {"handledAt": now}, "owner").status_code, 200)
        self.denied("PUT", self.path, self.payload(), token)
        self.assertEqual(self.request("PUT", self.path, {"handledAt": now - 4_000}, "owner").status_code, 200)
        self.assertEqual(self.request("PUT", self.path, self.payload(), token).status_code, 200)

    def test_recipient_permissions_and_revocation(self):
        token = self.credential()
        call = self.path.removesuffix("wake") + "call"
        self.assertEqual(self.request("PUT", call, self.payload(op="call"), token).status_code, 200)
        self.assertEqual(self.request("DELETE", f"{self.root}/grants", token="owner").status_code, 200)
        self.denied("PUT", self.path, self.payload(), token)
        self.assertEqual(self.request("DELETE", f"{self.root}/members/{self.sender}", token="owner").status_code, 200)
        register = self.path.removesuffix("wake") + "register"
        self.denied("PUT", register, self.payload(op="revoke", target=self.sender), token)

    def test_sse_and_conditional_cleanup(self):
        oauth = Mock()
        oauth.get.return_value = ("owner", time.monotonic() + 30)
        database = Database(SimpleNamespace(database_url="http://127.0.0.1:9000", relay_id=self.relay), oauth)
        database.client.params["ns"] = self.namespace
        slot = self.payload()
        relative = f"queue/{self.sender}/wake"
        with closing(database.client), closing(database.events(threading.Event())) as events:
            self.assertEqual(next(events), ("put", {"path": "/", "data": None}))
            self.assertEqual(self.request("PUT", self.path, slot, self.credential()).status_code, 200)
            self.assertEqual(next(events), ("put", {"path": f"/{self.sender}/wake", "data": slot}))
            self.assertTrue(database.clear(relative, slot_hash(slot)))
            marker = self.request("GET", self.path, token="owner").json()
            self.assertEqual(set(marker), {"handledAt"})
            self.assertIsInstance(marker["handledAt"], int)
            self.denied("PUT", self.path, slot, self.credential())


if __name__ == "__main__":
    unittest.main()

import base64
import hashlib
import json
import tempfile
import unittest
import uuid
from pathlib import Path

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa

from push_relay import FCM_SCOPE, OAUTH_TOKEN_URL, Relay, hint, service_assertion


class PushRelayTest(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.sent = []
        self.relay = Relay(Path(root.name) / "routes.sqlite", self.send)
        self.now = 1_000_000
        self.owner = ec.generate_private_key(ec.SECP256R1())
        self.friend = ec.generate_private_key(ec.SECP256R1())
        self.other = ec.generate_private_key(ec.SECP256R1())

    @staticmethod
    def public_key(key):
        return key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)

    def identity(self, key):
        return hashlib.sha256(self.public_key(key)).hexdigest()

    def request(self, key, op, **fields):
        raw = json.dumps(dict(operation=op, issued=self.now, nonce=str(uuid.uuid4()), **fields)).encode()
        proof = key.sign(raw, ec.ECDSA(hashes.SHA256()))
        return {k: base64.b64encode(v).decode() for k,v in dict(key=self.public_key(key), proof=proof, data=raw).items()}

    def send(self, token, data, ttl):
        self.sent.append((token, data, ttl))
        return True

    def test_only_allowed_sender_and_kind_can_trigger_a_wake(self):
        target = self.identity(self.owner)
        friend_hint = hint(target,self.identity(self.friend))
        self.relay.handle(self.request(self.owner,"register",token="device-token",calls=[friend_hint],messages=[]), self.now)
        self.relay.handle(self.request(self.other,"wake",recipient=target,kind="call"), self.now)
        self.relay.handle(self.request(self.friend,"wake",recipient=target,kind="message"), self.now)
        self.assertEqual(self.sent, [])
        valid = self.request(self.friend,"wake",recipient=target,kind="call")
        for _ in range(2):
            self.relay.handle(valid, self.now)
        self.assertEqual(self.sent, [("device-token", {
            "submarine":"1","kind":"call","hint":friend_hint,"expires":str(self.now+40_000)},40)])
        self.relay.handle(self.request(self.owner,"revoke"), self.now)
        self.relay.handle(self.request(self.friend,"wake",recipient=target,kind="call"), self.now)
        self.assertEqual(len(self.sent),1)

    def test_tampering_and_expiration_are_rejected(self):
        target = self.identity(self.owner)
        payload = self.request(self.friend,"wake",recipient=target,kind="call")
        with self.assertRaises(ValueError):
            self.relay.handle(payload,self.now+60_001)
        payload["data"] = self.request(self.friend,"wake",recipient=target,kind="message")["data"]
        with self.assertRaises(InvalidSignature):
            self.relay.handle(payload,self.now)
        self.assertEqual(self.sent,[])

    def test_users_share_relay_without_overwriting_other_routes(self):
        first, second = self.identity(self.owner), self.identity(self.friend)
        first_hint, second_hint = hint(first, second), hint(second, first)
        self.relay.handle(self.request(self.owner,"register",token="first-token",calls=[first_hint],messages=[]), self.now)
        self.relay.handle(self.request(self.friend,"register",token="second-token",calls=[],messages=[second_hint]), self.now)
        self.relay.handle(self.request(self.friend,"wake",recipient=first,kind="call"), self.now)
        self.relay.handle(self.request(self.owner,"wake",recipient=second,kind="message"), self.now)
        self.relay.handle(self.request(self.owner,"revoke"), self.now)
        self.relay.handle(self.request(self.friend,"wake",recipient=first,kind="call"), self.now)
        self.relay.handle(self.request(self.owner,"wake",recipient=second,kind="message"), self.now)
        self.assertEqual([(token, data["kind"]) for token, data, _ in self.sent],
                         [("first-token", "call"), ("second-token", "message"), ("second-token", "message")])

    def test_router_oauth_assertion_has_a_valid_signature_and_bounded_lifetime(self):
        private_key=rsa.generate_private_key(public_exponent=65537,key_size=2048)
        account={"private_key_id":"test","client_email":"service@example.test"}
        header,body,signature=service_assertion(account,private_key,1000).split(".")
        def decode(value):
            return base64.urlsafe_b64decode(value+"="*((-len(value))%4))
        private_key.public_key().verify(decode(signature),f"{header}.{body}".encode(),padding.PKCS1v15(),hashes.SHA256())
        self.assertEqual(json.loads(decode(body)),{"iss":"service@example.test","scope":FCM_SCOPE,
            "aud":OAUTH_TOKEN_URL,"iat":1000,"exp":1300})


if __name__=="__main__":
    unittest.main()

import json
import unittest
from unittest.mock import MagicMock

from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

import web_push
from relay_transport import b64, unb64


class WebPushTests(unittest.TestCase):
    def setUp(self):
        self.user = ec.generate_private_key(ec.SECP256R1())
        self.auth = bytes(range(16))
        self.registration = {
            "endpoint": "https://web.push.apple.com/example",
            "p256dh": b64(web_push.public_bytes(self.user.public_key())),
            "auth": b64(self.auth),
            "vapid": b64((1).to_bytes(32, "big")),
            "subject": "https://example.org",
        }

    def token(self):
        return web_push.normalize_token(b64(json.dumps(self.registration).encode()))

    def test_endpoint_validation(self):
        self.assertTrue(self.token().startswith(web_push.PREFIX))
        for endpoint in ("https://push.apple.com.example.org/x", "http://web.push.apple.com/x",
                         "https://web.push.apple.com:443/x", "https://localhost/x"):
            self.registration["endpoint"] = endpoint
            with self.assertRaises(ValueError):
                self.token()

    def test_payload_decrypts_with_subscriber_key(self):
        payload = b'{"kind":"wake"}'
        public = unb64(self.registration["p256dh"])
        frame = web_push.encrypt_payload(payload, public, self.auth, salt=bytes(16))
        server = frame[21:86]
        shared = self.user.exchange(ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), server))
        ikm = web_push.hkdf(shared, self.auth, b"WebPush: info\x00" + public + server, 32)
        key = web_push.hkdf(ikm, frame[:16], b"Content-Encoding: aes128gcm\x00", 16)
        nonce = web_push.hkdf(ikm, frame[:16], b"Content-Encoding: nonce\x00", 12)
        self.assertEqual(payload+b"\x02", AESGCM(key).decrypt(nonce, frame[86:], None))

    def test_sender_does_not_follow_redirects(self):
        client = MagicMock()
        response = client.post.return_value.__enter__.return_value
        response.status_code = 410
        response.headers = {}
        self.assertEqual(("unregistered", 0), web_push.send_signal(client, self.token(),
                         {"kind": "wake", "event_id": "id", "expires": "1234"}, 60))
        self.assertFalse(client.post.call_args.kwargs["allow_redirects"])

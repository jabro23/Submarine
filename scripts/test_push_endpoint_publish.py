import base64
import json
from pathlib import Path
import tempfile
import unittest
import urllib.error

from cryptography.exceptions import InvalidSignature
from push_endpoint_publish import PUBLIC_FILE, PUBLIC_FOLDER, manifest, publish, signing_key


class EndpointPublisherTest(unittest.TestCase):
    def test_signed_address_and_stable_signing_key(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "signing.pem"
            written = signing_key(path)
            address = "https://submarine-test.trycloudflare.com"
            result = json.loads(manifest(address, written, now=10))
            payload = self.decode(result["signed"])
            signature = self.decode(result["signature"])
            signer = signing_key(path).public_key()
            signer.verify(signature, payload)
            with self.assertRaises(InvalidSignature):
                signer.verify(signature, payload.replace(b"submarine-test", b"submarine-fake"))
            self.assertEqual(json.loads(payload), {"version": 1, "url": address, "issuedAt": 10, "expiresAt": 86410})

    def test_validates_quick_tunnel_origin(self):
        with tempfile.TemporaryDirectory() as work:
            key = signing_key(Path(work) / "signing.pem")
        for address in ("http://test.trycloudflare.com", "https://test.trycloudflare.com.example.org",
                        "https://test.trycloudflare.com:443", "https://test.trycloudflare.com/path"):
            with self.subTest(address=address), self.assertRaises(ValueError):
                manifest(address, key)

    def test_updates_a_public_folder_without_touching_bot_mailboxes(self):
        class FakeDisk:
            public = None
            exists = False

            def __init__(self):
                self.uploads = []
                self.published = 0

            def api(self, endpoint, params, method="GET", private=False):
                assert private
                if endpoint == "/resources/upload":
                    assert params == {"path": PUBLIC_FOLDER + "/" + PUBLIC_FILE, "overwrite": "true"}
                    return {"href": "test"}
                assert params["path"] == PUBLIC_FOLDER
                if endpoint == "/resources/publish":
                    assert method == "PUT"
                    self.published += 1
                    self.public = "https://disk.yandex.ru/d/push-discovery"
                    return {}
                assert endpoint == "/resources"
                if method == "PUT":
                    if self.exists:
                        raise urllib.error.HTTPError("", 409, "Exists", {}, None)
                    self.exists = True
                    return {}
                return {"public_url": self.public}

            def transfer(self, href, body, limit):
                assert href == "test" and limit == 4096
                self.uploads.append(body)

        disk = FakeDisk()
        self.assertEqual(publish(disk, b"first"), publish(disk, b"second"))
        self.assertEqual(disk.published, 1)
        self.assertEqual(disk.uploads, [b"first", b"second"])

    @staticmethod
    def decode(value):
        return base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))


if __name__ == "__main__":
    unittest.main()

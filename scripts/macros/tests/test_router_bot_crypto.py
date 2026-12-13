"""Use the Android Tink JAR as an independent interoperability reference."""
import base64
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import uuid
import zlib
from datetime import datetime, timedelta, timezone

from cryptography import x509
from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "group_bot"))
from router_bot import MAGIC, Envelope, GroupMesh, cloud_decrypt, cloud_encrypt, fingerprint, load_profile, millis, peer_from_invitation, process, read_cloud_keyset


class CloudCompatibility(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temp.cleanup)
        cls.build = Path(cls.temp.name)
        cls.tink = Path(os.environ["TINK_ANDROID_JAR"]).resolve()
        java_home = Path(os.environ["JAVA_HOME"]) / "bin"
        cls.java = java_home / "java"
        subprocess.run(
            [java_home / "javac", "-cp", cls.tink, "-d", cls.build, HERE / "RouterBotTinkReference.java"],
            check=True,
        )

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp(dir=self.build))
        self.info = Envelope.binding("sender", "recipient")
        self.plain = b"\x00Submarine\xff\n"
        (self.dir / "info.bin").write_bytes(self.info)
        (self.dir / "plain.bin").write_bytes(self.plain)

    def java_op(self, op, *args, folder=None):
        subprocess.run(
            [self.java, "-cp", os.pathsep.join(map(str, (self.build, self.tink))),
             "RouterBotTinkReference", op, folder or self.dir, *args],
            check=True,
        )

    def keys(self):
        public, _ = read_cloud_keyset((self.dir / "public.bin").read_bytes(), private=False)
        _, private = read_cloud_keyset((self.dir / "private.bin").read_bytes(), private=True)
        return public, private

    def test_direct_group_invitation_authenticates_the_members_mailbox(self):
        self.java_op("generate")
        key = ec.generate_private_key(ec.SECP256R1())
        author = fingerprint(key.public_key())
        invitation = {"version": 2, "fingerprint": author, "name": 'Участник "S22"', "hosts": [],
                      "port": 47473, "diskUrl": "https://disk.yandex.ru/d/test",
                      "signingKey": base64.b64encode(key.public_key().public_bytes(
                          serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)).decode(),
                      "encryptionKey": base64.b64encode((self.dir / "public.bin").read_bytes()).decode(),
                      "signature": ""}

        def encoded():
            return json.dumps(invitation, ensure_ascii=False, separators=(",", ":")).encode()

        def link():
            return "submarine://invite/" + base64.urlsafe_b64encode(encoded()).decode().rstrip("=")

        invitation["signature"] = base64.b64encode(key.sign(encoded(), ec.ECDSA(hashes.SHA256()))).decode()
        self.assertEqual(peer_from_invitation(link(), author)["diskUrl"], invitation["diskUrl"])
        with self.assertRaises(ValueError):
            peer_from_invitation(link(), "0"*64)
        invitation["diskUrl"] = "https://disk.yandex.ru/d/replaced"
        from cryptography.exceptions import InvalidSignature
        with self.assertRaises(InvalidSignature):
            peer_from_invitation(link(), author)

    def test_round_trip_in_both_directions(self):
        for variant in (None, "RAW", "CRUNCHY", "LEGACY"):
            with self.subTest(variant=variant):
                self.java_op("generate", *([variant] if variant else []))
                public, private = self.keys()
                self.java_op("encrypt")
                ciphertext = (self.dir / "ciphertext.bin").read_bytes()
                self.assertEqual(len(ciphertext), len(public[0]) + 32 + len(self.plain) + 16)
                self.assertEqual(cloud_decrypt(private, ciphertext, self.info), self.plain)
                (self.dir / "ciphertext.bin").write_bytes(cloud_encrypt(public, self.plain, self.info))
                (self.dir / "plain.bin").unlink()
                self.java_op("decrypt")
                self.assertEqual((self.dir / "plain.bin").read_bytes(), self.plain)

    def test_group_membership_forwarded_by_an_existing_peer_requires_admin_signature(self):
        key = ec.generate_private_key(ec.SECP256R1())
        admin = fingerprint(key.public_key())
        bot, sender, newcomer = "1"*64, "2"*64, "3"*64
        group = {"id": str(uuid.uuid4()), "version": 1, "members": [bot, admin, sender]}
        profile = {"identity": bot, "admin": {"id": admin, "signingKey": base64.b64encode(
            key.public_key().public_bytes(serialization.Encoding.DER,
                                          serialization.PublicFormat.SubjectPublicKeyInfo)).decode()},
                   "group": group, "directInvitation": "test-invitation"}
        names = json.dumps({newcomer: "Новый участник"}, ensure_ascii=False, separators=(",", ":"))
        roster = {"op": "roster", "group": group["id"], "value": "", "line": None,
                  "members": sorted(group["members"]+[newcomer]), "version": 2, "author": names}
        payload = b"submarine/group-membership/v1\n" + json.dumps(
            roster, ensure_ascii=False, separators=(",", ":")).encode()
        signature = base64.b64encode(key.sign(payload, ec.ECDSA(hashes.SHA256()))).decode()
        proof = dict(roster, op="meshMembership", author=signature+"\n"+names)
        with sqlite3.connect(":memory:") as db:
            db.execute("CREATE TABLE setting(key TEXT PRIMARY KEY, value TEXT)")
            mesh = GroupMesh(profile, None, None, db)
            mesh.state.update(epoch=1, ready=1, advertised=millis(), members=group["members"])
            mesh.receive_membership(dict(proof, version=3), sender)
            mesh.receive_membership(proof, newcomer)
            self.assertEqual(group["version"], 1)
            with patch.object(mesh, "control"):
                mesh.receive_membership(proof, sender)
            self.assertEqual(group["version"], 2)
            self.assertIn(newcomer, group["members"])
            self.assertEqual(mesh.state["membership_proof"], 2)

    def test_context_corruption_and_wrong_key(self):
        self.java_op("generate")
        public, private = self.keys()
        self.java_op("encrypt")
        ciphertext = (self.dir / "ciphertext.bin").read_bytes()
        self.assertEqual(public[0][0], 1)
        with self.assertRaises(InvalidTag):
            cloud_decrypt(private, ciphertext, self.info + b"\x00")
        with self.assertRaises(InvalidTag):
            cloud_decrypt(private, ciphertext[:-1] + bytes([ciphertext[-1] ^ 1]), self.info)
        with self.assertRaises(InvalidTag):
            cloud_decrypt(private, ciphertext[:5] + bytes(32) + ciphertext[37:], self.info)
        with self.assertRaises(InvalidTag):
            cloud_decrypt(private, ciphertext[1:], self.info)
        self.java_op("generate")
        _, other = self.keys()
        # Preserve the expected prefix so the wrong key reaches authentication.
        with self.assertRaises(InvalidTag):
            cloud_decrypt(((public[0], other[0][1]),), ciphertext, self.info)

    def test_reject_unsupported_and_malformed_keysets(self):
        self.java_op("generate")
        public = (self.dir / "public.bin").read_bytes()
        private = (self.dir / "private.bin").read_bytes()
        params = bytes.fromhex("080110011802")
        self.assertIn(params, public)
        for wrong_params in ("080210011802", "080110021802", "080110011801"):
            with self.subTest(params=wrong_params), self.assertRaises(ValueError):
                read_cloud_keyset(public.replace(params, bytes.fromhex(wrong_params)), private=False)
        for bad in (b"", b"\xff" * 10, public[:-1], public+b"\x18\x01",
                    public.replace(b"HpkePublicKey", b"FakePublicKey"), private):
            with self.subTest(length=len(bad)), self.assertRaises(ValueError):
                read_cloud_keyset(bad, private=False)
        with self.assertRaises(ValueError):
            read_cloud_keyset(public, private=True)
        secret = self.keys()[1][0][1].private_bytes_raw()
        mismatched = private.replace(secret, secret[:1] + bytes([secret[1] ^ 1]) + secret[2:])
        with self.assertRaises(ValueError):
            read_cloud_keyset(mismatched, private=True)

    def test_bad_packet_does_not_stop_mailbox_processing(self):
        broken, good = sorted((str(uuid.uuid4()), str(uuid.uuid4())))
        modified = datetime.now(timezone.utc).isoformat()

        class FakeDisk:
            incoming = "test"
            sent = {}

            def listing(self, mailbox):
                return [{"name": event_id + ".bin", "modified": modified} for event_id in (broken, good)]

            def read_packet(self, name):
                return name.encode()

            def send(self, name, packet):
                self.sent[name] = packet

        class FakeEnvelope:
            def decode(self, raw):
                event_id = raw.decode().removesuffix(".bin")
                if event_id == broken:
                    raise InvalidTag
                return {"packet": {"event": {"id": event_id, "kind": "MESSAGE"}}}

            def encode(self, payload):
                return json.dumps(payload).encode()

        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE received(name TEXT PRIMARY KEY, at INTEGER);"
                             "CREATE TABLE outbox(name TEXT PRIMARY KEY, packet BLOB);")
            disk = FakeDisk()
            process({"group": {}, "exportedAt": millis() - 1000}, disk, FakeEnvelope(), db, {}, {})
            self.assertEqual(list(disk.sent), ["ack-" + good + ".bin"])
            self.assertEqual(db.execute("SELECT name FROM received").fetchall(), [(good,)])

    def test_existing_sbot_format_loads_with_tink_keysets(self):
        self.java_op("generate")
        root, delegate, admin = [ec.generate_private_key(ec.SECP256R1()) for _ in range(3)]
        now = datetime.now(timezone.utc)
        root_name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "Test account")])
        leaf_name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "Submarine Profile Transfer v1")])

        def certificate(subject, pubkey):
            return (x509.CertificateBuilder().subject_name(subject).issuer_name(root_name)
                    .public_key(pubkey).serial_number(x509.random_serial_number())
                    .not_valid_before(now-timedelta(days=1)).not_valid_after(now+timedelta(days=1))
                    .sign(root, hashes.SHA256()).public_bytes(serialization.Encoding.DER))

        def kotlin(data):
            return [byte if byte < 128 else byte - 256 for byte in data]

        admin_public = admin.public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        profile = {
            "identity": fingerprint(root.public_key()),
            "cloud": kotlin((self.dir / "private.bin").read_bytes()),
            "admin": {
                "id": fingerprint(admin.public_key()),
                "signingKey": base64.b64encode(admin_public).decode(),
                "encryptionKey": base64.b64encode((self.dir / "public.bin").read_bytes()).decode(),
            },
            "signer": {
                "root": kotlin(certificate(root_name, root.public_key())),
                "leaf": kotlin(certificate(leaf_name, delegate.public_key())),
                "secret": kotlin(delegate.private_bytes(serialization.Encoding.DER,
                    serialization.PrivateFormat.PKCS8, serialization.NoEncryption())),
            },
        }
        salt, nonce = os.urandom(16), os.urandom(12)
        key = hashlib.pbkdf2_hmac("sha256", b"test-password", salt, 600_000, 32)
        file = self.dir / "fixture.sbot"
        file.write_bytes(MAGIC + salt + nonce + AESGCM(key).encrypt(nonce, json.dumps(profile).encode(), MAGIC))
        envelope = Envelope(load_profile(file, "test-password"))
        signed = envelope.encode({"ack": "test-profile"})
        size = int.from_bytes(signed[:4], "big")
        (self.dir / "ciphertext.bin").write_bytes(signed[4+size:])
        (self.dir / "info.bin").write_bytes(envelope.binding(profile["identity"], profile["admin"]["id"]))
        self.java_op("decrypt")
        self.assertEqual(json.loads(zlib.decompress((self.dir / "plain.bin").read_bytes())), {"ack": "test-profile"})


if __name__ == "__main__":
    unittest.main()

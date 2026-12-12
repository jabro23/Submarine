import io
import json
import tempfile
import threading
import unittest
from pathlib import Path
from secrets import token_hex
from urllib.request import urlopen
from wsgiref.simple_server import make_server

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from group_join import GroupJoinBroker, LocalHandler, invitation_broker, signed_bytes
from group_join_wsgi import create_application
from relay_transport import b64, unb64


class GroupJoinTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.database = Path(self.tmp.name) / "applications.sqlite"
        self.key = token_hex(32)
        self.now = 1_800_000_000
        self.broker = GroupJoinBroker(self.database, self.key, lambda: self.now)
        self.admin = ec.generate_private_key(ec.SECP256R1())
        self.guest = ec.generate_private_key(ec.SECP256R1())
        self.stranger = ec.generate_private_key(ec.SECP256R1())
        self.link = token_hex(16)
        self.group = token_hex(16)
        self.request = token_hex(16)
        self.descriptor = b64(b"signed public group descriptor")
        self.envelope_key = AESGCM.generate_key(128)
        self.envelope_nonce = bytes(12)
        self.envelope = b64(AESGCM(self.envelope_key).encrypt(
            self.envelope_nonce, b"private application", self.link.encode()
        ))

    def http(self, method, path, body=b"", key=None):
        code = []
        env = {
            "REQUEST_METHOD": method, "PATH_INFO": path, "CONTENT_LENGTH": str(len(body)),
            "wsgi.input": io.BytesIO(body), "HTTP_AUTHORIZATION": "Bearer " + key if key else "",
        }
        data = b"".join(self.broker(env, lambda status, _headers: code.append(int(status.split()[0]))))
        return code[0], json.loads(data)

    def command(self, actor, action, payload=None, *, link=None, token=None, tamper=None, contact=False, wrong_namespace=False):
        link = link or self.link
        payload = {} if payload is None else payload
        spki = actor.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        domain = not contact if wrong_namespace else contact
        proof = actor.sign(signed_bytes(action, link, self.now, payload, domain), ec.ECDSA(hashes.SHA256()))
        command = {"action": action, "time": self.now, "key": b64(spki), "sig": b64(proof),
                   "data": payload if tamper is None else tamper}
        endpoint = "/v1/contact-joins/" if contact else "/v1/group-joins/"
        return self.http("POST", endpoint + link, json.dumps(command).encode(), token)

    def test_one_host_isolates_contact_and_group_requests(self):
        self.assertEqual(self.create()[0], 200)
        self.assertEqual(self.apply()[0], 200)
        self.broker = invitation_broker(self.database, self.key, "https://example.com", lambda: self.now)
        self.assertEqual(self.http("GET", "/contact-health")[0], 200)
        self.assertEqual(self.http("GET", "/c/" + self.link)[0], 404)
        body = {"group": self.group, "duration": "week", "descriptor": self.descriptor}
        self.assertEqual(self.command(self.admin, "create", body, token=self.key, contact=True)[0], 200)
        self.assertEqual(self.command(self.guest, "status", contact=True, wrong_namespace=True)[0], 403)
        self.assertEqual(self.command(self.guest, "status", contact=True)[0], 404)
        other_request = token_hex(16)
        self.assertEqual(self.command(self.guest, "apply", {"request": other_request, "envelope": self.envelope}, contact=True)[0], 200)
        self.assertEqual(self.command(self.stranger, "list", contact=True)[0], 403)
        proof = b64(b"signed contact receipt")
        self.assertEqual(self.command(self.admin, "decide",
                                      {"request": other_request, "decision": "approved", "receipt": proof}, contact=True)[0], 200)
        self.assertEqual(self.command(self.guest, "status", contact=True)[1],
                         {"request": other_request, "state": "approved", "receipt": proof})
        self.assertEqual(self.command(self.guest, "status")[1], {"request": self.request, "state": "pending"})

    def create(self, duration="week", *, link=None, group=None, token=True):
        return self.command(self.admin, "create", {
            "group": group or self.group, "duration": duration, "descriptor": self.descriptor,
        }, link=link, token=self.key if token else None)

    def apply(self, actor=None, request=None):
        return self.command(actor or self.guest, "apply", {"request": request or self.request, "envelope": self.envelope})

    def test_application_flow_across_restart(self):
        self.assertEqual(self.create()[0], 200)
        self.assertEqual(self.http("GET", "/j/" + self.link)[1]["descriptor"], self.descriptor)
        self.assertEqual(self.apply(), (200, {"request": self.request, "state": "pending"}))
        self.broker = GroupJoinBroker(self.database, self.key, lambda: self.now)
        item, = self.command(self.admin, "list")[1]["applications"]
        private = AESGCM(self.envelope_key).decrypt(self.envelope_nonce, unb64(item["envelope"]), self.link.encode())
        self.assertEqual(private, b"private application")
        self.assertEqual(self.command(self.admin, "decide", {"request": self.request, "decision": "approved"})[0], 200)
        self.assertEqual(self.command(self.guest, "status"), (200, {"request": self.request, "state": "approved"}))
        self.assertEqual(self.command(self.admin, "list"), (200, {"applications": []}))

    def test_entire_term_is_available_and_deadline_is_exclusive(self):
        for duration, seconds in (("day", 86400), ("week", 604800), ("month", 2592000)):
            with self.subTest(duration=duration):
                self.link, self.group = token_hex(16), token_hex(16)
                self.assertEqual(self.create(duration), (200, {"expires": self.now + seconds}))
                self.now += seconds - 1
                self.assertEqual(self.http("GET", "/j/" + self.link)[0], 200)
                self.now += 1
                self.assertEqual(self.http("GET", "/j/" + self.link)[0], 410)
                self.assertEqual(self.apply()[0], 410)

    def test_unlimited_link_works_until_revoke(self):
        self.assertEqual(self.create("unlimited"), (200, {"expires": None}))
        self.now += 10 * 365 * 86400
        self.assertEqual(self.apply()[0], 200)
        self.assertEqual(self.command(self.admin, "revoke")[0], 200)
        self.assertEqual(self.apply(self.stranger, token_hex(16))[0], 410)
        self.assertEqual(len(self.command(self.admin, "list")[1]["applications"]), 1)

    def test_expired_link_can_still_be_moderated_and_retry_is_idempotent(self):
        self.assertEqual(self.create("day")[0], 200)
        self.assertEqual(self.apply()[0], 200)
        self.now += 86400
        self.assertEqual(self.apply()[1]["state"], "pending")
        self.assertEqual(self.command(self.admin, "decide", {"request": self.request, "decision": "declined"})[0], 200)
        self.assertEqual(self.command(self.guest, "status")[1]["state"], "declined")

    def test_authorization_and_signed_payload(self):
        self.assertEqual(self.create(token=False)[0], 403)
        self.assertEqual(self.create()[0], 200)
        self.assertEqual(self.apply()[0], 200)
        self.assertEqual(self.command(self.stranger, "list")[0], 403)
        self.assertEqual(self.command(self.stranger, "status")[0], 404)
        self.assertEqual(self.command(self.admin, "decide", {"request": self.request, "decision": "declined"},
                                      tamper={"request": self.request, "decision": "approved"})[0], 403)
        self.assertEqual(self.command(self.guest, "status")[1]["state"], "pending")

    def test_replacing_link_does_not_drop_the_pending_application(self):
        self.assertEqual(self.create()[0], 200)
        self.assertEqual(self.apply()[0], 200)
        replacement = token_hex(16)
        self.assertEqual(self.create(link=replacement)[0], 200)
        self.assertEqual(self.http("GET", "/j/" + self.link)[0], 410)
        self.assertEqual(self.command(self.admin, "list")[1]["applications"][0]["request"], self.request)
        self.assertEqual(self.command(self.guest, "apply", {
            "request": token_hex(16), "envelope": self.envelope,
        }, link=replacement)[0], 409)

    def test_public_link_on_a_loopback_http_socket(self):
        self.assertEqual(self.create()[0], 200)
        with make_server("127.0.0.1", 0, self.broker, handler_class=LocalHandler) as server:
            worker = threading.Thread(target=server.handle_request, daemon=True)
            worker.start()
            try:
                url = f"http://127.0.0.1:{server.server_port}/j/{self.link}"
                with urlopen(url, timeout=3) as response:
                    self.assertEqual(response.headers["Cache-Control"], "no-store")
                    self.assertEqual(json.load(response)["descriptor"], self.descriptor)
            finally:
                worker.join(timeout=3)
            self.assertFalse(worker.is_alive())

    def test_browser_link_opens_the_same_invitation_in_android(self):
        self.broker = GroupJoinBroker(self.database, self.key, lambda: self.now, "https://join.example.org")
        self.assertEqual(self.create()[0], 200)
        code = []
        body = b"".join(self.broker({
            "REQUEST_METHOD": "GET", "PATH_INFO": "/j/" + self.link, "HTTP_ACCEPT": "text/html",
        }, lambda status, _headers: code.append(int(status.split()[0]))))
        target = b64(f"https://join.example.org/j/{self.link}".encode())
        self.assertEqual(code, [200])
        self.assertIn(f'href="submarine://group-join/{target}"'.encode(), body)

    def test_hosted_app_health_reports_protocol_without_credentials(self):
        self.broker = create_application({
            "SUBMARINE_GROUP_JOIN_DB": str(self.database),
            "SUBMARINE_GROUP_JOIN_PUBLIC_ORIGIN": "https://join.example.org",
            "SUBMARINE_GROUP_JOIN_PROVISION_KEY": self.key,
        })
        self.assertEqual(self.http("GET", "/health"), (200, {"service": "submarine-group-join", "version": 1}))
        self.assertNotIn(self.key, json.dumps(self.http("GET", "/health")))

    def test_duplicate_profile_and_request_ids_are_refused(self):
        self.assertEqual(self.create()[0], 200)
        self.assertEqual(self.apply()[0], 200)
        self.assertEqual(self.apply(request=token_hex(16))[0], 409)
        self.assertEqual(self.apply(actor=self.stranger)[0], 409)

    def test_application_queue_is_bounded(self):
        self.assertEqual(self.create()[0], 200)
        for _ in range(30):
            self.assertEqual(self.apply(ec.generate_private_key(ec.SECP256R1()), token_hex(16))[0], 200)
        self.assertEqual(self.apply()[0], 429)

    def test_invalid_requests_are_refused_without_writing(self):
        self.assertEqual(self.http("POST", "/v1/group-joins/" + self.link, b"x" * 25000)[0], 413)
        self.assertEqual(self.http("POST", "/v1/group-joins/" + self.link, b"not-json")[0], 400)
        self.assertEqual(self.create("unknown")[0], 400)
        self.assertEqual(self.http("GET", "/j/" + self.link)[0], 404)


if __name__ == "__main__":
    unittest.main()

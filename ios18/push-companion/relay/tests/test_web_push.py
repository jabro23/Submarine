import json
import unittest
from types import SimpleNamespace
from unittest.mock import MagicMock, Mock

from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

import web_push
from relay_transport import b64, unb64
from relay_v2 import Fcm, dispatch
import test_relay_v2


class WebPushTests(unittest.TestCase):
    def registration(self):
        browser = ec.generate_private_key(ec.SECP256R1())
        vapid = ec.generate_private_key(ec.SECP256R1())
        data = {"endpoint": "https://web.push.apple.com/synthetic-subscription", "p256dh": b64(web_push.public_bytes(browser.public_key())),
                "auth": b64(b"0123456789abcdef"), "vapid": b64(vapid.private_numbers().private_value.to_bytes(32, "big")),
                "subject": "https://submarine.example/push/"}
        return browser, vapid, data

    def test_rfc8291_encryption_example(self):
        plaintext = unb64("V2hlbiBJIGdyb3cgdXAsIEkgd2FudCB0byBiZSBhIHdhdGVybWVsb24")
        ephemeral = ec.derive_private_key(int.from_bytes(unb64("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"), "big"), ec.SECP256R1())
        result = web_push.encrypt_payload(plaintext, unb64("BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"),
                     unb64("BTBZMqHH6r4Tts7J_aSIgg"), ephemeral=ephemeral, salt=unb64("DGv6ra1nlYgDCS1FRnbzlw"))
        expected = "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"
        self.assertEqual(b64(result), expected)

    def test_signed_registration_routes_call_and_encrypts_notification(self):
        fixture = test_relay_v2.RelayV2Tests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        sender, recipient = fixture.profile(), fixture.profile()
        source, dest = fixture.ticket(sender), fixture.ticket(recipient)
        fixture.register(source)
        browser, vapid, data = self.registration()
        body = {"profile":recipient.uid,"spki":b64(recipient.spki),"token":b64(json.dumps(data).encode()),
                "platform":"web","allow":{"call":[sender.uid],"wake":[]}}
        fixture.ingest(dest, "register", fixture.slot(dest,"register","register",body))
        fixture.ingest(source, "wake", fixture.signal(source,"wake",[recipient.uid]))
        self.assertFalse(dispatch(fixture.db,fixture.config,fixture,fixture.now+1000))
        fixture.ingest(source, "call", fixture.signal(source,"call",[recipient.uid]))
        self.assertTrue(dispatch(fixture.db,fixture.config,fixture,fixture.now+1000))
        token, signal, ttl = fixture.sent[0]
        self.assertTrue(token.startswith(web_push.PREFIX))
        fcm = object.__new__(Fcm)
        fcm.client, fcm.oauth = MagicMock(), Mock()
        fcm.client.post.return_value.__enter__.return_value = SimpleNamespace(status_code=201,headers={})
        self.assertEqual(fcm.send_signal(token,signal,ttl),("accepted",0))
        fcm.oauth.get.assert_not_called()
        call = fcm.client.post.call_args
        self.assertEqual(call.args[0], data["endpoint"])
        headers = call.kwargs["headers"]
        self.assertEqual(headers["Urgency"], "high")
        self.assertFalse(call.kwargs["allow_redirects"])
        jwt, public = headers["Authorization"].removeprefix("vapid t=").split(", k=")
        h,p,sig = jwt.split(".")
        self.assertEqual(unb64(public),web_push.public_bytes(vapid.public_key()))
        raw = unb64(sig)
        vapid.public_key().verify(encode_dss_signature(int.from_bytes(raw[:32],"big"),int.from_bytes(raw[32:],"big")), (h+"."+p).encode(),ec.ECDSA(hashes.SHA256()))
        self.assertEqual(json.loads(unb64(p))["aud"],"https://web.push.apple.com")
        encrypted = call.kwargs["data"]
        salt, sender_pub = encrypted[:16],encrypted[21:86]
        shared = browser.exchange(ec.ECDH(),ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(),sender_pub))
        ikm = web_push.hkdf(shared,unb64(data["auth"]),b"WebPush: info\x00"+unb64(data["p256dh"])+sender_pub,32)
        key = web_push.hkdf(ikm,salt,b"Content-Encoding: aes128gcm\x00",16)
        nonce = web_push.hkdf(ikm,salt,b"Content-Encoding: nonce\x00",12)
        plaintext = AESGCM(key).decrypt(nonce,encrypted[86:],None)
        self.assertEqual(plaintext[-1],2)
        self.assertEqual(json.loads(plaintext[:-1]), {"kind":"call","event":signal["event_id"],"expires":int(signal["expires"])})

    def test_rejects_untrusted_endpoint_and_reuses_authentication(self):
        _, _, data = self.registration()
        for endpoint in ("https://web.push.apple.com.bad.example/x", "https://127.0.0.1/x", "https://web.push.apple.com:444/x", "https://user@web.push.apple.com/x"):
            self.assertRaises(ValueError,web_push.normalize_token,b64(json.dumps(dict(data,endpoint=endpoint)).encode()))
        one = web_push.vapid_authorization(data["vapid"],"https://web.push.apple.com",data["subject"],10000)
        two = web_push.vapid_authorization(data["vapid"],"https://web.push.apple.com",data["subject"],10001)
        self.assertEqual(one,two)

    def test_badge_snapshot_is_private_to_web_device_and_latest_wins(self):
        fixture = test_relay_v2.RelayV2Tests()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        owner = fixture.profile()
        web, android = fixture.ticket(owner), fixture.ticket(owner)
        fixture.register(android)
        _, _, data = self.registration()
        body = {"profile": owner.uid, "spki": b64(owner.spki), "token": b64(json.dumps(data).encode()),
                "platform": "web", "allow": {"call": [], "wake": []}}
        fixture.ingest(web, "register", fixture.slot(web, "register", "register", body))
        def badge(device, count, at):
            payload = {"profile": owner.uid, "targets": [], "badge": count}
            return fixture.slot(device, "wake", "wake", payload, now=at)
        fixture.ingest(android, "wake", badge(android, 99, fixture.now))
        fixture.ingest(web, "wake", badge(web, 4, fixture.now))
        fixture.ingest(web, "wake", badge(web, 2, fixture.now + 1), fixture.now + 1)
        fixture.ingest(web, "wake", badge(web, 8, fixture.now), fixture.now + 2)
        self.assertTrue(dispatch(fixture.db, fixture.config, fixture, fixture.now + 2000))
        self.assertEqual(len(fixture.sent), 1)
        token, signal, _ = fixture.sent[0]
        self.assertTrue(token.startswith(web_push.PREFIX))
        self.assertEqual((signal["kind"], signal["badge"], signal["badge_at"]), ("badge", "2", str(fixture.now + 1)))
        fixture.ingest(web, "wake", badge(web, 0, fixture.now + 3000), fixture.now + 3000)
        self.assertTrue(dispatch(fixture.db, fixture.config, fixture, fixture.now + 15000))
        self.assertEqual(fixture.sent[-1][1]["badge"], "0")

import json
import os
from pathlib import Path
import secrets
import threading
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, Mock, patch

from cryptography.exceptions import InvalidSignature, InvalidTag
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, x25519, ed25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from relay_protocol import identity_uid, lines, millis
from pairing_lab import (REQUEST_TTL, approve_request, approve_requests, decide_request, enqueue_request, make_request, open_response,
                         publish_enrollment_summary,
                         prepare_enrollment, publish_enrollment, serve_operator, set_operator, store_profile_labels)
from relay_state import connect
from relay_transport import RemoteError, b64, json_bytes, session, unb64
from relay_v2 import (DAILY_SLOTS, SCHEMA, EnrollmentPolicyChanged, Fcm, FcmDispatch, admin_devices, admin_device_signal, admin_enrollment_permission,
                      admin_enrollment_profiles, admin_profile, dispatch, ingest_slot, reserve_tickets, signed)


class RelayV2Tests(unittest.TestCase):
    def setUp(self):
        temporary=TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.db=connect(Path(temporary.name)/"relay.sqlite")
        self.addCleanup(self.db.close)
        self.db.executescript(SCHEMA)
        self.encryption=x25519.X25519PrivateKey.generate()
        self.relay="a"*32
        self.config=SimpleNamespace(relay_id=self.relay)
        self.now=millis()
        self.sent=[]

    def send_signal(self,token,data,ttl):
        self.sent.append((token,data,ttl))
        return "accepted",0

    def profile(self):
        key=ec.generate_private_key(ec.SECP256R1())
        spki=key.public_key().public_bytes(serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo)
        return SimpleNamespace(key=key,spki=spki,uid=identity_uid(spki))

    def ticket(self,profile):
        device,epoch=secrets.token_hex(32),secrets.token_hex(16)
        self.db.execute("INSERT INTO v2_devices(device,epoch,deadline) VALUES (?,?,?)",(device,epoch,self.now+60_000))
        return SimpleNamespace(device=device,epoch=epoch,profile=profile)

    def slot(self,device,kind,op,body,now=None,identity=None):
        now=self.now if now is None else now
        identifier=secrets.token_hex(16)
        expiry=now+(25_000 if kind=="call" else 120_000)
        context=lines("submarine-push/request/v2",self.relay,device.device,kind,device.epoch,identifier,op,now,expiry)
        ephemeral=x25519.X25519PrivateKey.generate()
        shared=ephemeral.exchange(self.encryption.public_key())
        aes=HKDF(algorithm=hashes.SHA256(),length=32,salt=None,info=b"submarine-push/token/v2").derive(shared)
        nonce=secrets.token_bytes(12)
        box=b64(ephemeral.public_key().public_bytes_raw()+nonce+AESGCM(aes).encrypt(nonce,json_bytes(body),context))
        proof=(identity or device.profile).key.sign(context+b"\n"+box.encode(),ec.ECDSA(hashes.SHA256()))
        return {"request":{"epoch":device.epoch,"id":identifier,"op":op,"iat":now,"exp":expiry,"box":box,"sig":b64(proof)}}

    def register(self,device,sender=None):
        token="synthetic-test-token-"+device.device
        body={"profile":device.profile.uid,"spki":b64(device.profile.spki),"token":token,
              "allow":{kind:[sender.uid] if sender else [] for kind in ("call","wake")}}
        packet=self.slot(device,"register","register",body)
        self.assertNotIn(token,json.dumps(packet))
        self.ingest(device,"register",packet)
        return token

    def ingest(self,device,kind,packet,now=None):
        ingest_slot(self.db,self.relay,self.encryption,device.device,kind,packet,self.now if now is None else now)

    def signal(self,device,kind,targets,now=None):
        return self.slot(device,kind,kind,{"profile":device.profile.uid,"targets":targets},now=now)

    def test_one_sender_batch_reaches_multiple_devices_and_coalesces(self):
        sender=self.profile()
        recipient=self.profile()
        a,b,c=self.ticket(sender),self.ticket(recipient),self.ticket(recipient)
        self.register(a)
        t1,t2=self.register(b,sender),self.register(c,sender)
        packet=self.signal(a,"wake",[recipient.uid])
        self.ingest(a,"wake",packet)
        self.ingest(a,"wake",packet)
        self.ingest(a,"wake",self.signal(a,"wake",[recipient.uid]))
        for _ in range(3):
            dispatch(self.db,self.config,self,self.now+2000)
        self.assertEqual({token for token,_,_ in self.sent},{t1,t2})
        self.assertEqual(len(self.sent),2)
        self.assertTrue(all(data["spr_v"]=="2" and data["kind"]=="wake" for _,data,_ in self.sent))
        devices={entry["id"]:entry for entry in admin_devices(self.db,self.now+2000)}
        self.assertEqual((devices[a.device]["wake"],devices[b.device]["wake"],devices[c.device]["wake"]),(0,1,1))
        self.assertEqual(set(devices[b.device]),{"id","profile","status","until","wake","call"})
        self.assertEqual(devices[b.device]["profile"],recipient.uid)

    def test_ios_registration_and_silent_apns_payload_keep_android_routing(self):
        alice, bob = self.profile(), self.profile()
        source, recipient = self.ticket(alice), self.ticket(bob)
        self.register(source)
        token = "synthetic-fcm-token-for-ios"
        register = {"profile": bob.uid, "spki": b64(bob.spki), "token": token,
                    "platform": "ios", "allow": {"wake": [alice.uid], "call": []}}
        self.ingest(recipient, "register", self.slot(recipient, "register", "register", register))
        self.ingest(source, "wake", self.signal(source, "wake", [bob.uid]))
        self.assertTrue(dispatch(self.db, self.config, self, self.now + 2000))
        destination, data, ttl = self.sent[0]
        self.assertEqual(destination, "ios|" + token)
        devices = {entry["id"]: entry for entry in admin_devices(self.db, self.now)}
        self.assertEqual(devices[recipient.device]["platform"], "ios")
        self.assertNotIn("platform", devices[source.device])

        fcm = object.__new__(Fcm)
        fcm.client, fcm.oauth, fcm.url, fcm.package = MagicMock(), Mock(), "https://fcm.invalid", "app.submarine"
        fcm.oauth.get.return_value = ("synthetic", 0)
        fcm.client.post.return_value.__enter__.return_value = SimpleNamespace(status_code=200, headers={})
        self.assertEqual(fcm.send_signal(destination, data, ttl), ("accepted", 0))
        ios = fcm.client.post.call_args.kwargs["json"]["message"]
        self.assertEqual(ios["token"], token)
        self.assertNotIn("android", ios)
        self.assertEqual(ios["apns"]["payload"], {"aps": {"content-available": 1}})
        self.assertEqual(ios["apns"]["headers"]["apns-priority"], "5")

        self.assertEqual(fcm.send_signal("synthetic-android-token", data, ttl), ("accepted", 0))
        android = fcm.client.post.call_args.kwargs["json"]["message"]
        self.assertNotIn("apns", android)
        self.assertEqual(android["android"]["restricted_package_name"], "app.submarine")

    def test_web_registration_badge_and_wake_use_correct_device(self):
        alice, bob = self.profile(), self.profile()
        sender, recipient = self.ticket(alice), self.ticket(bob)
        self.register(sender)
        web_key = ec.generate_private_key(ec.SECP256R1())
        web_token = b64(json_bytes({
            "endpoint": "https://web.push.apple.com/example",
            "p256dh": b64(web_key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)),
            "auth": b64(secrets.token_bytes(16)),
            "vapid": b64((1).to_bytes(32, "big")),
            "subject": "https://example.org",
        }))
        register = {"profile": bob.uid, "spki": b64(bob.spki), "token": web_token,
                    "platform": "web", "allow": {"wake": [alice.uid], "call": []}}
        self.ingest(recipient, "register", self.slot(recipient, "register", "register", register))
        devices = {entry["id"]: entry for entry in admin_devices(self.db, self.now)}
        self.assertEqual(devices[recipient.device]["platform"], "web")
        self.ingest(sender, "wake", self.signal(sender, "wake", [bob.uid]))
        self.db.execute("INSERT OR REPLACE INTO v2_meta VALUES ('fcm_pause',?)",
                        (str(self.now+60_000),))
        self.assertTrue(dispatch(self.db, self.config, self, self.now + 2000))
        self.assertTrue(self.sent[0][0].startswith("web|"))
        self.assertEqual(self.sent[0][1]["device"], recipient.device)
        badge = {"profile": bob.uid, "targets": [], "badge": 3}
        self.ingest(recipient, "wake", self.slot(recipient, "wake", "wake", badge))
        self.assertTrue(dispatch(self.db, self.config, self, self.now + 2000))
        self.assertEqual(self.sent[1][1]["kind"], "badge")
        self.assertEqual(self.sent[1][1]["badge"], "3")
        self.assertEqual(self.sent[1][1]["device"], recipient.device)

    def test_slow_wake_does_not_hold_call_for_another_device(self):
        sender=self.profile()
        a,b,c=self.ticket(sender),self.ticket(self.profile()),self.ticket(self.profile())
        self.register(a)
        wake_token=self.register(b,sender)
        call_token=self.register(c,sender)
        self.ingest(a,"wake",self.signal(a,"wake",[b.profile.uid]))
        self.ingest(a,"call",self.signal(a,"call",[c.profile.uid]))
        started,release,call_delivered=threading.Event(),threading.Event(),threading.Event()

        def send(token,data,ttl):
            if token==wake_token:
                started.set()
                if not release.wait(5):
                    raise AssertionError("slow wake was not released")
            elif token==call_token:
                call_delivered.set()
            return "accepted",0

        fake=SimpleNamespace(client=Mock(),send_signal=send)
        with patch("relay_v2.Fcm",return_value=fake):
            delivery=FcmDispatch(self.config,Mock())
            try:
                delivery.poll(self.db,self.now+2000)
                self.assertTrue(started.wait(2))
                self.assertTrue(call_delivered.wait(2))
            finally:
                release.set()
                delivery.close(self.db)
        self.assertEqual(self.db.execute("SELECT COUNT(*) FROM v2_push").fetchone()[0],0)

    def test_late_call_keeps_capacity_with_two_queued_wakes(self):
        sender=self.profile()
        origin=self.ticket(sender)
        self.register(origin)
        targets=[self.ticket(self.profile()) for _ in range(3)]
        for target in targets:
            self.register(target,sender)
        self.ingest(origin,"wake",self.signal(origin,"wake",[t.profile.uid for t in targets[:2]]))
        started,release,called=threading.Event(),threading.Event(),threading.Event()
        def send(token,data,ttl):
            if data["kind"]=="call":
                called.set()
            else:
                started.set()
                release.wait(5)
            return "accepted",0
        with patch("relay_v2.Fcm",return_value=SimpleNamespace(client=Mock(),send_signal=send)):
            delivery=FcmDispatch(self.config,Mock())
            try:
                delivery.poll(self.db,self.now+2000)
                self.assertTrue(started.wait(2))
                self.assertEqual(len(delivery.pending),1)
                self.ingest(origin,"call",self.signal(origin,"call",[targets[2].profile.uid]))
                delivery.poll(self.db,self.now+3000)
                self.assertTrue(called.wait(2))
            finally:
                release.set()
                delivery.close(self.db)
        self.assertEqual(self.db.execute("SELECT kind FROM v2_push").fetchone()[0],"wake")

    def test_bad_signature_expired_request_and_revocation(self):
        sender, target=self.profile(),self.profile()
        a,b=self.ticket(sender),self.ticket(target)
        self.register(a)
        self.register(b,sender)
        packet=self.signal(a,"call",[target.uid])
        packet["request"]["sig"]="A"*16
        self.ingest(a,"call",packet)
        stale=self.signal(a,"call",[target.uid],now=self.now-30_000)
        self.ingest(a,"call",stale)
        self.assertFalse(dispatch(self.db,self.config,self,self.now))
        self.ingest(a,"call",self.signal(a,"call",[target.uid]))
        self.ingest(b,"register",self.slot(b,"register","revoke",{"profile":target.uid}))
        self.assertFalse(dispatch(self.db,self.config,self,self.now))
        self.assertEqual(self.sent,[])

    def test_device_statistics_stay_local_and_are_removed_by_the_next_registration(self):
        device=self.ticket(self.profile())
        token=self.register(device)
        body={"profile":device.profile.uid,"spki":b64(device.profile.spki),"token":token,
              "allow":{"wake":[],"call":[]},"statistics":{"name":"Тестовый профиль","model":"Тестовый телефон"}}
        packet=self.slot(device,"register","register",body)
        self.assertNotIn(body["statistics"]["name"],json.dumps(packet,ensure_ascii=False))
        self.ingest(device,"register",packet)
        registered=admin_devices(self.db,self.now)[0]
        self.assertEqual((registered["name"],registered["model"]),("Тестовый профиль","Тестовый телефон"))
        raw=self.db.execute("SELECT ack FROM v2_slots WHERE device=?",(device.device,)).fetchone()["ack"]
        ack=json.loads(raw)
        self.assertTrue(ack["deviceStatistics"])
        self.assertNotIn("name",ack)
        self.assertNotIn("model",ack)
        body["statistics"]["model"]="x"*65
        self.ingest(device,"register",self.slot(device,"register","register",body))
        self.assertEqual(admin_devices(self.db,self.now)[0]["model"],"Тестовый телефон")
        self.register(device)
        self.assertNotIn("name",admin_devices(self.db,self.now)[0])
        self.assertEqual(self.db.execute("SELECT count(*) FROM v2_device_statistics").fetchone()[0],0)

    def test_admin_device_signal_has_its_own_rate_limit_and_statistics(self):
        first,second,unregistered=(self.ticket(self.profile()) for _ in range(3))
        token=self.register(first)
        self.register(second)
        self.assertEqual(admin_device_signal(self.db,self.config,self,unregistered.device,self.now),"inactive")
        self.assertEqual(admin_device_signal(self.db,self.config,self,first.device,self.now),"accepted")
        self.assertEqual(admin_device_signal(self.db,self.config,self,second.device,self.now),"limited")
        self.assertEqual(admin_device_signal(self.db,self.config,self,first.device,self.now+30_000),"limited")
        self.assertEqual(admin_device_signal(self.db,self.config,self,second.device,self.now+30_000),"accepted")
        actual,data,ttl=self.sent[0]
        self.assertEqual((actual,data["device"],data["kind"],ttl),(token,first.device,"test",60))
        self.assertEqual(set(data),{"spr_v","relay","device","kind","event_id","expires"})
        self.assertTrue(all(entry["wake"]==entry["call"]==0 for entry in admin_devices(self.db,self.now)))
        self.assertEqual(admin_device_signal(self.db,self.config,self,first.device,self.now,kind="info"),"accepted")
        self.assertEqual(self.sent[-1][1]["kind"],"info")
        self.assertEqual(set(self.sent[-1][1]),set(data))
        self.assertEqual(admin_device_signal(self.db,self.config,self,first.device,self.now,kind="info"),"limited")

    def test_profile_block_revokes_devices_and_rejects_new_tickets(self):
        profile=self.profile()
        first,second=self.ticket(profile),self.ticket(profile)
        self.register(first)
        self.register(second)
        remote=Mock()
        admin_profile(self.db,remote,profile.uid,True)
        remote.change.assert_called_once_with("PATCH","",{f"access/{first.device}":None,f"access/{second.device}":None,f"status/{first.device}":None,f"status/{second.device}":None})
        self.assertTrue(all(entry["status"]=="expired" for entry in admin_devices(self.db,self.now)))
        approval=(profile.uid,secrets.token_hex(16),self.now+30_000)
        account=Mock()
        with self.assertRaises(ValueError):
            reserve_tickets(self.config,self.db,remote,account,{},1,approval=approval,now=self.now)
        account.jwt.assert_not_called()
        third=self.ticket(profile)
        self.register(third)
        self.assertIsNone(self.db.execute("SELECT token FROM v2_devices WHERE device=?",(third.device,)).fetchone()["token"])
        admin_profile(self.db,remote,profile.uid,False)
        self.assertEqual(len(reserve_tickets(self.config,self.db,remote,account,{},1,approval=approval,now=self.now)),1)

    def test_persistent_manual_queue_and_retryable_result(self):
        profile=self.profile()
        reply=x25519.X25519PrivateKey.generate()
        signer=ed25519.Ed25519PrivateKey.generate()
        request=make_request(self.relay,profile.spki,lambda data:profile.key.sign(data,ec.ECDSA(hashes.SHA256())),
                             reply,self.now)
        envelope={"request":request,"spki":b64(profile.spki)}
        nonce=enqueue_request(self.config,self.db,envelope,"operator",self.now)
        self.assertEqual(nonce,enqueue_request(self.config,self.db,envelope,"operator",self.now))
        account=Mock(email="fixture@example.invalid")
        account.jwt.return_value="fixture-custom-token"
        remote=Mock()
        self.assertFalse(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now))
        with self.assertRaises(ValueError):
            decide_request(self.db,nonce,"approve",self.now,origin="other")
        decide_request(self.db,nonce,"approve",self.now)
        with self.assertRaises(ValueError):
            decide_request(self.db,nonce,"reject",self.now)
        path=self.db.execute("PRAGMA database_list").fetchone()["file"]
        restored=connect(path)
        self.addCleanup(restored.close)
        self.assertTrue(prepare_enrollment(self.config,restored,remote,account,{},signer,self.now))
        item=restored.execute("SELECT * FROM v2_enrollment WHERE nonce=?",(nonce,)).fetchone()
        remote.change.side_effect=RemoteError("temporary")
        with self.assertRaises(RemoteError):
            publish_enrollment(restored,remote,signer,item,self.now)
        remote.change.side_effect=None
        response=publish_enrollment(restored,remote,signer,item,self.now)
        ticket=open_response({},signer.public_key(),request,reply,json.loads(response["data"]),self.now)
        self.assertEqual("fixture-custom-token",ticket["customToken"])
        self.assertFalse(prepare_enrollment(self.config,restored,remote,account,{},signer,self.now))
        account.jwt.assert_called_once()

    def test_batch_approval_is_atomic_and_retryable(self):
        nonces=[]
        for _ in range(3):
            profile=self.profile()
            request=make_request(self.relay,profile.spki,lambda data:profile.key.sign(data,ec.ECDSA(hashes.SHA256())),
                                 x25519.X25519PrivateKey.generate(),self.now)
            nonces.append(enqueue_request(self.config,self.db,{"request":request,"spki":b64(profile.spki)},"",self.now))
        first,second,declined=nonces
        decide_request(self.db,declined,"reject",self.now)
        for batch, now in (([first,declined],self.now),([first,first],self.now),([first,second],self.now+REQUEST_TTL)):
            with self.assertRaises(ValueError):
                approve_requests(self.db,batch,now)
        decisions=dict(self.db.execute("SELECT nonce,decision FROM v2_enrollment"))
        self.assertEqual(decisions,{first:"pending",second:"pending",declined:"reject"})
        approve_requests(self.db,[first,second],self.now)
        approve_requests(self.db,[first,second],self.now)
        self.assertEqual(dict(self.db.execute("SELECT nonce,decision FROM v2_enrollment")),
                         {first:"approve",second:"approve",declined:"reject"})

    def test_queue_summary_is_signed_private_and_updated_when_count_changes(self):
        operator=self.ticket(self.profile())
        self.register(operator)
        remote=Mock()
        signer=ed25519.Ed25519PrivateKey.generate()
        set_operator(self.db,remote,operator.device,self.now)
        remote.reset_mock()
        snapshot=publish_enrollment_summary(self.db,remote,signer,self.now,None)
        self.assertEqual(publish_enrollment_summary(self.db,remote,signer,self.now+1,snapshot),snapshot)
        remote.change.assert_called_once()
        profile=self.profile()
        request=make_request(self.relay,profile.spki,lambda data:profile.key.sign(data,ec.ECDSA(hashes.SHA256())),
                             x25519.X25519PrivateKey.generate(),self.now)
        enqueue_request(self.config,self.db,{"request":request,"spki":b64(profile.spki)},"",self.now)
        publish_enrollment_summary(self.db,remote,signer,self.now+2,snapshot)
        method,path,record=remote.change.call_args.args
        self.assertEqual((method,path),("PUT",f"status/{operator.device}/enrollment"))
        signer.public_key().verify(unb64(record["signature"]),lines("submarine-push/record/v2",record["data"]))
        payload=json.loads(unb64(record["data"]))
        self.assertEqual(payload,{"device":operator.device,"epoch":operator.epoch,"pending":1,"review":[request["nonce"]],
                                  "issuedAt":self.now+2,"until":self.now+90_002,
                                  "missingLabels":sorted([operator.profile.uid,profile.uid])})
        store_profile_labels(self.db,{profile.uid:"S22"})
        from relay_v2 import admin_enrollment_requests
        self.assertEqual(admin_enrollment_requests(self.db,self.now)[0]["label"],"S22")
        with self.assertRaises(ValueError):
            store_profile_labels(self.db,{"f"*64:"Unknown"})

    def test_week_long_request_keeps_short_ticket_and_cannot_replay_after_ticket_expiry(self):
        profile=self.profile()
        reply=x25519.X25519PrivateKey.generate()
        signer=ed25519.Ed25519PrivateKey.generate()
        request=make_request(self.relay,profile.spki,lambda data:profile.key.sign(data,ec.ECDSA(hashes.SHA256())),
                             reply,self.now)
        nonce=enqueue_request(self.config,self.db,{"request":request,"spki":b64(profile.spki)},"",self.now)
        approved=self.now+6*24*60*60_000
        account=Mock(email="fixture@example.invalid")
        account.jwt.return_value="fixture-custom-token"
        remote=Mock()
        decide_request(self.db,nonce,"approve",approved)
        self.assertTrue(prepare_enrollment(self.config,self.db,remote,account,{},signer,approved))
        item=self.db.execute("SELECT * FROM v2_enrollment WHERE nonce=?",(nonce,)).fetchone()
        response=publish_enrollment(self.db,remote,signer,item,approved)
        ticket=open_response({},signer.public_key(),request,reply,json.loads(response["data"]),approved)
        self.assertEqual(approved+300_000,ticket["until"])
        self.assertEqual(ticket["until"],response["until"])
        self.assertEqual(admin_devices(self.db,ticket["until"]-1)[0]["status"],"pending")
        self.assertEqual(admin_devices(self.db,ticket["until"]),[])
        with self.assertRaises(ValueError):
            approve_request(self.config,self.db,remote,account,{},signer,request,profile.spki,ticket["until"]+1)
        with self.assertRaises(ValueError):
            enqueue_request(self.config,self.db,{"request":request,"spki":b64(profile.spki)},"",ticket["until"]+1)
        new_request=make_request(self.relay,profile.spki,lambda data:profile.key.sign(data,ec.ECDSA(hashes.SHA256())),
                                 reply,ticket["until"]+1)
        self.assertEqual(enqueue_request(self.config,self.db,{"request":new_request,"spki":b64(profile.spki)},
                                        "",ticket["until"]+1),new_request["nonce"])

    def test_automatic_mode_never_approves_an_unlisted_profile(self):
        profile=self.profile()
        reply=x25519.X25519PrivateKey.generate()
        signer=ed25519.Ed25519PrivateKey.generate()
        request=make_request(self.relay,profile.spki,lambda data:profile.key.sign(data,ec.ECDSA(hashes.SHA256())),
                             reply,self.now)
        enqueue_request(self.config,self.db,{"request":request,"spki":b64(profile.spki)},"",self.now)
        self.db.execute("INSERT INTO v2_meta VALUES ('enrollment-mode','automatic')")
        account=Mock(email="fixture@example.invalid")
        account.jwt.return_value="fixture-custom-token"
        remote=Mock()
        self.assertFalse(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now))
        account.jwt.assert_not_called()
        self.db.execute("INSERT INTO v2_enrollment_allow VALUES (?)",(profile.uid,))
        self.assertTrue(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now))
        account.jwt.assert_called_once()

    def test_local_signed_enrollment_obeys_the_configured_mode(self):
        from pairing_lab import enqueue_request, prepare_enrollment
        profile=self.profile()
        reply=x25519.X25519PrivateKey.generate()
        request=make_request(self.relay,profile.spki,
                             lambda data:profile.key.sign(data,ec.ECDSA(hashes.SHA256())),reply,self.now)
        enqueue_request(self.config,self.db,{"request":request,"spki":b64(profile.spki)},"local-admin",self.now)
        remote=Mock()
        account=Mock(email="fixture@example.invalid")
        account.jwt.return_value="fixture-custom-token"
        signer=ed25519.Ed25519PrivateKey.generate()
        for mode in ("manual","automatic","first-time"):
            self.db.execute("INSERT OR REPLACE INTO v2_meta VALUES ('enrollment-mode',?)",(mode,))
            approved=prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now)
            self.assertEqual(approved,mode=="first-time")
        account.jwt.assert_called_once()

    def test_first_time_enrollment_respects_operator_and_manual_revocation(self):
        from relay_v2 import admin_revoke_device
        operator=self.ticket(self.profile())
        self.register(operator)
        remote=Mock()
        set_operator(self.db,remote,operator.device,self.now)
        self.db.execute("INSERT INTO v2_meta VALUES ('enrollment-mode','first-time')")
        account=Mock(email="fixture@example.invalid")
        account.jwt.return_value="fixture-custom-token"
        signer=ed25519.Ed25519PrivateKey.generate()
        profile=self.profile()

        def enqueue(origin, now):
            reply=x25519.X25519PrivateKey.generate()
            request=make_request(self.relay,profile.spki,
                                 lambda data:profile.key.sign(data,ec.ECDSA(hashes.SHA256())),reply,now)
            return enqueue_request(self.config,self.db,{"request":request,"spki":b64(profile.spki)},origin,now)

        nonce=enqueue("",self.now)
        self.assertFalse(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now))
        self.db.execute("DELETE FROM v2_enrollment WHERE nonce=?",(nonce,))
        enqueue(operator.device,self.now)
        publish_enrollment_summary(self.db,remote,signer,self.now,None)
        summary=json.loads(unb64(remote.change.call_args.args[2]["data"]))
        self.assertEqual(summary["review"],[])
        self.assertEqual(summary["pending"],0)
        self.assertTrue(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now))
        store_profile_labels(self.db,{profile.uid:"samsung"})
        permission=next(row for row in admin_enrollment_profiles(self.db) if row["profile"]==profile.uid)
        self.assertTrue(permission["allowed"])
        self.assertEqual(permission["label"],"samsung")
        self.assertEqual(self.db.execute("SELECT deadline FROM v2_devices WHERE profile=?",
                                         (profile.uid,)).fetchone()[0],self.now+55*60_000)
        device=self.db.execute("SELECT device FROM v2_devices WHERE profile=?",(profile.uid,)).fetchone()[0]
        # A profile with a prior approval can reconnect using the same trusted operator.
        later=self.now+360_000
        enqueue(operator.device,later)
        self.assertTrue(prepare_enrollment(self.config,self.db,remote,account,{},signer,later))
        admin_revoke_device(self.db,remote,device)
        permission=next(row for row in admin_enrollment_profiles(self.db) if row["profile"]==profile.uid)
        self.assertFalse(permission["allowed"])
        self.assertTrue(permission["withdrawn"])
        later+=360_000
        enqueue(operator.device,later)
        self.assertFalse(prepare_enrollment(self.config,self.db,remote,account,{},signer,later))
        admin_enrollment_permission(self.db,profile.uid,True)
        self.assertTrue(prepare_enrollment(self.config,self.db,remote,account,{},signer,later))

    def test_operator_can_replace_a_previous_request_without_replaying_it(self):
        profile=self.profile()
        key=x25519.X25519PrivateKey.generate()
        sign=lambda data:profile.key.sign(data,ec.ECDSA(hashes.SHA256()))
        def envelope(now):
            return {"request":make_request(self.relay,profile.spki,sign,key,now),"spki":b64(profile.spki)}
        first=envelope(self.now)
        second=envelope(self.now+1)
        enqueue_request(self.config,self.db,first,"operator",self.now)
        enqueue_request(self.config,self.db,second,"operator",self.now+1)
        with self.assertRaises(ValueError):
            enqueue_request(self.config,self.db,first,"operator",self.now+1)
        self.assertEqual(self.db.execute("SELECT nonce FROM v2_enrollment").fetchone()[0],second["request"]["nonce"])

    def test_withdrawn_permission_can_be_reissued_without_an_old_ticket(self):
        profile=self.profile()
        key=x25519.X25519PrivateKey.generate()
        request=make_request(self.relay,profile.spki,lambda data:profile.key.sign(data,ec.ECDSA(hashes.SHA256())),
                             key,self.now)
        nonce=enqueue_request(self.config,self.db,{"request":request,"spki":b64(profile.spki)},"",self.now)
        self.db.execute("INSERT INTO v2_meta VALUES ('enrollment-mode','automatic')")
        admin_enrollment_permission(self.db,profile.uid,True)
        admin_enrollment_permission(self.db,profile.uid,False)
        self.assertEqual(admin_enrollment_profiles(self.db),[
            {"profile":profile.uid,"allowed":False,"withdrawn":True,"blocked":False}])
        account=Mock(email="fixture@example.invalid")
        account.jwt.return_value="fixture-custom-token"
        remote=Mock()
        signer=ed25519.Ed25519PrivateKey.generate()
        with self.assertRaises(EnrollmentPolicyChanged):
            reserve_tickets(self.config,self.db,remote,account,{},1,
                            approval=(profile.uid,nonce,request["expires"]),now=self.now,automatic=True)
        self.assertFalse(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now))
        account.jwt.assert_not_called()
        admin_enrollment_permission(self.db,profile.uid,True)
        self.db.execute("UPDATE v2_meta SET value='manual' WHERE key='enrollment-mode'")
        self.assertFalse(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now))
        self.db.execute("UPDATE v2_meta SET value='automatic' WHERE key='enrollment-mode'")
        self.assertTrue(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now))
        account.jwt.assert_called_once()

    def test_operator_mailbox_is_cleared_before_router_decision_and_returns_signed_rejection(self):
        operator=self.ticket(self.profile())
        self.register(operator)
        remote=MagicMock()
        set_operator(self.db,remote,operator.device,self.now)
        phone=self.profile()
        key=x25519.X25519PrivateKey.generate()
        request=make_request(self.relay,phone.spki,lambda data:phone.key.sign(data,ec.ECDSA(hashes.SHA256())),
                             key,self.now)
        signer=ed25519.Ed25519PrivateKey.generate()
        account=Mock()
        response=MagicMock(status_code=200)
        response.json.return_value={"request":{"data":json.dumps({"intent":"queue","envelope":{
            "request":request,"spki":b64(phone.spki)}})}}
        remote.request.return_value=(response,"",self.now)
        self.assertTrue(serve_operator(self.config,self.db,remote,account,{},signer,self.now))
        remote.change.assert_called_with("PUT",f"pairingBox/{operator.device}/request",None)
        self.assertEqual(self.db.execute("SELECT decision FROM v2_enrollment").fetchone()[0],"pending")
        decide_request(self.db,request["nonce"],"reject",self.now)
        self.assertTrue(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now))
        response.json.return_value=None
        self.assertTrue(serve_operator(self.config,self.db,remote,account,{},signer,self.now))
        method,path,reply=remote.change.call_args.args
        self.assertEqual((method,path),("PUT",f"pairingBox/{operator.device}/reply"))
        signed_reply=json.loads(reply["data"])
        signer.public_key().verify(unb64(signed_reply["signature"]),lines("submarine-push/record/v2",signed_reply["data"]))
        self.assertEqual(json.loads(unb64(signed_reply["data"]))["error"],"declined")
        account.jwt.assert_not_called()

    def test_signature_on_status_uses_separate_public_key(self):
        key=ed25519.Ed25519PrivateKey.generate()
        result=signed(key,{"result":"registered"})
        key.public_key().verify(unb64(result["signature"]),lines("submarine-push/record/v2",result["data"]))

    def test_operator_approval_without_qr_reaches_real_registration(self):
        phone, stranger = self.profile(), self.profile()
        reply_key = x25519.X25519PrivateKey.generate()
        relay_signer = ed25519.Ed25519PrivateKey.generate()
        descriptor = {"relayId": self.relay}
        request = make_request(self.relay, phone.spki,
                               lambda data: phone.key.sign(data, ec.ECDSA(hashes.SHA256())),
                               reply_key, self.now)
        remote = Mock()
        account = SimpleNamespace(email="test@example.invalid", jwt=Mock(return_value="synthetic-firebase-custom-token"))
        with self.assertRaises(ValueError):
            approve_request(self.config, self.db, remote, account, descriptor, relay_signer,
                            request, stranger.spki, self.now)
        remote.change.assert_not_called()
        response = approve_request(self.config, self.db, remote, account, descriptor, relay_signer,
                                   request, phone.spki, self.now)
        mailbox_record = json_bytes(response)
        self.assertNotIn(b"synthetic-firebase-custom-token", mailbox_record)
        with self.assertRaises(InvalidTag):
            open_response(descriptor, relay_signer.public_key(), request,
                          x25519.X25519PrivateKey.generate(), json.loads(mailbox_record), self.now)
        with self.assertRaises(InvalidSignature):
            open_response(descriptor, ed25519.Ed25519PrivateKey.generate().public_key(), request,
                          reply_key, json.loads(mailbox_record), self.now)
        ticket = open_response(descriptor, relay_signer.public_key(), request, reply_key,
                               json.loads(mailbox_record), self.now)
        self.assertEqual(ticket["customToken"], "synthetic-firebase-custom-token")
        allowed = {kind: [] for kind in ("call", "wake")}
        mailbox_device = SimpleNamespace(device=ticket["device"], epoch=ticket["epoch"], profile=phone)
        forged_profile = {"profile": stranger.uid, "spki": b64(stranger.spki),
                          "token": "synthetic-stranger-token", "allow": allowed}
        self.ingest(mailbox_device, "register", self.slot(mailbox_device, "register", "register",
                                                          forged_profile, identity=stranger))
        self.assertIsNone(self.db.execute("SELECT token FROM v2_devices").fetchone()["token"])
        genuine_token = self.register(mailbox_device)
        self.assertEqual(self.db.execute("SELECT token FROM v2_devices").fetchone()["token"], genuine_token)
        with self.assertRaisesRegex(ValueError, "already approved"):
            approve_request(self.config, self.db, remote, account, descriptor, relay_signer,
                            request, phone.spki, self.now)
        remote.change.assert_called_once()

    def test_modified_or_expired_pairing_request_allocates_no_slot(self):
        phone = self.profile()
        signer = ed25519.Ed25519PrivateKey.generate()
        reply = x25519.X25519PrivateKey.generate()
        request = make_request(self.relay, phone.spki,
                               lambda data: phone.key.sign(data, ec.ECDSA(hashes.SHA256())),
                               reply, self.now)
        remote = Mock()
        altered = {**request, "replyKey": b64(x25519.X25519PrivateKey.generate().public_key().public_bytes_raw())}
        with self.assertRaises(InvalidSignature):
            approve_request(self.config, self.db, remote, Mock(), {}, signer, altered, phone.spki, self.now)
        with self.assertRaises(ValueError):
            approve_request(self.config, self.db, remote, Mock(), {}, signer, request, phone.spki, request["expires"])
        remote.change.assert_not_called()
        self.assertEqual(self.db.execute("SELECT count(*) FROM v2_devices").fetchone()[0], 0)

    def test_existing_qr_ticket_is_compatible(self):
        remote = Mock()
        account = SimpleNamespace(email="test@example.invalid", jwt=Mock(return_value="synthetic-firebase-custom-token"))
        (ticket,) = reserve_tickets(self.config, self.db, remote, account, {}, 1, now=self.now)
        device = SimpleNamespace(device=ticket["device"], epoch=ticket["epoch"], profile=self.profile())
        self.assertIsNone(self.db.execute("SELECT profile FROM v2_devices").fetchone()["profile"])
        self.register(device)
        self.assertEqual(self.db.execute("SELECT profile FROM v2_devices").fetchone()["profile"], device.profile.uid)

    def test_operator_mailbox_forwards_only_a_bound_encrypted_ticket(self):
        operator=self.ticket(self.profile())
        self.register(operator)
        remote=MagicMock()
        account=SimpleNamespace(email="test@example.invalid", jwt=Mock(return_value="synthetic-firebase-custom-token"))
        phone=self.profile()
        reply_key=x25519.X25519PrivateKey.generate()
        signer=ed25519.Ed25519PrivateKey.generate()
        descriptor={"relayId":self.relay}
        request=make_request(self.relay,phone.spki,lambda data: phone.key.sign(data,ec.ECDSA(hashes.SHA256())),
                             reply_key,self.now)
        self.assertFalse(serve_operator(self.config,self.db,remote,account,descriptor,signer,self.now))
        remote.request.assert_not_called()
        set_operator(self.db,remote,operator.device,self.now)
        response=MagicMock()
        response.status_code=200
        response.json.return_value={"request":{"data":json.dumps({"request":request,"spki":b64(phone.spki)})}}
        remote.request.return_value=(response,"",self.now)
        self.assertTrue(serve_operator(self.config,self.db,remote,account,descriptor,signer,self.now))
        method,path,patch=remote.change.call_args.args
        self.assertEqual((method,path),("PATCH",f"pairingBox/{operator.device}"))
        self.assertIsNone(patch["request"])
        self.assertNotIn("synthetic-firebase-custom-token",patch["reply"]["data"])
        ticket=open_response(descriptor,signer.public_key(),request,reply_key,json.loads(patch["reply"]["data"]),self.now)
        self.assertEqual(self.db.execute("SELECT profile FROM v2_devices WHERE device=?",
                                         (ticket["device"],)).fetchone()["profile"],phone.uid)
        self.assertTrue(serve_operator(self.config,self.db,remote,account,descriptor,signer,self.now))
        account.jwt.assert_called_once()
        set_operator(self.db,remote,"off",self.now)
        self.assertFalse(serve_operator(self.config,self.db,remote,account,descriptor,signer,self.now))

    def test_operator_retries_same_reservation_after_losing_the_rtdb_write(self):
        operator=self.ticket(self.profile())
        self.register(operator)
        remote=MagicMock()
        set_operator(self.db,remote,operator.device,self.now)
        phone=self.profile()
        reply_key=x25519.X25519PrivateKey.generate()
        request=make_request(self.relay,phone.spki,lambda data: phone.key.sign(data,ec.ECDSA(hashes.SHA256())),
                             reply_key,self.now)
        recorded=MagicMock(status_code=200)
        recorded.json.return_value={"request":{"data":json.dumps({"request":request,"spki":b64(phone.spki)})}}
        remote.request.return_value=(recorded,"",self.now)
        signer=ed25519.Ed25519PrivateKey.generate()
        account=SimpleNamespace(email="test@example.invalid",jwt=Mock(return_value="synthetic-firebase-custom-token"))
        remote.change.side_effect=RemoteError("test timeout")
        with self.assertRaises(RemoteError):
            serve_operator(self.config,self.db,remote,account,{},signer,self.now)
        _,first_path,first_access=remote.change.call_args.args
        remote.change.side_effect=None
        self.assertTrue(serve_operator(self.config,self.db,remote,account,{},signer,self.now+15_000))
        self.assertEqual(remote.change.call_args_list[-2].args,("PUT",first_path,first_access))
        account.jwt.assert_called_once()
        reservation=self.db.execute("SELECT device FROM v2_devices WHERE profile=?",(phone.uid,)).fetchall()
        self.assertEqual(len(reservation),1)
        self.assertTrue(first_path.endswith(reservation[0]["device"]))
        self.register(SimpleNamespace(device=reservation[0]["device"],epoch=first_access["epoch"],profile=phone))
        remote.change.reset_mock()
        self.assertTrue(serve_operator(self.config,self.db,remote,account,{},signer,self.now+16_000))
        self.assertEqual(remote.change.call_count,1)
        self.assertEqual(remote.change.call_args.args[0],"PATCH")

    def test_direct_enrollment_without_operator_and_revocation(self):
        from pairing_lab import serve_direct
        from relay_v2 import admin_revoke_device, admin_profile
        self.db.execute("INSERT INTO v2_meta VALUES ('enrollment-mode','first-time')")
        remote = MagicMock()
        remote.direct_enabled = False
        remote.direct_cursor = None
        response = remote.request.return_value = (MagicMock(), None, None)
        response[0].status_code = 200
        account = Mock(email="fixture@example.invalid")
        account.jwt.return_value = "fixture-custom-token"
        signer = ed25519.Ed25519PrivateKey.generate()
        profile = self.profile()
        def submit(now):
            reply = x25519.X25519PrivateKey.generate()
            req = make_request(self.relay, profile.spki, lambda data: profile.key.sign(data, ec.ECDSA(hashes.SHA256())), reply, now)
            response[0].json.return_value = {
                req["nonce"]: {"request": json.dumps({"request": req, "spki": b64(profile.spki)})}}
            serve_direct(self.config, self.db, remote, signer, now)
            return req, reply
        req, reply = submit(self.now)
        original = response[0].json.return_value
        forged = json.loads(original[req["nonce"]]["request"])
        forged["request"]["nonce"] = "f"*32
        response[0].json.return_value = {"f"*32: {"request": json.dumps(forged)}}
        serve_direct(self.config, self.db, remote, signer, self.now)
        self.assertEqual(self.db.execute("SELECT count(*) FROM v2_enrollment").fetchone()[0], 1)
        response[0].json.return_value = original
        self.assertTrue(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now))
        serve_direct(self.config, self.db, remote, signer, self.now)
        result = remote.change.call_args.args[2]["reply"]
        self.assertEqual(result["nonce"], req["nonce"])
        self.assertGreater(result["until"], self.now + 5*60_000)
        self.assertNotIn("fixture-custom-token", result["data"])
        ticket = open_response({}, signer.public_key(), req, reply, json.loads(result["data"]), self.now)
        self.assertEqual(ticket["customToken"], "fixture-custom-token")
        device = SimpleNamespace(device=ticket["device"],epoch=ticket["epoch"],profile=profile)
        self.register(device)
        admin_revoke_device(self.db, remote, device.device)
        self.assertFalse(self.db.execute("SELECT deadline FROM v2_devices").fetchone()[0])
        submit(self.now+1000)
        self.assertIn("reply", remote.change.call_args.args[2])
        self.assertFalse(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now+1000))
        admin_profile(self.db, remote, profile.uid, True)
        submit(self.now+2000)
        self.assertFalse(prepare_enrollment(self.config,self.db,remote,account,{},signer,self.now+2000))
        account.jwt.assert_called_once()

    def test_permanent_registration_and_migration(self):
        from relay_v2 import PERMANENT, migrate_registrations, accepts
        sender = self.profile()
        device = self.ticket(self.profile())
        self.register(device, sender)
        row = self.db.execute("SELECT * FROM v2_devices").fetchone()
        self.assertEqual(row["deadline"], PERMANENT)
        self.assertTrue(accepts(row, sender.uid, "wake", self.now + 2*365*86400_000))
        remote = Mock()
        self.db.execute("UPDATE v2_devices SET deadline=?", (self.now + 1000,))
        migrate_registrations(self.db, remote, ed25519.Ed25519PrivateKey.generate(), self.relay, self.now)
        self.assertEqual(self.db.execute("SELECT deadline FROM v2_devices").fetchone()[0], PERMANENT)
        self.assertEqual(remote.change.call_count, 1)
        self.db.execute("UPDATE v2_devices SET deadline=0,token=NULL")
        migrate_registrations(self.db, remote, ed25519.Ed25519PrivateKey.generate(), self.relay, self.now)
        self.assertEqual(remote.change.call_count, 1)

    def test_saturated_mailbox_stays_occupied_until_the_next_utc_day(self):
        account=self.ticket(self.profile())
        self.register(account)
        day=self.now//86400_000
        self.db.execute("INSERT INTO v2_budget VALUES (?,?,?,?)",(account.device,"wake",day,DAILY_SLOTS["wake"]))
        self.ingest(account,"wake",self.signal(account,"wake",[self.profile().uid]))
        due=self.db.execute("SELECT due FROM v2_slots WHERE device=? AND kind='wake'",(account.device,)).fetchone()[0]
        self.assertEqual(due,(day+1)*86400_000)
        self.assertEqual(self.db.execute("SELECT count(*) FROM v2_push").fetchone()[0],0)


@unittest.skipUnless(os.environ.get("SPR_V2_RULES_EMULATOR"), "requires local RTDB emulator")
class RelayV2RulesTests(unittest.TestCase):
    def test_only_issued_device_can_write_and_read_its_status(self):
        account="demo-submarine-v2"
        relay,device,other,epoch="a"*32,"b"*64,"c"*64,"e"*32
        root=f"spr_v2/{relay}"
        path=f"{root}/queue/{device}/wake"
        now=millis()
        port=int(os.environ["SPR_V2_RULES_EMULATOR"])
        self.assertIn(port, range(1024,65536))
        client=session()
        self.addCleanup(client.close)

        def db(method,node,value=None,token=None):
            params={"ns":account}
            if token and token!="owner": params["auth"]=token
            return client.request(method,f"http://127.0.0.1:{port}/{node}.json",params=params,
                                  headers={"Authorization":"Bearer owner"} if token=="owner" else {},
                                  json=value,timeout=5,allow_redirects=False).status_code

        def token(uid=device,provider="custom"):
            claims={"iss":f"https://securetoken.google.com/{account}","aud":account,"iat":now//1000,
                    "exp":now//1000+3600,"sub":uid,"user_id":uid,"spr_relay":relay,"spr_epoch":epoch,
                    "firebase":{"identities":{},"sign_in_provider":provider}}
            return f"{b64(json_bytes({'alg':'none','typ':'JWT'}))}.{b64(json_bytes(claims))}."

        rules=json.loads((Path(__file__).resolve().parents[1]/"database-v2.rules.json").read_text())
        self.assertEqual(db("PUT",".settings/rules",rules,"owner"),200)
        dataset={"access":{device:{"epoch":epoch,"until":now+100_000}},"info":{"data":"demo"},
                 "status":{device:{"data":"demo"},other:{"data":"other"}}}
        self.assertEqual(db("PUT",root,dataset,"owner"),200)
        request={"request":{"id":"f"*32,"epoch":epoch,"op":"wake","iat":now,"exp":now+40_000,
                            "box":"A"*100,"sig":"B"*17}}
        self.assertIn(db("PUT",path,request),(401,403))
        self.assertIn(db("PUT",path,request,token(provider="anonymous")),(401,403))
        self.assertIn(db("PUT",path,request,token(other)),(401,403))
        self.assertIn(db("GET",f"{root}/info"),(401,403))
        self.assertEqual(db("GET",f"{root}/info",token=token()),200)
        self.assertEqual(db("GET",f"{root}/status/{device}",token=token()),200)
        self.assertIn(db("GET",f"{root}/status/{other}",token=token()),(401,403))
        malformed={"request":dict(request["request"],plaintext="no")}
        self.assertIn(db("PUT",path,malformed,token()),(401,403))
        self.assertEqual(db("PUT",path,request,token()),200)
        self.assertIn(db("PUT",path,request,token()),(401,403))
        self.assertIn(db("DELETE",path,token=token()),(401,403))
        self.assertEqual(db("PUT",path,{"handledAt":now},"owner"),200)
        self.assertIn(db("PUT",path,request,token()),(401,403))
        direct=f"{root}/direct/{'d'*32}"
        self.assertIn(db("PUT",f"{direct}/request","signed"),(401,403))
        self.assertEqual(db("PUT",f"{root}/directEnabled",True,"owner"),200)
        self.assertIn(db("PUT",f"{direct}/request","x"*4097),(401,403))
        self.assertEqual(db("PUT",f"{direct}/request","signed"),200)
        self.assertEqual(db("PUT",f"{direct}/request","signed"),200)
        self.assertIn(db("GET",f"{direct}/request"),(401,403))
        self.assertIn(db("GET",f"{root}/direct"),(401,403))
        self.assertIn(db("PUT",f"{direct}/request","replace"),(401,403))
        self.assertIn(db("PUT",f"{direct}/reply",{"data":"forged"}),(401,403))
        self.assertEqual(db("PUT",direct,{"reply":{"until":now+30000,"data":"sealed"}},"owner"),200)
        self.assertEqual(db("GET",f"{direct}/reply"),200)
        self.assertIn(db("PUT",f"{direct}/request","replace"),(401,403))
        pairing=f"{root}/pairingBox/{device}"
        approval={"data":"opaque test approval"}
        self.assertIn(db("PUT",f"{pairing}/request",approval,token()),(401,403))
        self.assertEqual(db("PUT",f"{root}/pairingOperator",device,"owner"),200)
        self.assertEqual(db("PUT",f"{root}/access/{other}",{"epoch":epoch,"until":now+100_000},"owner"),200)
        for credential in (None, token(other), token(provider="anonymous")):
            self.assertIn(db("PUT",f"{pairing}/request",approval,credential),(401,403))
        self.assertIn(db("PUT",f"{pairing}/request",{"data":"a"*4097},token()),(401,403))
        self.assertIn(db("PUT",f"{pairing}/request",{"data":"ok","extra":True},token()),(401,403))
        self.assertEqual(db("PUT",f"{pairing}/request",approval,token()),200)
        self.assertIn(db("GET",f"{pairing}/request",token=token()),(401,403))
        self.assertIn(db("PUT",f"{pairing}/request",approval,token()),(401,403))
        self.assertIn(db("PUT",f"{pairing}/reply",{"data":"forged"},token()),(401,403))
        reply={"data":"sealed reply","nonce":"1"*32,"until":now+10_000}
        self.assertEqual(db("PATCH",pairing,{"request":None,"reply":reply},"owner"),200)
        self.assertIn(db("GET",f"{pairing}/reply",token=token(other)),(401,403))
        self.assertEqual(db("GET",f"{pairing}/reply",token=token()),200)
        self.assertIn(db("PUT",f"{pairing}/request",approval,token()),(401,403))
        self.assertEqual(db("DELETE",f"{pairing}/reply",token=token()),200)
        self.assertEqual(db("DELETE",f"{root}/pairingOperator",token="owner"),200)
        self.assertIn(db("PUT",f"{pairing}/request",approval,token()),(401,403))


if __name__ == "__main__":
    unittest.main()


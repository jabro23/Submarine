import json
import os
from pathlib import Path
import secrets
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, x25519, ed25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from relay_protocol import identity_uid, lines, millis
from relay_state import connect
from relay_transport import b64, json_bytes, session, unb64
from relay_v2 import DAILY_SLOTS, SCHEMA, dispatch, ingest_slot, signed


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

    def test_signature_on_status_uses_separate_public_key(self):
        key=ed25519.Ed25519PrivateKey.generate()
        result=signed(key,{"result":"registered"})
        key.public_key().verify(unb64(result["signature"]),lines("submarine-push/record/v2",result["data"]))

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


if __name__ == "__main__":
    unittest.main()

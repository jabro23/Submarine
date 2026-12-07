#!/usr/bin/env python3
"""Submarine push hint relay. Serve behind HTTPS, with an FCM service account."""
import argparse
import base64
import hashlib
import json
import os
import re
import sqlite3
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from contextlib import closing
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa

HEX = re.compile(r"[a-f0-9]{64}\Z")
SIGNED_WINDOW_MS = 60_000
REGISTER_TTL_MS = 7 * 86_400_000
MAX_REQUEST = 800_000
FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"
OAUTH_TOKEN_URL = "https://oauth2.googleapis.com/token"


def millis():
    return int(time.time() * 1000)


def hint(recipient, sender):
    return hashlib.sha256(f"submarine-push-v1/{recipient}/{sender}".encode()).hexdigest()


def authenticated_request(envelope, now):
    key_bytes = base64.b64decode(envelope["key"], validate=True)
    proof = base64.b64decode(envelope["proof"], validate=True)
    data = base64.b64decode(envelope["data"], validate=True)
    if len(key_bytes)>256 or len(proof)>1662:
        raise ValueError("Invalid key")
    root = serialization.load_der_public_key(key_bytes)
    if not isinstance(root, ec.EllipticCurvePublicKey) or not isinstance(root.curve, ec.SECP256R1):
        raise ValueError("Invalid key")
    if key_bytes!=root.public_bytes(serialization.Encoding.DER,serialization.PublicFormat.SubjectPublicKeyInfo):
        raise ValueError("Invalid key encoding")
    signer = root
    if len(proof)>128:
        length = int.from_bytes(proof[4:6], "big")
        if proof[:4]!=b"SMT1" or not 1<=length<=1536 or not 8<=len(proof)-6-length<=128:
            raise ValueError("Invalid delegation")
        cert = x509.load_der_x509_certificate(proof[6:6+length])
        if cert.subject != x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "Submarine Profile Transfer v1")]):
            raise ValueError("Invalid delegation")
        current = datetime.fromtimestamp(now/1000, timezone.utc)
        if not cert.not_valid_before_utc<=current<=cert.not_valid_after_utc:
            raise ValueError("Expired delegation")
        root.verify(cert.signature, cert.tbs_certificate_bytes, ec.ECDSA(cert.signature_hash_algorithm))
        signer = cert.public_key()
        if not isinstance(signer, ec.EllipticCurvePublicKey):
            raise ValueError("Invalid delegation key")
        proof = proof[6+length:]
    signer.verify(proof, data, ec.ECDSA(hashes.SHA256()))
    body = json.loads(data)
    if type(body["issued"]) is not int or abs(now-body["issued"])>SIGNED_WINDOW_MS:
        raise ValueError("Expired request")
    if str(uuid.UUID(body["nonce"])) != body["nonce"]:
        raise ValueError("Invalid nonce")
    return hashlib.sha256(key_bytes).hexdigest(), body


def allowed_hints(value):
    if not isinstance(value,list) or len(value)>4096 or not all(isinstance(item,str) and HEX.fullmatch(item) for item in value):
        raise ValueError("Invalid push permissions")
    return json.dumps(sorted(set(value)), separators=(",",":"))


class Relay:
    def __init__(self, path, send):
        self.path, self.send = path, send
        with closing(sqlite3.connect(path)) as db:
            db.executescript(
                "CREATE TABLE IF NOT EXISTS routes(owner TEXT PRIMARY KEY, token TEXT NOT NULL,"
                " calls TEXT NOT NULL, messages TEXT NOT NULL, until INTEGER NOT NULL);"
                "CREATE TABLE IF NOT EXISTS seen(owner TEXT, nonce TEXT, time INTEGER, PRIMARY KEY(owner,nonce));"
                "CREATE INDEX IF NOT EXISTS seen_time ON seen(time);"
            )

    def handle(self, payload, now=None):
        now = millis() if now is None else now
        owner, body = authenticated_request(payload, now)
        operation = body["operation"]
        if operation=="register":
            token = body["token"]
            if not isinstance(token,str) or not re.fullmatch(r"[a-zA-Z0-9_.:\-]{1,4096}",token):
                raise ValueError("Invalid token")
            calls, messages = allowed_hints(body["calls"]), allowed_hints(body["messages"])
        elif operation=="wake":
            kind, recipient = body["kind"], body["recipient"]
            if kind not in ("call","message") or not isinstance(recipient,str) or not HEX.fullmatch(recipient):
                raise ValueError("Invalid wake")
        elif operation!="revoke":
            raise ValueError("Invalid operation")
        outgoing = None
        with closing(sqlite3.connect(self.path,timeout=5)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            db.execute("DELETE FROM seen WHERE time<?",(now-2*SIGNED_WINDOW_MS,))
            db.execute("DELETE FROM routes WHERE until<?",(now,))
            if db.execute("SELECT COUNT(*) FROM seen WHERE owner=? AND time>=?",(owner,now-60_000)).fetchone()[0]>=250:
                return 429
            if not db.execute("INSERT OR IGNORE INTO seen VALUES (?,?,?)",(owner,body["nonce"],now)).rowcount:
                return 204
            if operation=="register":
                db.execute("REPLACE INTO routes VALUES (?,?,?,?,?)",(owner,token,calls,messages,now+REGISTER_TTL_MS))
            elif operation=="revoke":
                db.execute("DELETE FROM routes WHERE owner=?",(owner,))
            else:
                route = db.execute("SELECT token,calls,messages FROM routes WHERE owner=?",(recipient,)).fetchone()
                target_hint = hint(recipient,owner)
                if route and target_hint in json.loads(route[1 if kind=="call" else 2]):
                    outgoing = (route[0], kind, target_hint)
        if outgoing:
            token, kind, target_hint = outgoing
            ttl = 40 if kind=="call" else 120
            data = {"submarine":"1","kind":kind,"hint":target_hint,"expires":str(now+ttl*1000)}
            if not self.send(token,data,ttl):
                with closing(sqlite3.connect(self.path)) as db, db:
                    db.execute("DELETE FROM routes WHERE owner=? AND token=?",(recipient,token))
        return 204


def b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=")


def service_assertion(account, key, now):
    header = {"alg":"RS256","typ":"JWT","kid":account["private_key_id"]}
    claims = {"iss":account["client_email"],"scope":FCM_SCOPE,"aud":OAUTH_TOKEN_URL,
              "iat":now,"exp":now+300}
    encoded = b".".join(b64url(json.dumps(part,separators=(",",":")).encode()) for part in (header,claims))
    signature = key.sign(encoded,padding.PKCS1v15(),hashes.SHA256())
    return (encoded+b"."+b64url(signature)).decode("ascii")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,request,fp,code,msg,headers,newurl):
        return None


class FcmSender:
    def __init__(self, project, account):
        self.endpoint = f"https://fcm.googleapis.com/v1/projects/{project}/messages:send"
        self.account = account
        self.key = serialization.load_pem_private_key(account["private_key"].encode(),password=None)
        if account.get("type")!="service_account" or not isinstance(self.key,rsa.RSAPrivateKey):
            raise ValueError("An RSA Google service account is required")
        self.client = urllib.request.build_opener(NoRedirect())
        self.lock = threading.Lock()
        self.token, self.expires = None, 0

    def access_token(self):
        with self.lock:
            if self.token and time.monotonic()<self.expires:
                return self.token
            value = urllib.parse.urlencode({"grant_type":"urn:ietf:params:oauth:grant-type:jwt-bearer",
                "assertion":service_assertion(self.account,self.key,int(time.time()))}).encode()
            request = urllib.request.Request(OAUTH_TOKEN_URL,data=value,
                headers={"Content-Type":"application/x-www-form-urlencoded"})
            with self.client.open(request,timeout=8) as response:
                result = json.loads(response.read(16_384))
            self.token=result["access_token"]
            self.expires=time.monotonic()+max(0,int(result["expires_in"])-60)
            return self.token

    def __call__(self,token,data,ttl):
        access = self.access_token()
        body = json.dumps({"message":{
            "token":token, "data":data, "android":{
                "priority":"high" if data["kind"]=="call" else "normal","ttl":f"{ttl}s"}}}).encode()
        request = urllib.request.Request(self.endpoint,data=body,
            headers={"Authorization":"Bearer "+access,"Content-Type":"application/json"})
        try:
            with self.client.open(request,timeout=8):
                return True
        except urllib.error.HTTPError as error:
            with error:
                if error.code==401:
                    with self.lock:
                        if self.token==access:
                            self.token=None
                if error.code==404 and any(item.get("errorCode")=="UNREGISTERED"
                        for item in json.loads(error.read(16_384)).get("error",{}).get("details",[])):
                    return False
            raise OSError("FCM request failed") from None


class RelayServer(ThreadingHTTPServer):
    def __init__(self,address,handler):
        self.slots=threading.BoundedSemaphore(6)
        super().__init__(address,handler)

    def get_request(self):
        sock,address=super().get_request()
        sock.settimeout(8)
        return sock,address

    def verify_request(self,request,address):
        return self.slots.acquire(blocking=False)

    def process_request_thread(self,request,address):
        try:
            super().process_request_thread(request,address)
        finally:
            self.slots.release()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", default="push.sqlite3")
    parser.add_argument("--listen", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8791)
    parser.add_argument("--credentials", default=os.environ.get("GOOGLE_APPLICATION_CREDENTIALS"))
    parser.add_argument("--tls-cert")
    parser.add_argument("--tls-key")
    args = parser.parse_args()
    project = os.environ.get("SUBMARINE_FIREBASE_PROJECT_ID","")
    if not args.credentials:
        parser.error("Set --credentials to a Firebase service account JSON file")
    if bool(args.tls_cert)!=bool(args.tls_key) or (not args.tls_cert and args.listen!="127.0.0.1"):
        parser.error("Both TLS files are required when listening outside localhost")
    os.umask(0o077)
    if os.stat(args.credentials).st_mode & 0o077 and os.name!="nt":
        parser.error("Service account JSON must have mode 600")
    with open(args.credentials,encoding="utf-8") as file:
        account=json.load(file)
    project=project or account.get("project_id","")
    if not re.fullmatch(r"[a-z0-9-]{4,63}",project):
        parser.error("Set SUBMARINE_FIREBASE_PROJECT_ID")
    relay = Relay(args.db,FcmSender(project,account))

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            code=400
            try:
                if self.path!="/v1":
                    code=404
                elif not 0<int(self.headers.get("Content-Length",0))<=MAX_REQUEST:
                    code=413
                else:
                    self.connection.settimeout(8)
                    code=relay.handle(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
            except InvalidSignature:
                code=401
            except (TypeError, KeyError, ValueError):
                code=400
            except (sqlite3.Error, OSError):
                code=503
            self.send_response(code)
            self.send_header("Content-Length","0")
            self.end_headers()

    server=RelayServer((args.listen,args.port),Handler)
    if args.tls_cert:
        tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.minimum_version=ssl.TLSVersion.TLSv1_2
        tls.load_cert_chain(args.tls_cert,args.tls_key)
        # Handshake on the bounded worker threads, so a slow client cannot block accept().
        plain_socket=server.get_request
        def secure_request():
            sock,address=plain_socket()
            return tls.wrap_socket(sock,server_side=True,do_handshake_on_connect=False),address
        server.get_request=secure_request
    with server:
        server.serve_forever()


if __name__=="__main__":
    main()

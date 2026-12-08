#!/usr/bin/env python3
"""Check Relay v2 configuration, signed heartbeat and optional FCM validation."""

import argparse
from contextlib import closing
import json
from pathlib import Path
import secrets

from cryptography.hazmat.primitives.asymmetric import ed25519, x25519
from push_relay import Config, OPERATION_FAILURE
from relay_protocol import lines, millis
from relay_transport import OAuth, DB_SCOPES, FCM_SCOPES, Messaging, unb64
from relay_v2 import Realtime, key_file, descriptor


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", default="/root/submarine_push/config.json")
    parser.add_argument("--fcm-token-file", type=Path)
    args = parser.parse_args()
    try:
        config = Config(args.config)
        auth, fcm = config.accounts()
        enc = key_file(config.relay_key, x25519.X25519PrivateKey)
        key = key_file(config.relay_key.with_suffix(".signing.pem"), ed25519.Ed25519PrivateKey)
        remote = Realtime(config, OAuth(auth, DB_SCOPES))
        with closing(remote.client):
            response, _, _ = remote.request("GET", "info")
            with response:
                if response.status_code != 200:
                    raise ValueError("RTDB heartbeat")
                record = response.json()
            data = record["data"]
            key.public_key().verify(unb64(record["signature"]), lines("submarine-push/record/v2",data))
            info = json.loads(unb64(data))
            if info["descriptor"] != descriptor(config,enc,key) or info["until"] <= millis():
                raise ValueError("stale relay")
        print("RTDB OAuth, descriptor and signed heartbeat OK", flush=True)
        oauth = OAuth(fcm, FCM_SCOPES)
        oauth.get()
        print("FCM OAuth OK", flush=True)
        if args.fcm_token_file:
            messaging = Messaging(config,oauth)
            with closing(messaging.client):
                token = args.fcm_token_file.read_text(encoding="ascii").strip()
                if messaging.send(token,"wake",secrets.token_hex(16),10,validate_only=True)[0] != "accepted":
                    raise ValueError("FCM validation")
            print("FCM validate_only OK", flush=True)
    except OPERATION_FAILURE:
        print("Diagnostic failed after the last successful step; check IAM, compatibility and service logs.")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

#!/usr/bin/env python3
"""Verify OAuth, isolated RTDB streaming/cleanup, and optional FCM validate_only."""

import argparse
import os
import secrets
import threading
from contextlib import closing
from pathlib import Path

from push_relay import Config, OPERATION_FAILURE
from relay_transport import Database, DB_SCOPES, FCM_SCOPES, Messaging, OAuth, RemoteError, slot_hash


def diagnose(config, token_file):
    auth, fcm = config.accounts()
    db_oauth = OAuth(auth, DB_SCOPES)
    db_oauth.get()
    print("RTDB OAuth OK", flush=True)
    config.key()
    print("Relay key OK", flush=True)

    writer, reader = Database(config, db_oauth), Database(config, db_oauth)
    path = "_diag/" + secrets.token_hex(16)
    sentinel = {"request": {"probe": True}}
    with closing(writer.client), closing(reader.client):
        writer.change("PUT", path, {"initial": True})
        try:
            with closing(reader.events(threading.Event(), path)) as events:
                if next(events, None) != ("put", {"path": "/", "data": {"initial": True}}):
                    raise RemoteError("initial event")
                writer.change("PUT", path, sentinel)
                if next(events, None) != ("put", {"path": "/", "data": sentinel}):
                    raise RemoteError("update event")
            if not writer.clear(path, slot_hash(sentinel)):
                raise RemoteError("conditional cleanup")
            response, _, _ = writer.request("GET", path)
            with response:
                marker = response.json()
                if (response.status_code != 200 or not isinstance(marker, dict)
                        or set(marker) != {"handledAt"} or type(marker["handledAt"]) is not int):
                    raise RemoteError("cleanup verification")
        finally:
            writer.change("DELETE", path, None)
    print("RTDB isolated write, initial/update SSE and cleanup OK", flush=True)

    fcm_oauth = OAuth(fcm, FCM_SCOPES)
    fcm_oauth.get()
    print("FCM OAuth OK", flush=True)
    if token_file:
        token = Path(token_file).read_text(encoding="ascii").strip()
        messaging = Messaging(config, fcm_oauth)
        with closing(messaging.client):
            outcome, _ = messaging.send(token, "wake", secrets.token_hex(16), 10, validate_only=True)
        if outcome != "accepted":
            raise RemoteError("FCM validation")
        print("FCM validate_only OK", flush=True)
    else:
        print("FCM validate_only skipped (no token file)", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", default="/root/submarine_push/config.json")
    parser.add_argument("--fcm-token-file")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        diagnose(Config(args.config), args.fcm_token_file)
    except OPERATION_FAILURE:
        print("Diagnostic failed at the next step after the last OK line")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

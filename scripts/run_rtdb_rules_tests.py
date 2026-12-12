#!/usr/bin/env python3
"""Run Relay tests and both RTDB rules suites against a temporary loopback emulator."""

import argparse
import hashlib
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time


EMULATOR_SHA256 = "b70d99344caf17c98b6f910fa8f6edf32a7c016cb1035e8915f70d38901eb97f"
HOST = "127.0.0.1"
PORT = 9000


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("emulator_jar", type=Path)
    args = parser.parse_args()
    with args.emulator_jar.open("rb") as jar:
        if hashlib.file_digest(jar, "sha256").hexdigest() != EMULATOR_SHA256:
            parser.error("The Firebase Database Emulator 4.11.2 SHA-256 does not match.")

    root = Path(__file__).resolve().parents[1]
    java_home = os.environ.get("JAVA_HOME")
    java = str(Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")) if java_home else "java"
    environment = os.environ.copy()
    environment["SPR_RULES_EMULATOR"] = "1"
    environment["SPR_V2_RULES_EMULATOR"] = str(PORT)
    environment["PYTHONPATH"] = str(root / "submarine_push") + os.pathsep + environment.get("PYTHONPATH", "")
    with socket.socket() as check:
        check.bind((HOST, PORT))

    with tempfile.TemporaryFile() as logs:
        emulator = subprocess.Popen(
            [java, "-Duser.language=en", "-jar", str(args.emulator_jar.resolve()),
             "--host", HOST, "--port", str(PORT), "--single_project_mode", "Warning"],
            stdout=logs, stderr=subprocess.STDOUT,
            creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0,
        )
        try:
            deadline = time.monotonic() + 30
            while emulator.poll() is None and time.monotonic() < deadline:
                try:
                    with socket.create_connection((HOST, PORT), timeout=1):
                        break
                except OSError:
                    time.sleep(.2)
            else:
                logs.seek(0)
                print(logs.read().decode(errors="replace"), file=sys.stderr)
                raise RuntimeError("The local RTDB emulator did not start.")
            return subprocess.run(
                [sys.executable, "-B", "-m", "unittest", "discover", "-s", "submarine_push/tests"],
                cwd=root, env=environment, timeout=180, check=False,
            ).returncode
        finally:
            emulator.terminate()
            try:
                emulator.wait(timeout=10)
            except subprocess.TimeoutExpired:
                emulator.kill()
                emulator.wait(timeout=5)


if __name__ == "__main__":
    sys.exit(main())

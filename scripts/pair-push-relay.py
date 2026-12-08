#!/usr/bin/env python3
"""Show a private Submarine Relay v2 pairing QR on the operator's computer."""

import argparse
import base64
import hashlib
import json
import re
import subprocess
import time


ISSUE_TICKET = """set -eu
umask 077
cd /root/submarine_push
temporary=$(mktemp -d)
trap 'rm -f "$temporary"/ticket-*.json; rmdir "$temporary"' EXIT
python3 -B relay_v2.py tickets "$temporary" --count 1 >/dev/null
set -- "$temporary"/ticket-*.json
test "$#" = 1
cat "$1"
"""


def issue_ticket(args):
    ssh = ["ssh", "-o", "StrictHostKeyChecking=yes", "-o", "ConnectTimeout=8"]
    if args.known_hosts:
        ssh.extend(("-o", f'UserKnownHostsFile="{args.known_hosts}"'))
    if args.identity:
        ssh.extend(("-i", args.identity))
    result = subprocess.run(
        [*ssh, args.router, ISSUE_TICKET], stdout=subprocess.PIPE,
        check=True, timeout=100, text=True, encoding="utf-8",
    )
    ticket = json.loads(result.stdout)
    if ticket["descriptor"]["version"] != 2 or ticket["until"] <= time.time_ns() // 1_000_000:
        raise ValueError("Invalid or expired relay ticket")
    return ticket


def ticket_qr(ticket):
    import qrcode

    content = "submarine-push-v2:" + json.dumps(ticket, separators=(",", ":"), ensure_ascii=True)
    if len(content) > 2500:
        raise ValueError("Ticket is too large for a pairing QR")
    code = qrcode.QRCode(error_correction=qrcode.constants.ERROR_CORRECT_L, border=4)
    code.add_data(content)
    code.make(fit=True)
    return code.get_matrix()


def show(window, tk, ticket):
    key = ticket["descriptor"]["relaySigningKey"]
    raw_key = base64.urlsafe_b64decode(key + "=" * (-len(key) % 4))
    fingerprint = hashlib.sha256(raw_key).hexdigest()
    matrix = ticket_qr(ticket)
    window.title("Submarine Push Relay")
    window.resizable(False, False)
    scale = max(2, min(6, (window.winfo_screenheight() - 150) // len(matrix)))
    size = scale * len(matrix)
    canvas = tk.Canvas(window, width=size, height=size, background="white", highlightthickness=0)
    canvas.pack()
    for y, row in enumerate(matrix):
        x = 0
        while x < len(row):
            if not row[x]:
                x += 1
                continue
            start = x
            while x < len(row) and row[x]:
                x += 1
            canvas.create_rectangle(start * scale, y * scale, x * scale, (y + 1) * scale, fill="black", width=0)
    tk.Label(window, text="Отпечаток Relay\n" + fingerprint, justify="center").pack(pady=5)
    tk.Button(window, text="Закрыть", command=window.destroy).pack(pady=8)
    remaining = ticket["until"] - time.time_ns() // 1_000_000
    window.after(max(1, remaining), window.destroy)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("router", help="SSH destination, for example root@192.168.1.1")
    parser.add_argument("--known-hosts")
    parser.add_argument("--identity")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9_][a-zA-Z0-9_.-]*@[a-zA-Z0-9][a-zA-Z0-9.-]*", args.router):
        parser.error("Use user@host for the SSH destination")
    try:
        import tkinter as tk
        import qrcode
    except ImportError:
        parser.exit(1, "Python на компьютере должен поддерживать Tk и пакет qrcode.\n")
    try:
        window = tk.Tk()
        window.withdraw()
        try:
            ticket = issue_ticket(args)
            show(window, tk, ticket)
        except Exception:
            window.destroy()
            raise
        window.deiconify()
        window.mainloop()
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError, tk.TclError):
        parser.exit(1, "Не удалось показать QR. Проверьте SSH и доступность Relay v2.\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

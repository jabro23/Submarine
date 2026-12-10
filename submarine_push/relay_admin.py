#!/usr/bin/env python3
"""Small desktop console for an OpenWrt Submarine Relay."""

import argparse
import datetime
import json
from pathlib import Path
import queue
import re
import subprocess
import threading
import tkinter as tk
from tkinter import messagebox, simpledialog, ttk


DEVICE = re.compile(r"[0-9a-f]{64}")
HOST = re.compile(r"(?:[a-zA-Z0-9_.-]+@)?[a-zA-Z0-9][a-zA-Z0-9_.-]*")
REMOTE = "python3 -B /root/submarine_push/relay_v2.py --quiet"


def ssh_command(host, action, device=None, identity=None, known_hosts=None):
    if not HOST.fullmatch(host) or action not in ("devices", "revoke"):
        raise ValueError("Invalid host or operation")
    if action == "revoke" and not DEVICE.fullmatch(device or ""):
        raise ValueError("Invalid device ID")
    command = ["ssh", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
               "-o", "ConnectTimeout=8"]
    if identity:
        command += ["-i", str(identity)]
    if known_hosts:
        path = Path(known_hosts).as_posix()
        if '"' in path or "\n" in path or "\r" in path:
            raise ValueError("Invalid known-hosts path")
        command += ["-o", f'UserKnownHostsFile="{path}"']
    return command + [host, REMOTE + " " + action + (" " + device if action == "revoke" else "")]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("host", nargs="?", default="root@192.168.24.1")
    parser.add_argument("--identity", type=Path)
    parser.add_argument("--known-hosts", type=Path)
    args = parser.parse_args()
    if not HOST.fullmatch(args.host):
        parser.error("Use an SSH host alias or user@hostname")
    label_file = Path.home() / ".submarine-relay-labels.json"
    try:
        labels = json.loads(label_file.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        labels = {}
    labels = labels if isinstance(labels, dict) else {}
    label_prefix = args.host + "/"
    replies = queue.Queue()
    window = tk.Tk()
    window.title("Submarine Push Relay")
    window.geometry("760x380")
    panel = ttk.Frame(window, padding=12)
    panel.pack(fill="both", expand=True)
    ttk.Label(panel, text=args.host).pack(anchor="w")
    table = ttk.Treeview(panel, columns=("name", "id", "status", "expiry", "wake", "call"),
                         show="headings", selectmode="browse")
    for column, title, width in zip(table["columns"], ("Устройство", "ID", "Статус", "Действует до",
                                                       "Пробуждения", "Звонки"), (155, 110, 100, 145, 105, 75)):
        table.heading(column, text=title)
        table.column(column, width=width)
    table.pack(fill="both", expand=True, pady=8)
    controls = ttk.Frame(panel)
    controls.pack(fill="x")
    status = tk.StringVar(value="Счётчики показывают принятие FCM с момента обновления Relay.")
    ttk.Label(panel, textvariable=status, wraplength=700).pack(anchor="w", pady=(8, 0))

    def request(action="devices", device=None):
        for button in buttons:
            button.state(["disabled"])
        status.set("Подключаемся по SSH…")

        def worker():
            try:
                options = (args.identity, args.known_hosts)
                if action == "revoke":
                    subprocess.run(ssh_command(args.host, action, device, *options), capture_output=True,
                                   check=True, timeout=30)
                result = subprocess.run(ssh_command(args.host, "devices", None, *options),
                                        capture_output=True, check=True, timeout=30)
                rows = json.loads(result.stdout)
                if not isinstance(rows, list) or not all(DEVICE.fullmatch(row["id"]) for row in rows):
                    raise ValueError("Unexpected device list")
                replies.put((rows, action))
            except (OSError, subprocess.SubprocessError, ValueError, TypeError, KeyError):
                replies.put((None, action))

        threading.Thread(target=worker, daemon=True).start()

    def selected():
        return next(iter(table.selection()), None)

    def rename():
        device = selected()
        if not device:
            return
        key = label_prefix + device
        value = simpledialog.askstring("Подпись устройства", "Имя или модель", parent=window,
                                       initialvalue=labels.get(key, ""))
        if value is not None:
            labels[key] = value.strip()[:80]
            try:
                label_file.write_text(json.dumps(labels, ensure_ascii=False), encoding="utf-8")
                table.set(device, "name", labels[key] or "—")
            except OSError:
                status.set("Не удалось сохранить подпись.")

    def revoke():
        device = selected()
        if device and messagebox.askyesno("Отозвать регистрацию",
                                          f"Отключить push для {labels.get(label_prefix+device) or device[:12]}?",
                                          parent=window):
            request("revoke", device)

    buttons = [ttk.Button(controls, text=text, command=action) for text, action in
               (("Обновить", request), ("Подписать устройство", rename), ("Отозвать push", revoke))]
    for button in buttons:
        button.pack(side="left", padx=(0, 8))

    def refresh():
        try:
            rows, action = replies.get_nowait()
        except queue.Empty:
            window.after(100, refresh)
            return
        for button in buttons:
            button.state(["!disabled"])
        if rows is None:
            status.set("Операция не подтверждена. Проверьте SSH, ключ сервера и версию Relay.")
        else:
            table.delete(*table.get_children())
            for row in rows:
                device = row["id"]
                expiry = datetime.datetime.fromtimestamp(row["until"]/1000).strftime("%d.%m %H:%M") if row["until"] else "—"
                state = {"expired":"Истёк", "registered":"Активен", "pending":"Ожидает"}[row["status"]]
                table.insert("", "end", iid=device, values=(labels.get(label_prefix+device) or "—",
                             device[:12], state, expiry, row["wake"], row["call"]))
            status.set("Регистрация отозвана." if action == "revoke" else
                       f"Устройств в Relay: {len(rows)}. Счётчики отражают приём FCM, а не доставку на телефон.")
        window.after(100, refresh)

    request()
    window.after(100, refresh)
    window.mainloop()


if __name__ == "__main__":
    main()

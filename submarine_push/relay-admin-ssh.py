#!/usr/bin/env python3
"""Restricted entry point for Dropbear-authorized management keys."""

import os
import re
import sys


def relay_arguments(command):
    if command in ("status", "devices"):
        return [command]
    if re.fullmatch(r"(?:revoke|test-push|device-info) [a-f0-9]{64}", command):
        return command.split(" ")
    if re.fullmatch(r"(?:approve|reject) [a-f0-9]{32}|mode (?:automatic|manual|first-time)", command):
        return command.split(" ")
    if re.fullmatch(r"approve-batch(?: [a-f0-9]{32}){2,8}", command):
        return command.split(" ")
    if re.fullmatch(r"(?:allow-enrollment|deny-enrollment|unblock) [a-f0-9]{64}", command):
        return command.split(" ")
    raise ValueError("Invalid management command")


if __name__ == "__main__":
    try:
        arguments = relay_arguments(os.environ.get("SSH_ORIGINAL_COMMAND", ""))
    except ValueError:
        sys.exit("Relay management command denied")
    os.execv("/usr/bin/python3", ["python3", "-B", "/root/submarine_push/relay_v2.py", "--quiet", *arguments])

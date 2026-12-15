#!/usr/bin/env python3
"""Provision the two test slots in the debug app over USB."""

import argparse
import getpass
import http.client
import json
import re
import subprocess
from pathlib import Path
from urllib.parse import urlsplit


def upload(slot, data):
    # Only fixed slot names reach the device shell. Stream file bytes over stdin.
    if slot not in ("reference.mkv", "remux.mkv", "session"):
        raise ValueError("Unknown clip slot")
    command = (
        f"mkdir -p files && cat > files/{slot}.part && "
        f"mv files/{slot}.part files/{slot}"
    )
    adb = ["adb", "shell", "-T", f"run-as dev.jellyfinvr sh -c '{command}'"]
    if isinstance(data, bytes):
        subprocess.run(adb, input=data, check=True)
    else:
        subprocess.run(adb, stdin=data, check=True)


def session(server, username, reference, remux):
    url = urlsplit(server)
    if (url.scheme != "https" or not url.hostname or url.username is not None
            or url.query or url.fragment or any(c.isspace() for c in server)):
        raise ValueError("Enter the HTTPS server base URL without credentials or query")
    for item in (reference, remux):
        if not re.fullmatch("[0-9a-fA-F]{32}", item.replace("-", "")):
            raise ValueError("Use the Jellyfin item ID for each clip")
    client = http.client.HTTPSConnection(url.hostname, url.port, timeout=20)
    try:
        client.request("POST", url.path.rstrip("/") + "/Users/AuthenticateByName",
                       json.dumps({"Username": username, "Pw": getpass.getpass("Jellyfin password: ")}),
                       {"Content-Type": "application/json",
                        "Authorization": 'MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="quest-spike", Version="0.1"'})
        response = client.getresponse()
        if response.status != 200:
            raise SystemExit(f"Sign-in failed (HTTP {response.status})")
        token = json.load(response)["AccessToken"]
        return "\n".join([server, reference, remux, token]).encode()
    finally:
        client.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    local = commands.add_parser("local")
    local.add_argument("slot", choices=["reference", "remux"])
    local.add_argument("file", type=Path)
    remote = commands.add_parser("server")
    for key in ("url", "username", "reference_id", "remux_id"):
        remote.add_argument(key)
    commands.add_parser("forget")
    args = parser.parse_args()
    if args.action == "local":
        with args.file.open("rb") as source:
            upload(args.slot + ".mkv", source)
    elif args.action == "server":
        upload("session", session(args.url, args.username, args.reference_id, args.remux_id))
    else:
        subprocess.run(["adb", "shell", "run-as", "dev.jellyfinvr", "rm", "-f",
                        "files/session", "files/session.part"], check=True)


if __name__ == "__main__":
    main()

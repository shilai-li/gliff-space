#!/usr/bin/env bash
# Quick Pairing helper for Gliff Space on Omarchy / Hyprland.
#
# Creates a dedicated Ed25519 SSH key (added to ~/.ssh/authorized_keys), detects your host IP
# and Wake-on-LAN MAC address, prints a copy-pasteable `gliffpair://v1/...` code (and optional
# terminal QR code), and runs a one-shot 6-digit PIN LAN pairing server (auto-discovered via
# `_gliffpair._tcp.` when avahi-publish is installed) that exits after a single successful pair
# or 120 seconds.

set -euo pipefail

SSH_PORT="${GLIFF_SSH_PORT:-22}"
REMOTE_CMD="${GLIFF_REMOTE_CMD:-gliff-server --stdio --headless}"
KEY_PATH="${HOME}/.ssh/gliff_space_ed25519"
TIMEOUT_SEC="${GLIFF_PAIR_TIMEOUT:-120}"

mkdir -p "${HOME}/.ssh"
chmod 700 "${HOME}/.ssh"

if [ ! -f "${KEY_PATH}" ]; then
    ssh-keygen -t ed25519 -N "" -C "gliff-space@$(hostname -s)" -f "${KEY_PATH}" >/dev/null
fi

PUB_KEY="$(cat "${KEY_PATH}.pub")"
AUTH_KEYS="${HOME}/.ssh/authorized_keys"
touch "${AUTH_KEYS}"
chmod 600 "${AUTH_KEYS}"
if ! grep -Fqx "${PUB_KEY}" "${AUTH_KEYS}"; then
    printf '\n%s\n' "${PUB_KEY}" >> "${AUTH_KEYS}"
fi

# Detect active LAN IPv4 address (preferring default route interface)
DEFAULT_IFACE="$(ip route show default 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="dev"){print $(i+1); exit}}')"
HOST_IP="${GLIFF_HOST_IP:-}"
if [ -z "${HOST_IP}" ] && [ -n "${DEFAULT_IFACE}" ]; then
    HOST_IP="$(ip -4 addr show dev "${DEFAULT_IFACE}" 2>/dev/null | awk '/inet /{print $2; exit}' | cut -d/ -f1)"
fi
if [ -z "${HOST_IP}" ]; then
    HOST_IP="$(hostname -I 2>/dev/null | awk '{print $1}')"
fi
if [ -z "${HOST_IP}" ]; then
    echo "Error: Could not detect LAN IPv4 address. Set GLIFF_HOST_IP=<ip> and retry." >&2
    exit 1
fi

HOST_MAC=""
if [ -n "${DEFAULT_IFACE}" ] && [ -r "/sys/class/net/${DEFAULT_IFACE}/address" ]; then
    HOST_MAC="$(tr '[:lower:]' '[:upper:]' < "/sys/class/net/${DEFAULT_IFACE}/address" | tr -d '[:space:]')"
fi

HOST_NAME="$(hostname -s 2>/dev/null || hostname)"
USER_NAME="$(id -un)"

export HOST_NAME HOST_IP SSH_PORT USER_NAME REMOTE_CMD HOST_MAC KEY_PATH TIMEOUT_SEC

python3 - <<'PY'
import base64
import hmac
import http.server
import json
import os
import secrets
import shutil
import socketserver
import subprocess
import sys
import threading
import urllib.parse
import zlib

with open(os.environ["KEY_PATH"], "r", encoding="utf-8") as f:
    private_key_pem = f.read().strip()

payload_dict = {
    "name": os.environ["HOST_NAME"],
    "host": os.environ["HOST_IP"],
    "port": int(os.environ["SSH_PORT"]),
    "user": os.environ["USER_NAME"],
    "cmd": os.environ["REMOTE_CMD"],
    "mac": os.environ["HOST_MAC"],
    "key": private_key_pem,
}
payload_json = json.dumps(payload_dict, separators=(",", ":")).encode("utf-8")
compressed = zlib.compress(payload_json, level=9)
token = "gliffpair://v1/" + base64.urlsafe_b64encode(compressed).decode("ascii").rstrip("=")

pin = f"{secrets.randbelow(1_000_000):06d}"
timeout_sec = int(os.environ["TIMEOUT_SEC"])
paired_event = threading.Event()
wrong_attempts = 0
max_attempts = 5


class PairHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_GET(self):
        global wrong_attempts
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path != "/pair":
            self.send_response(404)
            self.end_headers()
            return
        if paired_event.is_set() or wrong_attempts >= max_attempts:
            self.send_response(410)
            self.end_headers()
            return
        qs = urllib.parse.parse_qs(parsed.query)
        supplied = (qs.get("pin") or [""])[0].strip()
        if not hmac.compare_digest(supplied, pin):
            wrong_attempts += 1
            self.send_response(403)
            self.end_headers()
            if wrong_attempts >= max_attempts:
                print("\nToo many wrong PIN attempts — closing pairing server.", flush=True)
                paired_event.set()
            return

        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload_json)))
        self.end_headers()
        self.wfile.write(payload_json)
        print("\nPaired successfully with Gliff Space! Closing one-shot server.", flush=True)
        paired_event.set()


class ReusableTcpServer(socketserver.TCPServer):
    allow_reuse_address = True


server = ReusableTcpServer(("0.0.0.0", 0), PairHandler)
pair_port = server.server_address[1]

avahi_proc = None
if shutil.which("avahi-publish-service"):
    try:
        avahi_proc = subprocess.Popen(
            [
                "avahi-publish-service",
                os.environ["HOST_NAME"],
                "_gliffpair._tcp",
                str(pair_port),
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
    except OSError:
        avahi_proc = None

print("============================================================")
print("  Gliff Space — Quick Pair for Omarchy")
print("============================================================")
print(f"  Host:      {os.environ['HOST_NAME']} ({os.environ['USER_NAME']}@{os.environ['HOST_IP']}:{os.environ['SSH_PORT']})")
if os.environ["HOST_MAC"]:
    print(f"  WoL MAC:   {os.environ['HOST_MAC']}")
print()
print("  Option 1 (Fastest — LAN 6-Digit PIN in Gliff Space -> Quick Pair):")
print(f"    Endpoint:  {os.environ['HOST_IP']}:{pair_port}")
print(f"    PIN:       {pin[:3]} {pin[3:]}")
if avahi_proc:
    print("    (Broadcasted on LAN — tap this host under Quick Pair on PICO)")
print()
print("  Option 2 (Paste code — works over Tailscale too):")
print(f"    {token}")
print("============================================================")

if shutil.which("qrencode"):
    print()
    subprocess.run(["qrencode", "-t", "ANSIUTF8", token], check=False)

print(f"\nWaiting up to {timeout_sec}s for Gliff Space to pair (Ctrl+C to cancel)...", flush=True)

thread = threading.Thread(target=server.serve_forever, daemon=True)
thread.start()
try:
    paired_event.wait(timeout=timeout_sec)
except KeyboardInterrupt:
    print("\nCancelled.")
finally:
    server.shutdown()
    server.server_close()
    if avahi_proc is not None:
        avahi_proc.terminate()
        try:
            avahi_proc.wait(timeout=2)
        except subprocess.TimeoutExpired:
            avahi_proc.kill()
PY

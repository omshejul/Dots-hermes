"""Receipt-only Instagram messaging webhook behind Caddy."""

import hmac
import json
import os
import re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit


PATH = "/webhooks/instagram"
VERIFY_TOKEN = os.environ["IG_VERIFY_TOKEN"].encode()
APP_SECRET = os.environ["IG_APP_SECRET"].encode()
ACCOUNT_ID = os.environ["IG_ACCOUNT_ID"]
SENDERS = [value.strip() for value in os.getenv("IG_SENDERS", "").split(",") if value.strip()]
PAIRING = os.getenv("IG_PAIRING") == "1"

if not VERIFY_TOKEN or not APP_SECRET or not ACCOUNT_ID.isdecimal():
    raise ValueError("Missing webhook credentials or invalid Instagram account ID")
if len(SENDERS) > 2 or any(not re.fullmatch("[0-9a-f]{64}", value) for value in SENDERS):
    raise ValueError("IG_SENDERS must contain up to two comma-separated sender fingerprints")


def record_reels(event):
    if event.get("object") != "instagram":
        return
    for entry in event.get("entry", []):
        if entry.get("id") != ACCOUNT_ID:
            continue
        for item in entry.get("messaging", []):
            if item.get("recipient", {}).get("id") != ACCOUNT_ID:
                continue
            message = item.get("message", {})
            if message.get("is_echo") or not any(
                attachment.get("type") == "ig_reel" for attachment in message.get("attachments", [])
            ):
                continue
            sender = item.get("sender", {}).get("id")
            if not isinstance(sender, str) or not sender.isdecimal():
                continue
            fingerprint = hmac.digest(VERIFY_TOKEN, sender.encode(), "sha256").hex()
            if fingerprint in SENDERS:
                print(f"Instagram reel received sender={SENDERS.index(fingerprint) + 1}", flush=True)
            elif PAIRING:
                print(f"Instagram reel pairing fingerprint={fingerprint}", flush=True)


class Webhook(BaseHTTPRequestHandler):
    timeout = 10

    def log_message(self, *args):
        # The verification request URL contains a secret.
        pass

    def reply(self, status, body=b""):
        self.send_response(status)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        url = urlsplit(self.path)
        if url.path != PATH:
            return self.reply(404)
        query = parse_qs(url.query)
        token = query.get("hub.verify_token", [""])[0].encode()
        if query.get("hub.mode") != ["subscribe"] or not hmac.compare_digest(token, VERIFY_TOKEN):
            return self.reply(403)
        if "hub.challenge" not in query:
            return self.reply(400)
        self.reply(200, query["hub.challenge"][0].encode())

    def do_POST(self):
        if urlsplit(self.path).path != PATH:
            return self.reply(404)
        try:
            size = int(self.headers.get("Content-Length", ""))
        except ValueError:
            return self.reply(411)
        if not 0 < size <= 1024 * 1024:
            return self.reply(413)
        body = self.rfile.read(size)
        signature = self.headers.get("X-Hub-Signature-256", "").encode()
        expected = "sha256=" + hmac.digest(APP_SECRET, body, "sha256").hex()
        if not hmac.compare_digest(signature, expected.encode()):
            return self.reply(403)
        try:
            record_reels(json.loads(body))
        except (ValueError, AttributeError, TypeError, RecursionError):
            return self.reply(400)
        self.reply(200)


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 8796), Webhook) as server:
        server.serve_forever()

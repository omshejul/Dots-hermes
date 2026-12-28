"""Read-only web viewer for saved Menaka chats, reachable only through SSH.

With --stay it is a service shared by Tailscale with the devices in devices.json. Otherwise it runs
while the SSH command that started it is open, on a localhost port the same command forwards. Other
accounts on the server can reach either port, so no chat is served without the key. See README.md.
"""
import argparse
from contextlib import closing
import fcntl
import hashlib
import hmac
import html
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import sys
import threading
import time
from urllib import request
from urllib.parse import parse_qs, unquote, urlsplit

HERE = Path(__file__).resolve().parent
LOCAL = re.compile(r"(?:localhost|127\.0\.0\.1)(?::\d{1,5})?")
TYPES = {".html": "text/html; charset=utf-8", ".js": "text/javascript; charset=utf-8", ".css": "text/css; charset=utf-8",
         ".png": "image/png", ".woff2": "font/woff2", ".woff": "font/woff", ".ttf": "font/ttf"}
# Everything else downloads, so a saved HTML or SVG file never runs as this page.
INLINE = re.compile(r"(?:image/(?:png|jpeg|gif|webp)|audio/[\w.+-]+|video/[\w.+-]+)")
KINDS = {"text", "reaction", "image", "video", "audio", "reel", "post", "story", "share"}
POST = re.compile(r"https://(?:www\.)?instagram\.com/(?:[\w.]+/)?(reel|reels|p|tv)/([\w-]{5,64})/?(?:[?#].*)?")
CDN = re.compile(r"https://(?:[\w-]+\.)+(?:cdninstagram\.com|fbcdn\.net)/[^\s\\]+")
PREVIEWS = (("embed/", r'class="EmbeddedMediaImage"[^>]+src="([^"]+)"'), ("", r'<meta[^>]+og:image"[^>]+content="([^"]+)"'))
PREVIEW_LIMIT = 8 * 1024 * 1024
fetching, missed = threading.Lock(), {}
CSP = ("default-src 'self'; img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self'; "
       "style-src 'self' 'unsafe-inline'; script-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")


def query(path, sql, args=()):
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True, timeout=2)) as db:
        db.execute("PRAGMA query_only=ON")
        return db.execute(sql, args).fetchall()


def newest(rows, limit):
    return rows[:limit][::-1], len(rows) > limit


def app_page(home, limit):
    rows, more = newest(query(home / "platforms/dots/history.db",
                              "SELECT data FROM events WHERE chat='owner' ORDER BY seq DESC LIMIT ?", (limit + 1,)), limit)
    return {"events": [json.loads(data) for data, in rows], "more": more}


def instagram_message(row):
    """Split what instagram_bridge.save_incoming joined: kind, then words or emoji, then the caption."""
    ident, direction, text, url, ts = row
    text = text or ""
    message = dict(id=ident, role="user" if direction == "in" else "agent", ts=ts * 1000, kind="text", text=text,
                   caption="", url=url or "")
    if direction == "in":
        body, _, message["caption"] = text.partition("\nCaption: ")
        kind, _, rest = body.partition("\n")
        if kind in KINDS:
            message.update(kind=kind, text=rest)
    elif ident.startswith("reaction-"):
        message["kind"] = "reaction"
    return message


def instagram_page(home, role, limit):
    rows, more = newest(query(home / "instagram.db", """SELECT id,direction,text,url,ts FROM messages
        WHERE role=? AND direction IN ('in','out') ORDER BY ts DESC, rowid DESC LIMIT ?""", (role, limit + 1)), limit)
    return {"messages": [instagram_message(row) for row in rows], "more": more}


def stored_file(home, ident):
    """The attachment behind one owner message, confined to the plugin's two folders."""
    rows = query(home / "platforms/dots/history.db",
                 "SELECT data FROM events WHERE id=? AND chat='owner' ORDER BY seq DESC LIMIT 1", (ident,))
    event = json.loads(rows[0][0]) if rows else {}
    for key, name in (("audio", "voice"), ("file", "files")):
        if event.get(key):
            folder = home / "platforms/dots" / name
            path = folder / str(event[key])
            if path.parent == folder and path.is_file() and not path.is_symlink():
                return path, str(event.get("mime") or "")
    return None


def fetch(url):
    # A plain client with no cookies or account. Browser names get a page without the preview.
    with request.urlopen(request.Request(url, headers={"User-Agent": "curl/8.5.0"}), timeout=10) as response:
        return response.read(PREVIEW_LIMIT + 1)


def preview(home, role, ident, folder):
    """The public preview picture of a post this chat already contains, fetched once and kept."""
    rows = query(home / "instagram.db", "SELECT url FROM messages WHERE role=? AND id=? AND direction='in'", (role, ident))
    post = POST.fullmatch(rows[0][0] or "") if rows else None
    if not post:
        return None
    kind, code = post[1].replace("reels", "reel"), post[2]
    saved = folder / f"{code}.jpg"
    with fetching:  # One request to Instagram at a time.
        if saved.is_file():
            return saved.read_bytes()
        if time.monotonic() < missed.get(code, 0):
            return None
        for suffix, pattern in PREVIEWS:
            try:
                page = fetch(f"https://www.instagram.com/{kind}/{code}/{suffix}").decode("utf-8", "replace")
                found = re.search(pattern, page)
                url = html.unescape(found[1]) if found else ""
                picture = fetch(url) if CDN.fullmatch(url) else b""
            except OSError:
                continue
            if picture.startswith(b"\xff\xd8\xff") and len(picture) <= PREVIEW_LIMIT:
                folder.mkdir(exist_ok=True)
                part = saved.with_suffix(".part")
                part.write_bytes(picture)
                part.replace(saved)
                return picture
        missed[code] = time.monotonic() + 600
    return None


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 60
    home = site = key = None
    remote, devices, stay = "", {}, False

    def log_message(self, *_):
        pass

    def answer(self, status, body=b"", kind="text/plain; charset=utf-8", **headers):
        self.send_response(status)
        for name, value in {"Content-Type": kind, "Content-Length": str(len(body)), "Content-Security-Policy": CSP,
                            "Cache-Control": "no-store", "Referrer-Policy": "no-referrer", "X-Content-Type-Options": "nosniff",
                            "Cross-Origin-Resource-Policy": "same-origin", **headers}.items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(body)

    def json(self, value):
        body = json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode()
        tag = hashlib.sha256(body).hexdigest()[:32]
        if self.headers.get("X-Seen") == tag:
            return self.answer(204)
        self.answer(200, body, "application/json", **{"X-Version": tag})

    def known(self, value):
        return hmac.compare_digest(value.encode(), self.key.encode())

    def allowed(self):
        """Localhost, or a listed device. Tailscale sets X-Forwarded-For itself and drops any sent value."""
        host = self.headers.get("Host") or ""
        if self.remote and host == self.remote:
            return self.headers.get_all("X-Forwarded-For", []) in [[ip] for ip in self.devices]
        # Another website could otherwise point its own name at the forwarded port.
        return not self.stay and bool(LOCAL.fullmatch(host)) and "X-Forwarded-For" not in self.headers

    def do_GET(self):
        if not self.allowed():
            return self.answer(403, b"This device is not allowed")
        url = urlsplit(self.path)
        path = unquote(url.path)
        if path == "/open" and self.known(url.query):
            # Browsers send cookies to every port on a host. This path keeps the key away from the other sites there.
            secure = "; Secure" if self.stay else ""
            return self.answer(303, Location="/", **{
                "Set-Cookie": f"menaka_viewer={self.key}; Path=/chats/; Max-Age=31536000; HttpOnly; SameSite=Lax{secure}"})
        # Card frames have no origin and load this script. The pages themselves hold no chats.
        frame = path == "/menaka-preview.js"
        private = path.startswith("/chats/")
        if private and not any(self.known(part.strip().removeprefix("menaka_viewer=")) for part in (self.headers.get("Cookie") or "").split(";")):
            return self.answer(403, b"Open your private link again")
        path = path.removeprefix("/chats") if private else path
        try:
            if private and path.startswith("/api/"):
                args = parse_qs(url.query)
                limit = min(max(int(args.get("limit", ["200"])[0]), 1), 1_000_000)
                if path == "/api/app":
                    return self.json(app_page(self.home, limit))
                role = path.removeprefix("/api/instagram/")
                if role in ("owner", "friend"):
                    return self.json(instagram_page(self.home, role, limit))
            elif private and path.startswith("/preview/"):
                role, _, ident = path.removeprefix("/preview/").partition("/")
                if picture := preview(self.home, role, ident, HERE / "previews"):
                    return self.answer(200, picture, "image/jpeg", **{"Cache-Control": "private, max-age=86400"})
            elif private and path.startswith("/file/"):
                if found := stored_file(self.home, path.removeprefix("/file/")):
                    file, mime = found
                    if INLINE.fullmatch(mime):
                        return self.answer(200, file.read_bytes(), mime)
                    return self.answer(200, file.read_bytes(), "application/octet-stream",
                                       **{"Content-Disposition": "attachment"})
            elif not private and path != "/open":
                file = self.site / ("index.html" if path in ("/", "/instagram") else path.lstrip("/"))
                if file.suffix in TYPES and file.is_file() and file.resolve().is_relative_to(self.site):
                    return self.answer(200, file.read_bytes(), TYPES[file.suffix],
                                       **{"Cross-Origin-Resource-Policy": "cross-origin" if frame else "same-origin"})
        except (sqlite3.Error, OSError):
            return self.answer(503, b"Saved chats are unavailable right now")
        except ValueError:
            return self.answer(400, b"Bad request")
        self.answer(404, b"Not found")


class Server(ThreadingHTTPServer):
    def handle_error(self, *_):
        pass  # A closed tab drops its connection mid-reply.


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--home", type=Path, default=Path.home() / ".hermes")
    parser.add_argument("--site", type=Path, default=HERE / "site")
    parser.add_argument("--port", type=int, default=8130)
    parser.add_argument("--stay", action="store_true", help="run as a service for the devices in devices.json")
    args = parser.parse_args()
    os.umask(0o077)

    def stop_with_ssh():
        try:
            while os.read(0, 4096):
                pass
        except OSError:
            pass  # The terminal went away.
        os._exit(0)

    saved = HERE / "key"
    if not saved.is_file():
        saved.write_text(secrets.token_urlsafe(24))
    Handler.key = saved.read_text()
    if not args.stay:
        print(f"Open http://localhost:{args.port}/open?{Handler.key}\nPress Ctrl+C here to close the viewer.", flush=True)

    settings = HERE / "devices.json"
    if settings.is_file():
        settings = json.loads(settings.read_text())
        Handler.remote, Handler.devices = settings["host"], settings["devices"]
    Handler.stay = args.stay
    if args.stay and not (Handler.remote and Handler.devices):
        sys.exit("devices.json is missing")

    if not args.stay:
        threading.Thread(target=stop_with_ssh, daemon=True).start()
    lock = open(HERE / f"{args.port}.lock", "w")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        if args.stay:
            sys.exit("Already running")
        print("Already open from another terminal. The link works in both.", flush=True)
        fcntl.flock(lock, fcntl.LOCK_EX)
    Handler.home, Handler.site = args.home.resolve(), args.site.resolve()
    with Server(("127.0.0.1", args.port), Handler) as server:
        server.serve_forever()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(0)

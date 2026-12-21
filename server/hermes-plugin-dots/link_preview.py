"""Read-only, requester-local HTTPS unfurls. No browser, chat events or agent tools."""

import asyncio
import base64
from collections import OrderedDict, deque
from html.parser import HTMLParser
import io
import ipaddress
import re
import socket
import time

import aiohttp
from yarl import URL


PAGE_BYTES = 256 * 1024
IMAGE_BYTES = 1024 * 1024
THUMB_BYTES = 48 * 1024
DEADLINE = 8
GLOBAL_IPV6 = ipaddress.ip_network("2000::/3")
AZURE_WIRE_SERVER = ipaddress.ip_address("168.63.129.16")
DOMAIN = re.compile(r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{1,62}")
SECRET = re.compile(r"(?:^|[-_])(token|key|apikey|password|passwd|secret|auth|authorization|signature|sig|code)$", re.I)


def checked(value: str) -> URL:
    if not 1 <= len(value) <= 2048 or re.search(r"[\s\\\x00-\x1f\x7f-\x9f\ud800-\udfff]", value):
        raise ValueError
    url = URL(value)
    host = url.raw_host or ""
    # Domain names only. Literal addresses bypass aiohttp's resolver.
    if (url.scheme != "https" or url.port != 443 or url.raw_user is not None or url.raw_password is not None
            or "@" in value.split("://", 1)[-1].split("/", 1)[0] or len(host) > 253
            or not DOMAIN.fullmatch(host) or host.endswith((".localhost", ".local", ".internal", ".home.arpa", ".onion"))
            or any(SECRET.search(name) for name in url.query)):
        raise ValueError
    return url.with_fragment(None)


class PublicResolver(aiohttp.ThreadedResolver):
    """Pin the actual connection to the vetted DNS answers. TLS still verifies the URL host."""

    async def resolve(self, host, port=0, family=socket.AF_UNSPEC):
        answers = await super().resolve(host + ".", port, family)  # no search suffix
        for record in answers:
            ip = ipaddress.ip_address(record["host"])
            if (not ip.is_global or ip.is_multicast or ip.is_reserved or ip.is_loopback or ip.is_link_local
                    or ip == AZURE_WIRE_SERVER
                    or (ip.version == 6 and (ip not in GLOBAL_IPV6
                        or ip.sixtofour or ip.teredo or ip.scope_id))):
                raise OSError("Non-public address")
            record["hostname"] = host
        return answers


async def download(client, url, *, image=False):
    rasters = ("image/jpeg", "image/png", "image/webp")
    types = rasters if image else ("text/html", "application/xhtml+xml", *rasters)
    for _ in range(4):
        async with client.get(url, allow_redirects=False, headers={"Accept": ", ".join(types)}) as response:
            if response.status in (301, 302, 303, 307, 308):
                url = checked(str(url.join(URL(response.headers["Location"]))))
                continue
            if (response.status != 200 or response.content_type not in types
                    or response.headers.get("Content-Encoding", "identity").lower() != "identity"):
                raise ValueError
            raster = response.content_type in rasters
            limit = IMAGE_BYTES if raster else PAGE_BYTES
            data = bytearray()
            async for chunk in response.content.iter_chunked(16384):
                data += chunk
                if len(data) > limit:
                    if raster:
                        raise ValueError
                    break  # a partial head is sufficient, never download the rest of the page
            return url, bytes(data[:limit]), raster
    raise ValueError


class EndHead(Exception):
    pass


class Head(HTMLParser):
    def __init__(self):
        super().__init__()
        self.meta = {}
        self.title = []
        self.in_title = False

    def handle_starttag(self, tag, attrs):
        if tag == "body":
            raise EndHead
        elif tag == "title":
            self.in_title = True
        elif tag == "meta":
            fields = dict(attrs)
            name = (fields.get("property") or fields.get("name") or "").strip().lower()
            value = (fields.get("content") or "").strip()
            if value:
                self.meta.setdefault(name, value)

    def handle_data(self, data):
        if self.in_title:
            self.title.append(data)

    def handle_endtag(self, tag):
        if tag == "title":
            self.in_title = False
        elif tag == "head":
            raise EndHead

    def first(self, *names):
        return next((self.meta[k] for k in names if k in self.meta), "")


def clean(value, limit):
    value = re.sub(r"[\x00-\x08\x0e-\x1f\x7f\u202a-\u202e\u2066-\u2069]", "", value)
    return " ".join(value.split())[:limit]


def metadata(data):
    head = Head()
    try:
        head.feed(data.decode("utf-8", "replace"))
    except EndHead:
        pass
    title = clean(head.first("og:title", "twitter:title") or "".join(head.title), 180)
    description = clean(head.first("og:description", "twitter:description", "description"), 320)
    image = head.first("og:image:secure_url", "og:image", "og:image:url", "twitter:image", "twitter:image:src")
    return title, description, image


def thumbnail(data):
    from PIL import Image
    # Decode only small still rasters. Re-encode pixels alone, without EXIF, scripts or remote URLs.
    with Image.open(io.BytesIO(data), formats=("JPEG", "PNG", "WEBP")) as image:
        if image.width * image.height > 6_000_000 or max(image.size) > 4096 or getattr(image, "is_animated", False):
            raise ValueError
        image.thumbnail((256, 256))
        out = io.BytesIO()
        image.convert("RGB").save(out, format="JPEG", quality=75)
        if out.tell() > THUMB_BYTES:
            raise ValueError
        return "data:image/jpeg;base64," + base64.b64encode(out.getvalue()).decode("ascii")


async def fetch(url):
    async with aiohttp.ClientSession(
        connector=aiohttp.TCPConnector(resolver=PublicResolver(), use_dns_cache=False, force_close=True),
        timeout=aiohttp.ClientTimeout(total=4, connect=3), cookie_jar=aiohttp.DummyCookieJar(),
        headers={"Accept-Encoding": "identity", "User-Agent": "Menaka-LinkPreview/1.0"},
        trust_env=False, auto_decompress=False,
    ) as client:
        page, data, direct = await download(client, url)
        if direct:
            return dict(title="", description="", image=await asyncio.to_thread(thumbnail, data))
        title, description, image = await asyncio.to_thread(metadata, data)
        raster = ""
        if image and len(image) <= 2048:
            try:
                target = checked(str(page.join(URL(image))))
                async with asyncio.timeout(2.5):
                    _, raw, _ = await download(client, target, image=True)
                    raster = await asyncio.to_thread(thumbnail, raw)
            except Exception:
                pass  # an unavailable or malformed thumbnail must not hide a valid citation
        if not (title or description or raster):
            raise ValueError
        return dict(title=title, description=description, image=raster)


class LinkPreviews:
    """One owner per gateway. Share the budget across paired browsers and phones."""

    def __init__(self):
        self.cache = OrderedDict()
        self.started = deque()
        self.jobs = {}
        self.replies = set()

    async def lookup(self, url):
        try:
            async with asyncio.timeout(DEADLINE):
                result = await fetch(url)
        except Exception:
            result = {"error": "unavailable"}
        finally:
            self.jobs.pop(url, None)
        self.cache[url] = (time.monotonic() + (60 if "error" in result else 3600), result)
        if len(self.cache) > 64:
            self.cache.popitem(last=False)
        return result

    async def request(self, frame, ws, push):
        ref, raw = frame.get("ref"), frame.get("url")
        if (not isinstance(ref, str) or not 1 <= len(ref) <= 128 or not isinstance(raw, str)
                or len(raw) > 2048 or re.search(r"[\ud800-\udfff]", ref + raw)):
            return  # never echo an oversized or invalid envelope
        reply = dict(type="link_preview", ref=ref, url=raw)
        failure = dict(reply, error="unavailable")
        now = time.monotonic()
        while self.started and self.started[0] <= now - 60:
            self.started.popleft()
        if len(self.started) >= 30 or len(self.replies) >= 12:
            return await push(failure, ws)
        self.started.append(now)
        try:
            url = checked(raw)
        except (ValueError, UnicodeError):
            return await push(failure, ws)
        expires, cached = self.cache.get(url, (0, None))
        if expires > now:
            self.cache.move_to_end(url)
            return await push({**reply, **cached}, ws)
        if url not in self.jobs:
            if len(self.jobs) >= 4:
                return await push(failure, ws)
            self.jobs[url] = asyncio.create_task(self.lookup(url))
        job = self.jobs[url]

        async def deliver():
            result = await job
            try:
                async with asyncio.timeout(2):
                    await push({**reply, **result}, ws)
            except (OSError, RuntimeError):
                pass

        task = asyncio.create_task(deliver())
        self.replies.add(task)
        task.add_done_callback(self.replies.discard)

    async def close(self):
        tasks = [*self.jobs.values(), *self.replies]
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        self.jobs.clear()

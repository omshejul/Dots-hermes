"""Read-only, requester-local HTTPS unfurls. No browser, chat events or agent tools."""

import asyncio
import base64
from collections import OrderedDict, deque
from contextlib import closing
from dataclasses import dataclass
from html.parser import HTMLParser
import io
import ipaddress
import math
import re
import socket
import sqlite3
import time
from urllib.parse import unquote_plus

import aiohttp
from hermes_constants import get_hermes_home
from yarl import URL


PAGE_BYTES = 256 * 1024
IMAGE_BYTES = 1024 * 1024
THUMB_BYTES = 48 * 1024
DEADLINE = 8
IMAGE_SECONDS = 2.5
IMAGE_FIELDS = ("og:image:secure_url", "og:image", "og:image:url", "twitter:image", "twitter:image:src",
                "itemprop:image", "image_src")
MAPS_HOSTS = {"google.com", "www.google.com", "maps.google.com", "google.co.in", "www.google.co.in", "maps.google.co.in"}
MAPS_FIELDS = {"q", "query", "query_place_id", "destination", "destination_place_id", "daddr"}
MAPS_LOGO = re.compile(r"/(?:branding|logos?|tactile/basepage)/|/[^/]*(?:logo|favicon|pegman|maps_\d+)[^/]*$", re.I)
COORD = r"(-?[0-9]{1,3}(?:\.[0-9]+)?)"
TILE_ZOOM = 15
TILE_TTL = 7 * 86400
TILE_HEADERS = {"Accept": "image/png", "User-Agent": "Menaka/1.0 (+https://github.com/omshejul/Dots-hermes)"}
GLOBAL_IPV6 = ipaddress.ip_network("2000::/3")
AZURE_WIRE_SERVER = ipaddress.ip_address("168.63.129.16")
DOMAIN = re.compile(r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{1,62}")
SECRET = re.compile(r"(?:^|[-_])((?:access|refresh|id|auth)?token|key|apikey|authkey|password|passwd|secret|clientsecret|auth|authorization|session|sessionid|credential|signature|sig|code)$", re.I)


def checked(value: str) -> URL:
    if not 1 <= len(value) <= 2048 or re.search(r"[\s\\\x00-\x1f\x7f-\x9f\ud800-\udfff]", value):
        raise ValueError
    url = URL(value)
    host = url.raw_host or ""
    # Domain names only. Literal addresses bypass aiohttp's resolver.
    if (url.scheme != "https" or url.port != 443 or url.raw_user is not None or url.raw_password is not None
            or "@" in value.split("://", 1)[-1].split("/", 1)[0] or len(host) > 253
            or not DOMAIN.fullmatch(host) or host == "app.t3.codes"
            or host.endswith((".localhost", ".local", ".internal", ".home.arpa", ".onion"))
            or any(SECRET.search(name) for name in url.query)):
        raise ValueError
    return url.with_fragment(None)


def maps_page(url):
    return url.raw_host in MAPS_HOSTS and (
        (url.raw_host.startswith("maps.") and url.raw_path == "/")
        or re.fullmatch(r"/maps(?:/(?:place|dir|search)(?:/.*)?|/)?", url.raw_path)
    )


def maps_redirect(source, page):
    # Only forward place and route fields from the actual vetted page. Never echo
    # arbitrary redirect destinations, tracking parameters or HTML canonical URLs.
    if page == source or not maps_page(page):
        return None
    if (maps_page(source)
            or (source.raw_host == "maps.app.goo.gl" and re.fullmatch(r"/[A-Za-z0-9_-]{5,80}/?", source.raw_path))
            or (source.raw_host == "goo.gl" and re.fullmatch(r"/maps/[A-Za-z0-9_-]{5,80}/?", source.raw_path))):
        return str(page.with_query([(k, v) for k, v in page.query.items() if k in MAPS_FIELDS]))
    return None


def maps_pin(url):
    """Only an explicit destination. A camera, origin or route waypoint is not a pin."""
    if not maps_page(url):
        return None
    parts = url.raw_path.split("/")[2:]
    action = parts[0] if parts else ""
    stops = []
    for part in parts[1:]:
        if part.startswith(("@", "data=")):
            break
        stops.append(unquote_plus(part))
    route = action == "dir" or "destination" in url.query or "daddr" in url.query
    keys = ("destination", "daddr") if route else ("query", "q")
    values = [v for k, v in url.query.items() if k in keys]
    if len(values) > 1:
        return None
    if values:
        label = values[0]
    elif route:
        label = next((s for s in reversed(stops[1:]) if s), "")
    else:
        label = stops[0] if stops else ""
    pair = re.fullmatch(rf"{COORD}, *{COORD}", label.strip())
    if pair:
        lat, lon = map(float, pair.groups())
    elif action == "place" and not route and not values:
        # Only a single place marker, never an arbitrary point from route data.
        markers = [m for part in parts if part.startswith("data=")
                   for m in re.findall(rf"!3d{COORD}!4d{COORD}(?=!|$)", part)]
        if len(markers) != 1:
            return None
        lat, lon = map(float, markers[0])
    else:
        return None
    if -85 <= lat <= 85 and -180 <= lon <= 180:
        return lat, lon


def tile_cache(path, data=None):
    # Persist public tiles across gateway restarts. Never store the link or pin here.
    db_path = get_hermes_home() / "platforms" / "dots" / "osm-tiles.sqlite3"
    with closing(sqlite3.connect(db_path, timeout=0.2)) as db, db:
        db.execute("CREATE TABLE IF NOT EXISTS tiles (path TEXT PRIMARY KEY, expires REAL, png BLOB)")
        now = time.time()
        if data is None:
            row = db.execute("SELECT png FROM tiles WHERE path=? AND expires>?", (path, now)).fetchone()
            if row:
                return row[0]
            db.execute("DELETE FROM tiles WHERE expires<=?", (now,))
            if db.execute("SELECT count(*) FROM tiles").fetchone()[0] >= 1024:
                raise ValueError  # keep all unexpired tiles, do not download more
        else:
            db.execute("INSERT OR REPLACE INTO tiles VALUES (?, ?, ?)", (path, now + TILE_TTL, data))


def tile_image(data):
    from PIL import Image
    with Image.open(io.BytesIO(data), formats=("PNG",)) as tile:
        if tile.size != (256, 256) or getattr(tile, "is_animated", False):
            raise ValueError
        return tile.convert("RGB")


async def map_tile(client, x, y):
    path = f"{TILE_ZOOM}/{x}/{y}.png"
    cached = await asyncio.to_thread(tile_cache, path)
    if cached is not None:
        return await asyncio.to_thread(tile_image, cached)
    url = URL("https://tile.openstreetmap.org/" + path)
    async with client.get(url, allow_redirects=False, headers=TILE_HEADERS) as response:
        if (response.status != 200 or response.content_type != "image/png"
                or response.headers.get("Content-Encoding", "identity").lower() != "identity"):
            raise ValueError
        data = bytearray()
        async for chunk in response.content.iter_chunked(16384):
            data += chunk
            if len(data) > 128 * 1024:
                raise ValueError
    tile = await asyncio.to_thread(tile_image, data)
    await asyncio.to_thread(tile_cache, path, bytes(data))
    return tile


def render_map(tiles):
    from PIL import Image
    canvas = Image.new("RGB", (512, 256))
    for offset, tile in tiles:
        canvas.paste(tile, offset)
    return jpeg(canvas, True)


async def map_image(client, pin):
    # Web Mercator. Only fetch tiles intersecting this crop, at most 3 columns by 2 rows.
    lat, lon = pin
    n = 1 << TILE_ZOOM
    left = round((lon + 180) / 360 * n * 256) - 256
    top = round((1 - math.asinh(math.tan(math.radians(lat))) / math.pi) * n * 128) - 128
    tiles = []
    for y in range(top // 256, (top + 255) // 256 + 1):
        for x in range(left // 256, (left + 511) // 256 + 1):
            tile = await map_tile(client, x % n, y)
            tiles.append(((x * 256 - left, y * 256 - top), tile))
    return await asyncio.to_thread(render_map, tiles)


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


@dataclass
class ImageBudget:
    deadline: float
    remaining: int = IMAGE_BYTES
    requests: int = 4


async def download(client, url, *, image_budget=None):
    rasters = ("image/jpeg", "image/png", "image/webp")
    types = rasters if image_budget else ("text/html", "application/xhtml+xml", *rasters)
    for _ in range(4):
        if image_budget:
            if not image_budget.requests:
                raise ValueError
            image_budget.requests -= 1
        async with client.get(url, allow_redirects=False, headers={"Accept": ", ".join(types)}) as response:
            if response.status in (301, 302, 303, 307, 308):
                url = checked(str(url.join(URL(response.headers["Location"]))))
                continue
            if (response.status != 200 or response.content_type not in types
                    or response.headers.get("Content-Encoding", "identity").lower() != "identity"):
                raise ValueError
            raster = response.content_type in rasters
            limit = IMAGE_BYTES if raster else PAGE_BYTES
            if image_budget and (response.content_length or 0) > image_budget.remaining:
                raise ValueError
            data = bytearray()
            async for chunk in response.content.iter_chunked(16384):
                if image_budget:
                    image_budget.remaining -= len(chunk)
                    if image_budget.remaining < 0:
                        raise ValueError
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
        elif tag in ("meta", "link"):
            fields = dict(attrs)
            if tag == "link":
                if "image_src" not in (fields.get("rel") or "").lower().split():
                    return
                name, value = "image_src", (fields.get("href") or "").strip()
            else:
                name = (fields.get("property") or fields.get("name") or "").strip().lower()
                if not name and (fields.get("itemprop") or "").strip().lower() == "image":
                    name = "itemprop:image"
                value = (fields.get("content") or "").strip()
            if value:
                self.meta.setdefault(name, []).append(value)

    def handle_data(self, data):
        if self.in_title:
            self.title.append(data)

    def handle_endtag(self, tag):
        if tag == "title":
            self.in_title = False
        elif tag == "head":
            raise EndHead

    def first(self, *names):
        return next((self.meta[k][0] for k in names if k in self.meta), "")

    def images(self, page):
        targets = []
        maps = maps_page(page)
        for field in IMAGE_FIELDS:
            for value in self.meta.get(field, ()):
                if len(value) > 2048:
                    continue
                try:
                    target = checked(str(page.join(URL(value))))
                except ValueError:
                    continue
                if maps and MAPS_LOGO.search(target.path):
                    continue
                if target != page and target not in targets:
                    targets.append(target)
                    if len(targets) == 3:
                        return targets
        return targets


def clean(value, limit):
    value = re.sub(r"[\x00-\x08\x0e-\x1f\x7f\u202a-\u202e\u2066-\u2069]", "", value)
    return " ".join(value.split())[:limit]


def metadata(data, page):
    head = Head()
    try:
        head.feed(data.decode("utf-8", "replace"))
    except EndHead:
        pass
    title = clean(head.first("og:title", "twitter:title") or "".join(head.title), 180)
    description = clean(head.first("og:description", "twitter:description", "description"), 320)
    return title, description, head.images(page)


def thumbnail(data, large_image=False):
    from PIL import Image
    # Decode only small still rasters. Re-encode pixels alone, without EXIF, scripts or remote URLs.
    with Image.open(io.BytesIO(data), formats=("JPEG", "PNG", "WEBP")) as image:
        if image.width * image.height > 6_000_000 or max(image.size) > 4096 or getattr(image, "is_animated", False):
            raise ValueError
        return jpeg(image, large_image)


def jpeg(image, large_image):
    for size in ((560, 256) if large_image else (256,)):
        image.thumbnail((size, size))
        out = io.BytesIO()
        image.convert("RGB").save(out, format="JPEG", quality=75)
        if out.tell() <= THUMB_BYTES:
            return "data:image/jpeg;base64," + base64.b64encode(out.getvalue()).decode("ascii")
    raise ValueError


async def fetch(url, large_image=False, include_map=False):
    loop = asyncio.get_running_loop()
    deadline = loop.time() + DEADLINE
    async with aiohttp.ClientSession(
        connector=aiohttp.TCPConnector(resolver=PublicResolver(), use_dns_cache=False, force_close=True),
        timeout=aiohttp.ClientTimeout(total=4, connect=3), cookie_jar=aiohttp.DummyCookieJar(),
        headers={"Accept-Encoding": "identity", "User-Agent": "Menaka-LinkPreview/1.0"},
        trust_env=False, auto_decompress=False,
    ) as client:
        explicit = maps_pin(url) if include_map and large_image else None
        try:
            async with asyncio.timeout(4 if explicit else DEADLINE):
                page, data, direct = await download(client, url)
        except (ValueError, KeyError, OSError, TimeoutError, aiohttp.ClientError):
            # A Maps consent page or a redirect loop cannot erase a pin in the original URL.
            if not explicit:
                raise
            page, data, direct = url, b"", False
        if direct:
            return dict(title="", description="", image=await asyncio.to_thread(thumbnail, data, large_image))
        title, description, images = await asyncio.to_thread(metadata, data, page)
        resolved = maps_redirect(url, page)
        raster = ""
        # Reserve time to return the text even when redirects consumed most of the deadline.
        budget = ImageBudget(min(deadline - 0.1, loop.time() + IMAGE_SECONDS))
        for i, target in enumerate(images):
            remaining = budget.deadline - loop.time()
            if remaining <= 0 or budget.remaining <= 0:
                break
            try:
                async with asyncio.timeout(remaining if i == len(images) - 1 else remaining / 2):
                    final, raw, _ = await download(client, target, image_budget=budget)
                    if maps_page(page) and MAPS_LOGO.search(final.path):
                        continue
                    raster = await asyncio.to_thread(thumbnail, raw, large_image)
                    break
            except Exception:
                continue  # one broken thumbnail must not hide a useful citation
        result = dict(title=title, description=description, image=raster)
        if resolved:
            result["resolved_url"] = resolved
        if large_image and include_map:
            pin = explicit or (resolved and maps_pin(page))
            remaining = min(IMAGE_SECONDS, deadline - loop.time() - 0.1)
            if pin and remaining > 0:
                try:
                    async with asyncio.timeout(remaining):
                        result["map_image"] = await map_image(client, pin)
                except Exception:
                    pass  # retain the original link preview on any tile failure
        if not any(result.values()):
            raise ValueError
        return result


class LinkPreviews:
    """One owner per gateway. Share the budget across paired browsers and phones."""

    def __init__(self):
        self.cache = OrderedDict()
        self.started = deque()
        self.jobs = {}
        self.replies = set()

    async def lookup(self, url, large_image=False, include_map=False):
        key = (url, large_image, include_map)
        try:
            async with asyncio.timeout(DEADLINE):
                result = await fetch(*key)
        except Exception:
            result = {"error": "unavailable"}
        finally:
            self.jobs.pop(key, None)
        self.cache[key] = (time.monotonic() + (60 if "error" in result else 3600), result)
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
        large = frame.get("large_image") is True
        key = (url, large, large and frame.get("include_map") is True)
        expires, cached = self.cache.get(key, (0, None))
        if expires > now and not (frame.get("retry") is True and "error" in cached):
            self.cache.move_to_end(key)
            return await push({**reply, **cached}, ws)
        if key not in self.jobs:
            if len(self.jobs) >= 4:
                return await push(failure, ws)
            self.jobs[key] = asyncio.create_task(self.lookup(*key))
        job = self.jobs[key]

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

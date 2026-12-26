"""Read Instagram media without a login or conversation history."""

import io
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from http.client import HTTPException
from urllib import request

LIMIT = 256 * 1024 * 1024
PHOTO_LIMIT = 8 * 1024 * 1024
MAX_PHOTOS = 10
POST = re.compile(r"https://(?:www\.)?instagram\.com/(?:[\w.]+/)?(reels?|p)/"
                  r"([a-zA-Z0-9_-]{5,32})/?(?:[?#].*)?")


def is_post(url):
    match = POST.fullmatch(url) if isinstance(url, str) else None
    return bool(match and match[1] == "p")


def photo_url(url):
    # A signed preview is a temporary capability. Accept only Instagram's CDN, never a page URL.
    return (isinstance(url, str) and len(url) <= 8192 and url.isprintable() and
            re.fullmatch(r"https://(?:[A-Za-z0-9-]+\.)+(?:cdninstagram\.com|fbcdn\.net)/[^\s\\]+", url) is not None)


STORY = re.compile(r"https://(?:www\.)?instagram\.com/stories/[A-Za-z0-9._]+(?:/[A-Za-z0-9_-]+)?/?")
DIRECT_TYPES = {
    "image": {"IMAGE", "IMAGES", "PHOTO", "PHOTOS", "PICTURE"},
    "video": {"VIDEO", "VIDEOS"},
    "audio": {"AUDIO", "AUDIOS", "AUDIO_CLIP", "AUDIO_MESSAGE", "VOICE", "VOICE_NOTE", "VOICE_MESSAGE",
              "VOICE_MEDIA", "VOICE_CLIP"},
}


def disappearing(*records):
    # The stream normalizer omits visibility fields. Check raw message and attachment metadata too.
    for record in records:
        if not isinstance(record, dict):
            continue
        for key, value in record.items():
            field = key.lower().replace("_", "")
            if field in ("type", "kind", "contenttype", "contenttypename", "attachmenttype", "typename"):
                field = str(value).lower().replace("_", "")
            elif field == "viewmode" and value and str(value).lower() not in ("permanent", "keep_in_chat"):
                return True
            if value and any(marker in field for marker in (
                    "ephemeral", "raven", "disappear", "viewonce", "vanish", "replay", "shh", "expiring", "expired")):
                return True
    return False


def attachments(message):
    # Only ordinary normalized media. Never resolve an attachment ID or infer a type from a URL.
    def kind(value):
        tag = str(value or "").upper().removeprefix("MESSAGE_").removeprefix("ATTACHMENT_")
        return next((k for k, tags in DIRECT_TYPES.items() if tag in tags), None)

    content = message.get("type")
    fallback = kind(content)
    if content and not fallback and content not in ("MEDIA", "MESSAGE_MEDIA", "ATTACHMENTS", "ATTACHMENT", "MESSAGE_ATTACHMENT"):
        return []
    fallback = fallback or kind(message.get("kind"))
    items = []
    for item in (message.get("attachments") or [])[:MAX_PHOTOS]:
        if not isinstance(item, dict):
            continue
        media = kind(item.get("type")) if item.get("type") else fallback
        url = item.get("url") if photo_url(item.get("url")) else ""
        preview = item.get("preview_url") if media in ("image", "video") and photo_url(item.get("preview_url")) else ""
        if media and (url or preview):
            items.append(dict(kind=media, url=url, preview=preview))
    return items


def _post_photos(info):
    photos = []
    for item in (info.get("entries") or [info])[:MAX_PHOTOS]:
        if item.get("formats"):
            continue  # Video posters are not carousel photos.
        sizes = [t for t in item.get("thumbnails") or [] if photo_url(t.get("url"))]
        if sizes:
            photos.append(max(sizes, key=lambda t: t.get("width") or 0)["url"])
    return photos


def _photo(url, name):
    from PIL import Image, ImageOps

    if not photo_url(url):
        return False
    try:
        with _opener().open(url, timeout=5) as response:
            data = response.read(PHOTO_LIMIT + 1)
        if len(data) > PHOTO_LIMIT:
            return False
        with Image.open(io.BytesIO(data), formats=("JPEG", "PNG", "WEBP")) as image:
            if image.width * image.height > 16000000 or getattr(image, "is_animated", False):
                return False
            image.thumbnail((2048, 2048))
            rgb = ImageOps.exif_transpose(image).convert("RGB")
            rgb.info.clear()
            part = Path(name).with_name("photo.part")
            rgb.save(part, "JPEG", quality=92)
        os.replace(part, name)
        return True
    except (OSError, ValueError, HTTPException, Image.DecompressionBombError):
        return False


def _photos(data):
    for i, url in enumerate(data["photos"][:MAX_PHOTOS]):
        _photo(url, f"photo-{i:02}.jpg")
    if not any(Path.cwd().glob("photo-*.jpg")):
        _photo(data["preview"], "preview.jpg")


def _stream(url, kind, index, budget):
    # The CDN can return an error page or a different media type. Check local bytes only.
    limit = min(budget, (64 if kind == "video" else 24) * 1024 * 1024)
    part = Path("stream.part")
    try:
        with _opener().open(url, timeout=8) as response, part.open("wb") as out:
            expected = getattr(response, "length", None)
            if expected is not None and expected > limit:
                return 0
            while chunk := response.read(65536):
                if out.tell() + len(chunk) > limit:
                    return 0
                out.write(chunk)
            size = out.tell()
            if not size or (expected is not None and size != expected):
                return 0
        with part.open("rb") as source:
            probe = subprocess.run([
                "/usr/bin/ffprobe", "-v", "error", "-protocol_whitelist", "pipe",
                "-format_whitelist", "mov,mp4,m4a,3gp,3g2,mj2,ogg,mp3,aac,wav,matroska,webm",
                "-show_entries", "format=format_name:stream=codec_type,codec_name:stream_disposition=attached_pic",
                "-of", "json", "pipe:0"], stdin=source, capture_output=True, check=True, timeout=5)
        info = json.loads(probe.stdout)
        streams = {s.get("codec_type") for s in info.get("streams", []) if s.get("codec_name")
                   and not s.get("disposition", {}).get("attached_pic")}
        if kind not in streams or (kind == "audio" and "video" in streams):
            return 0
        fmt = info.get("format", {}).get("format_name", "").split(",")[0]
        suffix = {"mov": "mp4" if kind == "video" else "m4a", "matroska": "webm",
                  "ogg": "ogg", "mp3": "mp3", "aac": "aac", "wav": "wav"}.get(fmt)
        if not suffix:
            return 0
        part.replace(f"{kind}-{index:02}.{suffix}")
        return size
    except (OSError, ValueError, HTTPException, subprocess.SubprocessError):
        return 0
    finally:
        part.unlink(missing_ok=True)


def _direct(items):
    budget = LIMIT
    fallback = ""
    for i, item in enumerate(items[:MAX_PHOTOS]):
        kind, url, preview = item["kind"], item["url"], item["preview"]
        if kind in ("image", "video") and photo_url(preview) and not fallback:
            fallback = preview
        if not photo_url(url):
            continue
        if kind == "image" and budget >= PHOTO_LIMIT:
            if _photo(url, f"photo-{i:02}.jpg"):
                budget -= PHOTO_LIMIT
        elif kind in ("video", "audio") and budget > 0:
            budget -= _stream(url, kind, i, budget)
    if fallback and not files(Path.cwd()):
        _photo(fallback, "preview.jpg")


def files(root):
    result = {}
    for key, pattern in (("local_videos", "video-??.*"), ("local_audio", "audio-??.*")):
        paths = sorted(str(path) for path in root.glob(pattern) if path.is_file() and not path.is_symlink()
                       and path.suffix in (".mp4", ".m4a", ".webm", ".ogg", ".mp3", ".aac", ".wav"))
        if paths:
            result[key] = paths
    if (root / "reel.mp4").is_file():
        result["local_reel"] = str(root / "reel.mp4")
    images = sorted(root.glob("photo-??.jpg"))
    if not images and (root / "preview.jpg").is_file():
        images = [root / "preview.jpg"]
        result["preview_only"] = True
    if images:
        result["local_images"] = [str(path) for path in images]
    return result


def _network_guard(event, args):
    # Installed only in the disposable downloader. Check redirects and resolved peers too.
    if event == "socket.getaddrinfo":
        host = args[0].lower().rstrip(".")
        if not any(host == site or host.endswith("." + site)
                   for site in ("instagram.com", "cdninstagram.com", "fbcdn.net")):
            raise PermissionError("Unexpected media host")
    if event == "socket.connect":
        peer = args[1]
        if not isinstance(peer, tuple) or peer[1] != 443 or not ipaddress.ip_address(peer[0]).is_global:
            raise PermissionError("Unexpected media destination")


def _download(url):
    import resource
    from yt_dlp import YoutubeDL

    resource.setrlimit(resource.RLIMIT_FSIZE, (LIMIT, LIMIT))
    sys.addaudithook(_network_guard)
    post = is_post(url)
    with YoutubeDL({
        "ignore_no_formats_error": post,
        "quiet": True, "noprogress": True, "cachedir": False, "proxy": "",
        "noplaylist": True, "retries": 0, "socket_timeout": 8, "max_filesize": LIMIT,
        "outtmpl": "reel.%(ext)s", "merge_output_format": "mp4",
        # Combine the best streams. Use a silent video only when no format has sound.
        "format": "bv[protocol=https]+ba[protocol=https]/b[protocol=https][ext=mp4]/bv[protocol=https][ext=mp4]",
    }) as client:
        info = client.extract_info(url, ie_key="Instagram", process=not post)
        caption = (info.get("description") or "")[:1800]
        if not post:
            print(caption)
            return
        # The Instagram extractor exposes photos as thumbnails on entries without video formats.
        photos = _post_photos(info)
        video = next((item for item in info.get("entries") or [info] if item.get("formats")), None)
        if video:
            from yt_dlp.utils import DownloadError
            try:
                client.process_ie_result(video)
            except DownloadError:
                if not photos:
                    raise
        print(json.dumps(dict(caption=caption, photos=photos)))


def _opener():
    class NoRedirect(request.HTTPRedirectHandler):
        def redirect_request(self, *args):
            return None

    return request.build_opener(request.ProxyHandler({}), NoRedirect())


def _apify(url, token):
    # Only submit a canonical public reel URL. Never forward auth on redirects.
    actor = "https://api.apify.com/v2/acts/apify~instagram-scraper/run-sync-get-dataset-items"
    body = dict(directUrls=[url], resultsType="reels", resultsLimit=1)
    req = request.Request(actor + "?timeout=30&limit=1&fields=shortCode,videoUrl,caption",
                          data=json.dumps(body).encode(), headers={"Authorization": "Bearer " + token,
                                                                  "Content-Type": "application/json"})
    with _opener().open(req, timeout=35) as response:
        rows = json.loads(response.read(65536))
    if not isinstance(rows, list) or not rows or not isinstance(rows[0], dict):
        return {}
    row = rows[0]
    return row if row.get("shortCode") == url.split("/")[-2] else {}


def _cdn_download(url):
    # Run in the same restricted, credential-free subprocess as yt-dlp.
    sys.addaudithook(_network_guard)
    with _opener().open(url, timeout=8) as response, open("video.part", "wb") as out:
        while chunk := response.read(65536):
            if out.tell() + len(chunk) > LIMIT:
                raise ValueError("Oversized video")
            if not out.tell() and chunk[4:8] != b"ftyp":
                raise ValueError("Invalid video")
            out.write(chunk)
        if out.tell():
            os.replace("video.part", "reel.mp4")


def _run(directory, *command, timeout=10, stdin=None):
    env = {"HOME": str(directory), "PATH": os.environ.get("PATH", os.defpath)}
    return subprocess.run(command, cwd=directory, env=env, timeout=timeout, capture_output=True,
                          check=True, text=True, input=stdin).stdout.strip()


def download(root, url, preview=""):
    # Direct messages have no durable URL. Neither these nor story previews use an extractor.
    if isinstance(preview, list) or STORY.fullmatch(url):
        try:
            if isinstance(preview, list):
                _run(root, sys.executable, "-I", "-B", Path(__file__).resolve(), "--direct",
                     stdin=json.dumps(preview), timeout=45)
            elif photo_url(preview):
                _run(root, sys.executable, "-I", "-B", Path(__file__).resolve(), "--photos",
                     stdin=json.dumps(dict(photos=[], preview=preview)), timeout=10)
        except (OSError, subprocess.SubprocessError):
            pass
        for part in ("photo.part", "stream.part"):
            (root / part).unlink(missing_ok=True)
        return ""
    match = POST.fullmatch(url)
    if not match:
        return ""
    python = (Path.home() / ".local/bin/yt-dlp").resolve().with_name("python")
    kind = "p" if match[1] == "p" else "reel"
    canonical = f"https://www.instagram.com/{kind}/{match[2]}/"
    caption = ""
    photos = []
    try:
        raw = _run(root, python, "-I", "-B", Path(__file__).resolve(), canonical, timeout=35)
        if kind == "p":
            item = json.loads(raw)
            caption, photos = item["caption"], item["photos"]
        else:
            caption = raw
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError):
        pass
    if kind == "p" and (photos or (photo_url(preview) and not (root / "reel.mp4").is_file())):
        try:
            _run(root, sys.executable, "-I", "-B", Path(__file__).resolve(), "--photos",
                 stdin=json.dumps(dict(photos=photos, preview=preview)), timeout=20)
        except (OSError, subprocess.SubprocessError):
            pass
        (root / "photo.part").unlink(missing_ok=True)
    video = root / "reel.mp4"
    for part in root.glob("reel.*"):
        if part != video:
            part.unlink()  # Never leave separate or partial streams for the agent.
    if video.is_file() and video.stat().st_size:
        return caption
    video.unlink(missing_ok=True)
    if kind == "reel":
        token = os.getenv("APIFY_TOKEN")
        if not token:
            from dotenv import dotenv_values
            token = dotenv_values(Path.home() / ".hermes/.env", interpolate=False).get("APIFY_TOKEN")
        if token:
            try:
                item = _apify(canonical, token)
                if isinstance(item.get("caption"), str):
                    caption = caption or item["caption"][:1800]
                cdn = item.get("videoUrl")
                if isinstance(cdn, str) and cdn.startswith("https://"):
                    _run(root, sys.executable, "-I", "-B", Path(__file__).resolve(), "--cdn", stdin=cdn, timeout=20)
            except (OSError, ValueError, HTTPException, subprocess.SubprocessError):
                pass
    return caption


if __name__ == "__main__":
    if sys.argv[1] == "--direct":
        sys.addaudithook(_network_guard)
        _direct(json.load(sys.stdin))
    elif sys.argv[1] == "--photos":
        sys.addaudithook(_network_guard)
        _photos(json.load(sys.stdin))
    elif sys.argv[1] == "--cdn":
        _cdn_download(sys.stdin.read())
    else:
        _download(sys.argv[1])

"""Open the personal Instagram client in a standalone Python process."""
from contextlib import contextmanager
import os
import re
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from urllib import request
from urllib.parse import urljoin, urlsplit
from xml.etree import ElementTree

LIBRARY = Path.home() / ".local/opt/menaka-igdm-af94ead1"
PROFILE = Path.home() / ".local/share/menaka-instagram-personal"


@contextmanager
def instagram():
    # igdm binds profile paths at import. Never reuse the gateway's imported client.
    if "igdm.client" in sys.modules and sys.modules["igdm.client"].HOME != PROFILE:
        raise RuntimeError("Use a separate interpreter for personal Instagram")
    session = PROFILE / "cookies.json"
    owner = PROFILE / "owner-id"
    if not session.is_file() or not owner.is_file():
        raise RuntimeError("Personal Instagram is disconnected")
    expected = owner.read_text().strip()
    if not expected.isdecimal() or any(p.is_symlink() for p in (PROFILE, session, owner)):
        raise RuntimeError("Invalid personal profile")
    os.umask(0o077)
    os.environ["IGDM_HOME"] = str(PROFILE)
    os.environ["IGDM_CATALOG"] = str(LIBRARY / "ops_catalog.json")
    sys.path.insert(0, str(LIBRARY))
    from igdm.instagram import Instagram
    client = Instagram()
    try:
        if client.s.cookies.get("ds_user_id") != expected:
            raise RuntimeError("Wrong Instagram account")
        yield client
    finally:
        client.s.close()


def resolve_share(ig, link):
    """Resolve a shared Instagram URL without sending the session off-site."""
    import requests

    for _ in range(4):
        url = urlsplit(link)
        if url.scheme != "https" or url.netloc not in ("instagram.com", "www.instagram.com"):
            break
        if url.path.strip("/") in {"accounts", "challenge", "login", "explore", "share", "direct", "stories", "reels"}:
            break
        if not re.fullmatch(r"/share/(?:[A-Za-z0-9_-]+/)?[A-Za-z0-9_-]+/?", url.path):
            if re.fullmatch(r"/(?:stories/[\w.]+(?:/\d+)?|(?:p|reel)/[\w-]+|[\w.]+)/?", url.path):
                return "https://www.instagram.com" + url.path
            break
        response = ig.s.get(url.geturl(), allow_redirects=False, timeout=10)
        # Some signed-in shares return a 200 error page instead of the Story redirect.
        if response.status_code == 200 and "comet.igweb.PolarisErrorRoute" in response.text:
            response = requests.get("https://www.instagram.com" + url.path, allow_redirects=False, timeout=10)
        response.raise_for_status()
        target = response.headers.get("Location")
        if not target:
            match = re.search(r"""(?:rel=["']canonical["']\s+href|property=["']og:url["']\s+content)=["']([^"']+)""",
                              response.text, re.I)
            if not match:
                break
            target = match[1]
        resolved = urljoin(link, target)
        if resolved == link:
            break
        link = resolved
    return None


def _videos(raw):
    if isinstance(raw, dict):
        if raw.get("video_versions") or raw.get("video_dash_manifest"):
            yield raw
        raw = list(raw.values())
    if isinstance(raw, list):
        for value in raw:
            yield from _videos(value)


def _streams(manifest):
    """Return the best video and audio URLs in an Instagram DASH manifest."""
    best = {}
    for group in ElementTree.fromstring(manifest).iterfind(".//{*}AdaptationSet"):
        for item in group.iterfind("{*}Representation"):
            kind = (item.get("mimeType") or group.get("mimeType") or group.get("contentType") or "").split("/")[0]
            url = item.findtext("{*}BaseURL")
            score = (int(item.get("width") or 0) * int(item.get("height") or 0), int(item.get("bandwidth") or 0))
            if url and score > best.get(kind, ((-1, 0), ""))[0]:
                best[kind] = score, url.strip()
    return [best.get(kind, (None, None))[1] for kind in ("video", "audio")]


def _fetch(url, path):
    # CDN links are already signed. Never send the session with them.
    parts = urlsplit(url)
    if parts.scheme != "https" or not (parts.hostname or "").endswith((".cdninstagram.com", ".fbcdn.net")):
        raise ValueError("Unexpected media host")
    with request.urlopen(url, timeout=30) as response, open(path, "wb") as out:
        shutil.copyfileobj(response, out)
        size = response.headers.get("Content-Length")
        if not out.tell() or size and out.tell() != int(size):
            raise OSError("Incomplete media")


def save_video(raw, path, pk=None):
    """Save the best video and audio as one MP4 from a raw=True API response.
    Pass pk to pick one item from a carousel or several stories. Returns the path."""
    found = {str(v.get("pk") or v.get("id")).split("_")[0]: v for v in _videos(raw)}
    if pk is None and len(found) != 1:
        raise ValueError(f"Pass pk, one of {list(found)}")
    item = found[str(pk).split("_")[0]] if pk is not None else next(iter(found.values()))
    manifest = item.get("video_dash_manifest")
    video, audio = _streams(manifest) if manifest else (None, None)
    versions = [v for v in item.get("video_versions") or [] if v.get("url")]
    path = Path(path).absolute()
    with tempfile.TemporaryDirectory(dir=path.parent) as directory:
        root = Path(directory)
        out = root / "combined.mp4"
        if video and audio:
            _fetch(video, root / "video")
            _fetch(audio, root / "audio")
            subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-i", root / "video", "-i", root / "audio",
                            "-map", "0:v:0", "-map", "1:a:0", "-c", "copy", "-movflags", "+faststart", out],
                           check=True, timeout=120)
        elif video and (item.get("has_audio") is False or not versions):
            _fetch(video, out)
        elif versions:
            _fetch(max(versions, key=lambda v: (v.get("width") or 0) * (v.get("height") or 0))["url"], out)
        else:
            raise ValueError("No video available")
        os.replace(out, path)
    return path

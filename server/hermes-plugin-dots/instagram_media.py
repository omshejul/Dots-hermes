"""Read public reel evidence without an Instagram login or conversation history."""

import ipaddress
import json
import math
import os
from pathlib import Path
import re
import subprocess
import sys
from http.client import HTTPException
from urllib import request

LIMIT = 48 * 1024 * 1024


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
    with YoutubeDL({
        "quiet": True, "noprogress": True, "cachedir": False, "proxy": "",
        "noplaylist": True, "retries": 0, "socket_timeout": 8, "max_filesize": LIMIT,
        "outtmpl": "reel.mp4", "format": "best[protocol=https][ext=mp4]",
    }) as client:
        info = client.extract_info(url, ie_key="Instagram")
        print((info.get("description") or "")[:1800])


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


def download(root, url):
    match = re.fullmatch(r"https://(?:www\.)?instagram\.com/(?:[\w.]+/)?(reels?|p)/"
                         r"([a-zA-Z0-9_-]{5,32})/?(?:[?#].*)?", url)
    if not match:
        return ""
    python = (Path.home() / ".local/bin/yt-dlp").resolve().with_name("python")
    kind = "p" if match[1] == "p" else "reel"
    canonical = f"https://www.instagram.com/{kind}/{match[2]}/"
    caption = ""
    try:
        caption = _run(root, python, "-I", "-B", Path(__file__).resolve(), canonical, timeout=20)
    except (OSError, subprocess.SubprocessError):
        pass
    video = root / "reel.mp4"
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


def attachments(root):
    """Only the tool-free friend needs separate image and audio inputs."""
    video = root / "reel.mp4"
    audio = root / "speech.wav"
    decode = ("ffmpeg", "-nostdin", "-v", "error", "-protocol_whitelist", "file",
              "-format_whitelist", "mov", "-threads", "2", "-i", video, "-t", "120")
    try:
        duration = float(_run(root, "ffprobe", "-v", "error", "-protocol_whitelist", "file",
                              "-format_whitelist", "mov", "-show_entries", "format=duration",
                              "-of", "csv=p=0", video))
        if math.isfinite(duration) and duration > 0:
            _run(root, *decode, "-an", "-vf",
                 f"fps=8/{min(duration,120)},scale=480:800:force_original_aspect_ratio=decrease",
                 "-frames:v", "8", "frame-%02d.jpg")
    except (OSError, ValueError, subprocess.SubprocessError):
        pass
    try:
        _run(root, *decode, "-vn", "-ac", "1", "-ar", "16000", audio)
    except (OSError, subprocess.SubprocessError):
        audio.unlink(missing_ok=True)
        audio = None
    return {"images": sorted(root.glob("frame-*.jpg")), "audio": audio}


if __name__ == "__main__":
    if sys.argv[1] == "--cdn":
        _cdn_download(sys.stdin.read())
    else:
        _download(sys.argv[1])

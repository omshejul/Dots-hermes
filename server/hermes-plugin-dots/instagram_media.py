"""Read public reel evidence without an Instagram login or conversation history."""

import ipaddress
import math
import os
from pathlib import Path
import re
import subprocess
import sys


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

    limit = 48 * 1024 * 1024
    resource.setrlimit(resource.RLIMIT_FSIZE, (limit, limit))
    sys.addaudithook(_network_guard)
    with YoutubeDL({
        "quiet": True, "noprogress": True, "cachedir": False, "proxy": "",
        "noplaylist": True, "retries": 0, "socket_timeout": 8, "max_filesize": limit,
        "outtmpl": "reel.mp4", "format": "best[protocol=https][ext=mp4]",
    }) as client:
        info = client.extract_info(url, ie_key="Instagram")
        print((info.get("description") or "")[:1800])


def _run(directory, *command, timeout=10):
    env = {"HOME": str(directory), "PATH": os.environ.get("PATH", os.defpath)}
    return subprocess.run(command, cwd=directory, env=env, timeout=timeout, capture_output=True,
                          check=True, text=True).stdout.strip()


def download(root, url):
    match = re.fullmatch(r"https://(?:www\.)?instagram\.com/(?:[\w.]+/)?(reels?|p)/"
                         r"([a-zA-Z0-9_-]{5,32})/?(?:[?#].*)?", url)
    if not match:
        return ""
    python = (Path.home() / ".local/bin/yt-dlp").resolve().with_name("python")
    canonical = f"https://www.instagram.com/{match[1]}/{match[2]}/"
    try:
        caption = _run(root, python, "-I", "-B", Path(__file__).resolve(), canonical, timeout=20)
    except (OSError, subprocess.SubprocessError):
        return ""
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
    _download(sys.argv[1])

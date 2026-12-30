"""Isolated Instagram downloads and media for verified direct replies."""

import hashlib
import io
import ipaddress
import json
import os
import shutil
import stat
import time
import uuid
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from http.client import HTTPException
from itertools import islice
from urllib import request
from urllib.error import HTTPError

LIMIT = 256 * 1024 * 1024
PHOTO_LIMIT = 16 * 1024 * 1024
MAX_PHOTOS = 20
SHARE = re.compile(r"https://(?:www\.)?instagram\.com/share/(?:(?:reel|p)/)?[a-zA-Z0-9_-]{5,64}/?(?:[?#].*)?")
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
        # The inbox API labels a sent photo IMAGES but uses the integer 2 on the attachment.
        if content == "IMAGES" and message.get("kind") == "image" and item.get("type") == 2:
            media = "image"
        url = item.get("url") if photo_url(item.get("url")) else ""
        preview = item.get("preview_url") if media in ("image", "video") and photo_url(item.get("preview_url")) else ""
        if media and (url or preview):
            items.append(dict(kind=media, url=url, preview=preview))
    return items


def _has_video(item):
    # A single MP4 can be returned directly instead of a list of formats.
    if item.get("formats"):
        return True
    url = item.get("url")
    return photo_url(url) and (item.get("ext") == "mp4" or url.partition("?")[0].lower().endswith(".mp4"))


def _post_photos(entries):
    photos = []
    for item in entries:
        photos.append(None)  # Keep the original slide index across mixed photos and videos.
        if not isinstance(item, dict) or _has_video(item):
            continue  # Video posters are not carousel photos.
        sizes = [t for t in item.get("thumbnails") or [] if isinstance(t, dict) and photo_url(t.get("url"))]
        if sizes:
            photos[-1] = max(sizes, key=lambda t: t["width"] if isinstance(t.get("width"), int) else 0)["url"]
        elif photo_url(item.get("thumbnail")):
            photos[-1] = item["thumbnail"]
    return photos


def _photo(url, name, budget=PHOTO_LIMIT):
    from PIL import Image, ImageOps

    if not photo_url(url):
        return False
    try:
        with _opener().open(url, timeout=5) as response:
            expected = getattr(response, "length", None)
            data = response.read(budget + 1)
        if len(data) > budget or (expected is not None and len(data) != expected):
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
        return len(data)
    except (OSError, ValueError, HTTPException, Image.DecompressionBombError):
        return False


def _photos(data):
    budget = LIMIT
    for i, url in enumerate(data["photos"][:MAX_PHOTOS]):
        if budget > 0:
            budget -= _photo(url, f"photo-{i:02}.jpg", min(budget, PHOTO_LIMIT))
    if not files(Path.cwd()):
        _photo(data["preview"], "preview.jpg")


def _complete_mp4(part):
    # ffprobe can accept a shortened final packet. Check declared top-level box sizes too.
    length = part.stat().st_size
    with part.open("rb") as source:
        while source.tell() < length:
            start = source.tell()
            header = source.read(8)
            if len(header) != 8:
                return False
            size = int.from_bytes(header[:4], "big")
            if size == 0:  # This box extends to EOF.
                return True
            if size == 1:
                size = int.from_bytes(source.read(8), "big")
            if size < source.tell() - start or start + size > length:
                return False
            source.seek(start + size)
    return True


def _signal_state(part, track):
    # An apparently valid AAC stream can consist entirely of digital silence.
    try:
        decoded = subprocess.run([
            "/usr/bin/ffmpeg", "-nostdin", "-nostats", "-v", "info", "-xerror",
            "-protocol_whitelist", "file", "-f", "mov", "-i", str(part),
            "-map", f"0:a:{track}", "-af", "volumedetect", "-f", "null", "-",
        ], capture_output=True, check=True, timeout=5)
        peaks = re.findall(rb"max_volume: (-?[0-9.]+) dB", decoded.stderr)
        if peaks:
            return "silent" if float(peaks[-1]) <= -90 else "present"
    except (OSError, ValueError, subprocess.SubprocessError):
        pass
    return "unknown"


def _video_signal(part, tracks):
    # A default track may be silent or undecodable. Keep the chosen ordinal on
    # the temporary clip so speech extraction decodes the very same stream.
    state = "unknown" if len(tracks) > 3 else "silent"
    for index in tracks[:3]:
        signal = _signal_state(part, index)
        if signal == "present":
            if index:
                try:
                    os.setxattr(part, "user.reel_track", str(index).encode("ascii"))
                except (AttributeError, OSError):
                    return "unknown"
            return signal
        if signal == "unknown":
            state = "unknown"
    return state


def reel_track(path):
    try:
        value = os.getxattr(path, "user.reel_track", follow_symlinks=False)
        if value.isdigit() and len(value) <= 3:
            return int(value)
    except (AttributeError, OSError):
        pass
    return 0


def _stream_info(part, kind):
    # The CDN can return an error page or a different media type. Check local bytes only.
    try:
        probe = subprocess.run([
            "/usr/bin/ffprobe", "-v", "error", "-protocol_whitelist", "file",
            "-format_whitelist", "mov,mp4,m4a,3gp,3g2,mj2,ogg,mp3,aac,wav,matroska,webm",
            "-count_packets", "-show_entries",
            "format=format_name:stream=codec_type,codec_name,nb_read_packets:stream_disposition=attached_pic",
            "-of", "json", str(part)], capture_output=True, check=True, timeout=5)
        if probe.stderr:
            return None, "unknown"  # Even a successful probe can report a truncated stream.
        info = json.loads(probe.stdout)
        streams = set()
        audio = "absent"
        tracks = []
        ordinal = -1
        for stream in info.get("streams", []):
            if stream.get("disposition", {}).get("attached_pic"):
                continue
            track = stream.get("codec_type")
            if track == "audio":
                ordinal += 1
            packets = str(stream.get("nb_read_packets"))
            if not stream.get("codec_name") or not packets.isdecimal():
                if track == "audio":
                    audio = "unknown"
            elif int(packets) > 0:
                streams.add(track)
                if track == "audio":
                    tracks.append(ordinal)
        if kind not in streams or (kind == "audio" and "video" in streams):
            return None, "unknown"
        fmt = info.get("format", {}).get("format_name", "").split(",")[0]
        if fmt == "mov" and not _complete_mp4(part):
            return None, "unknown"
        suffix = {"mov": "mp4" if kind == "video" else "m4a", "matroska": "webm",
                  "ogg": "ogg", "mp3": "mp3", "aac": "aac", "wav": "wav"}.get(fmt)
        if "audio" in streams:
            audio = _video_signal(part, tracks) if suffix == "mp4" else "present"
        return suffix, audio
    except (OSError, ValueError, subprocess.SubprocessError):
        return None, "unknown"


def _save_reel(part, audio, target="reel.mp4"):
    # Store only the probe result on the temporary inode. It moves atomically with
    # the clip and disappears with it. Never run ffprobe on the bridge event loop.
    try:
        os.setxattr(part, "user.reel_audio", audio.encode("ascii"))
    except (AttributeError, OSError):
        pass
    part.replace(target)


def _reel_audio(path):
    try:
        value = os.getxattr(path, "user.reel_audio", follow_symlinks=False)
        if value in (b"present", b"absent", b"silent", b"unknown"):
            return value.decode("ascii")
    except (AttributeError, OSError):
        pass
    return None


def _fetch_part(url, part, limit):
    with _opener().open(url, timeout=8) as response, part.open("wb") as out:
        expected = getattr(response, "length", None)
        if getattr(response, "status", 200) != 200 or (expected is not None and expected > limit):
            return 0
        while chunk := response.read(65536):
            if out.tell() + len(chunk) > limit:
                return 0
            out.write(chunk)
        size = out.tell()
        return size if expected is None or size == expected else 0


def _stream(url, kind, index, budget):
    part = Path("stream.part")
    try:
        size = _fetch_part(url, part, budget)
        if not size:
            return 0
        suffix, audio = _stream_info(part, kind)
        if not suffix or (index is None and suffix != "mp4"):
            return 0
        if kind == "video":
            _save_reel(part, audio, "reel.mp4" if index is None else f"video-{index:02}.{suffix}")
        else:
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
        if kind == "image" and budget > 0:
            budget -= _photo(url, f"photo-{i:02}.jpg", min(PHOTO_LIMIT, budget))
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
            if key == "local_videos":
                result["video_audio"] = {path: _reel_audio(path) or "unknown" for path in paths}
    if (root / "reel.mp4").is_file():
        result["local_reel"] = str(root / "reel.mp4")
        result["reel_audio"] = _reel_audio(root / "reel.mp4") or "unknown"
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


def _clear_pending(root):
    for path in root.glob("pending.*"):
        path.unlink(missing_ok=True)


def _audio_alternative(result, *, combined_only=False):
    # yt-dlp returns formats in ascending preference. Instagram's progressive
    # MP4s can omit acodec even when a separate DASH audio track is available.
    used = {f.get("url") for f in result.get("requested_formats") or [result] if isinstance(f, dict)}
    candidates = [f for f in result.get("formats") or []
                  if isinstance(f, dict) and f.get("protocol") == "https" and f.get("ext") in ("m4a", "mp4")
                  and f.get("acodec") not in ("none", "mp4a.40.42") and not f.get("has_drm")
                  and (not combined_only or (f["ext"] == "mp4" and f.get("vcodec") != "none"))
                  and photo_url(f.get("url")) and f["url"] not in used]
    return max(reversed(candidates), key=lambda f: (f.get("vcodec") == "none", bool(f.get("acodec"))),
               default=None)


def _recover_audio(result, target, budget):
    # One alternative from this same extraction, inside the original deadline.
    # Keep the verified picture even when the other rendition is lower resolution.
    have_video = target.is_file()
    alternative = _audio_alternative(result, combined_only=not have_video)
    # If there's no combined fallback, yt-dlp may still have finished the
    # video before the audio failed. Only reuse a verified file from this slide.
    if not have_video and not alternative and result.get("requested_formats"):
        alternative = _audio_alternative(result)
        parts = list(Path.cwd().glob("pending.f*.mp4"))
        if not alternative or len(parts) != 1 or not 0 < parts[0].stat().st_size <= budget:
            return
        suffix, audio = _stream_info(parts[0], "video")
        if suffix != "mp4":
            return
        _save_reel(parts[0], audio, target)
        if audio == "present":
            return
        have_video = True
    if not alternative:
        return
    _clear_pending(Path.cwd())
    source = Path("pending.track")
    merged = Path("pending.merged.mp4")
    limit = budget - target.stat().st_size if have_video else budget
    if limit <= 0 or not _fetch_part(alternative["url"], source, limit) or not _complete_mp4(source):
        return
    if not have_video:
        suffix, audio = _stream_info(source, "video")
        if suffix == "mp4":
            _save_reel(source, audio, target)
        return
    subprocess.run([
        "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-xerror",
        "-protocol_whitelist", "file", "-f", "mov", "-i", str(target),
        "-protocol_whitelist", "file", "-f", "mov", "-i", str(source),
        "-map", "0:v:0", "-map", "1:a:0", "-map", "1:a:1?", "-map", "1:a:2?",
        "-c", "copy", "-map_metadata", "-1", str(merged),
    ], capture_output=True, check=True, timeout=8)
    if merged.stat().st_size <= budget and _stream_info(merged, "video") == ("mp4", "present"):
        _save_reel(merged, "present", target)


def _download(url):
    import resource
    from yt_dlp import YoutubeDL
    from yt_dlp.utils import DownloadError, ExtractorError

    resource.setrlimit(resource.RLIMIT_FSIZE, (LIMIT, LIMIT))
    sys.addaudithook(_network_guard)
    post = is_post(url)

    def remember_selection(info, *, incomplete):
        # A failed download raises before returning its selected URLs. Keep them
        # so the recovery attempt cannot simply request the same broken MP4.
        nonlocal result
        if not incomplete:
            result = info

    with YoutubeDL({
        "ignore_no_formats_error": post,
        "quiet": True, "noprogress": True, "cachedir": False, "proxy": "",
        "noplaylist": True, "retries": 0, "socket_timeout": 8, "max_filesize": LIMIT,
        "outtmpl": "pending.%(ext)s", "merge_output_format": "mp4",
        "match_filter": remember_selection,
        # Prefer separate streams. The installed ffmpeg cannot decode xHE-AAC.
        "format": ("bv[protocol=https]+ba[protocol=https][acodec!=?mp4a.40.42]/"
                   "b[protocol=https][ext=mp4][acodec!=none][acodec!=mp4a.40.42]/"
                   "b[protocol=https][ext=mp4][acodec!=?mp4a.40.42]/bv[protocol=https][ext=mp4]"),
    }) as client:
        info = client.extract_info(url, ie_key="Instagram", process=False)
        caption = info["description"][:1800] if isinstance(info.get("description"), str) else ""
        entries = list(islice(info.get("entries") or [info], MAX_PHOTOS))
        # Return metadata before a slow video can exhaust the subprocess deadline.
        print(json.dumps(dict(caption=caption, photos=_post_photos(entries))) if post else caption, flush=True)
        budget = LIMIT
        pending = Path("pending.mp4")
        for i, item in enumerate(entries):
            if budget <= 0:
                break
            if not isinstance(item, dict) or not _has_video(item):
                continue
            client.params["max_filesize"] = budget
            target = Path("reel.mp4" if len(entries) == 1 else f"video-{i:02}.mp4")
            result = item
            try:
                result = client.process_ie_result(item)
                size = pending.stat().st_size
                if 0 < size <= budget:
                    suffix, audio = _stream_info(pending, "video")
                    if suffix == "mp4":
                        _save_reel(pending, audio, target)
            except (DownloadError, ExtractorError, OSError, ValueError, HTTPException, subprocess.SubprocessError):
                pass  # A failed pair can still have a playable progressive MP4.
            try:
                if isinstance(result, dict) and _reel_audio(target) != "present":
                    _recover_audio(result, target, budget)
            except (OSError, ValueError, HTTPException, subprocess.SubprocessError):
                pass
            finally:
                _clear_pending(Path.cwd())
            if target.is_file():
                budget -= target.stat().st_size


def _opener():
    class NoRedirect(request.HTTPRedirectHandler):
        def redirect_request(self, *args):
            return None

    return request.build_opener(request.ProxyHandler({}), NoRedirect())


def resolve_share(url):
    # One anonymous request. Read the redirect without following it or forwarding tracking data.
    if not SHARE.fullmatch(url):
        return url
    clean = url.split("?", 1)[0].split("#", 1)[0]
    try:
        with _opener().open(request.Request(clean, headers={"User-Agent": "Mozilla/5.0"}), timeout=6):
            pass
    except HTTPError as redirect:
        with redirect:
            if redirect.code in (301, 302, 303, 307, 308):
                location = redirect.headers.get("Location", "")
                target = POST.fullmatch(location)
                if target and not SHARE.fullmatch(location):
                    kind = "p" if target[1] == "p" else "reel"
                    return f"https://www.instagram.com/{kind}/{target[2]}/"
    except (OSError, ValueError, HTTPException):
        pass
    return clean  # Keep the original source available for a later refresh.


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
    if photo_url(url):
        _stream(url, "video", None, LIMIT)


def _run(directory, *command, timeout=10, stdin=None):
    env = {"HOME": str(directory), "PATH": os.environ.get("PATH", os.defpath)}
    return subprocess.run(command, cwd=directory, env=env, timeout=timeout, capture_output=True,
                          check=True, text=True, input=stdin).stdout.strip()


def replace_if_audible(root, cdn):
    # The signed URL goes to the same credential-free CDN reader, never argv or the model.
    if not photo_url(cdn):
        return False
    with tempfile.TemporaryDirectory(dir=root) as directory:
        candidate = Path(directory) / "reel.mp4"
        _run(candidate.parent, sys.executable, "-I", "-B", Path(__file__).resolve(), "--cdn",
             stdin=cdn, timeout=20)
        if _reel_audio(candidate) != "present":
            return False
        candidate.replace(root / "reel.mp4")
        return True


def _reel_fallback(root, canonical):
    caption = ""
    try:
        token = os.getenv("APIFY_TOKEN")
        if not token:
            from dotenv import dotenv_values
            token = dotenv_values(Path.home() / ".hermes/.env", interpolate=False).get("APIFY_TOKEN")
        if token:
            item = _apify(canonical, token)
            if isinstance(item.get("caption"), str):
                caption = item["caption"][:1800]
            cdn = item.get("videoUrl")
            if photo_url(cdn):
                _run(root, sys.executable, "-I", "-B", Path(__file__).resolve(), "--cdn", stdin=cdn, timeout=20)
    except (ImportError, OSError, ValueError, HTTPException, subprocess.SubprocessError):
        (root / "reel.mp4").unlink(missing_ok=True)
    finally:
        (root / "stream.part").unlink(missing_ok=True)
    return caption


def _read_attachments(root, mode, payload, timeout):
    try:
        _run(root, sys.executable, "-I", "-B", Path(__file__).resolve(), mode, stdin=json.dumps(payload), timeout=timeout)
    except (OSError, subprocess.SubprocessError):
        pass
    finally:
        for part in ("photo.part", "stream.part"):
            (root / part).unlink(missing_ok=True)


def download(root, url, preview=""):
    # Direct messages have no durable URL. Neither these nor story previews use an extractor.
    if isinstance(preview, list) or STORY.fullmatch(url) or SHARE.fullmatch(url):
        if isinstance(preview, list):
            _read_attachments(root, "--direct", preview, 45)
        elif photo_url(preview):
            _read_attachments(root, "--photos", dict(photos=[], preview=preview), 10)
        return ""
    match = POST.fullmatch(url)
    if not match:
        return ""
    python = (Path.home() / ".local/bin/yt-dlp").resolve().with_name("python")
    kind = "p" if match[1] == "p" else "reel"
    canonical = f"https://www.instagram.com/{kind}/{match[2]}/"
    caption = ""
    photos = []
    video = root / "reel.mp4"
    try:
        raw = _run(root, python, "-I", "-B", Path(__file__).resolve(), canonical, timeout=35)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        # A timeout during optional audio recovery must not discard a verified reel
        # or trigger a paid fallback. Unverified partial output is still discarded.
        if _reel_audio(video) is None:
            video.unlink(missing_ok=True)
        raw = getattr(error, "stdout", None) or ""
        if isinstance(raw, bytes):
            raw = raw.decode("utf-8", errors="replace")
    finally:
        _clear_pending(root)
    try:
        if kind == "p":
            item = json.loads(raw)
            if isinstance(item, dict):
                caption = item["caption"] if isinstance(item.get("caption"), str) else ""
                photos = item["photos"] if isinstance(item.get("photos"), list) else []
        else:
            caption = raw
    except (ValueError, TypeError):
        pass
    for part in root.glob("reel.*"):
        if part != video or not part.stat().st_size:
            part.unlink()
    if kind == "reel" and not files(root):
        fallback = _reel_fallback(root, canonical)
        caption = caption or fallback
    if any(photos) or (photo_url(preview) and not files(root)):
        _read_attachments(root, "--photos", dict(photos=photos, preview=preview), 20 if kind == "p" else 6)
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

VIDEO_REPLY_LIMIT = 25 * 1024 * 1024
TEXT_REPLY_LIMIT = 32_000
REPLY_TTL = 7 * 86400
REPLY_BUDGET = 1024**3
IMAGES = (".jpg", ".jpeg", ".png", ".webp")


def _replies(home, role):
    if role not in ("owner", "friend"):
        raise ValueError("Unknown DM")
    folder = home / f"instagram-{role}-replies"
    if folder.is_symlink():
        raise ValueError("Invalid reply folder")
    return folder


def prune_replies(home):
    """Only remove files we created. Each DM has a separate storage budget."""
    for role in ("owner", "friend"):
        folder = _replies(home, role)
        history = []
        for path in folder.glob("*"):
            if re.fullmatch(r"[0-9a-f]{64}\.(?:png|jpe?g|webp|mp4)", path.name):
                try:
                    info = path.lstat()
                except FileNotFoundError:
                    continue
                if stat.S_ISREG(info.st_mode):
                    history.append((info.st_mtime, path, info.st_size))
        remaining = REPLY_BUDGET
        for modified, path, size in sorted(history, reverse=True):
            remaining -= size
            if remaining < 0 or modified <= time.time() - REPLY_TTL:
                path.unlink(missing_ok=True)


def keep_reply(home, role, mid, path):
    folder = _replies(home, role)
    folder.mkdir(mode=0o700, exist_ok=True)
    dest = folder / (hashlib.sha256(mid.encode()).hexdigest() + path.suffix.lower())
    with tempfile.TemporaryDirectory(dir=folder) as tmp:
        staged = Path(tmp) / "sent"
        shutil.copyfile(path, staged)
        staged.chmod(0o600)
        staged.replace(dest)
    prune_replies(home)


def saved_reply(home, role, mid):
    digest = hashlib.sha256(mid.encode()).hexdigest()
    for path in _replies(home, role).glob(digest + ".*"):
        info = path.lstat()
        if (path.suffix in (*IMAGES, ".mp4") and stat.S_ISREG(info.st_mode)
                and info.st_nlink == 1 and info.st_mtime > time.time() - REPLY_TTL):
            return path


def reply_media(home, role, mid, root, client, thread):
    """Retrieve just the selected outgoing media, including replies sent before local retention."""
    folder = Path(tempfile.mkdtemp(dir=root))
    if path := saved_reply(home, role, mid):
        dest = folder / ("sent" + path.suffix)
        shutil.copyfile(path, dest)
        if path.suffix == ".mp4":
            return dict(local_videos=[str(dest)], video_audio={str(dest): _reel_audio(path) or "unknown"})
        return dict(local_images=[str(dest)])
    if not thread:
        return {}
    page = client.thread(thread)
    if str(page.get("thread_fbid")) != str(thread) or page.get("is_group") is not False:
        return {}
    for index in range(3):
        for msg in page.get("messages", []):
            if str(msg.get("id")) != mid or not msg.get("is_from_me"):
                continue
            if not disappearing(msg, *(msg.get("attachments") or [])) and (items := attachments(msg)):
                download(folder, "", items)
            return files(folder)
        info = page.get("page_info") or {}
        cursor = page.get("next_cursor") or (info.get("has_next_page") and info.get("end_cursor"))
        if not cursor or index == 2:
            break
        page = client.older_messages(thread, cursor)
    return {}


def text_parts(text):
    """Prefer word boundaries and keep each DM within 1,000 UTF-16 code units."""
    if len(text) > TEXT_REPLY_LIMIT:
        raise ValueError("Reply too long")
    while text:
        chunk = text[:1000].encode("utf-16-le")[:2000].decode("utf-16-le", "ignore")
        if len(chunk) < len(text):
            split = max(chunk.rfind(" "), chunk.rfind("\n"))
            if split > len(chunk) // 2:
                chunk = chunk[:split + 1]
        if chunk.strip():
            yield chunk
        text = text[len(chunk):]


def _reply_video(path):
    """Fit larger movies to the DM upload and give audio a visible waveform."""
    movie = path.suffix == ".mp4"
    if movie and path.stat().st_size <= VIDEO_REPLY_LIMIT:
        return path
    common = ("-v", "error", "-protocol_whitelist", "file",
              "-format_whitelist", "mov,mp4,m4a,3gp,3g2,mj2,ogg,mp3,aac,wav,matroska,webm")
    if movie:
        duration = float(_run(path.parent, "ffprobe", *common, "-show_entries", "format=duration",
                              "-of", "csv=p=0", path))
        if not duration > 0:
            raise ValueError("Invalid video duration")
        rate = min(6_000_000, max(64000, int(VIDEO_REPLY_LIMIT * 7 / duration) - 96000))
        options = ("-map", "0:v:0", "-map", "0:a:0?", "-b:v", str(rate),
                   "-vf", "scale='min(1280,iw)':'min(1280,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2")
    else:
        options = ("-filter_complex", "[0:a:0]showwaves=s=640x360:mode=cline:colors=0xe3a3ff:rate=12[v]",
                   "-map", "[v]", "-map", "0:a:0")
    output = path.with_suffix(".encoded.mp4")
    _run(path.parent, "ffmpeg", "-nostdin", "-xerror", *common, "-i", path, *options,
         "-pix_fmt", "yuv420p", "-c:v", "libx264", "-threads", "2", "-preset", "veryfast",
         "-c:a", "aac", "-b:a", "96k", "-map_metadata", "-1", "-movflags", "+faststart",
         "-fs", str(VIDEO_REPLY_LIMIT + 1), output, timeout=150)
    return output


def _stage_reply(root, name, folder, index, budget):
    # Do not follow links in any component, even if the worker is still writing.
    path = Path(name)
    if path.is_absolute() or ".." in path.parts or not path.name:
        raise ValueError("Invalid reply path")
    dest = folder / f"{index}{path.suffix.lower()}"
    fd = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        for part in path.parts[:-1]:
            child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
            os.close(fd)
            fd = child
        with os.fdopen(os.open(path.name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=fd), "rb") as src:
            info = os.fstat(src.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or not 0 < info.st_size <= budget:
                raise ValueError("Invalid reply file")
            with dest.open("xb") as out:
                while data := src.read(1024 * 1024):
                    if out.tell() + len(data) > info.st_size:
                        raise ValueError("Reply file changed")
                    out.write(data)
                if out.tell() != info.st_size:
                    raise ValueError("Reply file changed")
    finally:
        os.close(fd)
    return dest


def prepare_reply(root, result, folder):
    """Validate and convert the entire reply before attempting any Instagram write."""
    from PIL import Image, ImageOps

    names = result.get("files", [])
    if not isinstance(names, list) or len(names) > MAX_PHOTOS or not all(isinstance(n, str) and n for n in names):
        raise ValueError("Invalid files")
    aliases = [name for key, name in (("image", "reply.png"), ("video", "reply.mp4")) if result.get(key) == "send"]
    text = result.get("text", "")
    parts = list(text_parts(text))
    size, length, count = 0, len(text), 0
    for index, name in enumerate(dict.fromkeys(aliases + names)):
        path = _stage_reply(root, name, folder, index, LIMIT - size)
        size += path.stat().st_size
        if path.suffix in (".txt", ".md", ".csv"):
            if path.stat().st_size > TEXT_REPLY_LIMIT * 4:
                raise ValueError("Reply too long")
            content = path.read_text(encoding="utf-8-sig")
            length += len(content)
            if not content.strip() or length > TEXT_REPLY_LIMIT:
                raise ValueError("Invalid text file")
            parts.extend(text_parts(content))
            continue
        if path.suffix == ".pdf":
            prefix = folder / f"page{index}"
            _run(folder, "pdftoppm", "-q", "-scale-to", "1600", "-l", str(MAX_PHOTOS + 1 - count),
                 "-jpeg", "-jpegopt", "quality=92", path, prefix, timeout=45)
            items = sorted(folder.glob(prefix.name + "-*.jpg"), key=lambda p: int(p.stem.split("-")[-1]))
        elif path.suffix in IMAGES:
            with Image.open(path, formats=("JPEG", "PNG", "WEBP")) as image:
                if image.width * image.height > 40_000_000 or getattr(image, "is_animated", False):
                    raise ValueError("Unsupported image")
                if image.width * image.height > 20_000_000 or path.stat().st_size > 12 * 1024**2:
                    image.thumbnail((2560, 2560))
                    path = path.with_suffix(".scaled.jpg")
                    ImageOps.exif_transpose(image).convert("RGB").save(path, "JPEG", quality=92)
                else:
                    image.load()
            items = [path]
        elif path.suffix in (".mp4", ".m4a", ".mp3", ".ogg", ".aac", ".wav"):
            video = _reply_video(path)
            if video.stat().st_size > VIDEO_REPLY_LIMIT or _stream_info(video, "video")[0] != "mp4":
                raise ValueError("Invalid video")
            items = [video]
        else:
            raise ValueError("Unsupported attachment")
        count += len(items)
        if not items or count > MAX_PHOTOS:
            raise ValueError("Invalid attachment count")
        parts.extend(items)
    return parts


def send_video(client, thread, path, reply_to):
    """Send one MP4 in a DM. The pinned client only sends photos, so this mirrors its photo upload."""
    from igdm.client import ASBD_ID, IGError, _otid
    if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= VIDEO_REPLY_LIMIT:
        raise FileNotFoundError("Instagram reply video unavailable")
    blob = path.read_bytes()
    client.bootstrap()
    t = client.tokens
    dt = t.get("fb_dtsg_full") or t["fb_dtsg"]
    query = {"__d": "www", "__user": "0", "__a": "1", "__req": "b", "__hs": t["hs"], "dpr": "1",
             "__ccg": "EXCELLENT", "__rev": t["rev"], "__hsi": t["hsi"], "__comet_req": "7", "fb_dtsg": dt,
             "jazoest": "2" + str(sum(map(ord, dt))), "lsd": t["lsd"], "__spin_r": t["rev"],
             "__spin_b": t["spin_b"], "__spin_t": t["spin_t"], "__crn": "comet.igweb.PolarisDirectInboxRoute"}
    headers = {"video_type": "FILE_ATTACHMENT", "Offset": "0", "X-Entity-Length": str(len(blob)),
               "X-Entity-Type": "video/mp4", "X-Entity-Name": "video.mp4", "X-IG-D": "www", "X-ASBD-ID": ASBD_ID,
               "Origin": "https://www.instagram.com", "Referer": f"https://www.instagram.com/direct/t/{thread}/"}
    with client.lock:
        response = client.s.post(f"https://rupload.instagram.com/messenger_video/{uuid.uuid4()}", params=query,
                                 data=blob, headers=headers, timeout=180)
    try:
        media = str(response.json().get("media_id") or "")
    except ValueError:
        media = ""
    if not media:
        raise IGError(f"DM video upload HTTP {response.status_code}", 502)
    data = client.gql("IGDirectMediaSendMutation", {
        "attachment_fbid": media, "thread_id": str(thread), "offline_threading_id": _otid(),
        "reply_to_message_id": reply_to, "forwarded_from_thread_id": None,
        "is_forwarded_from_own_message": None}, write=True)
    sent = data.get("xig_direct_media_send_with_slide_messaging_response") or {}
    if not sent.get("message_id"):
        raise IGError("video send returned no message_id", 502)
    return {"message_id": sent["message_id"]}

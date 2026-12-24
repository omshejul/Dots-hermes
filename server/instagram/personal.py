"""Open the personal Instagram client in a standalone Python process."""
from contextlib import contextmanager
import os
import re
from pathlib import Path
import sys
from urllib.parse import urljoin, urlsplit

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

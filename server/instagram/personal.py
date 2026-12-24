"""Open the personal Instagram client in a standalone Python process."""
from contextlib import contextmanager
import os
from pathlib import Path
import sys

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

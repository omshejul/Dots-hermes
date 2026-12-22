#!/usr/bin/python3 -I
"""Register in the work directory only. Chrome runs this once at pairing."""
import json
import os
from pathlib import Path
import re
import struct
import sys

BASE = Path(__file__).resolve().parent
NAME = "ai.openclaw.browser_bootstrap"
MANIFEST = BASE / "Profile" / "NativeMessagingHosts" / (NAME + ".json")
ORIGIN = "chrome-extension://kcdjddhmeafeomebliikmbpblkmkfoig/"


def install():
    MANIFEST.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    manifest = dict(name=NAME, description="Pair Menaka Work", path=str(Path(__file__).resolve()),
                    type="stdio", allowed_origins=[ORIGIN])
    if MANIFEST.exists() and json.loads(MANIFEST.read_text()) != manifest:
        raise SystemExit("Another OpenClaw installation is using this work profile")
    MANIFEST.write_text(json.dumps(manifest))


def bootstrap():
    denied = dict(v=1, ok=False, code="invalid_request")
    size, = struct.unpack("=I", sys.stdin.buffer.read(4))
    if not 0 < size <= 1024:
        return denied
    data = json.loads(sys.stdin.buffer.read(size))
    if not isinstance(data, dict) or set(data) != {"v", "op", "nonce"} or data["v"] != 1 or \
            data["op"] != "bootstrap" or not re.fullmatch(r"[A-Za-z0-9_-]{22}", data["nonce"]):
        return denied
    pair = BASE / "extension.pair"
    if not pair.exists() or pair.is_symlink() or pair.stat().st_mode & 0o077:
        return dict(v=1, ok=False, code="pairing_unavailable")
    return dict(v=1, ok=True, nonce=data["nonce"], pairingString=pair.read_text().strip())


if __name__ == "__main__":
    os.umask(0o077)
    if sys.argv[1:] == ["--install"]:
        install()
    elif sys.argv[1:] == [ORIGIN]:
        try:
            response = bootstrap()
        except (OSError, ValueError, struct.error, TypeError):
            response = dict(v=1, ok=False, code="invalid_frame")
        raw = json.dumps(response).encode()
        sys.stdout.buffer.write(struct.pack("=I", len(raw)) + raw)
    else:
        sys.exit(1)

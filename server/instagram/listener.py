"""Receipt-only listener for cprite/open-instagram-api at af94ead1b7ce2f23722cdb8f257d637a6f4936ac."""

import asyncio
import hashlib
import hmac
import os
from pathlib import Path
import shutil
import sys

from igdm.client import COOKIES, DOC_IDS, IGDirect, IGError, SessionExpired
from igdm.realtime import Realtime
from requests import RequestException


def prepare_session():
    # The client rotates cookies in place. Keep rotations until the operator
    # installs a different login in the read-only systemd credential.
    source = Path(os.environ["CREDENTIALS_DIRECTORY"]) / "cookies.json"
    digest = hashlib.sha256(source.read_bytes()).hexdigest()
    marker = COOKIES.with_suffix(".sha256")
    if not COOKIES.exists() or not marker.exists() or marker.read_text() != digest:
        shutil.copyfile(source, COOKIES)
        marker.write_text(digest)
    if not DOC_IDS.exists():
        shutil.copyfile(Path(__file__).with_name("doc_ids.json"), DOC_IDS)


async def listen(client):
    async for event in Realtime(client).events():
        if event["type"] == "connected":
            print("Instagram stream connected")
        elif event["type"] == "disconnected":
            if event["error"].startswith("SessionExpired:"):
                raise SessionExpired()
            print("Instagram stream disconnected, reconnecting")
        elif event["type"] == "message":
            message = event["message"]
            sender = message.get("sender_fbid")
            if message["kind"] != "reel" or message["is_from_me"] or not sender:
                continue
            # A fresh realtime subscription doesn't populate the viewer ID.
            # Resolve it once from the first shared reel's thread to reject echoes.
            viewer = client.state.get("viewer_fbid")
            if not viewer:
                try:
                    thread = await asyncio.to_thread(client.thread_raw, message["thread_fbid"])
                    viewer = client._viewer_fbid(thread)
                except SessionExpired:
                    raise
                except (IGError, RequestException):
                    print("Instagram viewer lookup failed, skipping unverified receipt")
                    continue
            if not viewer:
                print("Instagram viewer unavailable, skipping unverified receipt")
                continue
            if str(sender) != str(viewer):
                key = client.state["device_id"].encode()
                label = hmac.digest(key, str(sender).encode(), "sha256").hex()[:16]
                print(f"Instagram reel received sender={label}")


if __name__ == "__main__":
    try:
        prepare_session()
        asyncio.run(listen(IGDirect()))
    except SessionExpired:
        print("Instagram login expired, replace the session credential and restart")
        sys.exit(os.EX_NOPERM)
    except Exception as error:
        # API errors can include private payloads.
        sys.exit(f"Instagram stream stopped ({type(error).__name__})")

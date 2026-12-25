"""Multiple selected photos become one inbound Hermes turn."""

import asyncio
import base64
import time
import uuid
from datetime import UTC, datetime
from pathlib import Path


async def album(adapter, frame, origin=None):
    from .adapter import ticket_context
    from gateway.platforms.base import cache_media_bytes
    from gateway.platforms.event import MessageEvent, MessageType

    raw_caption = frame.get("caption", "")
    if not isinstance(raw_caption, str) or len(raw_caption) > 16000:
        raise ValueError("Invalid album caption")
    parts = frame["photos"]
    if not 2 <= len(parts) <= 10:
        raise ValueError("Invalid album size")
    prepared = []
    for i, part in enumerate(parts):
        data = base64.b64decode(part, validate=True)
        name = f"Photo-{i + 1}.jpg"
        cached = await asyncio.to_thread(
            cache_media_bytes, data, filename=name, mime_type="image/jpeg"
        )
        if not cached or cached.kind != "image":
            raise ValueError("Unreadable image")
        mid = uuid.uuid4().hex
        stored = adapter._files_dir / (mid + ".jpg")
        await asyncio.to_thread(stored.write_bytes, data)
        prepared.append(
            (
                cached,
                {
                    "type": "message",
                    "id": mid,
                    "role": "user",
                    "kind": "file",
                    "chat": "owner",
                    "final": True,
                    "text": "",
                    "ts": int(time.time() * 1000),
                    "file": stored.name,
                    "name": name,
                    "mime": "image/jpeg",
                    "media": "image",
                    "size": len(data),
                    "cached": f"{Path(cached.path).parent.name}/{Path(cached.path).name}",
                },
            )
        )
    for _, event in prepared:
        event["exchange"] = mid  # Hermes knows the album by its last photo.
    history = adapter._history

    def words():
        # Checked last. What it quotes may be forgotten while the photos are prepared.
        prepared[0][1]["text"] = history.unquoted(frame, raw_caption.strip())
        return prepared[0][1]["text"]

    if origin is None:
        caption = words()
        events = [history.add(event) for _, event in prepared]
    else:
        # Another connection may have won while we were preparing the files.
        client = str(frame["client_id"])
        if await adapter._is_duplicate(client, origin):
            for _, event in prepared:
                (adapter._files_dir / event["file"]).unlink(missing_ok=True)
            return
        caption = words()
        prepared[0][1]["client_id"] = client
        prepared[0][1].update(history.reply_link(frame, "owner"))
        previous = history.seq
        try:
            # One album, one receipt. There must be no await inside this transaction.
            with history._db:
                history._db.execute("BEGIN IMMEDIATE")
                events = [history.add(event) for _, event in prepared]
        except Exception:
            history.seq = previous
            for _, event in prepared:
                (adapter._files_dir / event["file"]).unlink(missing_ok=True)
            raise
        await adapter._ack(history.receipt(client), origin)
        await adapter._push_others(events[0], origin)
        events = events[1:]
    for event in events:
        await adapter._push(event)
    await adapter.handle_message(
        MessageEvent(
            text=caption,
            message_type=MessageType.PHOTO,
            source=adapter._source("owner", mid),
            message_id=mid,
            media_urls=[str(c.path) for c, _ in prepared],
            media_types=["image/jpeg"] * len(parts),
            media_text_inlined=[False] * len(parts),
            raw_message={"type": "file"},
            timestamp=datetime.now(tz=UTC),
            channel_prompt=adapter._channel_prompt("owner"),
            channel_context=ticket_context(adapter, dict(prepared[-1][1], text=caption,
                                                          reply_to=prepared[0][1].get("reply_to"))),
        )
    )

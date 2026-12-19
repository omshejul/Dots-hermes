"""Multiple selected photos become one inbound Hermes turn."""

import asyncio
import base64
import time
import uuid
from datetime import UTC, datetime


async def album(adapter, frame):
    from gateway.platforms.base import cache_media_bytes
    from gateway.platforms.event import MessageEvent, MessageType

    parts = frame["photos"]
    if not 2 <= len(parts) <= 10:
        raise ValueError("Invalid album size")
    caption = str(frame.get("caption", ""))[:16000]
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
                    "text": caption if not i else "",
                    "ts": int(time.time() * 1000),
                    "file": stored.name,
                    "name": name,
                    "mime": "image/jpeg",
                    "media": "image",
                    "size": len(data),
                },
            )
        )
    events = [adapter._history.add(event) for _, event in prepared]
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
        )
    )

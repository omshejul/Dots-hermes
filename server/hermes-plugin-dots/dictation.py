"""Transient dictation only. No chat history, logging or audio fallback."""

import asyncio
import base64
import tempfile
from pathlib import Path

_lock = asyncio.Semaphore(1)


async def transcribe(encoded):
    import aiohttp
    from dotenv import dotenv_values

    audio = base64.b64decode(encoded, validate=True)
    if not 0 < len(audio) <= 10 * 1024 * 1024:
        raise ValueError("Invalid size")
    key = dotenv_values(Path.home() / ".config/openai.env")["OPENAI_API_KEY"]
    async with (
        _lock,
        aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=90)) as client,
    ):
        with tempfile.TemporaryDirectory() as root:
            src = Path(root) / "input.m4a"
            src.write_bytes(audio)
            proc = await asyncio.create_subprocess_exec(
                "ffmpeg",
                "-nostdin",
                "-loglevel",
                "error",
                "-protocol_whitelist",
                "file",
                "-enable_drefs",
                "0",
                "-f",
                "mov",
                "-i",
                str(src),
                "-vn",
                "-t",
                "1810",
                "-ac",
                "1",
                "-ar",
                "16000",
                "-c:a",
                "aac",
                "-b:a",
                "48k",
                "-f",
                "segment",
                "-segment_time",
                "240",
                "-reset_timestamps",
                "1",
                root + "/part%03d.m4a",
                stderr=asyncio.subprocess.DEVNULL,
            )
            try:
                if await asyncio.wait_for(proc.wait(), 45):
                    raise ValueError("Invalid audio")
            finally:
                if proc.returncode is None:
                    proc.kill()
                    await proc.wait()
            texts = []
            for part in sorted(Path(root).glob("part*.m4a")):
                data = aiohttp.FormData()
                data.add_field("model", "gpt-transcribe")
                data.add_field(
                    "file",
                    part.read_bytes(),
                    filename="speech.m4a",
                    content_type="audio/mp4",
                )
                async with client.post(
                    "https://api.openai.com/v1/audio/transcriptions",
                    data=data,
                    headers={"Authorization": "Bearer " + key},
                ) as response:
                    response.raise_for_status()
                    texts.append((await response.json())["text"].strip())
            return " ".join(texts).strip()

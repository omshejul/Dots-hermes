"""Private OpenAI dictation. No chat history, transcripts in logs or server audio archive."""

import asyncio
import base64
import io
import tempfile
import wave
from pathlib import Path

_lock = asyncio.Semaphore(1)
_live_lock = asyncio.Semaphore(1)
RATE = 24000


def _headers():
    from dotenv import dotenv_values
    key = dotenv_values(Path.home() / ".config/openai.env")["OPENAI_API_KEY"]
    return {"Authorization": "Bearer " + key}


async def _stream(phone, api):
    """One recording, one explicit commit. Only its matching completion is definitive."""
    import aiohttp

    await api.send_json({"type": "session.update", "session": {
        "type": "transcription", "audio": {"input": {
            "format": {"type": "audio/pcm", "rate": RATE},
            "transcription": {"model": "gpt-live-transcribe"}, "turn_detection": None,
        }},
    }})
    total = 0
    committed = False

    async def upload():
        nonlocal total, committed
        while True:
            message = await phone.receive(timeout=15)
            if message.type == aiohttp.WSMsgType.BINARY:
                size = len(message.data)
                if not 0 < size <= 24000 or size % 2 or total + size > 1800 * RATE * 2:
                    raise ValueError("Invalid dictation block")
                total += size
                await api.send_json({"type": "input_audio_buffer.append",
                                     "audio": base64.b64encode(message.data).decode("ascii")})
            elif message.type == aiohttp.WSMsgType.TEXT and message.data == f"finish:{total}" and total:
                committed = True
                await api.send_json({"type": "input_audio_buffer.commit"})
                return
            else:
                raise ValueError("Recording cancelled or incomplete")

    async def receive():
        item = None
        while True:
            event = await api.receive_json()
            kind = event.get("type")
            if kind == "conversation.item.input_audio_transcription.delta":
                await phone.send_json({"delta": event["delta"]})
            elif kind == "input_audio_buffer.committed":
                if not committed or item is not None:
                    raise ValueError("Unexpected audio turn")
                item = event["item_id"]
            elif kind == "conversation.item.input_audio_transcription.completed":
                text = event["transcript"].strip()
                if not item or event.get("item_id") != item or not text:
                    raise ValueError("Incomplete dictation")
                await phone.send_json({"final": text, "bytes": total})
                return
            elif kind in ("error", "conversation.item.input_audio_transcription.failed"):
                raise ValueError("Live transcription unavailable")

    jobs = [asyncio.create_task(fn()) for fn in (upload, receive)]
    try:
        # Long pauses are normal. Only start a finalization timeout after the phone stops.
        done, _ = await asyncio.wait(jobs, return_when=asyncio.FIRST_COMPLETED)
        for task in done:
            task.result()
        await asyncio.wait_for(asyncio.gather(*jobs), timeout=20)
    finally:
        for job in jobs:
            job.cancel()
        await asyncio.gather(*jobs, return_exceptions=True)


async def live(phone):
    import aiohttp
    try:
        if _live_lock.locked():
            return
        async with _live_lock, asyncio.timeout(1830), aiohttp.ClientSession() as client:
            async with client.ws_connect("wss://api.openai.com/v1/realtime?intent=transcription",
                                         headers=_headers(), heartbeat=20) as api:
                await _stream(phone, api)
    except (OSError, ValueError, KeyError, TypeError, TimeoutError, aiohttp.ClientError):
        # The phone keeps the recording and uses file transcription after any interruption.
        pass
    finally:
        await phone.close()


async def transcribe_pcm(encoded):
    """Bounded retry from the phone's private copy, with no second lossy encoding."""
    if not isinstance(encoded, str) or len(encoded) > 8 * 1024 * 1024:
        raise ValueError("Invalid audio size")
    audio = base64.b64decode(encoded, validate=True)
    if not 0 < len(audio) <= 120 * RATE * 2 or len(audio) % 2:
        raise ValueError("Invalid PCM")
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wav:
        wav.setparams((1, 2, RATE, 0, "NONE", ""))
        wav.writeframes(audio)
    async with _lock:
        return await transcribe_wav(buf.getvalue(), timeout=120)


async def transcribe_wav(audio, timeout):
    import aiohttp
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=timeout)) as client:
        return await _file_text(client, audio, "speech.wav", "audio/wav")


async def _file_text(client, audio, name, mime):
    import aiohttp
    data = aiohttp.FormData()
    data.add_field("model", "gpt-transcribe")
    data.add_field("file", audio, filename=name, content_type=mime)
    async with client.post("https://api.openai.com/v1/audio/transcriptions",
                           data=data, headers=_headers()) as response:
        response.raise_for_status()
        return (await response.json())["text"].strip()


async def transcribe(encoded):
    import aiohttp

    audio = base64.b64decode(encoded, validate=True)
    if not 0 < len(audio) <= 10 * 1024 * 1024:
        raise ValueError("Invalid size")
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
                texts.append(await _file_text(client, part.read_bytes(), "speech.m4a", "audio/mp4"))
            return " ".join(texts).strip()

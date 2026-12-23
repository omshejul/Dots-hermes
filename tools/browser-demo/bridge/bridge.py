"""Menaka Test viewer for one new tab in the Mac's existing work profile."""
import asyncio
import hmac
import os
from pathlib import Path
import re
import socket
import stat
import sys
from types import SimpleNamespace
from urllib.parse import urlsplit
import uuid

from aiohttp import ClientError, ClientSession, ClientTimeout, UnixConnector, web, WSMsgType

sys.path.insert(0, str(Path.home() / ".hermes/plugins"))
from dots import delegation

MAC = "browser.sock"
IDLE = 300


class WorkTab(delegation.LiveBrowser):
    """Only the job and tab we opened exist from this viewer’s perspective."""

    def __init__(self, ws):
        super().__init__(SimpleNamespace(a=self))
        self._clients = {ws: dict(native=True, browser_live=True, foreground=True)}
        self.job = uuid.uuid4().hex
        self.ident = None

    def _jobs(self):
        return {self.job: "work_browser"}

    async def _push(self, frame, ws):
        await ws.send_json(frame)

    async def _tabs(self, jobs):
        listing = await delegation._browser_request(MAC, "/live")
        for row in (listing or {}).get("tabs", []):
            if row.get("job") == self.job and row.get("id") == self.ident and row.get("work") is True:
                yield (self.job, MAC, self.ident), row

    # Earlier gateways discover one tab through _find instead of iterating _tabs.
    async def _find(self, jobs):
        return await anext(self._tabs(jobs), (None, {}))

    async def open(self, url):
        # A long first navigation would stall the serial relay for another active job.
        if (await delegation._browser_request(MAC, "/live") or {}).get("tabs") != []:
            raise ConnectionError
        # Navigation takes longer than the four-second live control deadline.
        path = Path.home() / ".config/menaka-work" / MAC
        async with ClientSession(connector=UnixConnector(path=str(path)), timeout=ClientTimeout(total=35)) as http:
            async with http.post("http://localhost/navigate", allow_redirects=False,
                                 json=dict(url=url, job=self.job, newTab=True)) as response:
                if response.status != 200:
                    raise ConnectionError
                self.ident = str(uuid.UUID((await response.json())["tabId"]))
        await self._poll()
        if not self.tab:
            raise ConnectionError
        self.start()

    async def shutdown(self):
        self._clients.clear()
        try:
            await super().shutdown()
        finally:
            if self.ident:
                await delegation._browser_request(MAC, f"/tabs/{self.ident}/close", {})


async def receive(ws, seconds):
    # A WebSocket ping answers a transport check, not a new viewer action.
    msg = await asyncio.wait_for(ws.receive(), seconds)
    if msg.type in (WSMsgType.CLOSED, WSMsgType.CLOSE, WSMsgType.CLOSING, WSMsgType.ERROR):
        return None
    if msg.type != WSMsgType.TEXT or not isinstance(data := msg.json(), dict):
        raise ValueError
    return data


def application(token_path):
    # Only the existing paired installation can use the signed-in profile.
    if stat.S_IMODE(token_path.parent.stat().st_mode) != 0o700:
        raise ValueError("Use a private 0700 token directory")
    if stat.S_IMODE(token_path.stat().st_mode) != 0o600:
        raise ValueError("Use a 0600 token file")
    token = token_path.read_text().strip()
    if not re.fullmatch("[a-f0-9]{64}", token):
        raise ValueError("Invalid test token")
    binding = token_path.with_name(token_path.name + ".device")
    active = None
    idle = None

    async def reset_timer(app):
        nonlocal idle
        idle = asyncio.get_running_loop().call_later(IDLE, sys.exit, 0)

    async def shutdown(app):
        idle.cancel()
        if active is not None:
            await active.close(code=1001)

    async def browser(request):
        nonlocal active
        device = request.headers.get("X-Menaka-Test-Device", "")
        auth = request.headers.get("Authorization", "").encode()
        if ("Origin" in request.headers or not hmac.compare_digest(auth, b"Bearer " + token.encode())
                or not re.fullmatch(r"[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}", device)
                or not binding.is_file() or not hmac.compare_digest(binding.read_bytes(), device.encode())):
            raise web.HTTPUnauthorized()
        if active is not None:
            raise web.HTTPConflict()
        ws = web.WebSocketResponse(max_msg_size=16384, compress=False, heartbeat=45, timeout=3)
        active = ws
        idle.cancel()
        tab = WorkTab(ws)
        try:
            await ws.prepare(request)
            first = await receive(ws, 10)
            if first is None:
                return ws
            url = first.get("url")
            if (first != dict(type="open", url=url) or not isinstance(url, str)
                    or not 1 <= len(url) <= 4096 or not url.startswith("https://")
                    or not urlsplit(url).hostname or urlsplit(url).username is not None):
                raise ValueError
            # The Mac relay independently checks public DNS and redirects for every request.
            await tab.open(url)
            while (frame := await receive(ws, IDLE)) is not None:
                if frame.get("type") not in ("browser_watch", "browser_input"):
                    raise ValueError
                await tab.receive(ws, frame)
        except (ValueError, RecursionError):
            await ws.close(code=1008)
        except (ClientError, OSError, KeyError, TimeoutError):
            await ws.close(code=1013)
        finally:
            # Closing the socket can cancel the handler midway through releasing control.
            cleanup = asyncio.create_task(tab.shutdown())
            try:
                await asyncio.shield(cleanup)
            except asyncio.CancelledError:
                await cleanup
                raise
            finally:
                active = None
                await reset_timer(request.app)
        return ws

    app = web.Application()
    app.router.add_get("/dots/test-browser", browser, allow_head=False)
    app.on_startup.append(reset_timer)
    app.on_shutdown.append(shutdown)
    return app


if __name__ == "__main__":
    os.umask(0o077)
    listener = socket.socket(fileno=3)
    if listener.getsockname() != "/run/menaka-browser-test.sock":
        raise SystemExit("Expected the Menaka Test Unix socket")
    web.run_app(application(Path(sys.argv[1])), sock=listener, access_log=None, print=None)

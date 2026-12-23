"""Disposable owner job and mocked Unix relays. No network or account data."""
import sqlite3
import time
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, call, patch

from . import delegation as d
from .adapter import DotsAdapter


class BrowserView(IsolatedAsyncioTestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        d.init(self.db)
        self.job = "a" * 32
        self.db.execute("""INSERT INTO work_jobs (id,turn,kind,created,state,return_session)
                           VALUES (?, 't','browser',?,'pending','owner')""", (self.job, int(time.time())))
        self.event = dict(type="message", seq=1, chat="owner", role="user")
        self.phone = object()
        self.peer = object()
        attrs = dict(native=True, web=None, browser_live=True, foreground=True)
        self.clients = {self.phone: attrs.copy(), self.peer: attrs.copy(), "old": dict(attrs, browser_live=False),
                        "web": dict(attrs, web="paired", native=False), "bg": dict(attrs, foreground=False)}
        self.push = AsyncMock()
        self.a = NS(_clients=self.clients, _push=self.push)
        self.r = NS(a=self.a, hist=NS(reset_seq=0, get=lambda t: self.event), db=self.db,
                    runner=NS(session_store=NS(peek_session_id=lambda key: "owner")))
        self.live = self.a._live_browser = d.LiveBrowser(self.r)
        self.tab = dict(job=self.job, work=False, id="v_one", epoch=2, desktop=False, host="example.org", owner=None)
        self.calls = []
        self.request = self.enterContext(patch.object(d, "_browser_request", side_effect=self.broker))
        # Drive each poll explicitly to exercise state transitions deterministically.
        self.start = self.enterContext(patch.object(self.live, "start"))

    async def broker(self, socket, path, body=None):
        self.calls.append((socket, path, body))
        if path == "/live":
            return dict(tabs=[dict(self.tab)])
        self.assertEqual(path, f"/tabs/{self.tab['id']}/live")
        action = body["action"]
        if action in ("take", "release", "viewport") or (action == "stop" and self.tab["owner"]):
            self.tab["epoch"] += 1
            if action == "viewport":
                self.tab["desktop"] = body["desktop"]
            else:
                self.tab["owner"] = body["owner"] if action == "take" else None
        if action == "watch" and body.get("lastFrame") != self.tab["epoch"]:
            return dict(self.tab, data="/9j/2Q==", frame=self.tab["epoch"], width=412, height=838)
        return dict(self.tab)

    def frames(self, ws, kind):
        return [call.args[0] for call in self.push.await_args_list
                if call.args[1] is ws and call.args[0]["type"] == kind]

    async def watch(self, take=False, on=True, ws=None, **fields):
        ws = ws or self.phone
        msg = dict(type="browser_watch", on=on, takeover=take, epoch=self.tab["epoch"],
                   session=self.clients.get(ws, {}).get("live_session"))
        await DotsAdapter._on_frame(self.a, {**msg, **fields}, ws)

    async def action(self, **fields):
        msg = dict(type="browser_input", session=self.clients[self.phone].get("live_session"),
                   action="click", x=.3, y=.5, seq=1, epoch=self.tab["epoch"])
        await DotsAdapter._on_frame(self.a, {**msg, **fields}, self.phone)

    async def test_opt_in_auth_and_no_idle_frames_or_replay(self):
        writes = self.db.total_changes
        self.assertTrue(await self.live._poll())
        self.assertEqual(self.calls, [("vps.sock", "/live", None)])
        session = self.frames(self.phone, "browser_active")[0]["session"]
        self.assertNotEqual(session, self.clients[self.peer]["live_session"])
        for ws in ("web", "old", "bg", "unknown", self.peer):
            await self.watch(ws=ws, session=session)
        self.assertEqual(len(self.calls), 1)
        await self.watch()
        await self.live._poll()
        self.assertEqual(len(self.frames(self.phone, "browser_frame")), 1)
        self.assertEqual(self.calls[-1][-1]["lastFrame"], 2)
        for ws in ("web", "old", "bg", self.peer, None):
            self.assertFalse(self.frames(ws, "browser_frame"))
        self.assertNotIn("v_one", str(self.push.await_args_list))
        self.assertNotIn(self.job, str(self.push.await_args_list))
        self.assertEqual(self.db.total_changes, writes)

    async def test_finish_closes_all_matching_tabs_on_both_hosts_without_a_viewer(self):
        self.clients.clear()
        await self.live.close_finished()
        self.request.assert_not_awaited()
        self.db.execute("UPDATE work_jobs SET state='ready'")
        self.request.side_effect = [
            dict(tabs=[self.tab, dict(self.tab, id="v_two"), dict(self.tab, job="b"*32),
                       dict(self.tab, id="../unsafe"), dict(self.tab, work=True)]),
            {}, {}, dict(tabs=[dict(self.tab, id="mac"), dict(self.tab, job=None)]), {}]
        await self.live.close_finished()
        self.assertEqual(self.request.await_args_list, [
            call("vps.sock", "/live"), call("vps.sock", "/tabs/v_one/close", {}),
            call("vps.sock", "/tabs/v_two/close", {}), call("browser.sock", "/live"),
            call("browser.sock", "/tabs/mac/close", {})])
        self.push.assert_not_awaited()

    async def test_cancelled_work_waits_for_handback_and_retries_a_disconnected_mac(self):
        self.db.execute("UPDATE work_jobs SET kind='work_browser'")
        d.cancel_requested(self.db, "t")
        tab = dict(self.tab, id="work", work=True)
        self.request.side_effect = [None, dict(tabs=[dict(tab, owner="phone")]), dict(tabs=[tab]), {}]
        for now in (100, 101, 105, 150, 200):
            with patch.object(d.time, "monotonic", return_value=now):
                await self.live.close_finished()
        self.assertEqual(self.request.await_args_list,
                         [call("browser.sock", "/live")]*3 + [call("browser.sock", "/tabs/work/close", {})])

    async def test_restart_recovers_failed_and_skipped_tabs_but_leaves_active_work(self):
        self.db.execute("UPDATE work_jobs SET state='failed'")
        self.db.executemany("""INSERT INTO work_jobs(id,turn,kind,state,created)
                            VALUES (?,?,'browser',?,?)""",
                            [(key*32,key,state,time.time()) for key,state in
                             (("b","skipped"),("c","pending"),("d","unconfirmed"))])
        self.request.side_effect = [dict(tabs=[dict(self.tab, id=k, job=k*32) for k in "abcd"]),
                                    {}, {}, dict(tabs=[])]
        await d.LiveBrowser(self.r).close_finished()
        self.assertCountEqual([c.args[1] for c in self.request.await_args_list if len(c.args) == 3],
                              ["/tabs/a/close", "/tabs/b/close"])

    async def test_take_release_stale_duplicate_foreign_and_invalid_input(self):
        await self.live._poll()
        await self.watch()
        await self.action()
        self.assertEqual(len(self.calls), 2)
        await self.watch(True)
        self.assertTrue(self.frames(self.phone, "browser_frame")[-1]["control"])
        before = len(self.calls)
        await self.watch(True, ws=self.peer)
        await self.action(epoch=2)
        await self.action(session="foreign")
        await self.action(x=float("nan"))
        await self.action(action="key", key="Ctrl+V")
        await self.action(action="type", text="x"*2001)
        await self.action(action="evaluate")
        await self.action(seq=True)
        await self.action(extra="must not pass")
        await self.action()
        self.assertEqual(len(self.calls), before + 1)
        self.assertNotIn("extra", self.calls[-1][2])
        await self.action(action="viewport", seq=2, desktop=True)
        self.assertTrue(self.frames(self.phone, "browser_frame")[-1]["desktop"])
        await self.action(epoch=3, seq=3)
        self.assertEqual(self.calls[-1][2]["action"], "watch")
        await self.watch(False)
        self.assertFalse(self.frames(self.phone, "browser_active")[-1]["control"])
        before = len(self.calls)
        await self.action(seq=4)
        self.assertEqual(len(self.calls), before)

    async def test_gateway_supplies_expiration_and_never_expires_cleanup(self):
        now = int(time.time())
        with patch.object(d.time, "time", return_value=now):
            await self.live._poll()
            await self.watch()
            await self.watch(True)
            await self.action(expires=1)
            await self.action(action="viewport", desktop=True, seq=2)
            await self.watch(False)
            await self.watch(on=False)
        actions = {body["action"]: body for _, _, body in self.calls if body}
        for op in ("watch", "take", "click", "viewport"):
            self.assertEqual(actions[op]["expires"], now * 1000 + 3500)
        for op in ("stop", "release"):
            self.assertNotIn("expires", actions[op])

    async def test_same_host_navigation_clears_old_frame_and_rejects_stale_input(self):
        await self.live._poll()
        await self.watch(True)
        old = self.tab["epoch"]
        self.tab["epoch"] += 1
        self.request.side_effect = lambda *args: dict(self.tab)
        await self.live._poll()
        self.assertIsNone(self.live.frame)
        self.assertEqual(self.frames(self.phone, "browser_active")[-1]["epoch"], old + 1)
        before = self.request.await_count
        await self.action(epoch=old)
        await self.action(epoch=old + 1)
        self.assertEqual(self.request.await_count, before)
        self.request.side_effect = self.broker
        await self.live._poll()
        self.assertEqual(self.frames(self.phone, "browser_frame")[-1]["epoch"], old + 1)
        await self.action()
        self.assertEqual(self.calls[-1][2]["action"], "click")

    async def test_disconnected_controller_loses_lease_then_watch_only(self):
        await self.live._poll()
        await self.watch(True)
        old = self.clients[self.phone]["live_session"]
        del self.clients[self.phone]
        await self.live.presence(self.phone)
        self.assertEqual(self.calls[-1][2]["action"], "stop")
        self.assertIsNone(self.tab["owner"])
        self.assertIsNone(self.live.viewer)
        await self.watch(ws=self.peer, take=True, session=old)
        self.assertIsNone(self.live.viewer)
        await self.watch(ws=self.peer)
        self.assertFalse(self.frames(self.peer, "browser_frame")[-1]["control"])

    async def test_stop_refreshes_epoch_and_presence_revokes_old_session(self):
        await self.live._poll()
        await self.watch(True)
        old = self.clients[self.phone]["live_session"]
        await self.watch(on=False)
        self.assertEqual(self.frames(self.phone, "browser_active")[-1]["epoch"], self.tab["epoch"])
        await self.watch(epoch=self.tab["epoch"] - 1)
        self.assertFalse(self.frames(self.phone, "browser_frame")[-1]["control"])
        await self.watch(True)
        for foreground in (False, True):
            await DotsAdapter._on_frame(self.a, dict(type="presence", foreground=foreground), self.phone)
        self.assertIsNone(self.tab["owner"])
        self.assertNotEqual(old, self.clients[self.phone]["live_session"])

    async def test_cancel_while_frame_is_in_flight(self):
        await self.live._poll()
        await self.watch(True)
        self.push.reset_mock()
        async def cancel(*args):
            d.cancel_requested(self.db, "t")
            return dict(self.tab, data="/9j/2Q==", width=412, height=838)
        self.request.side_effect = cancel
        await self.live._poll()
        self.assertFalse(self.frames(self.phone, "browser_frame"))
        self.assertEqual(self.frames(self.phone, "browser_active")[-1]["session"], "")
        self.request.reset_mock()
        self.assertFalse(await self.live._poll())
        self.request.assert_not_awaited()

    async def test_rooms_unrelated_jobs_and_signed_profile_cannot_leak(self):
        self.event["room"] = "other"
        self.assertFalse(await self.live._poll())
        self.request.assert_not_awaited()
        self.event.pop("room")
        self.tab["job"] = "b"*32
        await self.live._poll()
        self.assertIsNone(self.live.tab)
        self.tab.update(job=self.job, work=True)
        await self.live._poll()
        self.assertIsNone(self.live.tab)
        self.db.execute("UPDATE work_jobs SET kind='work_browser'")
        self.calls.clear()
        await self.live._poll()
        self.assertEqual(self.calls, [("browser.sock", "/live", None)])
        self.assertEqual(self.live.tab, (self.job, "browser.sock", "v_one"))
        self.r.hist.reset_seq = 1
        self.assertFalse(await self.live._poll())
        self.assertIsNone(self.live.tab)

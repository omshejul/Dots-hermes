"""Run the real Hermes adapter lifecycle offline with a fictional lookup and model."""
import asyncio
import json
import time
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import ANY, AsyncMock, Mock, patch

from gateway.config import Platform, PlatformConfig
from gateway.platforms.event import MessageEvent

from . import adapter, delegation, heartbeat, reminders
from .clear_main import KEY
from .place_bridge import PlaceBridge


class WorkGateway(IsolatedAsyncioTestCase):
    def _gateway(self):
        home = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.dict(Platform._value2member_map_))
        self.enterContext(patch.dict(Platform._member_map_))
        Platform._add_pseudo_member("dots")
        self.enterContext(patch.object(adapter, "get_hermes_home", return_value=home))
        self.enterContext(patch.object(adapter, "_extra_or_secret",
                                       lambda extra, key, env, default="": extra.get(key, default)))
        self.enterContext(patch("gateway.delivery_ledger.ledger_enabled", return_value=False))
        self.enterContext(patch.object(heartbeat, "allowed", return_value=True))
        inspect = self.enterContext(patch.object(delegation, "inspect", return_value=("ready", "Fictional findings")))
        a = adapter.DotsAdapter(PlatformConfig(extra={"agent_name": "Menaka"}))
        self.addCleanup(a._history._db.close)
        self.addCleanup(a._usage._db.close)
        a._running = True  # No connect(), listeners, credentials or remote delivery.
        a._notify, a._push = Mock(), AsyncMock()
        runner = NS(session_store=NS(peek_session_id=lambda key: "sid" if key == KEY else None),
                    _is_session_running=lambda key: False, _session_key_for_source=a._source_session_key)
        r = a.reminders = reminders.Reminders(a, runner, home)
        a.places = PlaceBridge(a)
        a.heartbeat_schedule = heartbeat.HeartbeatSchedule(r.db)
        return a, r, inspect

    async def test_voice_result_goes_only_to_audio_then_chat_resumes(self):
        a, r, _ = self._gateway()
        received = []

        async def model(event):
            received.append(event)
            return "The green train stops at six." if len(received) == 1 else "Hello again!"

        a.set_message_handler(model)
        result = await asyncio.wait_for(a._voice_request("What time is the train?", ""), 5)
        self.assertEqual(result, "The green train stops at six.")
        if task := a._session_tasks.get(KEY):
            await asyncio.wait_for(task, timeout=5)
        self.assertFalse(received[0].allow_gateway_control)
        self.assertFalse(a._call_active)
        self.assertEqual(r.hist.seq, 0)
        a._notify.assert_not_called()
        self.assertFalse(any(c.args[0]["type"] in ("message", "read", "tool") for c in a._push.await_args_list))
        r.hist.add(dict(type="message", chat="owner", role="user", id="next", ts=int(time.time()*1000),
                        text="Hey", final=True))
        await a.handle_message(MessageEvent(text="Hey", source=a._source("owner", "next"), message_id="next"))
        await asyncio.wait_for(a._session_tasks[KEY], timeout=5)
        last = r.hist.page("owner", None, 1)[0][-1]
        self.assertEqual((last["turn"], last["text"]), ("next", "Hello again!"))

    async def test_instagram_request_runs_once_as_an_ordinary_app_request(self):
        a, r, _ = self._gateway()
        received = []

        async def model(event):
            received.append((event, a.places.private_turn(event.message_id)))
            return "Your recap is ready."

        a.set_message_handler(model)
        with patch.object(a, "_owner_busy", return_value=True):
            self.assertEqual((await a.continue_from_instagram("m1", "make it", "2026 recap"))["status"], "busy")
        self.assertEqual(r.hist.seq, 0)
        self.assertEqual((await a.continue_from_instagram("m1", "make it", "2026 recap"))["status"], "continued")
        if task := a._session_tasks.get(KEY):
            await asyncio.wait_for(task, timeout=5)
        self.assertEqual((await a.continue_from_instagram("m1", "make it", "2026 recap"))["status"], "already_continued")
        (event, private), = received
        self.assertTrue(private)
        self.assertEqual(event.text, "From Instagram: make it\n\n2026 recap")
        self.assertIn("no permission to message anyone", event.channel_context)
        asked, answer = r.hist.page("owner", None, 2)[0]
        self.assertEqual((asked["role"], answer["text"], answer["turn"]), ("user", "Your recap is ready.", asked["id"]))

    async def test_instagram_t3_launches_once_and_returns_only_in_the_owner_app(self):
        from . import instagram_bridge as ig
        a, r, inspect = self._gateway()
        db = ig.open_db(r.home)
        self.addCleanup(db.close)
        brief = "Compare pottery at noon and painting at 2 pm for an early finish."
        args = dict(tool="instagram_continue_in_app", message_id="m", brief=brief, t3_kind="review")
        results = []

        async def dm(role, mid, payload):
            args["owner_turn"] = json.loads(payload)["owner_turn"]
            results.append(await a.places.call(args))
            results.append(await a.places.call(dict(args, t3_kind="")))
            return {}

        channel = ig.Channel(Mock(), db, dm, "11", "22")
        model = AsyncMock(return_value="Pottery starts earlier.")
        a.set_message_handler(model)
        with patch.object(adapter, "_live_adapter", a), patch.object(ig, "HOME", r.home), patch.object(
                delegation, "command", return_value=dict(threadId="tid", runId="rid")) as cli:
            await channel.respond("dm", dict(role="owner", id="m", kind="text", text="Help me choose",
                                             caption="Unrelated caption"))
            results.append(await a.places.call(args))
        self.assertEqual(results, [dict(status=s) for s in ("continued", "already_continued", "stale")])
        model.assert_not_awaited()
        cli.assert_called_once()
        self.assertEqual(cli.call_args.args[:3], ("start", str(delegation.ASSIGNMENTS), "-"))
        prompt = cli.call_args.kwargs["body"]
        self.assertIn(brief, prompt)
        self.assertIn("read-only assignment", prompt)
        for private in ("Help me choose", "Unrelated caption", args["owner_turn"]):
            self.assertNotIn(private, prompt)
        job, turn = r.db.execute("SELECT id,turn FROM work_jobs WHERE state='pending'").fetchone()
        self.assertEqual(r.hist.get(turn)["text"], f"From Instagram: Help me choose\n\n{brief}")
        await delegation.return_one(r)
        if task := a._session_tasks.get(KEY):
            await asyncio.wait_for(task, timeout=5)
        await delegation.return_one(r)
        inspect.assert_called_once_with(job, "tid", "rid", "review")
        model.assert_awaited_once()
        self.assertIn("Fictional findings", model.await_args.args[0].text)
        original, result = r.hist.page("owner", None, 5)[0]
        self.assertEqual((original["id"], result["reply_to"], result["text"]), (turn, turn, model.return_value))
        self.assertEqual(r.db.execute("SELECT state,return_session FROM work_jobs").fetchall(), [("answered", None)])
        channel.client.send_text.assert_not_called()

    async def test_instagram_t3_reserves_only_valid_work_and_never_replays_an_uncertain_start(self):
        a, r, _ = self._gateway()
        handoff = a.continue_from_instagram
        url = "https://example.invalid/classes"
        with patch.object(delegation, "start", side_effect=TimeoutError) as start:
            for kind in ("personal", "status", "send", "work_browser"):
                self.assertEqual((await handoff("m", "Check classes", url, t3_kind=kind))["status"], "invalid")
            with patch.object(a, "_owner_busy", return_value=True):
                self.assertEqual(await handoff("m", "Compare", "Details", t3_kind="review"), {"status": "busy"})
            self.assertEqual(r.hist.seq, 0)
            start.assert_not_called()
            result = await handoff("m", f"Check {url}", url, t3_kind="work_browser")
            self.assertEqual(result["status"], "unconfirmed")
            self.assertEqual((await handoff("m", "Check", "again"))["status"], "already_continued")
            self.assertEqual((await handoff("m", "Check", "again", t3_kind="review"))["status"], "already_continued")
            start.assert_called_once_with(ANY, "work_browser", url, False)
            self.assertEqual(r.db.execute("SELECT state FROM work_jobs").fetchall(), [("unconfirmed",)])

    async def test_owner_result_and_next_message_share_the_live_gateway_route(self):
        a, r, inspect = self._gateway()
        job, original = "a" * 32, "b" * 32
        now = int(time.time())
        r.hist.add(dict(type="message", chat="owner", role="user", id=original, ts=now * 1000,
                        text="When is the pottery class?", final=True))
        r.db.execute("""INSERT INTO work_jobs (id,turn,kind,created,thread,run,state,return_session)
                        VALUES (?,?,'inbox',?,'thread','run','pending','sid')""", (job, original, now))

        received, tools = [], []

        async def model(event):
            received.append(event)
            if event.internal:
                # Exercise a real local tool against the disposable profile.
                tools.append(await a.places.call(dict(tool="heartbeat", situation="resolved")))
                return "The class starts at noon."
            return "Good morning!"

        a.set_message_handler(model)
        await delegation.return_one(r)
        if task := a._session_tasks.get(KEY):
            await asyncio.wait_for(task, timeout=5)
        wake, = received
        self.assertTrue(wake.internal and not wake.allow_gateway_control)
        self.assertEqual((wake.message_id, wake.reply_anchor_override), ("work-" + job, original))
        self.assertEqual(a._event_session_key(wake), KEY)
        self.assertEqual(wake.metadata["gateway_session_key"], KEY)
        self.assertEqual(wake.metadata["gateway_session_id"], "sid")
        self.assertTrue(wake.metadata["gateway_session_strict"])
        self.assertIn("Fictional findings", wake.text)
        self.assertIn(original, wake.channel_context)
        self.assertEqual(tools[0]["status"], "assessed")
        self.assertIsNone(a._work_return)
        frames = [call.args[0] for call in a._push.await_args_list]
        self.assertFalse(any(f["type"] == "read" or
                             (f["type"] == "activity" and f["state"] != "idle") for f in frames))
        result, = [f for f in frames if f["type"] == "message"]
        self.assertTrue(result["work_result"] and result["reminder"])
        self.assertEqual((result["chat"], result["reply_to"], result["turn"]), ("owner", original, original))
        self.assertEqual(result["text"], "The class starts at noon.")
        a._notify.assert_called_once()
        self.assertNotIn("noon", a._notify.call_args.args[2])
        self.assertNotIn("Fictional findings", str(r.hist.page("owner", None, 10)))
        r.db.execute("UPDATE work_jobs SET checked=0")
        await delegation.return_one(r)
        inspect.assert_called_once()
        self.assertNotIn(KEY, a._active_sessions)

        # The very next turn must have normal owner activity, routing and replies.
        r.hist.add(dict(type="message", chat="owner", role="user", id="next", text="Hello", ts=now * 1000))
        await a.handle_message(MessageEvent(text="Hello", message_id="next", source=a._source("owner", "next")))
        await asyncio.wait_for(a._session_tasks[KEY], timeout=5)
        self.assertEqual([e.internal for e in received], [True, False])
        self.assertTrue(r.hist.get("next")["read"])
        last = r.hist.page("owner", None, 1)[0][-1]
        self.assertEqual((last["turn"], last["text"]), ("next", "Good morning!"))
        self.assertFalse(last.get("work_result"))
        self.assertEqual(a._activity_of("owner"), "idle")

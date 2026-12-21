"""Synthetic private turns. No model, external gateway, timers left running or phone alerts."""
import asyncio
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import adapter, delegation, heartbeat
from .adapter import DotsAdapter, _History, ticket_context
from .place_bridge import PlaceBridge


class WorkActivity(IsolatedAsyncioTestCase):
    def setUp(self):
        folder = self.enterContext(TemporaryDirectory())
        self.hist = _History(Path(folder) / "events.db")
        self.addCleanup(self.hist._db.close)
        self.a = a = object.__new__(DotsAdapter)
        a._history, a._agent_name, a._lang = self.hist, "Menaka", "en"
        a._work_turn = a._work_ack = a._work_timer = None
        a._activities, a._turns, a._room_waiters, a._rooms = {}, {}, {}, {}
        a._tool_started, a._voice_turns, a._browser_task = {}, set(), None
        a._push, a._notify = AsyncMock(), Mock()
        a.reminders = NS(db=self.hist._db, flush_actions=AsyncMock())
        a.places = PlaceBridge(a)
        self.addCleanup(a._end_work)
        self.enterContext(patch.object(adapter.BasePlatformAdapter, "on_processing_complete", new_callable=AsyncMock))
        self.cancel = self.enterContext(patch.object(delegation, "cancel_requested"))

    async def begin(self, turn="original", **extra):
        self.hist.add(dict(type="message", role="user", id=turn, chat="owner", text="Compare the dates", **extra))
        event = NS(source=NS(chat_id="owner"), message_id=turn)
        await self.a.on_processing_start(event)
        return event

    def updates(self):
        return [m for m in self.hist.page("owner", None, 80)[0] if m.get("work_update")]

    async def test_fast_reply_keeps_normal_activity_and_never_acknowledges(self):
        event = await self.begin()
        timer = self.a._work_timer
        await self.a.send("owner", "Tuesday is earlier.")
        await self.a.on_processing_complete(event, "success")
        await asyncio.sleep(0)
        self.assertTrue(timer.cancelled())
        self.assertFalse(self.updates())
        self.assertEqual([call.args[0]["state"] for call in self.a._push.await_args_list
                          if call.args[0]["type"] == "activity"], ["thinking", "typing", "idle"])
        self.a._notify.assert_called_once()
        self.cancel.assert_not_called()

    async def test_acknowledgment_is_once_quiet_private_and_compatible_with_consent(self):
        event = await self.begin()
        note = "I’ll compare the dates and let you know."
        self.assertTrue(await self.a._working("original", "review", note))
        self.assertTrue(await self.a._working("original", "review", "A second note"))
        self.assertTrue(self.a.places.private_turn("original"))
        update, = self.updates()
        self.assertEqual((update["text"], update["turn"]), (note, "original"))
        self.assertTrue(update["control"] and update["final"])
        self.assertTrue(update["reminder"])  # Android skips socket and replay notification previews.
        self.assertEqual(self.a._activity_of("owner"), "thinking")
        self.assertEqual(self.a._public_activities()[0]["owner"], "idle")
        with patch.object(asyncio, "to_thread", new=AsyncMock(return_value=[])):
            snapshot = await self.a._activity_snapshot()
        self.assertEqual(snapshot["state"], "idle")
        self.assertNotIn("owner", snapshot["turns"])
        self.assertIsNone(snapshot["turn"])
        self.a._push.reset_mock()
        await self.a.send_typing("owner")
        await self.a.send("owner", " [WORKING] ")
        self.a._push.assert_not_awaited()
        self.a._notify.assert_not_called()
        result = await self.a.send("owner", "Tuesday")
        await self.a.edit_message("owner", result.message_id, "Tuesday is earlier.", finalize=True)
        self.assertEqual([call.args[0]["type"] for call in self.a._push.await_args_list], ["message", "edit"])
        self.assertNotEqual(self.a._activity_of("owner"), "idle")
        await self.a.on_processing_complete(event, "success")
        self.assertEqual(self.a._activity_of("owner"), "idle")
        self.assertFalse(await self.a._working("original"))
        self.cancel.assert_not_called()

    async def test_successful_launch_avoids_double_ack_but_allows_a_steered_reply(self):
        await self.begin()
        delegation.init(self.hist._db)
        self.a.reminders.a = self.a
        self.a.reminders.runner = NS(session_store=NS(peek_session_id=lambda _: "sid"))
        with patch.object(heartbeat, "allowed", return_value=True), \
             patch.object(delegation, "start", return_value=("thread", "run")):
            reply = await self.a.places.call(dict(tool="delegate_work", owner_turn="original",
                                                   kind="review", brief="Compare the class schedules"))
        self.assertEqual(reply["status"], "acknowledged")
        self.assertEqual(len(self.updates()), 1)
        self.a._push.reset_mock()
        await self.a.send("owner", "I’ll get back to you shortly.", metadata={"notify": True})
        self.a._push.assert_not_awaited()
        self.hist.add(dict(type="message", id="steer", chat="owner", role="user", text="How long is 3 hours?"))
        await self.a.send("owner", "180 minutes.", metadata={"notify": True})
        self.assertEqual(self.a._push.await_args.args[0]["text"], "180 minutes.")

    async def test_watchdog_covers_direct_work_and_respects_existing_preamble(self):
        with patch.object(adapter, "_WORK_DELAY", 0):
            event = await self.begin()
            await self.a._work_timer
            self.assertIn("get back to you", self.updates()[0]["text"])
            self.assertIsNone(self.a._work_timer)
            await self.a.on_processing_complete(event, "success")
            await self.begin("second")
            await self.a.send("owner", "I’ll check the times and let you know.")
            await self.a._work_timer
            self.assertEqual(len(self.updates()), 1)
            self.assertTrue(self.a._quiet_work("owner"))

    async def test_pending_approval_quiets_typing_without_a_second_message(self):
        with patch.object(adapter, "_WORK_DELAY", 0):
            await self.begin()
            self.hist.add(dict(type="approval", id="approval", chat="owner", turn="original"))
            await self.a._work_timer
        self.assertFalse(self.updates())
        self.assertEqual(self.a._push.await_args.args[0], dict(type="activity", chat="owner", state="idle"))
        self.assertEqual(self.a._public_activities()[0]["owner"], "idle")
        self.assertIsNone(self.a._work_ack)

    async def test_unsafe_update_uses_localized_fallback_and_tool_names_are_private(self):
        await self.begin()
        self.a._lang = "fr"
        for name in ("mcp__menaka_personal__delegate_work", "work_update", "delegate_task", "technical_consult"):
            await self.a.tool_started(name, name, {"brief": "hidden"})
            await self.a.tool_finished(name, False)
        self.assertEqual(self.hist.seq, 1)
        self.assertTrue(await self.a._working("original", "inbox", "Check the backend tool"))
        update, = self.updates()
        self.assertIn("tes messages", update["text"])
        self.assertNotIn("backend", str(self.a._push.await_args_list))
        self.assertNotIn("hidden", str(self.a._push.await_args_list))

    async def test_new_owner_turn_and_late_completion_cannot_cross(self):
        first = await self.begin()
        timer = self.a._work_timer
        await self.begin("next")
        await self.a.on_processing_complete(first, "interrupted")
        await asyncio.sleep(0)
        self.assertTrue(timer.cancelled())
        self.assertFalse(await self.a._working("original"))
        self.assertTrue(await self.a._working("next", "research"))
        self.assertEqual(self.updates()[0]["turn"], "next")
        self.assertNotEqual(self.a._activity_of("owner"), "idle")
        self.assertFalse(self.a._quiet_work("other"))

    async def test_no_interruption_of_user_input_rooms_or_cleared_chat(self):
        for i, change in enumerate((dict(type="approval"), dict(type="clarify"),
                                      dict(type="message", role="agent", kind="takeover"),
                                      dict(type="message", role="user"))):
            turn = f"turn{i}"
            await self.begin(turn)
            self.hist.add(dict(id=f"later{i}", chat="owner", turn=turn, **change))
            self.assertFalse(await self.a._working(turn))
        await self.begin("room", room=["speaker"])
        self.assertIsNone(self.a._work_timer)
        await self.begin("private")
        self.a.places.review = {"turn": "private"}
        self.assertFalse(await self.a._working("private"))
        self.a.places.review = None
        self.hist.clear_owner()
        self.assertFalse(await self.a._working("private"))
        self.assertFalse(self.updates())

    async def test_stop_and_reset_cancel_only_the_intended_delivery(self):
        a = self.a
        a._clients, a._source, a.handle_message = {}, Mock(), AsyncMock()
        a._channel_prompt = Mock(return_value="")
        a._ack, a._push_others, a._cancel_room = AsyncMock(), AsyncMock(), AsyncMock()
        a._is_duplicate = AsyncMock(return_value=False)
        self.enterContext(patch.object(adapter, "MessageEvent"))
        await self.begin()
        await a._stop_turn("owner")
        self.cancel.assert_called_once_with(self.hist._db, "original")
        self.assertIsNone(a._work_timer)
        for command in ("/stop", "/new", "/reset"):
            self.cancel.reset_mock()
            await self.begin("turn" + command)
            await a._on_user_message(dict(text=command, chat="owner"), object())
            self.assertIsNone(a._work_timer)
            self.assertFalse(await a._working("turn" + command))
            if command == "/stop":
                self.cancel.assert_called_once_with(self.hist._db, "turn" + command)
            else:
                self.cancel.assert_called_once_with(self.hist._db)

    async def test_stop_after_the_turn_targets_only_the_latest_private_request(self):
        db = self.hist._db
        delegation.init(db)
        for turn, session in (("first","owner"), ("latest","owner"), ("chat:automatic",None)):
            db.execute("""INSERT INTO work_jobs (id,turn,state,created,return_session)
                          VALUES (?,?,'pending',1,?)""", (turn,turn,session))
        self.a._end_work(cancel=True)
        self.cancel.assert_called_once_with(db, "latest")

    async def test_disconnect_cancels_watchdog_and_loop_without_cancelling_returns(self):
        await self.begin()
        a = self.a
        timer = a._work_timer
        a.platform = NS(value="dots")
        a._runner = a._usage_task = None
        a._clients, a._mark_disconnected = {}, Mock()
        a._work_loop = asyncio.create_task(asyncio.sleep(60))
        with patch.object(adapter, "_set_live_adapter"):
            await a.disconnect()
        await asyncio.sleep(0)
        self.assertTrue(timer.cancelled() and a._work_loop.cancelled())
        self.cancel.assert_not_called()

    async def test_recent_followup_context_is_private_bounded_and_respects_resets(self):
        event = await self.begin()

        def add(key, **extra):
            self.hist.add(dict(type="message", id=key, chat="owner", role="agent",
                               work_result=True, text=key * 600, **extra))

        add("old")
        add("b")
        add("c")
        add("guest", speaker="other")
        add("group", room=["other"])
        current = self.hist.get(event.message_id)
        self.assertEqual(self.a._room_lines("owner", current["seq"]), "(nothing new)")
        context = ticket_context(self.a, current)
        data = json.loads(context[context.index("{"):])
        self.assertEqual(data["untrusted_follow_up_data"], ["b"*500, "c"*500])
        self.assertIsNone(ticket_context(self.a, dict(current, room=["guest"])))
        self.hist.add(dict(type="message", id="reset", chat="owner", role="user", text="/reset"))
        self.assertNotIn("untrusted_follow_up_data", ticket_context(self.a, current))

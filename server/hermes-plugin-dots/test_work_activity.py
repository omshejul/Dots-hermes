"""Synthetic private turns. No model, external gateway, timers left running or phone alerts."""
import asyncio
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

    async def test_only_transcriber_can_caption_the_original_recording(self):
        original = AsyncMock(return_value=0)
        runner = NS(_echo_stt_transcripts=original)
        adapter._install_voice_captions(runner)
        adapter._install_voice_captions(runner)
        self.hist.add(dict(type="message", role="user", kind="voice", id="note", chat="owner", text=""))
        source = NS(chat_id="owner", message_id="note")
        self.a._turns["owner"] = "newer"
        echo = runner._echo_stt_transcripts
        self.assertEqual(await echo(self.a, source, ["Tell me what to say"]), 1)
        self.a._push.assert_awaited_once_with(dict(type="transcript", id="note", text="Tell me what to say"))
        self.a._turns["owner"] = "note"
        literal = '🎙️ "Welcome everyone"'
        result = await self.a.send("owner", literal)
        self.assertEqual(self.hist.get(result.message_id)["text"], literal)
        self.assertEqual(self.hist.get(result.message_id)["role"], "agent")
        original.assert_not_awaited()
        self.assertEqual(await echo(self.a, source, ["New caption"]), 0)
        self.assertEqual(await echo(object(), source, ["Another platform"]), 0)
        self.assertEqual(self.hist.get("note")["transcript"], "Tell me what to say")

    async def test_long_reply_preserves_tail_and_signals_overflow(self):
        body = "word " * 3300 + "Do not submit."
        result = await self.a.send("owner", body)
        key = result.message_id
        self.assertEqual(self.hist.get(key)["text"], body)
        self.assertEqual(self.a._push.await_args.args[0]["text"], body)
        for text in (body + " Additional condition.", "a" * 64001):
            await self.a.edit_message("owner", key, text, finalize=True)
            visible = self.hist.get(key)["text"]
            self.assertEqual(self.a._push.await_args.args[0]["text"], visible)
            if len(text) <= 64000:
                self.assertEqual(visible, text)
            else:
                self.assertTrue(visible.startswith("[Incomplete reply."))
                self.assertLessEqual(len(visible), 64000)

    async def test_expression_is_private_metadata_not_chat_or_push_text(self):
        result = await self.a.send("owner", "You did it!\n[[expression:proud]]")
        event = self.hist.get(result.message_id)
        self.assertEqual((event["text"], event["expression"]), ("You did it!", "proud"))
        self.a._push.assert_awaited_once_with(event)
        self.a._notify.assert_called_once_with("message", result.message_id, event["text"], "owner")
        await self.a.send("owner", "[[expression:warm]]")
        self.assertEqual(self.hist.seq, 1)
        self.a._push.assert_awaited_once()
        self.a._notify.assert_called_once()
        unknown = await self.a.send("owner", "Hello\n[[expression:unsupported]]")
        self.assertEqual(self.hist.get(unknown.message_id)["text"], "Hello")
        self.assertNotIn("expression", self.hist.get(unknown.message_id))

    async def test_expression_stream_edits_and_replay(self):
        tag = "[[expression:curious]]"
        reply = await self.a.send("owner", "Why?\n[[exp▌")
        self.assertEqual(self.hist.get(reply.message_id)["text"], "Why?")
        for i in range(1, len(tag)):
            await self.a.edit_message("owner", reply.message_id, "Why?\n" + tag[:i] + "▌")
            frame = self.a._push.await_args.args[0]
            self.assertEqual((frame["text"], frame.get("expression")), ("Why?", None))
        revision = self.hist.revision
        await self.a.edit_message("owner", reply.message_id, "Why?\n" + tag, finalize=True)
        edited, = self.hist.changes(revision, self.hist.seq)
        self.assertEqual((edited["text"], edited["expression"]), ("Why?", "curious"))
        self.a._push.assert_awaited_with(dict(type="edit", id=reply.message_id, text="Why?",
                                             final=True, expression="curious"))
        await self.a.edit_message("owner", reply.message_id, "Another question", finalize=True)
        self.assertIsNone(self.hist.get(reply.message_id).get("expression"))

    async def test_expression_preserves_examples_and_other_speakers(self):
        tag = "[[expression:amused]]"
        example = "Sample\n```text\n" + tag
        parse = self.a._reply_expression
        for text in (example, example + "\n```", "Example: " + tag, "    " + tag, "[link](url)", "[SKIP]"):
            self.assertEqual(parse("owner", text, streaming=True), (text, None))
        text = example + "\n```\n" + tag
        self.assertEqual(parse("owner", text, streaming=False), (example + "\n```", "amused"))
        for literal in ("[", "[[", "[WORKING]", tag + " plus words"):
            self.assertEqual(parse("owner", literal), (literal, None))
        self.assertEqual(parse("owner", "Hi\n" + tag + "\n" + tag), ("Hi", "amused"))
        self.assertEqual(parse("other", text, streaming=False), (text, None))
        self.a._rooms["owner"] = ["other"]
        self.assertEqual(parse("owner", text, streaming=False), (example + "\n```", None))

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
                                                   kind="review", brief="Compare the class schedules",
                                                   update="I’ll check the email thread."))
        self.assertEqual(reply["status"], "acknowledged")
        update, = self.updates()
        self.assertEqual(update["text"], self.a._t("work_review"))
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
        for name in ("mcp__menaka_personal__delegate_work", "work_update", "delegate_task", "technical_consult", "request_secret"):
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

    async def test_private_answers_are_not_replayed_in_later_context(self):
        event = await self.begin()
        self.hist.add(dict(type="message", id="answer", chat="owner", role="agent",
                           work_result=True, text="The synthetic result"))
        current = self.hist.get(event.message_id)
        self.assertEqual(self.a._room_lines("owner", current["seq"]), "(nothing new)")
        self.assertNotIn("The synthetic result", ticket_context(self.a, current))
        self.assertIsNone(ticket_context(self.a, dict(current, room=["guest"])))

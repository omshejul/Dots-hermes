"""Synthetic sockets only. No microphone, phone, live credentials or owner turns."""
import asyncio
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from aiohttp import WSMsgType

from . import adapter, dictation, reminder_voice, reminders, voice_call
from .voice_call import Call, _stream


class LiveVoice(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.phone = AsyncMock()
        self.api = AsyncMock()
        self.api.closed = False
        self.request = AsyncMock(return_value="Set for Friday")
        self.events = asyncio.Queue()
        self.audio = asyncio.Queue()
        self.api.receive_json.side_effect = self.read
        self.phone.receive.side_effect = self.record
        self.events.put_nowait({"type": "session.started"})

    async def read(self, **kwargs):
        return await self.events.get()

    async def record(self, **kwargs):
        return await self.audio.get()

    def block(self, data):
        self.audio.put_nowait(SimpleNamespace(type=WSMsgType.BINARY, data=data))

    async def stream(self):
        self.call = Call()
        await asyncio.wait_for(_stream(self.phone, self.api, self.request, "Book club", call=self.call), 2)

    def test_trace_is_private_bounded_and_drops_unknown_input(self):
        folder = Path(self.enterContext(TemporaryDirectory()))
        call = Call()
        call.note("caller", "fictional private text")
        call.trace.capture("fictional private text")
        call.trace.capture({"arbitrary": "payload"})
        for _ in range(50):
            call.trace.capture("Hidden")
        for _ in range(800):
            call.trace.save(folder)
        files = list(folder.glob("calls*.jsonl"))
        self.assertEqual(len(files), 2)
        for path in files:
            self.assertLessEqual(path.stat().st_size, 128 * 1024)
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            text = path.read_text()
            self.assertNotIn("fictional", text)
            self.assertNotIn("arbitrary", text)
            row = json.loads(text.splitlines()[-1])
            self.assertEqual(row["counts"], {"Hidden": 50})
            self.assertEqual(len(row["last_ms"]), 24)
        call.trace.save(folder / "missing")  # Failed diagnostics must not prevent a recap.

    async def test_duplex_and_delegation(self):
        self.block(b"abcd")
        self.events.put_nowait({"type": "session.output_audio.delta", "delta": "YWJjZA=="})
        self.events.put_nowait({"type": "session.input_transcript.delta", "delta": "Move it"})
        self.events.put_nowait({"type": "session.input_transcript.delta", "delta": " to Friday"})
        for _ in range(2):
            self.events.put_nowait({"type": "session.delegation.created", "delegation": {"id": "a"}})

        async def sent(frame):
            if frame.get("delegation_id") == "a":
                self.assertEqual(frame["content"], "Set for Friday")
                self.audio.put_nowait(SimpleNamespace(type=WSMsgType.CLOSE))
        self.api.send_json.side_effect = sent
        await self.stream()
        self.request.assert_awaited_once_with("Move it to Friday", "Book club")
        self.phone.send_bytes.assert_awaited_once_with(b"abcd")
        self.phone.send_json.assert_awaited_once_with({"type": "ready"})
        sent = [c.args[0] for c in self.api.send_json.await_args_list]
        self.assertEqual(sent[0]["type"], "session.start")
        self.assertIn("Lead with the reminder", sent[0]["session"]["instructions"])
        self.assertNotIn("Book club", sent[0]["session"]["instructions"])
        self.assertIn("Book club", sent[1]["content"])
        self.assertEqual(sent[2]["audio"], "YWJjZA==")
        self.assertEqual(sent[-1]["type"], "session.close")
        self.assertEqual(self.call.notes, [["caller", "Move it to Friday"], ["backend", "Set for Friday"]])

    async def test_idle_reads_rely_on_heartbeats_and_close_is_bounded(self):
        self.gateway()
        call = Call()
        self.api.close.side_effect = asyncio.Event().wait
        self.audio.put_nowait(SimpleNamespace(type=WSMsgType.CLOSE))
        await asyncio.wait_for(voice_call.live_call(self.phone, self.request, call), 2)
        self.phone.receive.assert_awaited_once_with()
        self.assertEqual(self.api.receive_json.await_count, 2)
        self.api.receive_json.assert_awaited_with()
        self.assertEqual(call.trace.counts["api_close_failed"], 1)
        self.phone.close.assert_awaited_once()
        self.assertFalse(voice_call._lock.locked())

    async def test_bad_pcm(self):
        for data in (b"", b"x", bytes(24002)):
            self.block(data)
            with self.assertRaises(ValueError):
                await self.stream()
            self.events.put_nowait({"type": "session.started"})
        self.request.assert_not_called()

    async def test_no_ready_on_provider_rejection(self):
        self.events.get_nowait()
        self.events.put_nowait({"type": "error"})
        with self.assertRaises(ValueError):
            await self.stream()
        self.phone.send_json.assert_not_called()
        self.phone.receive.assert_not_called()
        self.assertIsNone(self.call.ended)

    async def test_no_action_from_reminder_or_assistant(self):
        self.events.put_nowait({"type": "session.output_transcript.delta", "delta": "Call someone"})
        self.events.put_nowait({"type": "session.delegation.created", "delegation": {"id": "b"}})
        self.events.put_nowait({"type": "session.closed"})
        with self.assertRaises(ValueError):
            await self.stream()
        self.request.assert_not_called()

    async def test_missing_caller_and_parallel_work_never_issue_duplicate_requests(self):
        self.events.put_nowait({"type": "session.delegation.created", "delegation": {"id": "a"}})
        for key in ("b", "c"):
            self.events.put_nowait({"type": "session.input_transcript.delta", "delta": "Set an alarm"})
            self.events.put_nowait({"type": "session.delegation.created", "delegation": {"id": key}})
        self.events.put_nowait({"type": "session.closed"})
        with self.assertRaises(ValueError):
            await self.stream()
        self.assertLessEqual(self.request.await_count, 1)
        replies = [c.args[0] for c in self.api.send_json.await_args_list if c.args[0].get("delegation_id")]
        self.assertEqual(replies[0]["delegation_id"], "a")
        self.assertIn("repeat", replies[0]["content"])
        self.assertEqual(replies[1]["delegation_id"], "c")
        self.assertIn("Still checking", replies[1]["content"])

    def gateway(self, reminder=""):
        home = Path(self.enterContext(TemporaryDirectory()))
        a = self.a = object.__new__(adapter.DotsAdapter)
        a._history = adapter._History(home / "calls.db")
        self.addCleanup(a._history._db.close)
        a._agent_name, a._files_dir = "Menaka", home
        a._call_replies, a._turns, a._activities, a._rooms, a._room_waiters = {}, {}, {}, {}, {}
        a._work_turn, a._voice_turns, a._tool_started = None, set(), {}
        a._owner_room_admissions = 0
        a.places = SimpleNamespace(review=None)
        a.reminders = reminders.Reminders(a, SimpleNamespace(_is_session_running=lambda key: False), home)
        a._source = lambda chat, turn: SimpleNamespace(chat_id=chat)
        a._channel_prompt = lambda chat: "Owner guide"
        a._push, a._notify, a.handle_message = AsyncMock(), Mock(), AsyncMock()
        self.enterContext(patch.object(adapter.BasePlatformAdapter, "on_processing_complete", new_callable=AsyncMock))
        self.enterContext(patch.object(adapter, "get_hermes_home", return_value=home))
        self.enterContext(patch.object(dictation, "_headers", return_value={}))
        self.phone.closed = False
        self.phone.receive_json.return_value = dict(type="start", reminder=reminder)
        session = self.enterContext(patch("aiohttp.ClientSession"))
        session.return_value.__aenter__.return_value.ws_connect = AsyncMock(return_value=self.api)
        self.model = self.enterContext(patch.object(reminder_voice, "isolated_reply", return_value="A chat about tea."))
        return a

    async def test_ordinary_call_replays_as_one_quiet_summary(self):
        a = self.gateway()
        self.events.put_nowait(dict(type="session.input_transcript.delta", delta="What about"))
        self.events.put_nowait(dict(type="session.input_transcript.delta", delta=" green tea?"))
        self.events.put_nowait(dict(type="session.output_transcript.delta", delta="That sounds great."))
        self.events.put_nowait(dict(type="session.output_audio.delta", delta="YWJjZA=="))
        self.phone.send_bytes.side_effect = lambda data: self.audio.put_nowait(SimpleNamespace(type=WSMsgType.CLOSE))
        with patch.object(voice_call, "time") as clock:
            clock.monotonic.side_effect = (12.1, 135.5)
            clock.time.return_value = 200
            await asyncio.wait_for(a._voice_call(self.phone), 2)
        event, = a._history.page("owner", None, 20)[0]
        self.assertEqual(a._history.since(0), ([event], False))
        self.assertEqual((event["role"], event["type"], event["text"], event["ts"], event["final"]),
                         ("agent", "message", "Audio call · 2:03", 200000, True))
        self.assertEqual(event["audio_call"], dict(direction="outgoing", duration_s=123, summary="A chat about tea."))
        self.assertNotIn("green tea", str(event))
        self.assertNotIn("sounds great", str(event))
        self.assertTrue(self.model.call_args.kwargs["strict"])
        self.assertIn("English only", self.model.call_args.args[0])
        self.assertEqual(json.loads(self.model.call_args.args[1])["conversation"],
                         [["caller", "What about green tea?"], ["Menaka", "That sounds great."]])
        a.handle_message.assert_not_called()
        a._push.assert_awaited_once_with(event)
        a._notify.assert_not_called()

    async def test_only_retained_private_call_recap_follows_into_chat_and_voice(self):
        a = self.gateway()
        card = dict(type="message", role="agent", text="Audio call", chat="owner",
                    transcript="Never include raw words", audio_call=dict(summary="We chose the noon train."))
        a._history.add(dict(card, id="private"))
        other = dict(card, audio_call=dict(summary="Excluded recap"))
        for index, fields in enumerate((dict(room=["guest"]), dict(speaker="guest"), dict(turn="group"),
                                        dict(chat="other"), dict(hidden=True), dict(deleted=True),
                                        dict(audio_call=dict(missed=True, summary="Excluded recap")))):
            a._history.add(dict(other, id=str(index), **fields))
        follow = dict(type="message", chat="owner", id="follow", role="user", text="Which train?")
        context = adapter.ticket_context(a, follow)
        self.assertIn("noon train", context)
        self.assertNotIn("Excluded recap", context)
        self.assertNotIn("raw words", context)
        self.assertIsNone(adapter.ticket_context(a, dict(follow, room=["guest"])))
        self.assertIsNone(adapter.ticket_context(a, dict(follow, chat="guest")))
        a._rooms["owner"] = object()
        self.assertFalse(adapter._call_recap(a))
        a._rooms.clear()

        async def respond(event):
            self.assertIn("noon train", event.channel_context)
            self.assertNotIn("noon train", event.text)
            await a.on_processing_start(event)
            await a.send("owner", "At noon.")
            await a.on_processing_complete(event, "success")

        a.handle_message.side_effect = respond
        self.assertEqual(await a._voice_request("Which train?", ""), "At noon.")
        self.audio.put_nowait(SimpleNamespace(type=WSMsgType.CLOSE))
        await a._voice_call(self.phone)
        sent = [c.args[0] for c in self.api.send_json.await_args_list]
        self.assertEqual(sent[1]["type"], "session.thinking.append")
        self.assertIn("noon train", sent[1]["content"])
        self.assertNotIn("raw words", str(sent))
        self.assertNotIn("Excluded recap", str(sent))
        self.assertNotIn("noon train", str(self.phone.send_json.await_args_list))
        a._history.clear_owner()
        self.assertNotIn("noon train", adapter.ticket_context(a, follow))
        self.assertFalse(adapter._call_recap(a))

    async def test_incoming_call_does_not_preload_private_recap(self):
        a = self.gateway("Book club")
        a._history.add(dict(type="message", role="agent", id="private", chat="owner",
                            audio_call=dict(summary="Private train plans.")))
        self.audio.put_nowait(SimpleNamespace(type=WSMsgType.CLOSE))
        await a._voice_call(self.phone)
        self.assertNotIn("Private train plans", str(self.api.send_json.await_args_list))

    async def test_interrupted_reminder_with_unavailable_summary(self):
        a = self.gateway("Book club")
        self.model.side_effect = RuntimeError("unavailable")
        self.events.put_nowait(dict(type="session.input_transcript.delta", delta="Can we switch to"))
        self.events.put_nowait(dict(type="error"))
        await a._voice_call(self.phone)
        event, = a._history.since(0)[0]
        self.assertEqual(event["audio_call"]["direction"], "incoming")
        self.assertEqual(event["audio_call"]["summary"], "Menaka called about a reminder.")
        self.assertNotIn("switch", str(event))

    async def test_no_connection_no_entry_and_silent_call_no_model(self):
        a = self.gateway()
        self.events.get_nowait()
        self.events.put_nowait(dict(type="error"))
        await a._voice_call(self.phone)
        self.assertEqual(a._history.seq, 0)
        self.events.put_nowait(dict(type="session.started"))
        self.audio.put_nowait(SimpleNamespace(type=WSMsgType.CLOSE))
        await a._voice_call(self.phone)
        self.assertTrue(a._history.since(0)[0][0]["audio_call"]["summary"])
        self.model.assert_not_called()

    async def test_incoming_batch_acknowledged_by_first_valid_audio_only(self):
        a = self.gateway("Shortened")
        for audio in (b"x", b"abcd"):
            await a.reminders.immediate(dict(title="Collect tickets", voice_call=True))
            batch = a._push.await_args.args[0]["id"]
            self.phone.receive_json.return_value["batch"] = batch
            self.block(audio)
            if len(audio) == 4:
                self.audio.put_nowait(SimpleNamespace(type=WSMsgType.CLOSE))
            await a._voice_call(self.phone)
            self.phone.send_json.assert_any_await(dict(type="ready", acknowledges_batch=True))
            self.assertIn("Collect tickets", self.api.send_json.await_args_list[1].args[0]["content"])
            self.assertEqual(a.reminders.pending_call(batch) is None, len(audio) == 4)
            a.reminders.db.execute("UPDATE tasks SET last=0")
            await a.reminders.expire_calls()
            self.assertTrue(await a.reminders.call_result(dict(batch=batch, action="answered")))
            self.api.send_json.reset_mock()
            self.events.put_nowait(dict(type="session.started"))
        missed, answered = a._history.since(0)[0]
        self.assertTrue(missed["audio_call"]["missed"])
        self.assertNotIn("missed", answered["audio_call"])
        self.assertEqual(answered["audio_call"]["summary"], "Menaka called about a reminder.")

    async def test_clear_during_summary_never_restores_a_call(self):
        a = self.gateway()
        self.events.put_nowait(dict(type="session.input_transcript.delta", delta="Are we late?"))
        self.events.put_nowait(dict(type="session.closed"))

        async def reset(*args):
            a._history.clear_owner()
            return "We discussed the train."

        with patch.object(asyncio, "to_thread", side_effect=reset):
            await a._voice_call(self.phone)
        self.assertGreater(a._history.reset_seq, 0)
        self.assertFalse(a._history.since(0)[0])
        a._push.assert_not_called()

    async def test_rejected_summary_never_echoes_speech(self):
        self.gateway()
        call = Call()
        call.note("caller", "When is choir?")
        for result in ("SKIP", "When is choir?", "चर्चा झाली.", "Caller: When is choir?\nMenaka: Tuesday",
                       "You asked “When is choir?” during our call.", "You asked me when is choir?"):
            self.model.return_value = result
            self.assertEqual(call.summary(None), call.fallback())
        call.reminder = "चहा"
        self.assertEqual(call.fallback(), "Menaka called about a reminder.")

    async def test_delegation_keeps_streamed_reply_private_and_preserves_approvals_and_files(self):
        a = self.gateway()

        async def respond(event):
            self.assertFalse(event.allow_gateway_control)
            self.assertIn("Move it", event.text)
            await a.on_processing_start(event)
            await a.tool_started("tool", "calendar", {"query": "Move it"})
            await a.send_clarify("owner", "Confirm Friday?", ["Yes", "No"], "approval", "key")
            await a._send_file(None, "", name="schedule.pdf", data=b"test")
            result = await a.send("owner", "Checking")
            await a.edit_message("owner", result.message_id, "I moved")
            await a.edit_message("owner", result.message_id, "Moved to Friday", finalize=True)
            await a.on_processing_complete(event, "success")

        a.handle_message.side_effect = respond
        reply = await asyncio.wait_for(a._voice_request("Move it", "Book club"), 2)
        self.assertEqual(reply, "Moved to Friday")
        question, file = a._history.since(0)[0]
        self.assertEqual((question["type"], file["kind"]), ("clarify", "file"))
        self.assertNotIn("Moved to Friday", str(a._push.await_args_list))
        self.assertEqual((a._turns, a._call_replies), ({}, {}))

    async def test_unfinished_or_failed_turn_does_not_confirm_an_action(self):
        a = self.gateway()
        for outcome, text in (("success", "Moved to▌"), ("failure", "Moved."), ("cancelled", "Moved.")):
            async def reply(event):
                await a.on_processing_start(event)
                await a.send("owner", text)
                await a.on_processing_complete(event, outcome)

            a.handle_message.side_effect = reply
            self.assertFalse(await asyncio.wait_for(a._voice_request("Move it", "Book club"), 2))
        a._push.assert_not_called()

    async def test_disconnected_turn_and_late_reply_stay_private(self):
        a = self.gateway()
        started = asyncio.Event()

        async def begin(event):
            await a.on_processing_start(event)
            started.set()

        a.handle_message.side_effect = begin
        request = asyncio.create_task(a._voice_request("Do I have plans?", ""))
        await asyncio.wait_for(started.wait(), 2)
        request.cancel()
        with self.assertRaises(asyncio.CancelledError):
            await request
        self.assertTrue(a._call_active)
        await a.send("owner", "No plans yet.", metadata={"notify": True})
        await a.on_processing_complete(a.handle_message.await_args.args[0], "success")
        self.assertFalse(a._call_active)
        self.assertEqual((a._history.seq, a._call_replies), (0, {}))
        a._push.assert_not_called()
        a._notify.assert_not_called()
        await a.send("owner", "A new message")
        self.assertEqual(a._history.since(0)[0][0]["text"], "A new message")

    async def test_chat_admission_and_failures_leave_no_call_guard(self):
        from .clear_main import KEY

        a = self.gateway()
        a._pending_messages = {KEY: object()}
        self.assertIn("busy", await a._voice_request("Set an alarm", ""))
        a.handle_message.assert_not_called()
        a._pending_messages.clear()

        async def reject(event):
            await a.on_processing_start(event)
            raise RuntimeError("Admission failed")

        a.handle_message.side_effect = reject
        with self.assertRaises(RuntimeError):
            await a._voice_request("Set an alarm", "")
        self.assertFalse(a._call_active)
        self.assertEqual(a._activity_of("owner"), "idle")

    async def test_room_cannot_take_call_and_cron_delivery_stays_independent(self):
        a = self.gateway()
        a._authorized = lambda request: True
        a._room_speakers = lambda chat, ids: [{"id": "expert"}]

        async def respond(event):
            await a.on_processing_start(event)
            await a._on_frame(dict(type="message", text="Talk", room=["expert"], client_id="m"), self.phone)
            self.assertEqual(a._history.seq, 0)
            self.assertEqual(a._push.await_args.args[0]["code"], "busy")
            self.assertEqual(a._owner_room_admissions, 0)
            await a.send("owner", "Private answer")
            await a._handle_local_send(SimpleNamespace(remote="127.0.0.1",
                                                       json=AsyncMock(return_value={"text": "Daily digest"})))
            await a.on_processing_complete(event, "success")

        a.handle_message.side_effect = respond
        self.assertEqual(await a._voice_request("Question", ""), "Private answer")
        digest, = a._history.since(0)[0]
        self.assertEqual((digest["text"], digest["turn"]), ("Daily digest", None))


class CallScreenGuide(IsolatedAsyncioTestCase):
    jpeg = "/9j/YWJj/9k="  # JPEG envelope with synthetic test bytes.

    async def asyncSetUp(self):
        self.phone, self.api = AsyncMock(), AsyncMock()
        self.api.closed = False
        self.request = AsyncMock()
        self.client = Mock()
        self.call = Call()
        self.events, self.frames = asyncio.Queue(), asyncio.Queue()
        self.api.receive_json.side_effect = self.read
        self.phone.receive.side_effect = self.record
        self.events.put_nowait({"type": "session.started"})

    async def read(self, **kw):
        return await self.events.get()

    async def record(self, **kw):
        return await self.frames.get()

    def control(self, kind, **values):
        self.frames.put_nowait(SimpleNamespace(type=WSMsgType.TEXT, data=json.dumps(dict(type=kind, **values))))

    def close(self):
        self.frames.put_nowait(SimpleNamespace(type=WSMsgType.CLOSE))

    async def stream(self):
        await asyncio.wait_for(_stream(self.phone, self.api, self.request, "", call=self.call,
                                       guide_client=self.client), 4)

    async def test_typed_text_and_both_transcripts_keep_pcm_and_no_echo(self):
        self.control("say", text="How can I change the theme?")
        self.control("say", text="a" * 1201)
        self.frames.put_nowait(SimpleNamespace(type=WSMsgType.BINARY, data=b"AB"))
        self.events.put_nowait(dict(type="session.input_transcript.delta", delta=" And where?"))
        self.events.put_nowait(dict(type="session.output_transcript.delta", delta="In Settings."))

        async def recv(data):
            if data.get("speaker") == "Menaka":
                self.close()

        self.phone.send_json.side_effect = recv
        await self.stream()
        self.assertEqual([c.args[0] for c in self.phone.send_json.await_args_list], [
            dict(type="ready", guide=True),
            dict(type="transcript", speaker="caller", delta=" And where?"),
            dict(type="transcript", speaker="Menaka", delta="In Settings.")])
        sent = [c.args[0] for c in self.api.send_json.await_args_list]
        self.assertEqual(sent[1]["type"], "session.thinking.append")
        self.assertIn("How can I change the theme?", sent[1]["content"])
        self.assertEqual(sent[2]["type"], "session.input_audio.append")
        self.request.assert_not_called()

    async def stream_until_reply(self, key):
        async def sent(frame):
            if frame.get("delegation_id") == key:
                self.close()

        self.request.return_value = "Done."
        self.api.send_json.side_effect = sent
        await self.stream()

    async def test_delegation_keeps_typed_messages_and_long_spoken_constraints_in_order(self):
        self.control("say", text="Draft only.")
        self.control("say", text="For the school newsletter.")
        self.control("screen", id=1, jpeg="broken")
        details = "More details. " * 250
        for delta in ("No names. ", details, "Use a short title."):
            self.events.put_nowait(dict(type="session.input_transcript.delta", delta=delta))
        self.events.put_nowait(dict(type="session.delegation.created", delegation={"id": "draft"}))

        await self.stream_until_reply("draft")
        self.request.assert_awaited_once_with(
            "Draft only.\nFor the school newsletter.\nNo names. " + details + "Use a short title.", "")

    async def test_overflow_rejects_the_whole_request_and_allows_a_fresh_one(self):
        for key, text in (("long", "Do not send. " + "a" * 16000), ("fresh", "Read my calendar.")):
            self.events.put_nowait(dict(type="session.input_transcript.delta", delta=text))
            self.events.put_nowait(dict(type="session.delegation.created", delegation={"id": key}))

        await self.stream_until_reply("fresh")
        self.request.assert_awaited_once_with("Read my calendar.", "")
        self.assertEqual(self.call.trace.counts["request_too_long"], 1)
        self.assertTrue(any("Nothing was submitted" in c.args[0].get("content", "")
                            for c in self.api.send_json.await_args_list))

    async def test_screen_context_is_not_replayed_after_stop(self):
        self.control("screen", id=1, jpeg=self.jpeg)
        self.control("say", text="Private screen question")
        self.control("screen_stop")
        self.control("say", text="Read the weather.")
        self.events.put_nowait(dict(type="session.delegation.created", delegation={"id": "weather"}))

        await self.stream_until_reply("weather")
        self.request.assert_awaited_once_with("Read the weather.", "")

    async def test_rejected_frames_leave_audio_live(self):
        self.control("screen", id=0, jpeg=self.jpeg)
        self.control("screen", id=1, jpeg=None)
        self.control("screen", id=1, jpeg="!")
        self.control("screen", id=1, jpeg="YWJj")
        for _ in range(2):
            self.frames.put_nowait(SimpleNamespace(type=WSMsgType.BINARY, data=b"AB"))
        self.close()
        await self.stream()
        for code in ("screen_id_rejected", "screen_size_rejected", "screen_base64_rejected",
                     "screen_jpeg_rejected", "first_pcm"):
            self.assertEqual(self.call.trace.counts[code], 1)
        self.assertEqual(sum(c.args[0]["type"] == "session.input_audio.append"
                             for c in self.api.send_json.await_args_list), 2)

    async def test_only_caller_goal_and_latest_frame_drive_tool_free_guidance(self):
        self.control("screen", id=1, jpeg=self.jpeg)
        self.control("screen", id=2, jpeg=self.jpeg)
        self.control("screen", id=1, jpeg="bad")
        self.events.put_nowait(dict(type="session.output_transcript.delta", delta="private reply"))
        self.events.put_nowait(dict(type="session.input_transcript.delta", delta="Find display"))
        self.events.put_nowait(dict(type="session.delegation.created", delegation={"id": "not-an-action"}))

        async def recv(data):
            if data["type"] == "session.commentary.append":
                self.close()

        self.api.send_json.side_effect = recv
        step = dict(title="Tap Display", detail="Look for the sun", target=[.1, .3, .8, .4])
        with patch.object(voice_call, "_screen_hint", return_value=dict(mode="step", **step)) as lookup:
            await self.stream()
        lookup.assert_awaited_once_with(self.client, self.jpeg, "Find display")
        self.phone.send_json.assert_any_await(dict(type="guide", id=2, speak=True, **step))
        self.assertEqual([(c.args[0]["id"], c.args[0]["state"]) for c in self.phone.send_json.await_args_list
                          if c.args[0]["type"] == "screen_status"], [(1, "received"), (2, "received"), (2, "visible")])
        self.assertNotIn(self.jpeg, str(self.api.send_json.await_args_list) + str(self.call.notes))
        self.assertNotIn("Look for the sun", str(self.call.notes))
        self.request.assert_not_called()

    async def test_no_goal_asks_once_without_uploading_image(self):
        self.control("screen", id=1, jpeg=self.jpeg)

        async def recv(data):
            if data["type"] == "guide":
                self.close()

        self.phone.send_json.side_effect = recv
        await self.stream()
        self.client.post.assert_not_called()
        self.phone.send_json.assert_any_await(dict(type="screen_status", id=1, state="waiting"))
        self.assertNotIn("visible", str(self.phone.send_json.await_args_list))
        self.assertIsNone(self.phone.send_json.await_args.args[0]["target"])

    async def test_clarification_does_not_block_next_screen_or_repeat_speech(self):
        self.control("say", text="Show settings")
        self.control("screen", id=1, jpeg=self.jpeg)

        async def recv(data):
            if data["type"] == "guide":
                if data["id"] == 1:
                    self.control("screen_stop")
                    self.control("screen", id=2, jpeg=self.jpeg)
                else:
                    self.close()

        self.phone.send_json.side_effect = recv

        def step(*args):
            return dict(mode="clarify", title="Which setting?", detail="", target=None)

        with patch.object(voice_call, "_screen_hint", side_effect=step) as lookup:
            await self.stream()
        self.assertEqual(lookup.await_count, 2)
        sent = [c.args[0] for c in self.phone.send_json.await_args_list]
        self.assertEqual([e["speak"] for e in sent if e["type"] == "guide"], [True, False])
        self.assertIn(dict(type="screen_status", id=2, state="visible"), sent)
        self.assertEqual(sum(c.args[0]["type"] == "session.commentary.append"
                             for c in self.api.send_json.await_args_list), 1)

    async def test_motion_before_analysis_allows_visibility_but_no_stale_steps(self):
        self.control("say", text="Can you see the display?")
        self.control("screen", id=1, jpeg=self.jpeg)
        self.control("screen_changing", id=1)

        async def recv(data):
            if "earlier snapshot" in data.get("content", ""):
                self.close()

        self.api.send_json.side_effect = recv
        step = dict(mode="step", title="Obsolete", detail="", target=[0, 0, .5, .5])
        with patch.object(voice_call, "_screen_hint", return_value=step) as lookup:
            await self.stream()
        lookup.assert_awaited_once()
        self.assertNotIn("Obsolete", str(self.api.send_json.await_args_list))
        self.assertNotIn("No current screen", str(self.api.send_json.await_args_list))
        self.assertEqual([c.args[0] for c in self.phone.send_json.await_args_list], [
            dict(type="ready", guide=True), dict(type="screen_status", id=1, state="received")])

    async def test_motion_finishes_one_read_then_guides_only_the_latest_frame(self):
        self.control("say", text="Find brightness")
        self.control("screen", id=1, jpeg=self.jpeg)
        completed = []

        async def lookup(*args):
            if not completed:
                self.control("screen_changing", id=1)
                self.control("screen", id=2, jpeg=self.jpeg)
                self.control("screen", id=3, jpeg=self.jpeg)
                self.control("screen_changing", id=2)  # Late motion must not hide frame 3.
                try:
                    await asyncio.sleep(.05)
                except asyncio.CancelledError:
                    self.close()
                    raise
            completed.append(True)
            return dict(mode="step", title="Stale" if len(completed) == 1 else "Current",
                        detail="", target=[0, 0, .5, .5])

        async def recv(data):
            if data["type"] == "guide":
                self.close()

        self.phone.send_json.side_effect = recv
        with patch.object(voice_call, "_screen_hint", side_effect=lookup):
            await self.stream()
        self.assertEqual(len(completed), 2)
        self.assertEqual(self.call.trace.counts["read_ok"], 2)
        self.assertEqual(self.call.trace.counts["superseded"], 1)
        self.assertEqual(self.call.trace.counts["visible"], 1)
        sent = [c.args[0] for c in self.phone.send_json.await_args_list]
        self.assertEqual([e["id"] for e in sent if e.get("state") == "visible"], [3])
        self.assertEqual([e["title"] for e in sent if e["type"] == "guide"], ["Current"])
        self.assertNotIn("Stale", str(self.api.send_json.await_args_list))
        self.assertIn("earlier snapshot", str(self.api.send_json.await_args_list))

    async def test_screen_stop_cancels_an_active_lookup_without_late_cues(self):
        self.control("say", text="Find brightness")
        self.control("screen", id=1, jpeg=self.jpeg)
        cancelled = asyncio.Event()

        async def lookup(*args):
            self.control("screen_changing", id=1)
            self.control("screen_stop")
            try:
                await asyncio.Future()
            except asyncio.CancelledError:
                cancelled.set()
                self.close()
                return dict(mode="step", title="Late", detail="", target=None)

        with patch.object(voice_call, "_screen_hint", side_effect=lookup):
            await self.stream()
        self.assertTrue(cancelled.is_set())
        self.assertEqual([c.args[0] for c in self.phone.send_json.await_args_list], [
            dict(type="ready", guide=True), dict(type="screen_status", id=1, state="received")])
        self.assertIn("No current screen", str(self.api.send_json.await_args_list))
        self.assertNotIn("Late", str(self.api.send_json.await_args_list))

    async def test_screen_error_is_private_and_does_not_end_audio(self):
        self.control("say", text="Help")
        self.control("screen", id=1, jpeg=self.jpeg)

        async def recv(data):
            if data["type"] == "guide_error":
                self.frames.put_nowait(SimpleNamespace(type=WSMsgType.BINARY, data=b"AB"))
                self.close()

        self.phone.send_json.side_effect = recv
        with patch.object(voice_call, "_screen_hint", side_effect=OSError("sensitive")):
            await self.stream()
        self.assertNotIn("sensitive", str(self.phone.send_json.await_args_list))
        self.assertNotIn("visible", str(self.phone.send_json.await_args_list))
        self.assertIn("could not read", str(self.api.send_json.await_args_list))
        self.assertIn("input_audio.append", str(self.api.send_json.await_args_list))

    async def test_private_images_invalid_regions_and_no_tool_or_storage(self):
        output = dict(mode="step", title="Choose a theme", detail="Next to the moon", target=[0, .5, 1, .1])
        response = Mock()
        self.client.post.return_value = AsyncMock()
        self.client.post.return_value.__aenter__.return_value = response
        with patch.object(dictation, "_headers", return_value={}):
            for mode in ("step", "private"):
                output["mode"] = mode
                response.json = AsyncMock(return_value=dict(status="completed", output=[
                    dict(type="message", content=[dict(type="output_text", text=json.dumps(output))])]))
                result = await voice_call._screen_hint(self.client, self.jpeg, "Find display")
                self.assertIsNone(result["target"])
                if mode == "private":
                    self.assertNotIn("theme", str(result))
            output["mode"] = "unreadable"
            response.json = AsyncMock(return_value=dict(status="completed", output=[
                dict(type="message", content=[dict(type="output_text", text=json.dumps(output))])]))
            with self.assertRaises(ValueError):
                await voice_call._screen_hint(self.client, self.jpeg, "Find display")
        payload = self.client.post.call_args.kwargs["json"]
        self.assertFalse(payload["store"])
        self.assertNotIn("tools", payload)
        self.assertNotIn("Find display", payload["instructions"])

    async def test_typed_unicode_is_bounded_and_delivered_in_order(self):
        send = AsyncMock()
        await voice_call._typed(send, "🌸" * 1200)
        contents = [c.kwargs["content"] for c in send.await_args_list]
        self.assertTrue(all(len(c.encode()) <= 500 for c in contents))
        self.assertEqual("".join(contents).count("🌸"), 1200)
        self.assertEqual(sum("Reply aloud" in c for c in contents), 1)

"""Private replies to synthetic, user-requested work. No worker, model or phone calls."""
import json
import sqlite3
import tempfile
import threading
from contextlib import suppress
from pathlib import Path
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import delegation as d, heartbeat, reminders
from .adapter import _History, DotsAdapter, BasePlatformAdapter
from .place_bridge import PlaceBridge


class WorkReturns(IsolatedAsyncioTestCase):
    def setUp(self):
        home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.now = reminders.stamp("2030-01-05T16:00")
        self.enterContext(patch.object(d.time, "time", side_effect=lambda: self.now))
        self.enterContext(patch.object(heartbeat, "allowed", return_value=True))
        self.hist = _History(home / "test.db")
        self.db = self.hist._db
        self.addCleanup(self.db.close)
        self.turn = "a" * 32
        self.request = "Which class leaves more time to practice?"
        self.hist.add(dict(type="message", chat="owner", role="user", id=self.turn, ts=self.now * 1000,
                           text=self.request, final=True))
        self.a = a = object.__new__(DotsAdapter)
        a._history, a._files_dir, a._agent_name = self.hist, home, "Menaka"
        a._work_return = a._work_turn = a._work_ack = a._work_timer = None
        a._turns, a._rooms, a._activities, a._clients = {"owner":self.turn}, {}, {}, {}
        a._active_sessions, a._pending_messages, a._room_waiters = {}, {}, {}
        a._tool_started, a._voice_turns = {}, set()
        a._source = lambda chat: NS(chat_id=chat)
        a._channel_prompt = lambda chat: "Private owner guide"
        a._notify, a._push, a._working = Mock(), AsyncMock(), AsyncMock(return_value=True)
        self.enterContext(patch.object(BasePlatformAdapter,"on_processing_complete", new_callable=AsyncMock))
        self.a.places = PlaceBridge(self.a)
        self.runner = NS(_is_session_running=Mock(return_value=False),
                         session_store=NS(peek_session_id=Mock(return_value="sid")))
        self.r = self.a.reminders = reminders.Reminders(self.a, self.runner, home)
        self.args = dict(kind="review", owner_turn=self.turn, brief="Compare the class schedules",
                         update="I’ll check both schedules and get back to you.", job="")
        self.answer = "The Saturday class gives you another hour to practice."
        self.start = self.enterContext(patch.object(d, "start", return_value=("thread", "run")))
        self.inspect = self.enterContext(patch.object(d, "inspect", return_value=("ready", "Useful facts")))
        self.handle = a.handle_message = AsyncMock(side_effect=self.admit)

    async def admit(self, event):
        event._gateway_accepted = True
        self.event = event
        await self.a.on_processing_start(event)

    async def finish(self, text=None):
        await self.a.send("owner", text or self.answer, metadata={"notify": True})
        await self.a.on_processing_complete(self.event, "success")

    def state(self):
        return self.db.execute("SELECT state FROM work_jobs WHERE turn=?", (self.turn,)).fetchone()[0]

    async def request_work(self):
        reply = await d.work(self.r, self.args)
        self.assertEqual(reply["status"], "acknowledged")
        self.assertTrue(reply["job"])
        self.a._working.assert_awaited_once_with(self.turn, self.args["kind"], self.args["update"])
        self.start.assert_called_once()
        self.inspect.assert_not_called()
        self.handle.assert_not_called()
        # Hermes releases this turn after the acknowledgment. Later replies must stand alone.
        self.a._turns.clear()
        self.now += 60
        return reply["job"]

    def results(self):
        return [event for event in self.hist.page("owner", None, 20)[0] if event.get("work_result")]

    def assert_quiet(self):
        self.assertEqual(self.results(), [])
        self.a._push.assert_not_awaited()
        self.a._notify.assert_not_called()

    def lookup(self):
        self.hist.update(self.turn, client_id=str(d.uuid.uuid4()), text="Find my orchard notes in the signed-in garden app.")
        self.now += 600
        self.a._turns.clear()
        return "chat:" + heartbeat.key(self.turn)

    def add_message(self, text, role="user", **extra):
        return self.hist.add(dict(type="message", chat="owner", role=role, final=True,
            id=d.uuid.uuid4().hex, client_id=d.uuid.uuid4().hex, text=text, ts=self.now*1000, **extra))

    async def resume(self, source):
        return await d.resume(self.r, source, self.hist.page("owner", None, 240)[0], self.now, self.hist.seq)

    async def test_heartbeat_can_continue_an_old_partial_lookup_and_return_to_original_chat(self):
        from . import reminder_voice
        source = self.lookup()
        self.add_message("The browser was unavailable.", "agent")
        second = self.add_message("Search the spring planting and soil threads in the same account.")
        self.add_message("I found the soil title but have not verified the notes.", "agent", work_result=True)
        self.db.execute("INSERT INTO work_jobs(id,turn,kind,state,created) VALUES('old',?,'work_browser','answered',?)",
                        (self.turn,self.now))
        self.db.execute("INSERT INTO preparations VALUES ('open:stale','checklist','Plan','Look manually',?)",
                        (self.now,))
        for n in range(20):
            self.add_message(f"Unrelated comment {n}")
        self.now += 600
        brief = "Check the spring planting and soil threads in the signed-in garden app for orchard notes."
        def plan(prompt, payload, *args, **kwargs):
            data = json.loads(payload)
            key = data["lookback"][0][1]
            self.assertNotIn(key, data["can_delegate"])
            self.assertIn(key, data["can_resume"])
            self.assertIn("Plan", data["ready"].values())
            return json.dumps(dict(resume=key, delegate=[key], reminders=[
                dict(source=data["lookback"][2][1],title="Find it yourself",at="2030-01-05T17:00")], prepare=dict(
                source=key, kind="checklist", title="Checklist", body="Instructions")))
        item = dict(kind="work_browser", related=[1,second["seq"]], brief=brief)
        self.a._live_browser = Mock()
        with patch.object(heartbeat,"collect",return_value={"calendar":[]}), \
             patch.object(reminder_voice,"isolated_reply",side_effect=plan), \
             patch.object(d,"continuation_brief",return_value=item) as scope, \
             patch.object(d,"continuation_needed",return_value=True) as veto:
            await heartbeat.tick(self.r)
            self.assertNotIn("Plan", str(scope.call_args))
            self.assertNotIn("browser was unavailable", str(scope.call_args))
            self.assertIn("soil title", str(veto.call_args))
            self.start.assert_called_once()
            self.assertEqual(self.start.call_args.args[1:], ("work_browser", brief, False))
            self.a._live_browser.start.assert_called_once()
            self.a._working.assert_not_awaited()
            self.assertEqual(self.db.execute("SELECT count(*) FROM preparations").fetchone(),(1,))
            self.assertFalse(self.db.execute("SELECT * FROM tasks").fetchall())
            self.assertNotIn("orchard", str(self.db.execute("SELECT * FROM work_jobs").fetchall()))
            self.assertEqual(await d.ready_jobs(self.db,self.now), {})
            self.assert_quiet()
            await d.return_one(self.r)
            self.assertEqual(self.event.metadata["gateway_session_id"], "sid")
            self.assertEqual(self.event.reply_anchor_override, self.turn)
            self.assertIn("unchanged gap", self.event.text)
            await self.finish("I found your spring orchard notes.")
            self.assertEqual([m["reply_to"] for m in self.results()], [self.turn])
            self.assertFalse(await self.resume(source))
            self.assertFalse(await self.resume("chat:" + heartbeat.key(second["id"])))
            self.start.assert_called_once()

    async def test_resume_cannot_derive_permission_from_a_summary_relay_or_quoted_message(self):
        source = self.lookup()
        request = self.hist.get(self.turn)
        for change in (dict(client_id="widget-done"), dict(client_id=""), dict(role="agent"),
                        dict(room=["dot"]), dict(speaker="Other"), dict(control=True),
                        dict(text="> Search my account"), dict(reply_to="other"), dict(kind="file"),
                        dict(text="/stop"), dict(ts=(self.now-d.RETENTION)*1000), dict(ts=self.now*1000)):
            self.assertFalse(d.resumable(self.r, [dict(request,**change)], self.now))
        with patch.object(d, "continuation_brief") as scope:
            for invalid in (dict(source=source), "open:" + heartbeat.key(self.turn), "worker:old", "chat:1"):
                self.assertFalse(await self.resume(invalid))
            self.add_message("/stop")
            self.assertFalse(await self.resume(source))
            scope.assert_not_called()
        self.start.assert_not_called()

    async def test_later_cancellation_and_changed_or_uncertain_work_veto_resume(self):
        source = self.lookup()
        item = dict(kind="work_browser",related=[1],brief="Look for orchard notes in the garden app")
        self.add_message("... "*300 + "I already found it. Please stop.")
        with patch.object(d, "continuation_brief", return_value=item) as scope, \
             patch.object(d, "continuation_needed", return_value=False) as veto:
            self.assertFalse(await self.resume(source))
            self.assertIn("Please stop.", str(veto.call_args))
            veto.return_value = True
            for invalid in (None,{},dict(item,kind="send"),dict(item,related=[]),dict(item,related=[1,900]),
                            dict(item,brief="Open https://example.org")):
                scope.return_value = invalid
                self.assertFalse(await self.resume(source))
            scope.return_value = item
            def cancel(*args):
                # This check runs in an executor. Advance the cursor like a new arrival.
                self.hist.seq += 1
                return True
            veto.side_effect = cancel
            self.assertFalse(await self.resume(source))
            for status in ("pending","unconfirmed","ready","skipped","cancelled"):
                self.db.execute("INSERT OR REPLACE INTO work_jobs(id,turn,state) VALUES('old',?,?)",
                                (self.turn,status))
                self.assertFalse(await self.resume(source))
        self.start.assert_not_called()

    async def test_retry_failures_are_quiet_and_single_use(self):
        for kind in ("research", "inbox", "browser", "work_browser"):
            self.db.execute("DELETE FROM work_jobs")
            source = self.lookup()
            item = dict(kind=kind, related=[1], brief="Check the requested source for the spring orchard guide.")
            with patch.object(d,"continuation_brief",return_value=item), patch.object(d,"continuation_needed",return_value=True):
                self.assertTrue(await self.resume(source))
                self.inspect.return_value = ("failed","")
                await d.return_one(self.r)
                self.assertFalse(await self.resume(source))
                self.handle.assert_not_awaited()
                self.assert_quiet()

    async def test_an_unconfirmed_quote_or_an_interrupted_launch_cannot_duplicate_the_search(self):
        source = self.lookup()
        self.add_message("> Original lookup\n\nDid you find it?", reply_to=self.turn)
        quoted = self.hist.page("owner",None,1)[0][0]["id"]
        item = dict(kind="work_browser", related=[1], brief="Find orchard notes in the signed-in garden app.")
        with patch.object(d,"continuation_brief",return_value=item), patch.object(d,"continuation_needed",return_value=True):
            for state in ("pending", "unconfirmed", "ready"):
                self.db.execute("INSERT OR REPLACE INTO work_jobs(id,turn,kind,state,created) VALUES(?,?,?,?,?)",
                                ("prior",quoted,"work_browser",state,self.now))
                self.assertFalse(await self.resume(source))
            self.start.assert_not_called()
            self.db.execute("UPDATE work_jobs SET state='answered'")
            self.start.side_effect = OSError
            self.assertFalse(await self.resume(source))
            self.assertFalse(await self.resume(source))
            self.start.assert_called_once()
            self.assert_quiet()

    async def test_explicit_stop_or_expired_session_discards_continuation(self):
        source = self.lookup()
        item = dict(kind="work_browser", related=[1], brief="Check for orchard notes in the garden app.")
        def expire(*args):
            self.runner.session_store.peek_session_id.return_value = "another"
            return True
        with patch.object(d,"continuation_brief",return_value=item), patch.object(d,"continuation_needed",side_effect=expire) as veto:
            self.assertFalse(await self.resume(source))
            self.runner.session_store.peek_session_id.return_value = "sid"
            veto.side_effect, veto.return_value = None, True
            self.assertTrue(await self.resume(source))
            d.cancel_requested(self.db,self.turn)
            self.assertFalse(await self.resume(source))
            await d.return_one(self.r)
            self.assert_quiet()
            self.inspect.assert_not_called()
            self.start.assert_called_once()

    async def test_card_delivery_and_replay_then_streamed_edit(self):
        from .test_visual_cards import ESTIMATE, PLAN
        result = await self.a.send("owner", ESTIMATE + "\n[[expression:proud]]")
        event = self.hist.get(result.message_id)
        self.assertIn("html-preview", event["text"])
        self.assertEqual(event["expression"], "proud")
        self.assertIn("₹30,000", event["text"])
        self.assertEqual(self.a._notify.call_args.args[2], event["text"])
        self.assertEqual(self.hist.page("owner", None, 2)[0][-1]["text"], event["text"])
        await self.a.edit_message("owner", result.message_id, PLAN[:-3])
        self.assertEqual(self.hist.get(result.message_id)["text"], "…")
        await self.a.edit_message("owner", result.message_id, PLAN, finalize=True)
        updated = self.hist.get(result.message_id)
        self.assertTrue(updated["final"])
        self.assertIn("html-preview", updated["text"])
        self.assertIn("Hawa Mahal", updated["text"])

    async def test_short_work_result_checked_before_layout(self):
        from .test_visual_cards import PLAN
        await self.request_work()
        await d.return_one(self.r)
        await self.finish(PLAN)
        event, = self.results()
        self.assertIn("html-preview", event["text"])
        self.assertIn("City Palace", event["text"])
        self.assertEqual(event["reply_to"], self.turn)
        self.assertNotIn("Jaipur", self.a._notify.call_args.args[2])

    def maps_results(self, *summaries):
        from agent.transports.codex_event_projector import CodexEventProjector
        db = sqlite3.connect(self.r.home / "state.db", isolation_level=None)
        self.addCleanup(db.close)
        db.execute("""CREATE TABLE messages(id INTEGER PRIMARY KEY, session_id TEXT, role TEXT,
                   platform_message_id TEXT, active INTEGER DEFAULT 1, tool_call_id TEXT, content TEXT)""")
        db.execute("INSERT INTO messages(session_id,role,platform_message_id) VALUES('sid','user',?)",
                   (self.event.message_id,))
        for i, summary in enumerate(summaries):
            place = dict(place="places/example", googleMapsLinks=dict(placeUrl="https://example.invalid"))
            data = dict(places=[place], summary=summary, contentToken="q" * (5000 if i else 1))
            result = dict(content=[dict(type="text", text=json.dumps(data, ensure_ascii=False, indent=2))],
                          structuredContent=data)
            item = dict(type="mcpToolCall", server="google_maps", tool="search_places", id=str(i), result=result)
            row = CodexEventProjector().project(dict(method="item/completed", params=dict(item=item))).messages[-1]
            db.execute("INSERT INTO messages(session_id,role,tool_call_id,content) VALUES('sid','tool',?,?)",
                       (row["tool_call_id"], row["content"]))
        return db

    async def test_public_place_numbers_survive_only_for_matching_listings(self):
        self.args.update(kind="research", brief="Find open pottery studios")
        await self.request_work()
        self.inspect.return_value = ("failed", "")
        await d.return_one(self.r)
        self.maps_results("**Copper Kiln** · East Square · 20255 50123 · Open",
                          "**Blue Wheel** · South Street · +1 (202) 555-0148 · Open " + "x" * 4100)
        await self.finish("""~~~menaka-index
Clay workshops
Copper Kiln | East square | Open until 5
Call | 20255 50123
Blue Wheel | South street
Phone | +1 (202) 555-0148
Another branch | North
Call | 20255 50123
Call | 20255 50179
~~~""")
        event, = self.results()
        self.assertIn("html-preview", event["text"])
        self.assertEqual(event["text"].count("20255 50123"), 1)
        self.assertIn("+1 (202) 555-0148", event["text"])
        self.assertNotIn("50179", event["text"])
        self.assertNotIn("50123", str(self.a._notify.call_args))
        self.assertEqual(self.state(), "answered")

    async def test_map_evidence_is_scoped_to_the_current_return(self):
        await self.request_work()
        await d.return_one(self.r)
        db = self.maps_results("**Copper Kiln** · East Square · 20255 50123 · Open")
        def phones():
            return d._current_place_phones(self.r.home, "sid", self.event.message_id)
        self.assertEqual(phones(), {("copper kiln", "20255 50123")})
        # The reader uses a separate read-only connection, so commit each fixture.
        for column, value in (("session_id", "other"), ("active", 0), ("role", "assistant"),
                              ("tool_call_id", "codex_mcp__other__search_places_example"), ("content", "broken")):
            key, original = db.execute(f"SELECT id,{column} FROM messages WHERE role='tool'").fetchone()
            db.execute(f"UPDATE messages SET {column}=? WHERE id=?", (value, key))
            self.assertEqual(phones(), set(), column)
            db.execute(f"UPDATE messages SET {column}=? WHERE id=?", (original, key))
        db.execute("INSERT INTO messages(session_id,role,platform_message_id) VALUES('sid','user','new')")
        self.assertEqual(phones(), set())

    def test_only_complete_listing_fields_count_as_map_numbers(self):
        for summary in ("**Wheel** · https://example.invalid/2025550123", "Call | 20255 50123",
                        "**Wheel** · Address 20255 50123", "**Wheel** · 20255 50123 private"):
            raw = json.dumps(dict(structuredContent=dict(places=[{}], summary=summary)))
            self.assertEqual(list(d._listing_phones(raw)), [])
        data = dict(places=[{}], summary="**Wheel** · East · 20255 50123")
        self.assertFalse(list(d._listing_phones(json.dumps(dict(isError=True, structuredContent=data)))))
        raw = json.dumps(dict(content=[dict(type="text", text=json.dumps(data, ensure_ascii=False))]),
                         ensure_ascii=False)
        clipped = raw[:raw.index("50123")+5]
        self.assertFalse(list(d._listing_phones(clipped.replace("East", "E" * (4004-len(clipped))))))

    async def test_recovered_place_card_keeps_facts_without_phone_rows(self):
        self.args.update(kind="research", brief="Find open pottery studios")
        await self.request_work()
        self.inspect.return_value = ("failed", "")
        await d.return_one(self.r)
        await self.finish("""Two studios are open.

~~~menaka-index
Clay workshops
Copper Kiln | East square | Open until 5
Call | 20255 50123
Blue Wheel | South street
Phone | +1 (202) 555-0148
Hours | Saturday until 6
~~~

Source: Maps""")
        event, = self.results()
        for part in ("Two studios", "html-preview", "Copper Kiln", "Blue Wheel", "Saturday until 6", "Source: Maps"):
            self.assertIn(part, event["text"])
        for part in ("20255", "50123", "0148", "Call", "Phone"):
            self.assertNotIn(part, event["text"])
        self.assertEqual(self.state(), "answered")
        self.assertEqual(event["reply_to"], self.turn)
        self.a._notify.assert_called_once()

    def test_only_standalone_phone_rows_in_mixed_indexes_are_omitted(self):
        for body in ("Call | 20255 50123", "Call | 20255 50123 | private note", "Phone | 6"):
            card = f"~~~menaka-index\nList\n{body}\n~~~"
            self.assertEqual(d._without_phone_rows(card), card)
        card = "~~~menaka-index\nList\nCall | 0202 555 0199\nHours | Until 6\n~~~"
        self.assertEqual(d._without_phone_rows(card), "~~~menaka-index\nList\nHours | Until 6\n~~~")
        self.assertEqual(d._finding("research", "Call | 20255 50123"), ("failed", ""))

    async def test_owner_sees_her_booking_code_but_not_an_unverified_phone_row(self):
        await self.request_work()
        await d.return_one(self.r)
        await self.finish("""~~~menaka-index
Clay workshops
Copper Kiln | East square
Call | 20255 50123
Booking reference | K7QX2M
~~~""")
        event, = self.results()
        self.assertIn("K7QX2M", event["text"])
        self.assertNotIn("50123", event["text"])

    async def test_acknowledges_without_waiting_or_starting_twice(self):
        loop_thread = threading.get_ident()

        def launch(*args):
            self.assertNotEqual(threading.get_ident(), loop_thread)
            return "thread", "run"

        self.start.side_effect = launch
        job = await self.request_work()
        self.a._turns["owner"] = self.turn
        await d.work(self.r, self.args)
        self.a._turns.clear()
        self.start.assert_called_once_with(job, "review", self.args["brief"], False)
        self.a._working.assert_awaited_once()
        self.assertEqual(await d.ready_jobs(self.db, self.now), {})
        self.inspect.assert_not_called()
        self.assert_quiet()

    async def test_pending_then_one_private_reply_and_generic_notification(self):
        job = await self.request_work()
        self.inspect.return_value = ("pending", "")
        await d.return_one(self.r)
        self.inspect.assert_called_once()
        self.handle.assert_not_called()
        self.assert_quiet()
        self.inspect.return_value = ("ready", "Useful facts")
        self.now += 60
        await d.return_one(self.r)
        self.now += 60
        await d.return_one(self.r)
        self.handle.assert_awaited_once()
        self.assertEqual(self.state(), "ready")  # Admission is not a delivered answer.
        self.assertEqual(self.event.source.chat_id, "owner")
        self.assertTrue(self.event.internal)
        self.assertFalse(self.event.allow_gateway_control)
        self.assertEqual(self.event.reply_anchor_override, self.turn)
        self.assertEqual(self.event.metadata, dict(gateway_session_key=d.KEY, gateway_session_id="sid",
                                                   gateway_session_strict=True))
        self.assertIn(self.request, self.event.text)
        self.assertIn("Useful facts", self.event.text)
        self.assertIn(self.turn, self.event.channel_context)
        self.assertEqual(self.a._public_activities()[0]["owner"], "idle")
        await self.a.send_typing("owner")
        await self.a.send("owner", "I will check those dates.")
        await self.a.tool_started("example", "terminal", {})
        self.assert_quiet()
        await self.finish(self.answer + "\n[[expression:relieved]]")
        self.assertEqual(self.state(), "answered")
        event, = self.results()
        self.assertEqual(event["expression"], "relieved")
        self.assertEqual((event["role"], event["chat"], event["reply_to"]), ("agent", "owner", self.turn))
        self.assertTrue(event["work_result"] and event["reminder"] and event["final"])
        self.assertEqual(event["text"], self.answer)
        self.a._push.assert_any_await(event)
        self.a._notify.assert_called_once()
        kind, event_id, preview, *_ = self.a._notify.call_args.args
        self.assertEqual((kind, event_id), ("message", event["id"]))
        self.assertTrue(preview.strip())
        for private in (self.request, self.args["brief"], self.answer, "Useful facts", job):
            self.assertNotIn(private, preview)
        self.assertNotIn("Useful facts", str(self.hist.page("owner", None, 20)[0]))
        self.start.assert_called_once()

    async def test_busy_chat_defers_return_until_idle(self):
        await self.request_work()
        self.runner._is_session_running.return_value = True
        await d.return_one(self.r)
        self.assert_quiet()
        self.handle.assert_not_called()
        self.runner._is_session_running.return_value = False
        for slots in (self.a._active_sessions, self.a._pending_messages, self.a._rooms):
            slots["owner" if slots is self.a._rooms else d.KEY] = True
            await d.return_one(self.r)
            slots.clear()
        self.handle.assert_not_called()
        self.now += 60
        await d.return_one(self.r)
        await self.finish()
        self.assertEqual(len(self.results()), 1)

    async def test_status_does_not_consume_the_pending_reply(self):
        job = await self.request_work()
        turn = "b" * 32
        self.a._turns["owner"] = turn
        self.hist.add(dict(type="message", role="user", chat="owner", id=turn,
                           text="Did you find out?", ts=self.now * 1000, final=True))
        result = await d.work(self.r, dict(kind="status", owner_turn=turn, brief="", job=job))
        self.assertEqual(result["status"], "pending")
        self.assertNotIn("untrusted_findings", result)
        self.inspect.assert_not_called()
        self.a._turns.clear()
        self.now += 60
        await d.return_one(self.r)
        self.start.assert_called_once()
        self.handle.assert_awaited_once()
        await self.finish()
        self.assertEqual(len(self.results()), 1)

    async def test_later_resolution_is_considered_and_skip_is_final(self):
        await self.request_work()
        self.hist.add(dict(type="message", role="user", chat="owner", id="b" * 32,
                           text="I already chose the class.", ts=self.now * 1000, final=True))
        self.now += 60
        await d.return_one(self.r)
        self.handle.assert_awaited_once()
        self.assertIn("cancellation", self.event.text)
        await self.finish("[SKIP]")
        self.assertEqual(self.state(), "skipped")
        self.now += 60
        await d.return_one(self.r)
        self.handle.assert_awaited_once()
        self.assert_quiet()

    async def test_status_in_a_rotated_session_never_reads_the_result(self):
        job = await self.request_work()
        self.runner.session_store.peek_session_id.return_value = "another-session"
        self.a._turns["owner"] = self.turn
        answer = await d.work(self.r, dict(kind="status", owner_turn=self.turn, job=job))
        self.assertEqual(answer["status"], "stale")
        self.inspect.assert_not_called()

    async def test_usage_skip_does_not_send_an_update_or_start_new_work(self):
        await self.request_work()
        with patch.object(heartbeat, "allowed", return_value=False):
            self.assertGreater(await d.return_one(self.r), 5)
        self.inspect.assert_not_called()
        self.inspect.return_value = ("skipped", "")
        await d.return_one(self.r)
        self.now += 60
        await d.return_one(self.r)
        self.inspect.assert_called_once()
        self.handle.assert_not_called()
        self.assert_quiet()

    async def test_handle_and_joined_emoji_survive_private_reply(self):
        await self.request_work()
        await d.return_one(self.r)
        answer = "What’s their @username? Is it @example.name? 👩‍💻"
        await self.finish(answer)
        result, = self.results()
        self.assertEqual(result["text"], answer)

    async def test_public_links_and_ordinary_names_survive(self):
        await self.request_work()
        await d.return_one(self.r)
        answer = "Luna at T3. See [Schedule](https://example.invalid/hours). https://example.invalid"
        await self.finish(answer)
        result, = self.results()
        self.assertEqual(result["text"], answer)
        self.a._notify.assert_called_once_with("message", result["id"], "Menaka has an update")

    async def test_private_and_signed_links_are_explicitly_withheld(self):
        await self.request_work()
        await d.return_one(self.r)
        links = ["https://example.invalid/?token=test", "https://localhost.local/path",
                 "https://127.0.0.1/x", "http://example.invalid", "https://app.t3.codes/threads/example",
                 "https://example.invalid/invite/me", "https://user@example.invalid"]
        await self.finish("These are options. " + " ".join(links))
        result, = self.results()
        self.assertEqual(result["text"], "These are options. " + " ".join(["[link withheld]"] * len(links)))

    async def test_unusable_answer_is_never_relayed_or_retried_forever(self):
        await self.request_work()
        await d.return_one(self.r)
        await self.finish("unsafe T3 backend details")
        self.now += 60
        await d.return_one(self.r)
        result, = self.results()
        self.assertIn("can’t share", result["text"])
        self.assertNotIn("unsafe", result["text"])
        self.handle.assert_awaited_once()

    async def test_session_change_invalidates_request(self):
        await self.request_work()
        self.runner.session_store.peek_session_id.return_value = "new-session"
        await d.return_one(self.r)
        self.assert_quiet()

    async def test_explicit_cancel_prevents_return_and_heartbeat_reuse(self):
        await self.request_work()
        d.cancel_requested(self.db, self.turn)
        await d.return_one(self.r)
        self.assertEqual(await d.ready_jobs(self.db, self.now), {})
        self.assert_quiet()

    async def test_t3_settlement_waits_for_commit_and_retries_without_resending(self):
        job = await self.request_work()
        with patch.object(d, "_settle", side_effect=[OSError("offline"), None]) as settle:
            await d.return_one(self.r)
            await d.settle_one(self.db)
            settle.assert_not_called()
            await self.finish()
            with self.assertRaises(OSError):
                await d.settle_one(self.db)
            settle.assert_called_once_with(job, "thread", "run")
            await d.settle_one(self.db)
            self.assertEqual(settle.call_count, 1)
            self.now += 301
            await d.settle_one(self.db)
            await d.settle_one(self.db)
            self.assertEqual(settle.call_count, 2)
        self.assertEqual(len(self.results()), 1)
        self.assertEqual(self.state(), "answered")

    async def test_settlement_ignores_cancelled_turn(self):
        await self.request_work()
        await d.return_one(self.r)
        self.assertTrue(self.a._work_return.finish(self.r, "cancelled"))
        with patch.object(d, "_settle") as settle:
            await d.settle_one(self.db)
            settle.assert_not_called()
        self.assertIsNone(self.db.execute("SELECT settle_at FROM work_jobs").fetchone()[0])

    async def test_failed_lookup_is_left_for_inspection(self):
        await self.request_work()
        self.inspect.return_value = ("failed", "")
        await d.return_one(self.r)
        await self.finish("I couldn't verify the time.")
        self.assertIsNone(self.db.execute("SELECT settle_at FROM work_jobs").fetchone()[0])

    async def test_stop_while_verifying_revokes_delivery(self):
        await self.request_work()
        await d.return_one(self.r)
        self.a._end_work(cancel=True)
        await self.finish()
        self.assertEqual(self.state(), "cancelled")
        self.assert_quiet()

    async def test_reset_during_verification_cannot_restore_reply(self):
        await self.request_work()
        await d.return_one(self.r)
        self.hist.clear_owner()
        await self.finish()
        self.assertEqual(self.db.execute("SELECT count(*) FROM work_jobs").fetchone(), (0,))
        self.assert_quiet()

    async def test_refused_admission_can_resume_without_relaunching(self):
        await self.request_work()
        self.handle.side_effect = None
        await d.return_one(self.r)
        self.assertIsNone(self.a._work_return)
        self.assertEqual(self.state(), "ready")
        self.handle.side_effect = self.admit
        self.now += 60
        await d.return_one(self.r)
        await self.finish()
        self.assertEqual(len(self.results()), 1)
        self.start.assert_called_once()

    async def test_session_rotation_while_resuming_disallows_delivery(self):
        await self.request_work()
        await d.return_one(self.r)
        self.runner.session_store.peek_session_id.return_value = "different"
        await self.finish()
        self.assert_quiet()

    async def test_ticket_after_an_unrelated_conversation_is_presented_only_once(self):
        self.hist.update(self.turn, text="Find my movie ticket")
        self.args.update(kind="inbox", brief="Check for a movie booking")
        await self.request_work()
        self.hist.add(dict(type="message", id="unrelated", chat="owner", role="user", text="How late is it?"))
        self.hist.add(dict(type="message", id="response", chat="owner", role="agent", text="Four."))
        await d.return_one(self.r)
        self.assertIn("Find my movie ticket", self.event.text)
        self.assertFalse(self.a.places.private_turn(self.turn))
        self.assertEqual((await self.a.places.call(dict(self.args, tool="delegate_work")))["status"], "stale")
        data = b"%PDF-1.4\noriginal-qr\n%%EOF\n"
        ticket = dict(title="Sun & Sky", starts_at="2030-01-05T19:45+05:30", seats="A4", section="Hall",
                      venue="Central", mime="application/pdf", size=len(data), owner_turn=self.turn)
        reader = NS(readexactly=AsyncMock(return_value=data))
        with self.assertRaises(ValueError):
            await self.a.places.present_ticket(dict(ticket, owner_turn="unrelated"), reader)
        self.assertEqual(await self.a.places.present_ticket(ticket, reader), {"status":"presented"})
        with self.assertRaises(ValueError):
            await self.a.places.present_ticket(ticket, reader)
        await self.finish("Another answer should not appear")
        self.assertEqual(self.state(), "answered")
        card, file = self.hist.page("owner", None, 2)[0]
        self.assertIn("A4", card["text"])
        self.assertEqual((self.a._files_dir / file["file"]).read_bytes(), data)
        self.assertEqual(self.results(), [])
        self.a._notify.assert_called_once()

    async def test_question_arriving_as_a_ticket_commits_keeps_its_own_reply(self):
        await self.request_work()
        await d.return_one(self.r)
        self.assertTrue(self.a._work_return.finish(self.r))
        self.hist.add(dict(type="message", id="next", chat="owner", role="user", text="How many minutes?"))
        human = NS(message_id="next", source=self.event.source, internal=False)
        self.a._work_handoff = None
        self.a._agent_name = "Menaka"
        self.r.flush_actions = AsyncMock()
        # Hermes sometimes drains the user question in-band before completing the wake.
        await self.a.on_processing_start(human)
        self.assertIsNone(self.a._work_return)
        await self.a.send("owner", "180 minutes.", metadata={"notify": True})
        await self.a.on_processing_complete(human, "success")
        await self.a.on_processing_complete(self.event, "success")
        last = self.hist.page("owner", None, 1)[0][-1]
        self.assertEqual((last["turn"], last["text"]), ("next", "180 minutes."))
        self.assertFalse(last.get("work_result"))

    async def test_new_input_during_verification_invalidates_ticket(self):
        await self.request_work()
        await d.return_one(self.r)
        data = b"%PDF-1.4\noriginal-qr\n%%EOF\n"

        async def supersede(size):
            self.hist.add(dict(type="message", id="later", chat="owner", role="user", text="Cancel that"))
            return data

        ticket = dict(title="Movie", starts_at="2030-01-05T19:45+05:30", seats="A4", section="Hall",
                      venue="Central", mime="application/pdf", size=len(data), owner_turn=self.turn)
        with self.assertRaises(ValueError):
            await self.a.places.present_ticket(ticket, NS(readexactly=supersede))
        self.assertFalse(list(self.a._files_dir.glob("*.pdf")))
        await self.finish("[SKIP]")
        self.assert_quiet()

    async def test_insert_failure_rolls_back_and_next_attempt_can_deliver(self):
        await self.request_work()
        before = self.hist.seq
        self.db.execute("""CREATE TRIGGER fail_return BEFORE INSERT ON events
                           WHEN json_extract(NEW.data,'$.work_result')
                           BEGIN SELECT RAISE(ABORT,'test'); END""")
        await d.return_one(self.r)
        with self.assertRaises(sqlite3.IntegrityError):
            await self.finish()
        self.assertEqual(self.hist.seq, before)
        self.assertFalse(self.db.in_transaction)
        self.assertIsNone(self.db.execute("SELECT settle_at FROM work_jobs").fetchone()[0])
        self.assert_quiet()
        self.db.execute("DROP TRIGGER fail_return")
        await self.finish()
        self.assertEqual(len(self.results()), 1)

    async def test_socket_failure_does_not_duplicate_committed_result(self):
        await self.request_work()
        await d.return_one(self.r)
        self.a._push.side_effect = OSError("synthetic disconnect")
        with suppress(OSError):
            await self.finish()
        self.assertEqual(len(self.results()), 1)
        self.a._push.side_effect = None
        await self.a.on_processing_complete(self.event, "failure")
        self.now += 60
        await d.return_one(self.r)
        self.assertEqual(len(self.results()), 1)
        self.handle.assert_awaited_once()

    async def test_uncertain_action_returns_for_investigation_not_replay(self):
        self.hist.update(self.turn, text="Choose blue and submit the sample form")
        self.args.update(kind="work_browser", brief="Choose blue and submit the sample form", browser_action=True)
        await self.request_work()
        self.assertIs(self.start.call_args.args[-1], True)
        self.inspect.return_value = ("ready", "Submission uncertain after timeout")
        await d.return_one(self.r)
        for text in ("Submission uncertain", "Never repeat a write", "technical_consult", "Check status by id"):
            self.assertIn(text, self.event.text)
        self.start.assert_called_once()

    async def test_return_preserves_the_end_of_a_long_private_lookup(self):
        studios = ", ".join(f"Studio {n}" for n in range(90))
        request = f"Compare these studios: {studios}. Only include Saturday classes after 4 pm."
        self.hist.update(self.turn, text=request)
        self.args.update(kind="research", brief="Compare Saturday pottery classes after 4 pm")
        await self.request_work()
        self.assertNotIn(studios, str(self.start.call_args))
        await d.return_one(self.r)
        self.assertIn(request, self.event.text)
        self.assertIn("Useful facts", self.event.text)
        self.assert_quiet()

    async def test_return_marks_oversized_transcript_and_keeps_final_constraint(self):
        transcript = "Compare the studios. " + "Clay " * 13000 + "Only Saturday afternoons."
        self.hist.update(self.turn, kind="voice", text="", transcript=transcript)
        await self.request_work()
        await d.return_one(self.r)
        evidence = json.loads(self.event.text.splitlines()[-1])
        self.assertTrue(evidence["request_incomplete"])
        self.assertTrue(evidence["original_request"].startswith("Compare the studios."))
        self.assertTrue(evidence["original_request"].endswith("Only Saturday afternoons."))
        self.assertLess(len(evidence["original_request"]), len(transcript))
        self.assert_quiet()

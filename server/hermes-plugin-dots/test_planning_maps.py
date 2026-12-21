"""Synthetic owner messages and in-memory Google Maps MCP responses only."""
import json
from pathlib import Path
import sqlite3
import tempfile
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

import httpx

from . import delegation, heartbeat as h, reminder_voice, reminders, specialists


ROUTE = dict(origin="India Gate, New Delhi", destination="Red Fort, Delhi", mode="DRIVE")
TRIP = "I'll drive from India Gate, New Delhi to Red Fort, Delhi tomorrow at 9."
URL = "https://mapstools.googleapis.com/mcp"


class PlanningMaps(IsolatedAsyncioTestCase):
    def setUp(self):
        self.now = reminders.stamp("2030-01-01T17:00")
        self.enterContext(patch.object(h.time, "time", return_value=self.now))
        self.enterContext(patch.object(h, "allowed", return_value=True))
        home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (home / "config.yaml").write_text("model: {default: test}")
        (home / "codex").mkdir()
        self.config = home / "codex/config.toml"
        self.config.write_text('[mcp_servers.google_maps]\nurl="' + URL + '"\nhttp_headers={"X-Goog-Api-Key"="fake"}')
        self.db = sqlite3.connect(":memory:", isolation_level=None)
        self.addCleanup(self.db.close)
        reminders.init(self.db)
        self.app = NS(heartbeat_schedule=h.HeartbeatSchedule(self.db, specialists=True), send=AsyncMock())
        self.r = NS(home=home, db=self.db, a=self.app, hist=NS(seq=2), busy=lambda: False)
        self.owner = dict(id="synthetic", seq=1, type="message", role="user", chat="owner",
                          text=TRIP, ts=(self.now-600)*1000)
        self.planner = []
        self.model = self.enterContext(patch.object(reminder_voice, "isolated_reply", side_effect=self.answer))
        self.requests = []
        self.response = httpx.Response(200, json={"id":1, "result":{"structuredContent":{
            "routes":[{"duration":"901s", "retrievalToken":"ignore me"}]}}})
        client = httpx.AsyncClient
        self.enterContext(patch.object(httpx, "AsyncClient", side_effect=lambda **kwargs: client(
            transport=httpx.MockTransport(self.maps), **kwargs)))

    def maps(self, request):
        self.requests.append(request)
        return self.response

    def answer(self, prompt, payload, *args, stage, **kwargs):
        packet = json.loads(payload)
        if stage == "heartbeat":
            self.planner.append(packet)
            return "{}"
        if stage == "specialist_planning":
            for source in packet["evidence"]:
                if source.startswith("chat:"):
                    return json.dumps(dict(source=source, priority="next", finding="Allow travel time.",
                                           route=dict(ROUTE, extra="never forward this")))
        return "SKIP"

    async def plan(self, *extra):
        await h.plan(self.r, {}, [self.owner, *extra], self.now)

    async def test_only_one_minimal_request_then_internal_timing(self):
        await self.plan()
        request, = self.requests
        self.assertEqual(str(request.url), URL)
        self.assertEqual(request.headers["X-Goog-Api-Key"], "fake")
        self.assertEqual(json.loads(request.content), dict(jsonrpc="2.0", id=1, method="tools/call",
            params=dict(name="compute_routes", arguments=dict(origin=dict(address=ROUTE["origin"]),
                destination=dict(address=ROUTE["destination"]), travelMode="DRIVE"))))
        finding, = self.planner[0]["private_findings"]
        self.assertEqual(finding["route_minutes"], 16)
        self.assertNotIn("route", finding)
        self.assertNotIn("ignore me", str(self.planner))
        self.assertTrue(all(c.kwargs["tools_off"] for c in self.model.call_args_list))
        self.assertNotIn("India Gate", str(self.db.execute("SELECT * FROM specialist_sessions").fetchall()))
        self.app.heartbeat_schedule = h.HeartbeatSchedule(self.db, specialists=True)
        self.app.heartbeat_schedule.team.wakes["planning"] = self.now
        await self.plan()
        self.assertEqual(len(self.requests), 1)
        self.app.send.assert_not_awaited()
        self.assertFalse(self.db.execute("SELECT * FROM tasks").fetchall())

    async def test_new_message_during_lookup_and_preempted_retry(self):
        async def interrupted(*args):
            self.r.hist.seq += 1
            return 18
        with patch.object(h, "route_minutes", side_effect=interrupted) as check:
            with self.assertRaises(delegation.UsageSkipped):
                await self.plan()
            self.assertFalse(self.planner)
            await self.plan()
            check.assert_awaited_once()
            self.assertNotIn("route_minutes", str(self.planner))

    async def test_skip_completed_chat_lookup_but_allow_a_first_check_after_a_note(self):
        tool = dict(type="tool", turn=self.owner["id"], name="mcp__google_maps__compute_routes", state="done")
        await self.plan(tool)
        self.assertFalse(self.requests)
        ref = specialists.digest("chat:" + h.key(self.owner["id"]))
        reviews = [dict(at=self.now-600, ref=ref, priority="note")]
        self.db.execute("INSERT OR REPLACE INTO specialist_sessions VALUES(?,?,?,?,?)",
                        ("planning", self.now-600, "", self.now, json.dumps(reviews)))
        await self.plan(dict(tool, state="error"))
        self.assertEqual(len(self.requests), 1)

    async def test_later_reply_supersedes_and_untrusted_material_never_routes(self):
        await self.plan(dict(self.owner, id="cancel", seq=2, text="Actually, cancel that."))
        owner = self.owner
        for changes in (dict(reply_to="someone"), dict(text="> " + TRIP), dict(text=TRIP + " " * 500),
                        dict(text=TRIP + " Password gate"), dict(text=TRIP + " Cancelled"),
                        dict(text=TRIP + " From my flat."), dict(text=TRIP + " Ghar se."), dict(text=TRIP + " Or walk."),
                        dict(chat="other"), dict(role="agent"), dict(room="group"), dict(ts=self.now*1000)):
            self.owner = dict(owner, **changes)
            await self.plan()
        self.assertFalse(self.requests)
        self.assertFalse(any(c.kwargs["stage"] == "specialist_planning" for c in self.model.call_args_list))

    def test_walk_requires_explicit_mode_and_public_names_only(self):
        route = dict(ROUTE, mode="WALK")
        text = TRIP.replace("drive", "walk")
        self.assertEqual(specialists.public_route(route, text), route)
        self.assertIsNone(specialists.public_route(route, TRIP))
        self.assertIsNone(specialists.public_route(dict(route, destination="Red Fort Road"),
                                                  text.replace("Red Fort", "Red Fort Road")))

    def test_invalid_route_is_ignored_without_losing_advice(self):
        for role, source, route in (("personal", "chat:1", ROUTE), ("planning", "event:1", ROUTE),
                ("planning", "chat:1", dict(ROUTE, origin="Another Station")),
                ("planning", "chat:1", dict(ROUTE, mode="WALK")),
                ("planning", "chat:1", dict(ROUTE, origin="New Delhi")),
                ("planning", "chat:1", dict(ROUTE, destination="41 Street")),
                ("planning", "chat:1", dict(ROUTE, mode=[]))):
            raw = json.dumps(dict(source=source, finding="Prepare.", priority="next", route=route))
            result = specialists.parse(raw, {source:TRIP}, role)
            self.assertNotIn("route", result)
            self.assertEqual(result["finding"], "Prepare.")

    async def test_honors_maps_mcp_configuration(self):
        config = self.config.read_text()
        for policy in ('disabled_tools=["compute_routes"]', 'enabled_tools=["search_places"]',
                       'enabled_tools=[]', 'enabled=false'):
            self.config.write_text(config + "\n" + policy)
            self.assertIsNone(await h.route_minutes(self.r.home, ROUTE))
        self.config.write_text(config.replace('"fake"', '" "'))
        self.assertIsNone(await h.route_minutes(self.r.home, ROUTE))
        self.assertFalse(self.requests)

    async def test_optional_lookup_fails_closed(self):
        for bad in (httpx.Response(302, headers={"Location":"https://elsewhere.invalid"}),
                    httpx.Response(403), httpx.Response(200, content=b"x"*70000),
                    httpx.Response(200, json={"id":1, "result":{"isError":True}}),
                    httpx.Response(200, json={"id":1, "result":{"structuredContent":{"routes":[]}}})):
            self.response = bad
            self.assertIsNone(await h.route_minutes(self.r.home, ROUTE))
        self.assertEqual(len(self.requests), 5)
        self.config.unlink()
        await self.plan()
        self.assertEqual(len(self.requests), 5)
        self.assertNotIn("route_minutes", self.planner[0]["private_findings"][0])

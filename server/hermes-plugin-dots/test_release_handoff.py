"""Fictional owner, isolated model stub, no live connections."""
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch
import json

from . import adapter
from .clear_main import KEY
from .reminders import Reminders


class ReleaseHandoff(IsolatedAsyncioTestCase):
    def setUp(self):
        home = Path(self.enterContext(TemporaryDirectory()))
        self.hist = adapter._History(home / "history.db")
        self.addCleanup(self.hist._db.close)
        self.a = NS(_history=self.hist, _push=AsyncMock(), _notify=Mock(), _rooms={}, places=NS(review=None),
                    morning=NS(idle=NS(is_set=lambda: True)), _activity_of=lambda _: "idle",
                    _token="example", _agent_name="Menaka")
        self.a._authorized = lambda request: adapter.DotsAdapter._authorized(self.a, request)
        self.store = NS(messages=Mock(), scope=NS(profile_dir=home),
                        sessions=NS(get=lambda _: NS(source="dots", session_key=KEY, chat_id="owner")))
        self.runner = NS(_session_db=self.store, _is_session_running=Mock(return_value=False),
                         session_store=NS(peek_session_id=Mock(return_value="private")))
        self.a.reminders = Reminders(self.a, self.runner, home)
        self.body = dict(release="example.1", context="Private facts", text="Hello! 🪴")
        self.model = self.enterContext(patch.object(adapter, "_release_reply", return_value=self.body["text"]))

    async def post(self, remote="127.0.0.1", host="127.0.0.1:8787", **headers):
        request = NS(remote=remote, host=host, headers={"Authorization":"Bearer example", **headers},
                     json=AsyncMock(return_value=self.body))
        response = await adapter.DotsAdapter._handle_release(self.a, request)
        return json.loads(response.text)["status"]

    async def test_local_auth(self):
        for options in ({"remote":"10.0.0.1"}, {"Authorization":"Bearer invalid"}, {"host":"example.com"},
                        {"X-Forwarded-For":"1.2.3.4"}, {"Forwarded":"for=example"}):
            self.assertEqual(await self.post(**options), "forbidden")
        self.body["text"] = " "
        self.assertEqual(await self.post(), "invalid")
        self.model.assert_not_called()

    async def test_exact_or_nothing(self):
        self.model.return_value = self.body["context"]
        self.assertEqual(await self.post(), "mismatch")
        self.model.side_effect = TimeoutError()
        self.assertEqual(await self.post(), "unavailable")
        self.a._push.assert_not_awaited()
        self.store.messages.append.assert_not_called()
        self.assertEqual(self.hist.seq, 0)

    async def test_busy_and_changed_session(self):
        self.runner._is_session_running.return_value = True
        self.assertEqual(await self.post(), "busy")
        self.model.assert_not_called()
        self.runner._is_session_running.return_value = False
        self.runner.session_store.peek_session_id.side_effect = ["before", "after"]
        self.assertEqual(await self.post(), "busy")
        self.store.messages.append.assert_not_called()

    async def test_lost_receipt_and_conflict(self):
        self.a._push.side_effect = ConnectionError()
        self.assertEqual(await self.post(), "uncertain")
        self.assertEqual(await self.post(), "already_sent")
        self.body["release"] = "example.2"
        self.assertEqual(await self.post(), "conflict")
        self.body.update(release="example.1", text="changed")
        self.assertEqual(await self.post(), "conflict")
        self.model.assert_called_once()
        self.store.messages.append.assert_called_once()
        self.a._push.assert_awaited_once()
        self.assertNotIn("Private facts", str(self.a._push.await_args))

    async def test_failed_persistence_refuses_replay(self):
        self.store.messages.append.side_effect = RuntimeError()
        self.assertEqual(await self.post(), "uncertain")
        self.assertEqual(await self.post(), "uncertain")
        self.model.assert_called_once()
        self.a._push.assert_not_awaited()

from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock
from steering import install


class Steering(IsolatedAsyncioTestCase):
    def setUp(self):
        self.session = NS(_active_turn_id='turn', request_steer=Mock(return_value=True))
        self.turn = NS(agent=NS(_codex_session=self.session))
        self.original = AsyncMock(return_value=(False, None))
        self.runner = NS(_busy_skill_turn=self.original,
                         _effective_busy_input_mode=lambda source: 'steer',
                         _peek_session_state=lambda key: NS(turn=self.turn),
                         _prepare_busy_steer_text=AsyncMock(return_value='Thursday'),
                         _queue_or_replace_pending_event=Mock(),
                         _steer_text_with_origin=lambda text, event: text,
                         _fold_into_running_turn=Mock())
        self.fold = self.runner._fold_into_running_turn
        install(self.runner)
        self.event = NS(message_type=NS(value='text'), internal=False, get_command=lambda: None, media_urls=[])
        self.source = NS(platform=NS(value='dots'))

    async def send(self):
        return await self.runner._busy_skill_turn(self.event, self.source, 'key')

    async def test_text(self):
        self.assertEqual(await self.send(), (True, None))
        self.session.request_steer.assert_called_once_with('Thursday')
        self.fold.assert_called_once()

    async def test_private_follow_up_records_its_exchange(self):
        target = NS(_history=Mock())
        self.fold.return_value = NS(running_event=lambda: NS(message_id='first'))
        self.runner._delivery_adapter_for = Mock(return_value=target)
        self.runner._fold_into_running_turn(None, 'agent:main:dots:dm:owner', NS(message_id='later', source=None))
        target._history.update.assert_called_once_with('later', exchange='first')
        self.runner._fold_into_running_turn(None, 'another', NS(message_id='other', source=None))
        target._history.update.assert_called_once()
        self.assertEqual(self.fold.call_count, 2)

    async def test_voice(self):
        self.event.message_type.value = 'voice'
        self.event.media_urls = ['note.ogg']
        self.assertEqual(await self.send(), (True, None))
        self.runner._prepare_busy_steer_text.assert_awaited_once()
        self.session.request_steer.assert_called_once_with('Thursday')
        self.runner._queue_or_replace_pending_event.assert_not_called()

    async def test_uploads_queue_intact(self):
        queue = self.runner._queue_or_replace_pending_event
        for kind, files in [('photo', ['a.jpg', 'b.jpg']), ('audio', ['song.ogg']),
                            ('document', ['a.pdf']), ('video', ['a.mp4']), ('text', ['a.jpg'])]:
            self.event.message_type.value = kind
            self.event.media_urls = files
            self.event.text = 'caption'
            self.assertEqual(await self.send(), (True, None))
            queue.assert_called_once_with('key', self.event)
            queue.reset_mock()
        self.runner._prepare_busy_steer_text.assert_not_awaited()
        self.session.request_steer.assert_not_called()

    async def test_rejection_is_handled_once(self):
        self.session.request_steer.return_value = False
        handled, warning = await self.send()
        self.assertTrue(handled and warning)
        self.session.request_steer.assert_called_once()
        self.runner._queue_or_replace_pending_event.assert_not_called()
        self.original.assert_not_awaited()

    async def test_message_during_private_return_retains_its_own_turn(self):
        self.source.chat_id = "owner"
        target = NS(_work_return=object())
        self.runner._delivery_adapter_for = Mock(return_value=target)
        self.assertEqual(await self.send(), (True, None))
        self.runner._queue_or_replace_pending_event.assert_called_once_with("key", self.event)
        self.session.request_steer.assert_not_called()
        target._work_return = None
        self.assertEqual(await self.send(), (True, None))
        self.session.request_steer.assert_called_once()

    async def test_no_active_turn(self):
        self.runner._peek_session_state = lambda key: None
        handled, warning = await self.send()
        self.assertTrue(handled and warning)
        self.original.assert_not_awaited()

    async def test_chat_and_voice_notes_queue_during_call_turn(self):
        self.source.chat_id = "owner"
        target = NS(_call_active=True)
        self.runner._delivery_adapter_for = Mock(return_value=target)
        for kind in ("text", "voice"):
            self.event.message_type.value = kind
            self.assertEqual(await self.send(), (True, None))
            self.runner._queue_or_replace_pending_event.assert_called_with("key", self.event)
        self.assertEqual(self.runner._queue_or_replace_pending_event.call_count, 2)
        self.session.request_steer.assert_not_called()
        self.runner._prepare_busy_steer_text.assert_not_awaited()

    async def test_busy_call_request_never_steers_or_queues(self):
        self.source.chat_id = "owner"
        self.event.raw_message = {"type": "voice_call"}
        self.assertEqual(await self.send(), (True, None))
        self.assertTrue(self.event.raw_message["busy"])
        self.runner._queue_or_replace_pending_event.assert_not_called()
        self.session.request_steer.assert_not_called()

    async def test_stop_preserved(self):
        self.event.get_command = lambda: 'stop'
        self.assertEqual(await self.send(), (False, None))
        self.original.assert_awaited_once()

    async def test_other_platform(self):
        self.source.platform.value = 'other'
        self.assertEqual(await self.send(), (False, None))
        self.original.assert_awaited_once()


class ReleaseTests(IsolatedAsyncioTestCase):
    def test_release_only_idle_owner_before_replacement(self):
        events = []
        runner = NS(_busy_skill_turn=AsyncMock(),
                    _spawn_release_thread=lambda *a, **kw: events.append("spawn"))
        install(runner)
        session = NS(_active_turn_id=None)
        agent = NS(_codex_session=session, _close_codex_session=lambda: events.append("close"))
        def evict(key):
            runner._spawn_release_thread(Mock(), (agent,), "agent-xproc-evict-owner",
                                         session_key=key, inline_fallback=True)
        evict("other")
        evict("agent:main:dots:dm:owner")
        session._active_turn_id = "live"
        evict("agent:main:dots:dm:owner")
        self.assertEqual(events, ["spawn", "close", "spawn", "spawn"])

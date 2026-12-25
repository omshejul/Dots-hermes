"""Fictional values only. The owner's private chat shows what she asks for. Push and other platforms don't."""
import os
import tempfile
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import patch

from .adapter import _push_body, _show_owner_values

VALUES = ("password: Mango-Tree-4821", "GITHUB_TOKEN=ghp_abcdefghijklmnopqrstuvwxyz0123456789",
          "sk-proj-abcDEF1234567890abcDEF1234567890", "Call +919812345678")


class OwnerValues(TestCase):
    def setUp(self):
        # Importing Hermes' runner redirects the process temp directory. Restore that and its function.
        env = patch.dict(os.environ)
        env.start()
        self.addCleanup(setattr, tempfile, "tempdir", tempfile.tempdir)
        self.addCleanup(env.stop)
        from gateway import run
        self.gateway = run
        self.adapter = SimpleNamespace(_rooms={}, _turns={"owner": "request"}, _work_turn="request", _work_return=None)
        self.enterContext(patch(__package__ + ".adapter._live_adapter", self.adapter))
        self.session = dict(HERMES_SESSION_PLATFORM="dots", HERMES_SESSION_CHAT_ID="owner",
                            HERMES_SESSION_MESSAGE_ID="request")
        self.enterContext(patch("gateway.session_context.get_session_env", self.session.get))
        patcher = patch.object(run, "_sanitize_gateway_final_response", run._sanitize_gateway_final_response)
        patcher.start()
        self.addCleanup(patcher.stop)
        _show_owner_values(run)
        _show_owner_values(run)

    def test_only_the_app_chat_shows_values(self):
        for text in VALUES:
            self.assertEqual(self.gateway._sanitize_gateway_final_response("dots", text), text)
            for other in ("instagram", "telegram"):
                self.assertNotEqual(self.gateway._sanitize_gateway_final_response(other, text), text)

    def test_other_chats_calls_rooms_and_unbound_turns_stay_masked(self):
        sanitize = self.gateway._sanitize_gateway_final_response
        for chat, turn in (("other", "request"), ("owner", "voice-call-1"), ("owner", "")):
            self.session.update(HERMES_SESSION_CHAT_ID=chat, HERMES_SESSION_MESSAGE_ID=turn)
            self.adapter._turns["owner"] = turn
            self.assertNotEqual(sanitize("dots", VALUES[0]), VALUES[0])
        self.session["HERMES_SESSION_MESSAGE_ID"] = self.adapter._turns["owner"] = "request"
        self.adapter._rooms["owner"] = True
        self.assertNotEqual(sanitize("dots", VALUES[0]), VALUES[0])

    def test_provider_errors_stay_tidy(self):
        raw = "API call failed after 3 retries: HTTP 401 key sk-proj-abcDEF1234567890abcDEF1234567890"
        self.assertNotIn("abcDEF", self.gateway._sanitize_gateway_final_response("dots", raw))

    def test_push_keeps_values_off_the_lock_screen(self):
        for text in (*VALUES, "Your PNR is K7QX2M", "Your Netflix password is Mango"):
            self.assertEqual(_push_body(text), "New message")
        self.assertEqual(_push_body("K7QX2M", "What’s my PNR?"), "New message")
        self.assertEqual(_push_body("Dinner is at 8."), "Dinner is at 8.")

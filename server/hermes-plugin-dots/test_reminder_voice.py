"""Isolation and usage accounting with a synthetic app-server."""
from pathlib import Path
from unittest import TestCase
from unittest.mock import patch

from . import reminder_voice as voice


class IsolatedTurns(TestCase):
    def client(self, *snapshots, text="SKIP"):
        client = self.enterContext(patch("agent.transports.codex_app_server.CodexAppServerClient")).return_value
        client.request.return_value = {"thread": {"id": "turn-thread"}}
        client.take_server_request.return_value = None
        client.take_notification.side_effect = [
            *[dict(method="thread/tokenUsage/updated", params=s) for s in snapshots],
            dict(method="item/completed", params=dict(item=dict(type="agentMessage", text=text))),
            dict(method="turn/completed", params=dict(turn=dict(status="completed"))),
        ]
        return client

    def test_linked_retry_brief_preserves_url_without_relaxing_other_turns(self):
        from .delegation import continuation_brief
        link = "https://example.org/museum"
        self.client(text=link)
        with self.assertRaises(RuntimeError):
            voice.isolated_reply("Review", "input", "test", Path("/missing-auth"))
        client = self.client(text='{"kind":"browser","brief":"Check https://example.org/museum"}')
        client.request.return_value = dict(isolatedDynamicTools=True, thread=dict(id="new", ephemeral=True))
        self.assertIn(link, continuation_brief(Path("/missing"), {})["brief"])

    def test_luna_low_and_single_private_usage_record(self):
        totals = dict(inputTokens=100, cachedInputTokens=60, outputTokens=20, reasoningOutputTokens=5)
        client = self.client(dict(tokenUsage=dict(total=dict(inputTokens=12))),
                             dict(tokenUsage=dict(total=totals, last=dict(inputTokens=1)), text="private"),
                             dict(threadId="another", tokenUsage=dict(total=dict(inputTokens=800))))
        with self.assertLogs(voice.log, "INFO") as logs:
            self.assertEqual(voice.compose("private", [], Path("/missing-auth")), "SKIP")
        client.initialize.assert_called_once_with()
        start, turn = client.request.call_args_list
        self.assertNotIn("isolatedDynamicTools", start.args[1])
        self.assertEqual(start.args[1]["model"], "gpt-6-luna")
        self.assertEqual(turn.args[1]["effort"], "low")
        self.assertIn("private", turn.args[1]["input"][0]["text"])
        self.assertEqual(len(logs.records), 1)
        self.assertEqual(logs.records[0].getMessage(),
            "Menaka tokens stage=reminder model=gpt-6-luna effort=low input=100 cached=60 output=20 reasoning=5")
        client.close.assert_called_once()

    def test_strict_sends_payload_only_to_confirmed_thread(self):
        client = self.client()
        client.request.return_value = dict(isolatedDynamicTools=True, thread=dict(id="new", ephemeral=True))
        reply = voice.isolated_reply("Review", "sensitive payload", "test", Path("/missing-auth"), strict=True)
        self.assertEqual(reply, "SKIP")
        client.initialize.assert_called_once_with(capabilities={"experimentalApi": True})
        start, turn = client.request.call_args_list
        self.assertEqual(start.args[0], "thread/start")
        params = start.args[1]
        self.assertIs(params["isolatedDynamicTools"], True)
        self.assertIs(params["ephemeral"], True)
        self.assertEqual(params["environments"], [])
        self.assertEqual(params["dynamicTools"], [])
        self.assertEqual(params["baseInstructions"], "Review")
        self.assertTrue(params["developerInstructions"])
        self.assertNotIn("sensitive payload", str(params))
        self.assertEqual(turn.args[0], "turn/start")
        self.assertEqual(turn.args[1]["threadId"], "new")
        self.assertEqual(turn.args[1]["input"], [{"type": "text", "text": "sensitive payload"}])
        client.close.assert_called_once()

    def test_strict_rejects_unconfirmed_isolation_before_sending_payload(self):
        thread = {"id": "old", "ephemeral": True}
        for ack in (
            {"thread": thread},
            {"thread": thread, "isolatedDynamicTools": False},
            {"thread": thread, "isolatedDynamicTools": "true"},
            {"thread": thread, "isolatedDynamicTools": 1},
            {"thread": {"id": "old"}, "isolatedDynamicTools": True},
            {"thread": {"id": "old", "ephemeral": False}, "isolatedDynamicTools": True},
            {"thread": {"id": "", "ephemeral": True}, "isolatedDynamicTools": True},
        ):
            with self.subTest(ack=ack):
                client = self.client()
                client.request.return_value = ack
                with self.assertRaisesRegex(RuntimeError, "did not confirm"):
                    voice.isolated_reply("Review", "sensitive payload", "test", Path("/missing-auth"), strict=True)
                client.request.assert_called_once()
                self.assertEqual(client.request.call_args.args[0], "thread/start")
                self.assertNotIn("sensitive payload", str(client.mock_calls))
                client.close.assert_called_once()

    def test_medium_default_and_optional_usage(self):
        for stats, expected in [(None, "input=unknown"), ({"last": {"inputTokens": 50}}, "input=50"),
                                ({"total": {"inputTokens": "private"}}, "input=unknown")]:
            with self.subTest(stats=stats):
                client = self.client(dict(tokenUsage=stats))
                with self.assertLogs(voice.log, "INFO") as logs:
                    reply = voice.isolated_reply("private", "{}", "test", Path("/missing-auth"), stage="inbox")
                self.assertEqual(reply, "SKIP")
                self.assertEqual(client.request.call_args.args[1]["effort"], "medium")
                self.assertIn(expected, logs.output[0])
                self.assertNotIn("private", logs.output[0])


class AudioIsolation(TestCase):
    def test_confirmed_isolated_astra_receives_local_audio_only(self):
        with patch("agent.transports.codex_app_server.CodexAppServerClient") as factory:
            client = factory.return_value
            client.request.return_value = dict(model=voice.ASTRA, isolatedDynamicTools=True,
                                               thread=dict(id="session", ephemeral=True))
            client.take_server_request.return_value = None
            client.take_notification.side_effect = [
                dict(method="item/completed", params=dict(item=dict(type="agentMessage", text="ok"))),
                dict(method="turn/completed", params=dict(turn=dict(status="completed"))),
            ]
            self.assertEqual(voice.isolated_reply("Listen", "Transcribe", voice.ASTRA,
                             Path("/unused"), audio=Path("/note.wav")), "ok")
            start, turn = client.request.call_args_list
            self.assertTrue(start.args[1]["isolatedDynamicTools"])
            self.assertEqual(start.args[1]["dynamicTools"], [])
            self.assertEqual(turn.args[1]["input"][-1], {"type": "localAudio", "path": "/note.wav"})
            client.close.assert_called_once()

    def test_model_mismatch_withholds_audio(self):
        with patch("agent.transports.codex_app_server.CodexAppServerClient") as factory:
            client = factory.return_value
            client.request.return_value = dict(model="unexpected", isolatedDynamicTools=True,
                                               thread=dict(id="session", ephemeral=True))
            with self.assertRaises(RuntimeError):
                voice.isolated_reply("Listen", "Transcribe", voice.ASTRA, Path("/unused"), audio=Path("/note.wav"))
            client.request.assert_called_once()
            client.close.assert_called_once()


class ReviewRoute(TestCase):
    def test_only_default_menaka_reviews_borrow_the_active_login(self):
        from types import SimpleNamespace
        from agent import background_review as review
        from hermes_cli.auth_codex import DEFAULT_CODEX_BASE_URL
        from hermes_constants import get_hermes_home
        parent = SimpleNamespace(platform="dots", api_mode="codex_app_server", provider="custom",
            model="synthetic", _current_main_runtime=lambda: dict(api_mode="codex_app_server",
            api_key="unused", base_url="https://example.invalid"))
        original = review._resolve_review_runtime
        self.addCleanup(setattr, review, "_resolve_review_runtime", original)
        read = self.enterContext(patch("hermes_cli.auth_codex._import_codex_cli_tokens",
                                       return_value={"access_token": "fixture"}))
        self.enterContext(patch("agent.credential_sources.adopt_external_logins_enabled", return_value=True))
        voice.install_review_route(get_hermes_home())
        voice.install_review_route(get_hermes_home())
        for platform in ("dots", "instagram"):
            parent.platform = platform
            route = review._resolve_review_runtime(parent, {"provider":"auto"})
            self.assertEqual((route["provider"], route["api_mode"], route["base_url"], route["api_key"]),
                             ("openai-codex", "codex_responses", DEFAULT_CODEX_BASE_URL, "fixture"))
            self.assertIsNone(route["credential_pool"])
        read.return_value = None
        with self.assertRaises(RuntimeError):
            review._resolve_review_runtime(parent, {})
        parent.platform = "cli"
        self.assertEqual(review._resolve_review_runtime(parent, {})["api_key"], "unused")
        parent.platform = "dots"
        parent.api_mode = "codex_responses"
        self.assertEqual(review._resolve_review_runtime(parent, {})["api_key"], "unused")
        self.assertEqual(read.call_count, 3)

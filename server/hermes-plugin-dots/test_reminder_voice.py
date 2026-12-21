"""Isolated planner accounting with synthetic app-server notifications."""
from pathlib import Path
from unittest import TestCase
from unittest.mock import patch

from . import reminder_voice as voice


class IsolatedTurns(TestCase):
    def client(self, *snapshots):
        client = self.enterContext(patch("agent.transports.codex_app_server.CodexAppServerClient")).return_value
        client.request.return_value = {"thread": {"id": "turn-thread"}}
        client.take_server_request.return_value = None
        client.take_notification.side_effect = [
            *[dict(method="thread/tokenUsage/updated", params=s) for s in snapshots],
            dict(method="item/completed", params=dict(item=dict(type="agentMessage", text="SKIP"))),
            dict(method="turn/completed", params=dict(turn=dict(status="completed"))),
        ]
        return client

    def test_luna_low_and_single_private_usage_record(self):
        totals = dict(inputTokens=100, cachedInputTokens=60, outputTokens=20, reasoningOutputTokens=5)
        client = self.client(dict(tokenUsage=dict(total=dict(inputTokens=12))),
                             dict(tokenUsage=dict(total=totals, last=dict(inputTokens=1)), text="private"),
                             dict(threadId="another", tokenUsage=dict(total=dict(inputTokens=800))))
        with self.assertLogs(voice.log, "INFO") as logs:
            self.assertEqual(voice.compose("private", [], Path("/missing-auth")), "SKIP")
        start, turn = client.request.call_args_list
        self.assertEqual(start.args[1]["model"], "gpt-6-luna")
        self.assertEqual(turn.args[1]["effort"], "low")
        self.assertIn("private", turn.args[1]["input"][0]["text"])
        self.assertEqual(len(logs.records), 1)
        self.assertEqual(logs.records[0].getMessage(),
            "Menaka tokens stage=reminder model=gpt-6-luna effort=low input=100 cached=60 output=20 reasoning=5")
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

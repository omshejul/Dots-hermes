import tempfile
from pathlib import Path
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

from aiohttp.test_utils import TestClient, TestServer

from . import instagram_bridge as bridge
from .conversation_search import search


class InstagramBridge(IsolatedAsyncioTestCase):
    async def test_separate_chats_and_duplicate_shares(self):
        with tempfile.TemporaryDirectory() as folder:
            home = Path(folder)
            token = "t" * 40
            primary = AsyncMock(return_value={"text": "owner answer"})
            async with TestClient(TestServer(bridge.application(home, token, primary))) as client:
                owner = dict(role="owner", id="1", text="private detail")
                friend = dict(role="friend", id="1", text="test question")
                self.assertEqual((await client.post("/event", json=owner)).status, 403)
                headers = {"Authorization": "Bearer " + token}

                async def post(value, path="/event"):
                    result = await client.post(path, headers=headers, json=value)
                    return await result.json()

                with patch.object(bridge, "isolated_reply", return_value='{"text":"friend answer"}') as guest:
                    self.assertEqual((await post(owner))["text"], "owner answer")
                    self.assertEqual((await post(friend))["text"], "friend answer")
                    self.assertEqual(await post(friend), {})
                    await post(dict(friend, message_id="2", text="friend answer"), "/ack")
                    await post(dict(friend, id="3", reply_to="2"))
                    self.assertIn("friend answer", guest.call_args.args[1])
                    self.assertNotIn("private detail", guest.call_args.args[1])
                    self.assertTrue(guest.call_args.kwargs["strict"])
                    self.assertEqual(guest.call_count, 2)
                    primary.assert_awaited_once()
                    self.assertNotIn('"recent"', primary.call_args.args[1])
                    self.assertEqual([m["text"] for m in search(home)["messages"]], ["private detail"])

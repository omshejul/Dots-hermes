import json
import tempfile
from pathlib import Path
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from . import instagram_bridge as bridge
from .conversation_search import search


class InstagramBridge(IsolatedAsyncioTestCase):
    def setUp(self):
        self.home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(bridge, "HOME", self.home))
        db = bridge.open_db(self.home)
        self.addCleanup(db.close)
        self.client = Mock()
        self.client.send_text.return_value = {"message_id": "2"}
        self.owner = AsyncMock(return_value={"text": "owner answer", "reaction": "😂"})
        self.channel = bridge.Channel(self.client, db, self.owner, "11", "22")

    def test_only_verified_private_peers(self):
        def identify(sender, peer, pk, group=False):
            self.client.thread_raw.return_value = dict(
                is_group=group, users=[dict(interop_messaging_user_fbid=peer, pk=pk)])
            return self.channel.identify(sender, "thread")

        self.assertIsNone(identify("33", "33", "44"))
        self.assertIsNone(identify("33", "33", "11", group=True))
        self.assertIsNone(identify("22", "33", "11"))
        self.assertEqual(identify("33", "33", "11"), "owner")
        self.assertEqual(identify("22", "22", "44"), "friend")

    async def test_private_history_and_duplicate_delivery(self):
        msg = dict(role="owner", id="1", kind="text", text="private detail")
        await self.channel.respond("a", msg)
        await self.channel.respond("a", msg)
        self.client.mark_seen.assert_called_once_with("a", "1")
        self.owner.assert_awaited_once()
        self.assertNotIn("recent", json.loads(self.owner.call_args.args[1]))
        self.client.send_text.assert_called_once_with("a", "owner answer", "1")
        self.client.react.assert_called_once_with("a", "1", "😂")

        friend = dict(msg, role="friend", text="test question")
        with patch.object(bridge, "isolated_reply", return_value='{"text":"friend answer"}') as guest:
            await self.channel.respond("b", friend)
            self.client.send_text.assert_called_with("b", "friend answer", "1")
            await self.channel.respond("b", dict(friend, id="3", reply_to="2"))
            self.assertTrue(guest.call_args.kwargs["strict"])
            self.assertIn("friend answer", guest.call_args.args[1])
            self.assertNotIn("private detail", guest.call_args.args[1])
        self.assertNotIn("friend answer", str(search(self.home)["messages"]))

    async def test_reaction_quotes_original_without_reacting_back(self):
        _, thread, payload = bridge.incoming(dict(type="delta", delta_type="Reaction", raw=dict(
            thread_fbid="123", message_id="456", reaction=dict(sender_fbid="33", emoji="👍"))))
        await self.channel.respond(thread, dict(payload, role="owner"))
        self.client.send_text.assert_called_once_with("123", "owner answer", "456")
        self.client.react.assert_not_called()
        self.client.mark_seen.assert_not_called()

    async def test_photo_scoped_to_turn_even_if_receipt_fails(self):
        async def picture(mid, payload):
            path = Path(json.loads(payload)["image_output"])
            path.write_bytes(b"fake image")
            return bridge.response('{"image":"send"}')

        self.owner.side_effect = picture
        self.client.send_photo.return_value = {"message_id": "9"}
        self.client.mark_seen.side_effect = TimeoutError
        await self.channel.respond("a", dict(role="owner", kind="reel", id="4", note_id="5"))
        self.client.mark_seen.assert_called_once_with("a", "5")
        thread, path, target = self.client.send_photo.call_args.args
        self.assertEqual((thread, target), ("a", "4"))
        self.assertFalse(Path(path).exists())
        self.assertEqual(search(self.home)["messages"][0]["text"], "[Photo]")

    async def test_friend_can_only_reply_with_a_current_frame(self):
        def frames(root):
            frame = root / "frame-01.jpg"
            frame.touch()
            return {"images": [frame]}

        with patch.object(bridge.instagram_media, "download", side_effect=lambda root, url: (root / "reel.mp4").touch()), \
                patch.object(bridge.instagram_media, "attachments", side_effect=frames), \
                patch.object(bridge, "isolated_reply", side_effect=['{"image":"/etc/passwd"}', '{"image":"1"}']):
            self.client.send_photo.return_value = {"message_id": "8"}
            msg = dict(role="friend", kind="reel", id="1", url="https://example.invalid")
            await self.channel.respond("b", msg)
            self.client.send_photo.assert_not_called()
            await self.channel.respond("b", dict(msg, id="2"))
            self.client.send_photo.assert_called_once()
            self.assertEqual(Path(self.client.send_photo.call_args.args[1]).name, "frame-01.jpg")

    async def test_owner_tools_target_old_message_once_and_expire(self):
        from .place_bridge import PlaceBridge
        tools = object.__new__(PlaceBridge)
        self.channel.db.execute("INSERT INTO messages(role,id,direction,text,url) VALUES('owner','old','in','reel','https://example.invalid')")
        self.channel.db.execute("INSERT INTO messages(role,id,direction,text,url) VALUES('friend','other','in','private','')")
        token = None
        results = []

        async def turn(mid, payload):
            nonlocal token
            token = json.loads(payload)["owner_turn"]
            for tool, target in (("instagram_reply", "other"), ("instagram_reply", "old"),
                                 ("instagram_react", "old"), ("instagram_get_media", "old")):
                results.append(await tools.call(dict(tool=tool, owner_turn=token, message_id=target,
                                                     text="Cafe", emoji="🔥")))
            return {"text": "duplicate", "reaction": "👍"}

        self.owner.side_effect = turn
        with patch.object(bridge.instagram_media, "download", side_effect=lambda root, url: (root / "reel.mp4").touch()):
            await self.channel.respond("a", dict(role="owner", kind="text", id="now", text="Which cafe?"))
        self.assertEqual([r["status"] for r in results], ["unavailable", "queued", "queued", "ready"])
        self.assertFalse(Path(results[-1]["local_reel"]).exists())
        self.client.send_text.assert_called_once_with("a", "Cafe", "old")
        self.client.react.assert_called_once_with("a", "old", "🔥")
        stale = await tools.call(dict(tool="instagram_reply", owner_turn=token, message_id="old", text="late"))
        self.assertEqual(stale["status"], "stale")

import asyncio
import json
import sys
import tempfile
from pathlib import Path
from unittest import IsolatedAsyncioTestCase
from unittest.mock import ANY, AsyncMock, MagicMock, Mock, patch

from . import instagram_bridge as bridge
from .conversation_search import search


def fake_reel(root, url):
    (root / "reel.mp4").write_bytes(b"fixture")
    return ""


class InstagramBridge(IsolatedAsyncioTestCase):
    def setUp(self):
        self.home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(bridge, "HOME", self.home))
        db = bridge.open_db(self.home)
        self.addCleanup(db.close)
        self.report = self.enterContext(patch.object(bridge, "report"))
        self.client = Mock()
        self.client.send_text.return_value = {"message_id": "2"}
        self.owner = AsyncMock(return_value={"text": "owner answer", "reaction": "😂"})
        self.channel = bridge.Channel(self.client, db, self.owner, "11", "22")

    async def test_recovery_clears_failure_counts_without_replaying_delivery(self):
        with patch.dict(bridge.instagram_failures, clear=True):
            msg = dict(role="owner", kind="text", id="1", text="hello")
            self.owner.side_effect = [{}, bridge.response('{}'), {"text": "Hi"}]
            await self.channel.respond("a", msg)
            self.assertEqual(bridge.instagram_failures, {"instagram_reply": 1})
            await self.channel.respond("a", dict(msg, id="2"))
            self.assertFalse(bridge.instagram_failures)
            self.client.send_text.side_effect = TimeoutError
            with self.assertRaises(TimeoutError):
                await self.channel.respond("a", dict(msg, id="3"))
            await self.channel.respond("a", dict(msg, id="3"))
            self.client.send_text.assert_called_once()
            self.assertEqual(bridge.instagram_failures, {"instagram_delivery": 1})

    def test_profile_uses_local_monday_and_skips_unchanged_uploads(self):
        from PIL import Image
        from threading import Lock
        from zoneinfo import ZoneInfo
        from datetime import datetime, timedelta
        monday = datetime(2026, 12, 28, 6, tzinfo=ZoneInfo("Asia/Kolkata"))
        style, boundary = bridge.portrait_week(monday)
        self.assertEqual(boundary, monday + timedelta(days=7))
        self.assertEqual(bridge.portrait_week(boundary - timedelta(seconds=1))[0], style)
        self.assertNotEqual(bridge.portrait_week(boundary)[0], style)
        self.assertEqual(bridge.portrait_week(monday + timedelta(weeks=12))[0], style)
        folder = self.home / "Work/menaka/app/art/launcher-hair"
        folder.mkdir(parents=True)
        Image.new("RGBA", (336, 336)).save(folder / f"hair_{style}.png")
        rgb = bridge.base64.b64encode(bytes([180, 12, 70]) * 336).decode()
        self.client.lock = Lock()
        self.client.s.get.return_value.text = '"PolarisViewer",[],{"data":{"username":"menaka.agent"}}'
        self.client.op.return_value = {"xig_web_set_profile_picture": {"user": {"id": "1"}}}
        with patch.object(bridge, "LOGIN", self.home), patch.object(Path, "home", return_value=self.home):
            bridge.publish_portrait(self.client, rgb, style)
            bridge.publish_portrait(self.client, rgb, style)
            self.client.op.assert_called_once_with("PolarisUserActionSetProfilePicMutation",
                {"upload_id": self.client.rupload.call_args.args[1]}, write=True)
            self.client.rupload.assert_called_once()
            self.client.s.get.return_value.text = '"PolarisViewer",[],{"data":{"username":"other"}}'
            with self.assertRaises(ValueError):
                bridge.publish_portrait(self.client, bridge.base64.b64encode(bytes(1008)).decode(), style)
            self.client.rupload.assert_called_once()

    def test_unknown_response_is_not_intentional_silence(self):
        with self.assertRaises(ValueError):
            bridge.response('{"error":"could not reply"}')
        self.assertEqual(bridge.response('{}')["text"], "")

    def test_music_label_is_only_for_media(self):
        for kind in ("image", "video", "reel", "post", "story"):
            evidence = bridge.incoming_evidence(self.channel.db, dict(id="1", kind=kind))
            self.assertEqual(evidence["music"], "copyright free")
        for kind in ("text", "reaction", "profile", "link", "share", "other"):
            self.assertNotIn("music", bridge.incoming_evidence(self.channel.db, dict(id="1", kind=kind)))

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
        self.assertNotIn("recent", json.loads(self.owner.call_args.args[2]))
        self.client.send_text.assert_called_once_with("a", "owner answer", "1")
        self.client.react.assert_called_once_with("a", "1", "😂")

        friend = dict(msg, role="friend", text="test question")
        self.owner.return_value = {"text": "friend answer"}
        await self.channel.respond("b", friend)
        self.client.send_text.assert_called_with("b", "friend answer", "1")
        await self.channel.respond("b", dict(friend, id="3", reply_to="2"))
        role, mid, payload = self.owner.call_args.args
        self.assertEqual((role, mid), ("friend", "3"))
        self.assertIn("friend answer", json.loads(payload)["quoted"])
        self.assertNotIn("private detail", payload)
        self.assertNotIn("friend answer", str(search(self.home)["messages"]))

    async def test_reaction_quotes_original_without_reacting_back(self):
        _, thread, payload = bridge.incoming(dict(type="delta", delta_type="Reaction", raw=dict(
            thread_fbid="123", message_id="456", reaction=dict(sender_fbid="33", emoji="👍"))))
        await self.channel.respond(thread, dict(payload, role="owner"))
        self.client.send_text.assert_called_once_with("123", "owner answer", "456")
        self.client.react.assert_not_called()
        self.client.mark_seen.assert_not_called()

    async def test_photo_scoped_to_turn_even_if_receipt_fails(self):
        from PIL import Image

        async def picture(role, mid, payload):
            path = Path(json.loads(payload)["image_output"])
            Image.new("RGB", (48, 48)).save(path)
            return bridge.response('{"image":"send"}')

        self.owner.side_effect = picture
        self.client.send_photo.return_value = {"message_id": "9"}
        self.client.mark_seen.side_effect = TimeoutError
        await self.channel.respond("a", dict(role="owner", kind="reel", id="4"))
        self.client.mark_seen.assert_called_once_with("a", "4")
        thread, path, target = self.client.send_photo.call_args.args
        self.assertEqual((thread, target), ("a", "4"))
        self.assertFalse(Path(path).exists())
        self.assertEqual(search(self.home)["messages"][0]["text"], "[Photo]")

    async def test_video_reply_uploads_then_sends_to_the_same_dm(self):
        async def film(role, mid, payload):
            Path(json.loads(payload)["video_output"]).write_bytes(b"fake video")
            return bridge.response('{"video":"send"}')

        self.owner.side_effect = film
        self.client.tokens = dict.fromkeys(("fb_dtsg", "hs", "rev", "hsi", "lsd", "spin_b", "spin_t"), "t")
        self.client.lock = MagicMock()
        self.client.s.post.return_value.json.return_value = {"media_id": 77}
        self.client.gql.return_value = {"xig_direct_media_send_with_slide_messaging_response": {"message_id": "9"}}
        module = MagicMock(IGError=RuntimeError)
        with patch.dict(sys.modules, {"igdm": MagicMock(), "igdm.client": module}), \
                patch.object(bridge.instagram_media, "_stream_info", return_value=("mp4", "absent")):
            await self.channel.respond("a", dict(role="owner", kind="text", id="4", text="make it"))
        self.assertEqual(self.client.s.post.call_args.kwargs["data"], b"fake video")
        sent = self.client.gql.call_args.args[1]
        self.assertEqual((sent["thread_id"], sent["attachment_fbid"], sent["reply_to_message_id"]), ("a", "77", "4"))
        self.assertEqual(search(self.home)["messages"][0]["text"], "[Video]")

    async def test_multi_file_delivery_and_generated_followup_stay_in_verified_dm(self):
        from PIL import Image

        async def pictures(role, mid, payload):
            root = Path(json.loads(payload)["image_output"]).parent
            (root / "art").mkdir()
            Image.new("RGB", (20, 20), "green").save(root / "art/card.png")
            Image.new("RGB", (20, 20), "blue").save(root / "b.jpg")
            (root / "clip.mp4").write_bytes(b"clip")
            (root / "notes.md").write_text("Done")
            return bridge.response(json.dumps(dict(text="💓" * 1200, files=["art/card.png", "clip.mp4", "b.jpg", "notes.md"])))

        self.owner.side_effect = pictures
        self.client.send_text.side_effect = [dict(message_id=str(i)) for i in range(100, 104)]
        self.client.send_photo.side_effect = [dict(message_id="a"), dict(message_id="b")]
        with patch.object(bridge.instagram_media, "send_video", return_value=dict(message_id="v")) as send_video, \
                patch.object(bridge.instagram_media, "_stream_info", return_value=("mp4", "absent")):
            await self.channel.respond("dm", dict(role="friend", kind="text", id="1", text="make it"))
        self.assertEqual(send_video.call_args.args, (self.client, "dm", ANY, "1"))
        self.assertEqual([call.args[1] for call in self.client.send_text.call_args_list],
                         ["💓" * 500, "💓" * 500, "💓" * 200, "Done"])
        self.assertEqual([call.args[0::2] for call in self.client.send_photo.call_args_list], [("dm", "1")] * 2)
        evidence = bridge.incoming_evidence(self.channel.db, dict(role="friend", id="2", reply_to="a", kind="text"))
        self.assertEqual(evidence["media_message_id"], "a")
        bridge.save_incoming(self.channel.db, "friend", evidence)

        async def get(role, mid):
            return await bridge.dm_action(self.channel, role, self.home, {},
                                          dict(tool="instagram_get_media", message_id=mid), {})

        self.assertEqual((await get("owner", "a"))["status"], "unavailable")
        with Image.open((await get("friend", "2"))["local_images"][0]) as image:
            self.assertEqual(image.getpixel((0, 0)), (0, 128, 0))
        self.assertEqual(Path((await get("friend", "v"))["local_videos"][0]).read_bytes(), b"clip")
        self.client.thread.assert_not_called()

    async def test_older_outgoing_template_requires_exact_own_message_and_permanent_media(self):
        self.channel.save_reply("friend", "p", "[Photo]", "old")
        self.client.thread.return_value = dict(thread_fbid="t", is_group=False, messages=[],
                                               page_info=dict(has_next_page=True, end_cursor="next"))
        msg = dict(id="p", type="MEDIA", is_from_me=True,
                   attachments=[dict(type="IMAGE", url="https://media.fbcdn.net/photo.jpg")])

        async def read(**change):
            self.client.older_messages.return_value = dict(messages=[dict(msg, **change)])
            return await bridge.dm_action(self.channel, "friend", self.home, {},
                dict(tool="instagram_get_media", message_id="p"), {("thread", "friend"): "t"})

        with patch.object(bridge.instagram_media, "download",
                          side_effect=lambda root, *_: (root / "photo-00.jpg").write_bytes(b"saved")) as fetch:
            for change in (dict(is_from_me=False), dict(id="other"), dict(view_mode="once")):
                self.assertEqual((await read(**change))["status"], "unavailable")
            fetched = await read()
            self.assertEqual(Path(fetched["local_images"][0]).read_bytes(), b"saved")
            fetch.assert_called_once()
            # A stored outgoing photo uses a different type from a realtime attachment.
            fetch.reset_mock()
            photo = dict(type="IMAGES", kind="image", attachments=[dict(type=2, url="https://media.fbcdn.net/card")])
            for change in (dict(type="MEDIA"), dict(kind="other"), dict(view_mode="once"), dict(is_from_me=False)):
                self.assertEqual((await read(**{**photo, **change}))["status"], "unavailable")
            fetch.assert_not_called()
            self.assertEqual((await read(**photo))["status"], "ready")
            fetch.assert_called_once()
            self.assertEqual(fetch.call_args.args[2][0]["kind"], "image")

    async def test_unsupported_later_attachment_prevents_false_caption_and_replay(self):
        from PIL import Image

        async def failed(role, mid, payload):
            root = Path(json.loads(payload)["image_output"]).parent
            Image.new("RGB", (20, 20)).save(root / "ok.png")
            (root / "bad.xyz").write_bytes(b"bad")
            return dict(text="Sent both!", files=["ok.png", "bad.xyz"])

        self.owner.side_effect = failed
        msg = dict(role="friend", kind="text", id="failure")
        with patch.dict(bridge.instagram_failures, clear=True):
            with self.assertRaises(ValueError):
                await self.channel.respond("dm", msg)
            await self.channel.respond("dm", msg)
        self.client.send_photo.assert_not_called()
        self.client.send_text.assert_called_once()
        self.assertIn("No attachments", self.client.send_text.call_args.args[1])

    async def test_only_live_words_can_authorize_a_handoff_and_private_work_stays_in_app(self):
        from . import adapter
        live = Mock(continue_from_instagram=AsyncMock(return_value={"status": "continued"}))
        self.channel.db.execute("INSERT INTO messages(role,id,direction,text,url) VALUES('owner','m','in','text\nmake it','')")
        self.channel.db.execute("INSERT INTO messages(role,id,direction,text,url) VALUES('friend','f','in','text\nmake it','')")
        call = dict(tool="instagram_continue_in_app", brief=" 2026 recap ")
        cache = {}
        with patch.object(adapter, "_live_adapter", live):
            async def act(role, mid, **extra):
                return (await bridge.dm_action(self.channel, role, self.home, {}, dict(call, message_id=mid, **extra), cache))["status"]
            self.assertEqual(await act("friend", "f"), "invalid")
            self.assertEqual(await act("friend", "f", t3_kind="review"), "invalid")
            self.assertEqual(await act("owner", "m", t3_kind="review"), "invalid")  # older DM
            cache.update({("sender","m"): "make it", ("sender","f"): "make it", ("thread","friend"): "dm"})
            for kind in ("inbox", "work_browser"):
                self.assertEqual(await act("friend", "f", t3_kind=kind), "invalid")
                self.assertEqual(await act("owner", "m", t3_kind=kind, return_to="instagram"), "invalid")
            self.assertEqual(await act("friend", "f", media_ids=["m"]), "media_unavailable")
            self.assertEqual(await act("friend", "f", files=["../secret"]), "invalid_files")
            self.assertEqual(await act("owner", "m", t3_kind="browser", browser_action=True), "invalid")
            self.assertEqual(await act("owner", "f"), "unavailable")
            self.assertEqual(await act("owner", "m", brief=" "), "invalid")
            live.continue_from_instagram.assert_not_called()
            self.assertEqual(await act("owner", "m"), "continued")
        live.continue_from_instagram.assert_awaited_once_with("m", "make it", "2026 recap",
                                                             sender="owner", t3_kind="", files=())

    async def test_busy_app_handoff_preserves_om_template_and_survives_reconnect_once(self):
        from PIL import Image
        from . import adapter
        from .place_bridge import PlaceBridge
        live = Mock(continue_from_instagram=AsyncMock(side_effect=[{"status":"busy"}, {"status":"continued"}]))
        calls, places = [], PlaceBridge(live)
        self.client.send_photo.return_value = dict(message_id="template")

        async def handle(role, mid, raw):
            event = json.loads(raw)
            if mid == "make":
                Image.new("RGB", (40, 40), "orange").save(event["image_output"])
                return {"files": ["reply.png"]}
            self.assertEqual(event["recent_outputs"], [dict(message_id="template", type="[Photo]")])
            args = dict(tool="instagram_continue_in_app", owner_turn=event["owner_turn"], message_id=mid,
                        brief="Make a new card", media_ids=["template"])
            for _ in range(2):
                calls.append(await places.call(args))
            return {}

        self.owner.side_effect = handle
        with patch.object(adapter, "_live_adapter", live):
            await self.channel.respond("dm", dict(role="friend", id="make", kind="text", text="A card"))
            msg = dict(role="friend", id="ask", kind="text", text="Send to the main app agent")
            await self.channel.respond("dm", msg)
            self.assertEqual(calls, [{"status":"queued"}]*2)
            db = bridge.open_db(self.home)
            self.addCleanup(db.close)
            ch = bridge.Channel(self.client, db, self.owner, "11", "22")
            with db:
                db.execute("UPDATE dm_jobs SET due=0")
            await ch.followup_once()
            await ch.followup_once()
            await ch.respond("dm", msg)
        self.assertEqual(live.continue_from_instagram.await_count, 2)
        args, kwargs = live.continue_from_instagram.await_args
        self.assertEqual(args, ("ask", msg["text"], "Make a new card"))
        self.assertEqual(kwargs["sender"], "friend")
        with Image.open(kwargs["files"][0]) as image:
            self.assertEqual(image.size, (40, 40))
        self.assertEqual(db.execute("SELECT state,words,brief FROM dm_jobs").fetchall(), [("continued", None, None)])
        self.client.send_text.assert_not_called()

    async def test_worker_result_rechecks_dm_identity_and_never_replays_uncertain_upload(self):
        from . import delegation
        from PIL import Image
        self.client.thread_raw.return_value = dict(is_group=False, users=[dict(interop_messaging_user_fbid="22")])
        db, role, ch = self.channel.db, "friend", self.channel
        with patch.object(delegation, "start_dm", return_value=("worker","run")) as start, \
                patch.object(delegation, "inspect", return_value=("ready","Done")), \
                patch.object(delegation, "_settle") as settle:
            for mid in ("ok", "group", "timeout", "uncertain-start"):
                with self.subTest(mid=mid):
                    bridge.save_incoming(db, role, dict(message_id=mid, kind="text", sender_text="T3 please",
                                                        reaction="", caption="", url=""))
                    args = dict(message_id=mid, tool="instagram_continue_in_app", t3_kind="creative", brief="A grid",
                                files=["input.png"])
                    Image.new("RGB", (32,32)).save(self.home / "input.png")
                    cache = {("sender",mid): "T3 please", ("thread",role): "dm"}
                    if mid == "uncertain-start":
                        start.side_effect = TimeoutError
                    results = [await bridge.dm_action(ch, role, self.home, {}, args, cache) for _ in range(2)]
                    if mid == "uncertain-start":
                        self.assertEqual(results, [{"status":"unconfirmed"}]*2)
                        continue
                    self.assertEqual(results, [{"status":"continued"}, {"status":"already_continued"}])
                    folder = start.call_args.args[-1]
                    self.assertEqual((folder / "input/0.png").read_bytes(), (self.home / "input.png").read_bytes())
                    Image.new("RGB", (40,40)).save(folder / "output/card.png")
                    self.client.thread_raw.return_value["is_group"] = mid == "group"
                    self.client.send_photo.return_value = {"message_id":"result"}
                    with db:
                        db.execute("UPDATE dm_jobs SET due=0")
                    if mid == "timeout":
                        self.client.send_photo.side_effect = TimeoutError
                        with self.assertRaises(TimeoutError):
                            await ch.followup_once()
                    else:
                        await ch.followup_once()
                    await ch.followup_once()
            self.assertEqual(start.call_count, 4)
            self.assertEqual([c.args[0::2] for c in self.client.send_photo.call_args_list], [("dm","ok"), ("dm","timeout")])
            settle.assert_called_once()
            self.assertEqual(dict(db.execute("SELECT mid,state FROM dm_jobs")),
                             {"ok":"ready", "group":"wrong_peer", "timeout":"unconfirmed", "uncertain-start":"unconfirmed"})

    async def test_friend_gets_full_mp4(self):
        async def inspect(role, mid, payload):
            self.assertEqual(role, "friend")
            return {"text": Path(json.loads(payload)["local_reel"]).name}

        self.owner.side_effect = inspect
        with patch.object(bridge.instagram_media, "download", side_effect=fake_reel):
            await self.channel.respond("b", dict(role="friend", kind="reel", id="1", url="https://www.instagram.com/reel/ABC123/"))
        self.client.send_text.assert_called_once_with("b", "reel.mp4", "1")

    async def test_public_video_without_a_track_recovers_same_reel_and_transcribes(self):
        cdn = "https://media.fbcdn.net/video?signature=private"
        item = dict(code="ABC123", product_type="clips", user=dict(is_private=False), has_audio=True,
                    clips_metadata=dict(audio_type="original_sounds", original_sound_info=dict(should_mute_audio=False)),
                    video_versions=[dict(url=cdn)])
        self.client.op.return_value = {"xdt_api__v1__media__shortcode__web_info": {"items": [item]}}

        def read(folder, *cmd, stdin, timeout):
            self.assertEqual(stdin, cdn)
            self.assertEqual(cmd[-1], "--cdn")
            self.assertNotIn(cdn, str(cmd))
            (folder / "reel.mp4").write_bytes(b"audible")

        def probe(path):
            return "present" if path.read_bytes() == b"audible" else "absent"

        with patch.object(bridge.instagram_media, "download", side_effect=fake_reel), patch.object(
                bridge.instagram_media, "_reel_audio", side_effect=probe), patch.object(
                bridge.instagram_media, "_run", side_effect=read) as download, patch.object(
                bridge, "transcribe", return_value="a joke"):
            await self.channel.respond("b", dict(role="friend", kind="reel", id="1",
                                       url="https://www.instagram.com/reel/ABC123/"))
        self.client.op.assert_called_once_with("PolarisPostRootQuery", {"shortcode": "ABC123"})
        download.assert_called_once()
        data = json.loads(self.owner.call_args.args[2])
        self.assertEqual((data["media_status"], data["reel_transcript"]), ("ready", "a joke"))
        self.assertNotIn("signature", str(data))
        self.assertFalse(Path(data["local_reel"]).exists())
        self.report.assert_not_called()

    async def test_signed_retry_rejects_unrelated_private_or_muted_versions(self):
        clips = dict(audio_type="original_sounds", original_sound_info=dict(should_mute_audio=False))
        item = dict(code="ABC123", product_type="clips", user=dict(is_private=False), has_audio=True,
                    clips_metadata=clips, video_versions=[dict(url="https://media.fbcdn.net/video")])
        with patch.object(bridge.instagram_media, "_run") as download:
            for changes in (dict(code="OTHER"), dict(user=dict(is_private=True)), dict(has_audio=False),
                            dict(clips_metadata=dict(clips, music_info={"licensed": True})),
                            dict(clips_metadata=dict(clips, original_sound_info=dict(should_mute_audio=True))),
                            dict(video_versions=[dict(url="https://example.org/video")])):
                self.client.op.return_value = {"xdt_api__v1__media__shortcode__web_info": {"items": [dict(item, **changes)]}}
                self.assertFalse(await bridge.recover_reel(self.client, "ABC123", self.home))
            download.assert_not_called()

    async def test_reel_speech_survives_a_worse_refresh_only_within_this_turn(self):
        from .place_bridge import PlaceBridge
        tools = object.__new__(PlaceBridge)
        reads = []
        async def answer(role, mid, payload):
            data = json.loads(payload)
            reads.append(data)
            args = dict(tool="instagram_get_media", owner_turn=data["owner_turn"], message_id=mid)
            for refresh in (False, True, False):
                reads.append(await tools.call(dict(args, refresh=refresh)))
            return {"text": "OK"}

        self.channel.hermes_reply = answer
        self.client.op.side_effect = TimeoutError
        with patch.object(bridge.instagram_media, "download", side_effect=fake_reel), patch.object(
                bridge.instagram_media, "_reel_audio", side_effect=["present", "absent"]), patch.object(
                bridge, "transcribe", return_value="नीली पतंग") as speech:
            await self.channel.respond("b", dict(role="friend", kind="reel", id="1",
                                       url="https://www.instagram.com/reel/ABC123/"))
        path = Path(reads[0]["local_reel"])
        speech.assert_called_once_with(path, reel_deadline=ANY)
        self.assertFalse(path.exists())
        self.client.op.assert_called_once()
        self.assertTrue(reads[2]["kept_previous"])
        self.assertEqual([r["reel_transcript"] for r in reads], ["नीली पतंग"] * 4)
        self.assertEqual({r["local_reel"] for r in reads}, {str(path)})
        self.assertNotIn("पतंग", str(search(self.home)))
        self.report.assert_called_once_with("instagram_audio")

    async def test_failed_speech_keeps_video_and_reports_while_silence_stays_local(self):
        with patch.object(bridge.instagram_media, "download", side_effect=fake_reel), patch.object(
                bridge.instagram_media, "_reel_audio", side_effect=["present", "silent", "present"]), patch.object(
                bridge, "transcribe", side_effect=[TimeoutError, bridge.NoSpeech]) as speech:
            for mid in ("one", "two", "three"):
                await self.channel.respond("b", dict(role="friend", kind="reel", id=mid,
                                           url="https://www.instagram.com/reel/ABC123/"))
        failed, silent, unclear = [json.loads(call.args[2]) for call in self.owner.await_args_list]
        self.assertEqual(failed["media_status"], "partial")
        self.assertEqual(failed["reel_audio"], "present")
        self.assertNotIn("reel_transcript", failed)
        self.assertEqual(failed["automatic_repair"], "instagram_audio")
        self.assertNotIn("automatic_repair", silent)
        self.client.op.assert_not_called()
        self.assertTrue(unclear["speech_unclear"])
        self.assertNotIn("automatic_repair", unclear)
        self.assertEqual(speech.call_count, 2)
        self.report.assert_called_once_with("instagram_audio")

    async def test_shared_carousel_speech_is_scoped_to_its_slide_and_deadline(self):
        tracks = {"video-00.mp4": "present", "video-02.mp4": "absent", "video-03.mp4": "present"}
        with patch.object(bridge.instagram_media, "download", return_value=""), patch.object(
                bridge.instagram_media, "files", return_value=dict(video_audio=tracks, local_videos=list(tracks))), patch.object(
                bridge, "transcribe", side_effect=["first", "last"]) as speech:
            _, data = await bridge.fetch_media(self.home, "https://www.instagram.com/p/ABC123/", "")
        self.assertEqual(data["video_transcripts"], {"video-00.mp4": "first", "video-03.mp4": "last"})
        self.assertEqual(len({call.kwargs["reel_deadline"] for call in speech.call_args_list}), 1)
        self.report.assert_called_once_with("instagram_audio")

    async def test_reel_starts_immediately_and_followups_steer_until_turn_closes(self):
        adapter = object.__new__(bridge.InstagramAdapter)
        adapter.pending = {}
        adapter.build_source = lambda **kw: Mock(**kw)
        adapter.handle_message = AsyncMock()
        runner = adapter.gateway_runner = Mock(_startup_restore_in_progress=False)
        runner._steer_text_with_origin.side_effect = lambda text, event: text
        session = runner._peek_session_state.return_value.turn.agent._codex_session
        session.request_steer.side_effect = [True, True, False]
        self.channel.hermes_reply = adapter.hermes_reply
        queue = self.channel.queues["owner"]
        self.enterContext(patch.object(bridge, "MessageEvent", side_effect=lambda **kw: Mock(**kw)))
        self.enterContext(patch.object(bridge.instagram_media, "download", return_value=""))
        async def until(check):
            async with asyncio.timeout(2):
                while not check():
                    await asyncio.sleep(.01)
        worker = asyncio.create_task(self.channel.worker(queue, RuntimeError, adapter.steer))
        try:
            queue.put_nowait(("a", dict(role="owner", id="1", kind="reel", url="https://www.instagram.com/reel/ABC123/")))
            await until(lambda: ("owner", "1") in adapter.pending)
            for mid in ("2", "3", "4"):
                queue.put_nowait(("a", dict(role="owner", id=mid, kind="text", text=mid)))
            await until(lambda: session.request_steer.call_count == 3)
            self.assertEqual([json.loads(c.args[0])["sender_text"] for c in session.request_steer.call_args_list],
                             ["2", "3", "4"])
            await adapter.send("owner", '{"text":"combined"}', "1")
            await until(lambda: ("owner", "4") in adapter.pending)
            await adapter.send("owner", '{}', "4")
            await until(lambda: self.client.mark_seen.call_count == 4)
            self.assertEqual(adapter.handle_message.await_count, 2)
            self.client.send_text.assert_called_once_with("a", "combined", "1")
            self.assertEqual(self.channel.db.execute("SELECT count(*) FROM messages WHERE direction='in'").fetchone()[0], 4)
        finally:
            worker.cancel()
            await asyncio.gather(worker, return_exceptions=True)

    async def test_same_message_id_concurrent_chats(self):
        a = object.__new__(bridge.InstagramAdapter)
        a.pending = {}
        a.build_source = lambda **kw: Mock(**kw)
        a.handle_message = AsyncMock()
        with patch.object(bridge, "MessageEvent", side_effect=lambda **kw: Mock(**kw)):
            tasks = [asyncio.create_task(a.hermes_reply(role, "1", "{}")) for role in ("owner", "friend")]
            await asyncio.sleep(0)
            await a.send("friend", '{"text":"Om"}', "1")
            await a.send("owner", '{"text":"Shruti"}', "1")
            self.assertEqual([r["text"] for r in await asyncio.gather(*tasks)], ["Shruti", "Om"])
            self.assertFalse(a.pending)

    async def test_owner_tools_target_old_message_once_and_expire(self):
        from .place_bridge import PlaceBridge
        tools = object.__new__(PlaceBridge)
        self.channel.db.execute("INSERT INTO messages(role,id,direction,text,url) VALUES('owner','old','in','reel','https://example.invalid')")
        self.channel.db.execute("INSERT INTO messages(role,id,direction,text,url) VALUES('friend','other','in','private','')")
        token = None
        results = []

        async def turn(role, mid, payload):
            nonlocal token
            token = json.loads(payload)["owner_turn"]
            for tool, target in (("instagram_reply", "other"), ("instagram_reply", "old"),
                                 ("instagram_react", "old"), ("instagram_get_media", "old")):
                results.append(await tools.call(dict(tool=tool, owner_turn=token, message_id=target,
                                                     text="Cafe", emoji="✨")))
            return {"text": "duplicate", "reaction": "👍"}

        self.owner.side_effect = turn
        with patch.object(bridge.instagram_media, "download", side_effect=fake_reel):
            await self.channel.respond("a", dict(role="owner", kind="text", id="now", text="Which cafe?"))
        self.assertEqual([r["status"] for r in results], ["unavailable", "queued", "queued", "ready"])
        self.assertFalse(Path(results[-1]["local_reel"]).exists())
        self.client.send_text.assert_called_once_with("a", "Cafe", "old")
        self.client.react.assert_called_once_with("a", "old", "✨")
        stale = await tools.call(dict(tool="instagram_reply", owner_turn=token, message_id="old", text="late"))
        self.assertEqual(stale["status"], "stale")

    async def test_failed_download_can_retry_and_refresh_in_same_turn(self):
        from .place_bridge import PlaceBridge
        tools = object.__new__(PlaceBridge)
        seen = []
        def download(root, url):
            seen.append(root)
            if len(seen) < 3:
                raise TimeoutError
            (root / "photo-00.jpg").write_bytes(b"fixture")
            return ""
        async def answer(role, mid, payload):
            data = json.loads(payload)
            self.assertEqual(data["media_status"], "unavailable")
            args = dict(tool="instagram_get_media", owner_turn=data["owner_turn"], message_id=mid)
            self.assertEqual(await tools.call(args), {"status": "unavailable", "media_status": "unavailable",
                                                      "automatic_repair": "instagram_download"})
            first = await tools.call(args)
            self.assertEqual(first["status"], "ready")
            self.assertEqual(first, await tools.call(args))
            second = await tools.call(dict(args, refresh=True))
            self.assertNotEqual(first["local_images"], second["local_images"])
            self.assertTrue(Path(first["local_images"][0]).exists())
            return {}
        self.channel.hermes_reply = answer
        with patch.object(bridge.instagram_media, "download", side_effect=download):
            await self.channel.respond("a", dict(role="owner", kind="post", id="share",
                                       url="https://www.instagram.com/p/ABC123/"))
        self.assertEqual(len(seen), 4)
        self.assertFalse(any(path.exists() for path in seen))

    async def test_stalled_turn_releases_files_at_deadline(self):
        files = []
        async def hold(role, mid, payload):
            files.append(Path(json.loads(payload)["local_images"][0]))
            await asyncio.Event().wait()
        self.channel.hermes_reply = hold
        def download(root, url):
            (root / "photo-00.jpg").touch()
        with patch.object(bridge.instagram_media, "download", side_effect=download), patch.object(bridge, "MEDIA_TTL", .2):
            with self.assertRaises(TimeoutError):
                await self.channel.respond("a", dict(role="owner", kind="post", id="share",
                                           url="https://www.instagram.com/p/ABC123/"))
        self.assertFalse(files[0].exists())

    async def test_native_post_then_question_can_inspect_the_shared_preview(self):
        from .place_bridge import PlaceBridge
        tools = object.__new__(PlaceBridge)
        preview = "https://scontent.cdninstagram.com/example.jpg?signature=temporary"
        share = dict(url="https://www.instagram.com/p/ABC123/", preview_url=preview, caption="Clay studio")
        _, thread, post = bridge.incoming(dict(type="message", message=dict(
            id="post1", kind="post", share=share, sender_fbid="22", thread_fbid="b")))
        seen, denied = [], []

        def download(root, *args, **kwargs):
            if args[-1] != "--photos":
                raise TimeoutError
            self.assertIn(preview, kwargs["stdin"])
            (root / "preview.jpg").write_bytes(b"fixture")
            return ""

        async def answer(role, mid, payload):
            data = json.loads(payload)
            self.assertNotIn(preview, payload)
            if mid != "post1":
                data = await tools.call(dict(tool="instagram_get_media", owner_turn=data["owner_turn"],
                                             message_id="post1"))
            if role == "owner":
                denied.append(data)
            else:
                self.assertTrue(data["preview_only"])
                image, = data["local_images"]
                self.assertEqual(Path(image).read_bytes(), b"fixture")
                seen.append(Path(image))
            return {}

        self.channel.hermes_reply = answer
        with patch.object(bridge.instagram_media, "_run", side_effect=download):
            await self.channel.respond(thread, dict(post, role="friend"))
            await self.channel.respond(thread, dict(id="next", role="friend", kind="text", text="What color?"))
            await self.channel.respond("a", dict(id="next", role="owner", kind="text", text="What color?"))
        self.assertEqual(len(seen), 2)
        self.assertEqual(denied, [{"status": "unavailable"}])
        self.assertFalse(any(path.exists() for path in seen))
        self.assertNotIn(preview, str(self.channel.db.execute("SELECT * FROM messages").fetchall()))
        self.client.send_text.assert_not_called()

    async def test_native_carousel_attaches_images_to_hermes_for_one_turn(self):
        adapter = object.__new__(bridge.InstagramAdapter)
        adapter.pending = {}
        adapter.build_source = lambda **kw: Mock(**kw)
        adapter.gateway_runner = Mock(_startup_restore_in_progress=False)
        self.channel.hermes_reply = adapter.hermes_reply
        events = []

        async def receive(event):
            events.append((event, [Path(p).read_bytes() for p in event.media_urls]))
            await adapter.send("owner", '{}', event.message_id)

        adapter.handle_message = receive
        def download(root, url):
            (root / "photo-01.jpg").write_bytes(b"second")
            (root / "photo-00.jpg").write_bytes(b"first")
            return "Studio tour"

        with patch.object(bridge.instagram_media, "download", side_effect=download):
            await self.channel.respond("a", dict(role="owner", kind="post", id="share",
                                       url="https://www.instagram.com/p/ABC123/"))
        (event, images), = events
        self.assertEqual(images, [b"first", b"second"])
        self.assertEqual(event.media_types, ["image/jpeg", "image/jpeg"])
        self.assertEqual(json.loads(event.text)["local_images"], event.media_urls)
        self.assertFalse(any(Path(p).exists() for p in event.media_urls))
        self.client.send_text.assert_not_called()

    def test_alternate_xma_preview_must_match_the_shared_post(self):
        post = "https://www.instagram.com/p/ABC123/"
        preview = "https://scontent.cdninstagram.com/preview.jpg"
        xma = dict(target_url=post, xmaPreviewImage=dict(url=preview))
        raw = dict(slide_message=dict(content=dict(xmas=[xma])))
        event = dict(type="message", raw=raw, message=dict(id="post", kind="post",
                     sender_fbid="22", thread_fbid="b", share=dict(url=post)))
        self.assertEqual(bridge.incoming(event)[2]["preview"], preview)
        xma["target_url"] = "https://www.instagram.com/p/OTHER/"
        self.assertNotIn("preview", bridge.incoming(event)[2])

    async def test_post_steered_into_an_active_turn_is_available_by_incoming_id(self):
        from .place_bridge import PlaceBridge
        tools = object.__new__(PlaceBridge)
        queue = self.channel.queues["owner"]
        active = asyncio.Future()
        steered = AsyncMock(return_value=True)
        finished = asyncio.Event()
        async def hold(role, mid, payload):
            active.set_result(json.loads(payload)["owner_turn"])
            await finished.wait()
            return {}

        self.channel.hermes_reply = hold
        worker = asyncio.create_task(self.channel.worker(queue, RuntimeError, steered))
        try:
            async with asyncio.timeout(2):
                queue.put_nowait(("a", dict(id="first", role="owner", kind="text", text="Look at this")))
                token = await active
                preview = "https://scontent.cdninstagram.com/slide.jpg"
                post = dict(id="second", role="owner", kind="post", preview=preview,
                            url="https://www.instagram.com/p/ABC123/")
                def download(root, url, **kwargs):
                    self.assertEqual(kwargs["preview"], preview)
                    (root / "preview.jpg").write_bytes(b"fixture")
                    return ""
                with patch.object(bridge.instagram_media, "download", side_effect=download) as fetch:
                    queue.put_nowait(("a", post))
                    while not self.channel.received(post):
                        await asyncio.sleep(.01)
                    self.assertNotIn(preview, str(steered.call_args))
                    evidence = steered.call_args.args[2]
                    self.assertEqual(evidence["media_status"], "preview")
                    image = Path(evidence["local_images"][0])
                    self.assertEqual(image.read_bytes(), b"fixture")
                    args = dict(tool="instagram_get_media", owner_turn=token, message_id="second")
                    result = await tools.call(args)
                    self.assertEqual(result["status"], "ready")
                    self.assertTrue(result["preview_only"])
                    self.assertEqual(result["local_images"], evidence["local_images"])
                    self.assertEqual(result, await tools.call(args))
                    fetch.assert_called_once()
                finished.set()
                while image.exists() or Path(result["local_images"][0]).exists():
                    await asyncio.sleep(.01)
                self.assertEqual((await tools.call(args))["status"], "stale")
        finally:
            worker.cancel()
            await asyncio.gather(worker, return_exceptions=True)

    async def test_native_attachments_are_scoped_to_the_incoming_peer(self):
        cdn = "https://scontent.cdninstagram.com/example?signature=temporary"
        for kind, content, attachment, expected in (
                ("image", "IMAGES", "IMAGE", "image"), ("video", "VIDEO", "VIDEO", "video"),
                ("other", "VOICE_MESSAGE", "AUDIO", "audio"), ("other", "AUDIO", "AUDIO", "audio")):
            with self.subTest(content=content):
                msg = dict(id=content, sender_fbid="22", thread_fbid="b", kind=kind, type=content,
                           attachments=[dict(type=attachment, url=cdn)])
                if content == "AUDIO":
                    msg["text"] = "Listen " + cdn
                item = bridge.incoming(dict(type="message", message=msg))
                self.assertIsNotNone(item)
                payload = dict(item[2], role="friend")
                self.assertEqual(payload["kind"], expected)
                self.assertEqual(payload["url"], "")
                self.channel.remember_preview(payload)
                descriptor = self.channel.preview_for("friend", content)
                self.assertIn(cdn, str(descriptor))
                self.assertFalse(self.channel.preview_for("owner", content))
                evidence = bridge.incoming_evidence(self.channel.db, payload)
                self.assertNotIn(cdn, str(evidence))
                bridge.save_incoming(self.channel.db, "friend", evidence)
        self.assertNotIn(cdn, str(self.channel.db.execute("SELECT * FROM messages").fetchall()))

    def test_story_uses_the_supplied_preview_only(self):
        url = "https://www.instagram.com/stories/studio/123/"
        preview = "https://scontent.cdninstagram.com/preview.jpg?signature=temporary"
        share = dict(url=url + "?igsh=temporary", preview_url=preview, caption="Studio " + preview)
        msg = dict(id="story", sender_fbid="22", thread_fbid="b", kind="story", share=share)
        _, _, payload = bridge.incoming(dict(type="message", message=msg))
        self.assertEqual(payload["url"], url)
        self.assertEqual(payload["preview"], preview)
        self.assertNotIn("temporary", str(bridge.incoming_evidence(self.channel.db, payload)))

    def test_restricted_media_never_becomes_an_attachment_or_a_preview(self):
        url = "https://scontent.cdninstagram.com/example"
        msg = dict(id="x", sender_fbid="22", thread_fbid="b", kind="video", type="VIDEO",
                   attachments=[dict(type="VIDEO", url=url, preview_url=url)])
        for fields in (dict(type="RAVEN_VIDEO"), dict(is_ephemeral=True), dict(view_mode="view_once"),
                       dict(content_typename="SlideMessageDisappearingVideoContent"), dict(is_from_me=True)):
            with self.subTest(fields=fields):
                self.assertIsNone(bridge.incoming(dict(type="message", message=dict(msg, **fields))))
        for fields in (dict(is_shh_mode=True), dict(content=dict(view_mode="REPLAYABLE")),
                       dict(content=dict(attachments=[dict(is_view_once=True)]))):
            self.assertIsNone(bridge.incoming(dict(type="message", message=msg, raw=dict(message=fields))))

    async def test_direct_voice_note_auto_fetch_then_read_again_until_source_expires(self):
        from .place_bridge import PlaceBridge
        tools = object.__new__(PlaceBridge)
        url = "https://scontent.cdninstagram.com/example?signature=temporary"
        msg = dict(id="voice", sender_fbid="22", thread_fbid="b", kind="other", type="VOICE_MESSAGE",
                   attachments=[dict(type="AUDIO", url=url)])
        _, thread, event = bridge.incoming(dict(type="message", message=msg))
        seen = []
        def download(folder, *args, **kwargs):
            self.assertEqual(args[-1], "--direct")
            self.assertIn(url, kwargs["stdin"])
            (folder / "audio-00.m4a").write_bytes(b"fixture")
            return ""
        async def answer(role, mid, payload):
            self.assertNotIn(url, payload)
            data = json.loads(payload)
            if mid != "voice":
                data = await tools.call(dict(tool="instagram_get_media", message_id="voice",
                                             owner_turn=data["owner_turn"], refresh=True))
            seen.append(data)
            return {}
        self.channel.hermes_reply = answer
        with patch.object(bridge.instagram_media, "_run", side_effect=download) as reader:
            await self.channel.respond(thread, dict(event, role="friend"))
            await self.channel.respond(thread, dict(role="friend", id="again", kind="text"))
            self.channel.previews.clear()
            await self.channel.respond(thread, dict(role="friend", id="later", kind="text"))
        self.assertEqual(reader.call_count, 2)
        self.assertEqual(seen[0]["media_status"], "ready")
        self.assertEqual(seen[1]["status"], "ready")
        self.assertFalse(any(Path(row["local_audio"][0]).exists() for row in seen[:2]))
        self.assertEqual(seen[2], {"status": "unavailable"})

    async def test_full_queue_preserves_next_message_after_transient_peer_read(self):
        class LoginExpired(Exception):
            pass
        queue = self.channel.queues["friend"] = asyncio.Queue(1)
        queue.put_nowait(("b", {"id": "first"}))
        verified = dict(is_group=False, users=[dict(interop_messaging_user_fbid="22", pk="44")])
        self.client.thread_raw.side_effect = [TimeoutError(), verified]
        async def events():
            yield dict(type="message", message=dict(id="next", kind="text", text="hello",
                                                     sender_fbid="22", thread_fbid="b"))
        stream = asyncio.create_task(self.channel.receive(Mock(events=events), LoginExpired))
        try:
            async with asyncio.timeout(3):
                while self.client.thread_raw.call_count < 2 and not stream.done():
                    await asyncio.sleep(.01)
                self.assertFalse(stream.done())
                self.assertEqual(queue.get_nowait()[1]["id"], "first")
                await stream
                self.assertEqual(queue.get_nowait()[1]["id"], "next")
        finally:
            stream.cancel()
            await asyncio.gather(stream, return_exceptions=True)

    async def test_failed_steer_isolated_from_next_turn(self):
        queue = self.channel.queues["friend"]
        started, release, done = asyncio.Event(), asyncio.Event(), asyncio.Event()
        calls = []
        async def answer(role, mid, payload):
            calls.append(mid)
            if mid == "1":
                started.set()
                await release.wait()
            else:
                done.set()
            return {}
        async def fail(*args):
            release.set()
            raise ValueError("session closed before steering")
        self.channel.hermes_reply = answer
        worker = asyncio.create_task(self.channel.worker(queue, RuntimeError, fail))
        try:
            async with asyncio.timeout(2):
                queue.put_nowait(("b", dict(role="friend", kind="text", id="1", text="one")))
                await started.wait()
                queue.put_nowait(("b", dict(role="friend", kind="text", id="2", text="two")))
                await done.wait()
                self.assertEqual(calls, ["1", "2"])
                self.assertFalse(worker.done())
        finally:
            worker.cancel()
            await asyncio.gather(worker, return_exceptions=True)

    async def test_missing_output_is_failed_without_replaying_text(self):
        with patch.dict(bridge.instagram_failures, clear=True):
            self.owner.return_value = {"text": "Caption", "image": "send"}
            msg = dict(role="owner", kind="text", id="1", text="Show me")
            with self.assertRaises(FileNotFoundError):
                await self.channel.respond("a", msg)
            await self.channel.respond("a", msg)
            self.assertEqual(bridge.instagram_failures["instagram_delivery"], 1)
            self.client.send_text.assert_called_once()
            self.client.send_photo.assert_not_called()

    async def test_external_link_is_not_a_failed_media_download(self):
        with patch.object(bridge.instagram_media, "download") as fetch:
            data = await bridge.prepare(self.channel.db, dict(id="1", kind="link", url="https://example.org"), self.home)
            fetch.assert_not_called()
            self.assertNotIn("media_status", data)

    def test_reel_and_pasted_post_are_clean_media_sources(self):
        preview = "https://scontent.cdninstagram.com/frame.jpg?signature=temporary"
        msg = dict(id="r", kind="reel", sender_fbid="22", thread_fbid="b")
        reel = "https://www.instagram.com/reel/ABC123/"
        share = dict(url=reel+"?igsh=private", preview_url=preview, caption="Clip " + preview)
        data = bridge.incoming(dict(type="message", message=dict(msg, share=share)))[2]
        self.assertEqual(data["url"], reel)
        self.assertEqual(data["preview"], preview)
        self.assertEqual(data["caption"], "Clip")
        post = "https://www.instagram.com/p/ABC123/"
        pasted = bridge.incoming(dict(type="message", message=dict(msg, kind="text", text=post+"?igsh=private")))[2]
        self.assertEqual(pasted["url"], post)
        self.assertEqual(pasted["text"], post)
        self.assertNotIn("private", str(bridge.incoming_evidence(self.channel.db, data)))

    async def test_short_link_and_inline_share_resolve_before_preparing_media(self):
        short = "https://www.instagram.com/share/Short123"
        reel = "https://www.instagram.com/reel/ABC123/"
        preview = "https://media.fbcdn.net/poster"
        for content in (dict(kind="text", text=short + "?igsh=secret"),
                        dict(kind="link", share=dict(url=short + "?igsh=secret", preview_url=preview))):
            msg = dict(id="1", sender_fbid="22", thread_fbid="b", **content)
            payload = bridge.incoming(dict(type="message", message=msg))[2]
            with patch.object(bridge.instagram_media, "resolve_share", return_value=reel) as resolve, patch.object(
                    bridge.instagram_media, "download", return_value="") as fetch:
                data = await bridge.prepare(self.channel.db, payload, self.home)
            resolve.assert_called_once_with(short)
            self.assertEqual(fetch.call_args.args[1], reel)
            self.assertEqual(data["kind"], "reel")
            self.assertEqual(data["url"], reel)
            self.assertEqual(data["media_message_id"], "1")
            self.assertNotIn(short, str(data))
            self.assertNotIn("secret", str(data))
            self.assertNotIn(preview, str(data))

    def test_no_target_preview_stays_out_of_chat(self):
        preview = "https://scontent.cdninstagram.com/frame.jpg?signature=temporary"
        msg = dict(id="p", kind="post", sender_fbid="22", thread_fbid="b", share=dict(preview_url=preview))
        payload = bridge.incoming(dict(type="message", message=msg))[2]
        self.assertIn(preview, str(payload["preview"]))
        self.assertNotIn(preview, str(bridge.incoming_evidence(self.channel.db, payload)))

    async def test_reply_to_comment_resolves_original_media_across_turns(self):
        from .place_bridge import PlaceBridge
        tools = object.__new__(PlaceBridge)
        self.client.send_text.side_effect = [{"message_id": "comment"}, {"message_id": "answer"}]
        url = "https://www.instagram.com/reel/ABC123/"
        events, reads = [], []
        async def turn(role, mid, payload):
            data = json.loads(payload)
            events.append(data)
            if mid == "share":
                return {"text": "The ending!"}
            for message_id in ("comment", mid):
                args = dict(owner_turn=data["owner_turn"], message_id=message_id)
                reads.append(await tools.call(dict(args, tool="instagram_get_media")))
            reads.append(await tools.call(dict(tool="instagram_reply", owner_turn=data["owner_turn"],
                                               message_id="comment", text="wrong target")))
            return {"text": "The bell rang"} if mid == "question" else {}
        self.channel.hermes_reply = turn
        with patch.object(bridge.instagram_media, "download", side_effect=fake_reel) as download:
            await self.channel.respond("b", dict(role="friend", kind="reel", id="share", url=url))
            await self.channel.respond("b", dict(role="friend", kind="text", id="question", reply_to="comment"))
            await self.channel.respond("b", dict(role="friend", kind="text", id="more", reply_to="answer"))
            await self.channel.respond("a", dict(role="owner", kind="text", id="foreign", reply_to="comment"))
        self.assertEqual(events[0]["reel_audio"], "unknown")
        self.assertEqual(reads[0]["reel_audio"], "unknown")
        self.assertEqual(events[1]["quoted_message_id"], "comment")
        self.assertEqual(events[1]["media_message_id"], "share")
        self.assertEqual(events[2]["media_message_id"], "share")
        self.assertNotIn("media_message_id", events[3])
        self.assertEqual([r["status"] for r in reads], ["ready","ready","unavailable"] * 2 + ["unavailable"] * 3)
        self.assertEqual([c.args[1] for c in download.call_args_list], [url] * 3)
        self.client.send_text.assert_called_with("b", "The bell rang", "question")

    def test_legacy_database_does_not_guess_missing_reply_links(self):
        import sqlite3
        folder = self.home / "old"
        folder.mkdir()
        db = sqlite3.connect(folder / "instagram.db")
        db.execute("CREATE TABLE messages(role TEXT,id TEXT,direction TEXT,text TEXT,url TEXT,ts INTEGER,PRIMARY KEY(role,id,direction))")
        db.execute("INSERT INTO messages VALUES('friend','1','in','reel','https://www.instagram.com/reel/ABC123/',1)")
        db.execute("INSERT INTO messages VALUES('friend','2','out','Nice','',2)")
        db.commit()
        db.close()
        for _ in range(2):
            db = bridge.open_db(folder)
            self.addCleanup(db.close)
            msg = dict(role="friend", kind="text", id="3")
            self.assertNotIn("media_message_id", bridge.incoming_evidence(db, dict(msg, reply_to="2")))
            self.assertEqual(bridge.incoming_evidence(db, dict(msg, reply_to="1"))["media_message_id"], "1")

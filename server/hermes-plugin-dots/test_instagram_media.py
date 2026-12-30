import io
import json
import subprocess
from contextlib import chdir
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import MagicMock, patch

from . import instagram_media as media


class InstagramMedia(TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.dict(media.os.environ, APIFY_TOKEN="fake-token"))
        self.run = self.enterContext(patch.object(media, "_run"))
        self.open = self.enterContext(patch.object(media, "_opener")).return_value.open
        self.url = "https://www.instagram.com/reel/ABC123/"

    def test_share_reads_one_redirect_only_to_an_instagram_post(self):
        short = "https://www.instagram.com/share/Short123"
        for target, expected in ((self.url + "?igsh=tracking", self.url),
                                 ("https://instagram.com/p/Poster1/", "https://www.instagram.com/p/Poster1/"),
                                 ("https://example.org/reel/ABC123/", short), (short, short)):
            self.open.reset_mock()
            self.open.side_effect = media.HTTPError(short, 302, "", {"Location": target}, io.BytesIO())
            self.assertEqual(media.resolve_share(short + "?igsh=secret"), expected)
            self.open.assert_called_once()
            self.assertEqual(self.open.call_args.args[0].full_url, short)
        self.open.side_effect = TimeoutError
        self.assertEqual(media.resolve_share(short), short)
        self.open.reset_mock()
        self.assertEqual(media.resolve_share(self.url), self.url)
        self.open.assert_not_called()

    def test_signed_copy_must_improve_the_public_download(self):
        original = self.root / "reel.mp4"
        original.write_bytes(b"working picture")
        def fetch(folder, *args, **kwargs):
            (folder / "reel.mp4").write_bytes(b"unverified")
        self.run.side_effect = fetch
        self.assertFalse(media.replace_if_audible(self.root, "https://media.fbcdn.net/video"))
        self.assertEqual(original.read_bytes(), b"working picture")
        self.assertEqual(list(self.root.iterdir()), [original])

    def test_primary_success_and_nonreel_skip_actor(self):
        (self.root / "reel.mp4").write_bytes(b"video")
        self.run.return_value = "primary"
        self.assertEqual(media.download(self.root, self.url), "primary")
        (self.root / "reel.mp4").unlink()
        self.run.side_effect = TimeoutError
        media.download(self.root, self.url.replace("/reel/", "/p/"))
        self.open.assert_not_called()

    def test_only_a_probed_reel_reports_audio_and_repeated_reads_do_not_probe(self):
        clip = self.root / "reel.mp4"
        with patch.object(media.subprocess, "run") as probe:
            self.assertNotIn("reel_audio", media.files(self.root))
            clip.write_bytes(b"unverified")
            self.assertEqual(media.files(self.root)["reel_audio"], "unknown")
            with chdir(self.root):
                part = Path("pending.mp4")
                part.write_bytes(b"fixture")
                media._save_reel(part, "present")
            for _ in range(3):
                self.assertEqual(media.files(self.root)["reel_audio"], "present")
            with patch.object(media.os, "getxattr", side_effect=OSError):
                self.assertEqual(media.files(self.root)["reel_audio"], "unknown")
            clip.unlink()
            self.assertEqual(media.files(self.root), {})
            probe.assert_not_called()

    def test_audio_metadata_alone_is_not_packet_evidence(self):
        video = dict(codec_type="video", codec_name="h264", nb_read_packets="3")
        for count, state in (("0", "absent"), ("N/A", "unknown"), ("1", "present")):
            audio = dict(codec_type="audio", codec_name="aac", nb_read_packets=count)
            info = dict(format=dict(format_name="mov"), streams=[video, audio])
            with (patch.object(media.subprocess, "run") as probe, patch.object(media, "_complete_mp4", return_value=True),
                  patch.object(media, "_signal_state", return_value="present")):
                probe.return_value = subprocess.CompletedProcess([], 0, json.dumps(info), b"")
                self.assertEqual(media._stream_info(Path("example.mp4"), "video"), ("mp4", state))

    def test_timeout_during_recovery_preserves_verified_clip_without_actor(self):
        def timeout(root, *command, **kwargs):
            with chdir(root):
                part = Path("pending.mp4")
                part.write_bytes(b"verified picture")
                media._save_reel(part, "absent")
                Path("pending.track").write_bytes(b"partial")
                raise subprocess.TimeoutExpired("fixture", 1, output=b"Studio")
        self.run.side_effect = timeout
        self.assertEqual(media.download(self.root, self.url), "Studio")
        self.assertEqual(media.files(self.root)["reel_audio"], "absent")
        self.assertEqual([p.name for p in self.root.iterdir()], ["reel.mp4"])
        self.open.assert_not_called()

    def test_one_clean_url_on_failure(self):
        self.run.side_effect = [TimeoutError(), ""]
        cdn = "https://video.cdninstagram.com/abc"
        self.open.return_value = io.BytesIO(json.dumps([dict(shortCode="ABC123", videoUrl=cdn, caption="ok")]).encode())
        self.assertEqual(media.download(self.root, self.url + "?igsh=private"), "ok")
        req = self.open.call_args.args[0]
        self.assertEqual(json.loads(req.data), dict(directUrls=[self.url], resultsType="reels", resultsLimit=1))
        self.assertNotIn("fake-token", req.full_url)
        self.assertEqual(self.run.call_args.kwargs["stdin"], cdn)

    def test_caption_preserved_if_result_missing_or_wrong(self):
        self.run.return_value = "original"
        self.open.side_effect = [TimeoutError(), io.BytesIO(b'[{"shortCode":"other","videoUrl":"https://bad/"}]')]
        for _ in range(2):
            self.assertEqual(media.download(self.root, self.url), "original")
        self.assertEqual(self.run.call_count, 2)

    def test_agent_gets_only_the_combined_file(self):
        def merged(*args, **kwargs):
            for name in ("reel.mp4", "reel.f1.mp4", "reel.f2.m4a", "reel.mp4.part"):
                (self.root / name).write_bytes(b"x")
            return "caption"
        self.run.side_effect = merged
        self.assertEqual(media.download(self.root, self.url), "caption")
        self.assertEqual([p.name for p in self.root.iterdir()], ["reel.mp4"])

    def test_cdn_guard(self):
        with self.assertRaises(PermissionError):
            media._network_guard("socket.getaddrinfo", ("evil.example",))
        with self.assertRaises(PermissionError):
            media._network_guard("socket.connect", (None, ("127.0.0.1", 443)))

    def test_interrupted_reel_and_cdn_leave_only_preview(self):
        cdn = "https://media.fbcdn.net/movie"
        preview = "https://media.fbcdn.net/preview?sig=temporary"
        self.open.return_value = io.BytesIO(json.dumps([dict(shortCode="ABC123", videoUrl=cdn, caption="Studio")]).encode())
        def interrupted(root, *command, **kwargs):
            if command[-1] == "--photos":
                self.assertEqual(json.loads(kwargs["stdin"]), dict(photos=[], preview=preview))
                (root / "preview.jpg").write_bytes(b"preview")
                return ""
            for name in ("reel.mp4", "stream.part" if command[-1] == "--cdn" else "pending.mp4"):
                (root / name).write_bytes(b"partial")
            raise subprocess.TimeoutExpired("fixture", 1)
        self.run.side_effect = interrupted
        self.assertEqual(media.download(self.root, self.url, preview), "Studio")
        self.assertEqual([p.name for p in self.root.iterdir()], ["preview.jpg"])
        self.assertTrue(media.files(self.root)["preview_only"])
        self.assertNotIn(preview, str([call.args for call in self.run.call_args_list]))
        self.assertEqual(self.run.call_count, 3)

    def test_short_or_invalid_cdn_reel_never_becomes_ready(self):
        short = io.BytesIO(b"0000ftyptruncated")
        short.length = 99
        self.open.side_effect = [short, io.BytesIO(b"0000ftypnot-video")]
        with chdir(self.root), patch.object(media.sys, "addaudithook"):
            for _ in range(2):
                media._cdn_download("https://media.fbcdn.net/movie")
                self.assertEqual(list(self.root.iterdir()), [])

    def test_post_timeout_preserves_caption_photos_and_completed_slides(self):
        photo = "https://media.fbcdn.net/photo"
        raw = json.dumps(dict(caption="Studio", photos=[None, photo, None])).encode()
        (self.root / "video-00.mp4").write_bytes(b"completed")
        (self.root / "pending.mp4").write_bytes(b"incomplete")
        self.run.side_effect = [subprocess.TimeoutExpired("fixture", 1, output=raw), ""]
        self.assertEqual(media.download(self.root, self.url.replace("/reel/", "/p/")), "Studio")
        self.assertEqual(json.loads(self.run.call_args.kwargs["stdin"])["photos"], [None, photo, None])
        self.assertEqual([p.name for p in self.root.iterdir()], ["video-00.mp4"])

    def test_carousel_video_failure_does_not_hide_later_slides(self):
        direct = dict(url="https://media.fbcdn.net/movie.mp4", ext="mp4",
                      thumbnail="https://media.fbcdn.net/poster")
        entries = [dict(formats=[{}]), None, dict(formats=[{}]), direct]
        self.assertEqual(media._post_photos(entries), [None] * 4)
        module = MagicMock()
        module.utils.DownloadError = module.utils.ExtractorError = RuntimeError
        client = module.YoutubeDL.return_value.__enter__.return_value
        client.extract_info.return_value = dict(entries=entries)
        client.params = {}

        def process(item):
            Path("pending.mp4").write_bytes(b"fixture")
            if item is entries[2]:
                raise OSError("interrupted")
        client.process_ie_result.side_effect = process
        with (chdir(self.root), patch.object(media, "_stream_info", return_value=("mp4", "absent")),
              patch.dict(media.sys.modules, {"yt_dlp": module, "yt_dlp.utils": module.utils}),
              patch("resource.setrlimit"), patch.object(media.sys, "addaudithook"), patch("builtins.print")):
            media._download(self.url.replace("/reel/", "/p/"))
        self.assertEqual([Path(p).name for p in media.files(self.root)["local_videos"]],
                         ["video-00.mp4", "video-03.mp4"])
        self.assertEqual(list(media.files(self.root)["video_audio"].values()), ["absent", "absent"])
        self.assertEqual(len(list(self.root.iterdir())), 2)

    def test_failed_pair_recovers_only_the_same_slides_combined_file(self):
        base = "https://media.fbcdn.net/"
        track = dict(url=base + "audio", ext="m4a", protocol="https", vcodec="none", acodec="aac")
        video = dict(url=base + "video", ext="mp4", protocol="https", acodec="none")
        combined = dict(url=base + "combined", ext="mp4", protocol="https")
        unsupported = dict(track, url=base + "unsupported", acodec="mp4a.40.42")
        self.assertIsNone(media._audio_alternative(dict(formats=[unsupported])))
        module = MagicMock()
        module.utils.DownloadError = module.utils.ExtractorError = RuntimeError
        client = module.YoutubeDL.return_value.__enter__.return_value
        client.extract_info.return_value = dict(entries=[dict(formats=[combined, video, track]),
                                                         dict(formats=[combined])])

        def fail(item):
            selected = dict(requested_formats=[video, track]) if video in item["formats"] else combined
            module.YoutubeDL.call_args.args[0]["match_filter"]({**item, **selected}, incomplete=False)
            raise RuntimeError("download failed")

        client.process_ie_result.side_effect = fail
        self.open.return_value = io.BytesIO(b"fixture")
        with (chdir(self.root), patch.object(media, "_stream_info", return_value=("mp4", "present")),
              patch.object(media, "_complete_mp4", return_value=True),
              patch.dict(media.sys.modules, {"yt_dlp": module, "yt_dlp.utils": module.utils}),
              patch("resource.setrlimit"), patch.object(media.sys, "addaudithook"), patch("builtins.print")):
            media._download(self.url.replace("/reel/", "/p/"))
        self.open.assert_called_once_with(combined["url"], timeout=8)
        self.assertEqual(media.files(self.root)["video_audio"], {str(self.root / "video-00.mp4"): "present"})

    def test_completed_video_survives_failed_audio_and_uses_unused_track(self):
        base = "https://media.fbcdn.net/"
        video = dict(url=base + "video", ext="mp4", protocol="https", acodec="none")
        failed = dict(url=base + "expired", ext="m4a", protocol="https", vcodec="none", acodec="aac")
        spare = dict(failed, url=base + "spare")
        selected = dict(requested_formats=[video, failed], formats=[video, spare, failed])
        with chdir(self.root):
            subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=s=32x32",
                            "-t", "0.5", "-c:v", "mpeg4", "pending.fdash.mp4"], check=True)
            audio = subprocess.check_output(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                                             "sine=frequency=250", "-t", "0.5", "-c:a", "aac",
                                             "-movflags", "frag_keyframe+empty_moov", "-f", "mp4", "pipe:1"])
            self.open.return_value = io.BytesIO(audio)
            media._recover_audio(selected, Path("reel.mp4"), media.LIMIT)
            self.open.assert_called_once_with(spare["url"], timeout=8)
            self.assertEqual(media.files(self.root)["reel_audio"], "present")

    def test_partial_or_truncated_video_cannot_back_an_audio_retry(self):
        track = dict(url="https://media.fbcdn.net/spare", ext="m4a", protocol="https", vcodec="none")
        selected = dict(requested_formats=[dict(url="https://media.fbcdn.net/expired")], formats=[track])
        with chdir(self.root):
            for name in ("pending.fdash.mp4.part", "pending.fdash.mp4"):
                Path(name).write_bytes(b"partial")
                media._recover_audio(selected, Path("reel.mp4"), media.LIMIT)
                self.assertEqual(media.files(self.root), {})
            self.open.assert_not_called()

    def test_reel_transcribes_audible_track_even_if_default_is_silent(self):
        import time
        import wave
        from . import voice_notes
        with chdir(self.root):
            clip = Path("pending.mp4")
            subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=s=32x32",
                            "-f", "lavfi", "-i", "anullsrc=r=16000:cl=mono", "-f", "lavfi", "-i",
                            "sine=frequency=250", "-map", "0:v", "-map", "1:a", "-map", "2:a",
                            "-t", "0.5", "-c:v", "mpeg4", "-c:a", "aac", str(clip)], check=True)
            suffix, audio = media._stream_info(clip, "video")
            self.assertEqual((suffix, audio), ("mp4", "present"))
            media._save_reel(clip, audio)

            def recognize(wav, timeout):
                with wave.open(str(wav), "rb") as source:
                    self.assertTrue(any(source.readframes(source.getnframes())))
                return "example"

            with patch.object(voice_notes, "_astra", side_effect=recognize):
                self.assertEqual(voice_notes.transcribe(Path("reel.mp4"), reel_deadline=time.monotonic() + 10),
                                 "example")

    def test_bad_actor_result_still_uses_preview_without_losing_primary_caption(self):
        preview = "https://media.fbcdn.net/preview"
        self.run.side_effect = ["Studio", ""]
        self.open.return_value = io.BytesIO(b"invalid")
        self.assertEqual(media.download(self.root, self.url, preview), "Studio")
        self.assertEqual(self.run.call_args.args[-1], "--photos")
        self.assertEqual(json.loads(self.run.call_args.kwargs["stdin"])["preview"], preview)

    def test_reel_requires_complete_mp4_even_without_content_length(self):
        import shutil
        if not (shutil.which("ffmpeg") and shutil.which("ffprobe")):
            self.skipTest("media tools unavailable")
        clip = self.root / "example.mp4"
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=blue:s=64x64",
                        "-t", "1", "-c:v", "mpeg4", "-movflags", "+faststart", str(clip)], check=True)
        data = clip.read_bytes()
        clip.unlink()
        self.open.side_effect = [io.BytesIO(data[:-1]), io.BytesIO(data)]
        cdn = "https://media.fbcdn.net/movie"
        with chdir(self.root), patch.object(media.sys, "addaudithook"):
            media._cdn_download(cdn)
            self.assertEqual(media.files(self.root), {})
            media._cdn_download(cdn)
            self.assertEqual(Path(media.files(self.root)["local_reel"]).read_bytes(), data)
            self.assertEqual(media.files(self.root)["reel_audio"], "absent")

    def test_recover_one_same_item_track_and_preserve_original_video_on_failure(self):
        import shutil
        if not (shutil.which("ffmpeg") and shutil.which("ffprobe")):
            self.skipTest("media tools unavailable")
        base = "https://media.fbcdn.net/"
        video = dict(url=base + "video", ext="mp4", protocol="https")
        track = dict(url=base + "audio", ext="m4a", protocol="https", vcodec="none", acodec="aac")
        alternate = dict(video, url=base + "alternate")
        item = dict(url=video["url"], formats=[track, alternate, video, dict(track, url="https://invalid.example/a")])
        module = MagicMock()
        module.utils.DownloadError = module.utils.ExtractorError = RuntimeError
        client = module.YoutubeDL.return_value.__enter__.return_value
        client.extract_info.return_value = item
        with (chdir(self.root), patch.dict(media.sys.modules, {"yt_dlp": module, "yt_dlp.utils": module.utils}),
              patch("resource.setrlimit"), patch.object(media.sys, "addaudithook"), patch("builtins.print")):
            def clip(source, *opts):
                return subprocess.check_output(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                                                source, "-t", "0.5", *opts, "-movflags", "frag_keyframe+empty_moov",
                                                "-f", "mp4", "pipe:1"])
            picture = clip("color=white:s=32x32", "-c:v", "mpeg4")
            audio = clip("sine=frequency=440", "-c:a", "aac")
            silent = clip("anullsrc=r=16000:cl=mono", "-c:a", "aac")

            def process(entry):
                Path("pending.mp4").write_bytes(picture)
                return entry

            client.process_ie_result.side_effect = process
            self.open.side_effect = [io.BytesIO(picture), io.BytesIO(audio[:-1]), TimeoutError(),
                                     io.BytesIO(silent), io.BytesIO(audio)]
            for expected in ("absent", "absent", "absent", "absent", "present"):
                media._download(self.url)
                self.open.assert_called_once_with(track["url"], timeout=8)
                self.open.reset_mock()
                self.assertEqual(media.files(self.root)["reel_audio"], expected)
                self.assertEqual([p.name for p in self.root.iterdir()], ["reel.mp4"])
                if expected == "absent":
                    self.assertEqual(Path("reel.mp4").read_bytes(), picture)
            self.assertEqual(media._stream_info(Path("reel.mp4"), "video"), ("mp4", "present"))
            self.assertEqual(media._audio_alternative(dict(item, requested_formats=[video, track])), alternate)
            self.assertIsNone(media._audio_alternative(dict(item, formats=[video])))

    def test_post_photos_use_largest_cdn_images_in_order_and_skip_video_posters(self):
        tiny = "https://scontent.cdninstagram.com/small.jpg"
        large = "https://scontent.cdninstagram.com/large.jpg"
        other = "https://photos.fbcdn.net/next.jpg"
        info = dict(entries=[
            dict(thumbnails=[dict(url=large, width=1080), dict(url=tiny, width=320)]),
            dict(formats=[dict(url="movie")], thumbnails=[dict(url=tiny)]),
            dict(thumbnails=[dict(url="https://invalid.example/photo", width=2048), dict(url=other)])])
        photos = media._post_photos(info["entries"])
        self.assertEqual(photos, [large, None, other])
        self.run.side_effect = [json.dumps(dict(caption="Studio", photos=photos)), ""]
        post = "https://www.instagram.com/p/ABC123/"
        self.assertEqual(media.download(self.root, post + "?igsh=tracking"), "Studio")
        first, second = self.run.call_args_list
        self.assertEqual(first.args[-1], post)
        self.assertNotIn(large, str(second.args))
        self.assertEqual(json.loads(second.kwargs["stdin"])["photos"], photos)
        self.open.assert_not_called()

    def test_preview_requires_a_real_bounded_cdn_image(self):
        from PIL import Image
        preview = self.root / "preview.jpg"
        for url in ("file:///tmp/image", "http://photos.fbcdn.net/image", "https://127.0.0.1/image",
                    "https://photos.fbcdn.net@other.example/image", "https://cdninstagram.com.example/image",
                    "https://www.instagram.com/p/ABC123/", "https://photos.fbcdn.net:8443/image"):
            self.assertFalse(media._photo(url, preview))
        self.open.assert_not_called()
        cdn = "https://scontent.cdninstagram.com/preview.jpg"
        for bad in (b"<html>not an image</html>", b"x" * (media.PHOTO_LIMIT + 1)):
            self.open.return_value = io.BytesIO(bad)
            self.assertFalse(media._photo(cdn, preview))
            self.assertFalse(preview.exists())
        photo = io.BytesIO()
        Image.new("RGB", (36, 24), "green").save(photo, "PNG")
        photo.seek(0)
        self.open.return_value = photo
        self.assertTrue(media._photo(cdn, preview))
        with Image.open(preview) as image:
            self.assertEqual((image.format, image.size), ("JPEG", (36, 24)))
        self.assertEqual(media.files(self.root), dict(local_images=[str(preview)], preview_only=True))

    def test_direct_and_story_use_only_the_isolated_cdn_reader(self):
        cdn = "https://scontent.cdninstagram.com/photo?sig=temporary"
        items = [dict(kind="image", url=cdn, preview="")]
        for url, preview, command in (("", items, "--direct"),
                                      ("https://www.instagram.com/stories/studio/123/", cdn, "--photos")):
            with self.subTest(command=command):
                self.run.reset_mock()
                (self.root / "stream.part").touch()
                self.run.side_effect = TimeoutError()
                self.assertEqual(media.download(self.root, url, preview), "")
                self.run.assert_called_once()
                self.assertEqual(self.run.call_args.args[-1], command)
                self.assertNotIn(cdn, str(self.run.call_args.args))
                self.assertIn(cdn, self.run.call_args.kwargs["stdin"])
                self.assertEqual(media.files(self.root), {})
                self.assertFalse((self.root / "stream.part").exists())
        self.open.assert_not_called()

    def test_direct_message_images_audio_and_video_with_real_stream_probe(self):
        from PIL import Image
        import shutil
        if not (shutil.which("ffmpeg") and shutil.which("ffprobe")):
            self.skipTest("media tools unavailable")
        photo = io.BytesIO()
        Image.new("RGB", (36, 24), "green").save(photo, "PNG")
        def clip(source, *opts):
            return subprocess.check_output(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                                            source, "-t", "0.2", *opts, "pipe:1"])
        audio = clip("anullsrc=r=16000:cl=mono", "-c:a", "aac", "-movflags", "frag_keyframe+empty_moov", "-f", "mp4")
        video = clip("color=white:s=32x32", "-c:v", "mpeg4", "-movflags", "frag_keyframe+empty_moov", "-f", "mp4")
        self.open.side_effect = [io.BytesIO(b) for b in (photo.getvalue(), audio, video, video, b"not a clip")]
        items = [dict(kind=kind, url=f"https://media.fbcdn.net/example{i}", preview="")
                 for i, kind in enumerate(["image", "audio", "video", "audio", "video"])]
        with chdir(self.root):
            media._direct(items)
        files = media.files(self.root)
        self.assertEqual([Path(p).name for p in files["local_images"]], ["photo-00.jpg"])
        self.assertEqual([Path(p).name for p in files["local_audio"]], ["audio-01.m4a"])
        self.assertEqual([Path(p).name for p in files["local_videos"]], ["video-02.mp4"])
        self.assertEqual(Path(files["local_audio"][0]).read_bytes(), audio)
        self.assertEqual(Path(files["local_videos"][0]).read_bytes(), video)
        self.assertEqual(len(list(self.root.iterdir())), 3)

    def test_blocked_direct_urls_and_preview_fallback(self):
        from PIL import Image
        photo = io.BytesIO()
        Image.new("RGB", (24, 24), "green").save(photo, "PNG")
        preview = "https://scontent.cdninstagram.com/preview"
        self.open.return_value = io.BytesIO(photo.getvalue())
        with chdir(self.root):
            media._direct([dict(kind="video", url="file:///not-allowed", preview=preview),
                           dict(kind="audio", url="https://invalid.example/audio", preview="")])
        self.open.assert_called_once_with(preview, timeout=5)
        self.assertTrue(media.files(self.root)["preview_only"])

    def test_partial_or_oversize_streams_never_become_local_files(self):
        cdn = "https://media.fbcdn.net/example"
        short = io.BytesIO(b"short")
        short.length = 99
        self.open.side_effect = [short, io.BytesIO(b"oversized")]
        with chdir(self.root), patch.object(media.subprocess, "run") as probe:
            self.assertFalse(media._stream(cdn, "audio", 0, 100))
            self.assertFalse(media._stream(cdn, "video", 0, 4))
            probe.assert_not_called()
        self.assertEqual(list(self.root.iterdir()), [])


class InstagramReplyMedia(TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))

    def prepare(self, *names):
        output = Path(self.enterContext(TemporaryDirectory(dir=self.root)))
        return media.prepare_reply(self.root, dict(files=list(names)), output)

    def test_text_chunks_preserve_unicode_and_breaks(self):
        text = ("A quick note.\n" + "🧑🏽‍💻" * 70) * 6
        chunks = list(media.text_parts(text))
        self.assertEqual("".join(chunks), text)
        self.assertTrue(all(len(chunk.encode("utf-16-le")) <= 2000 for chunk in chunks))
        with self.assertRaises(ValueError):
            list(media.text_parts("x" * (media.TEXT_REPLY_LIMIT + 1)))

    def test_forbid_outside_links_and_nonregular_files(self):
        (self.root / "note.txt").write_text("file")
        (self.root / "link.txt").symlink_to(self.root / "note.txt")
        (self.root / "dir").symlink_to(self.root)
        (self.root / "copy.txt").hardlink_to(self.root / "note.txt")
        for name in ("../file", str(self.root / "note.txt"), "dir/note.txt", "link.txt", "copy.txt", "note.txt"):
            with self.subTest(name=name), self.assertRaises((OSError, ValueError)):
                self.prepare(name)

    def test_reply_cache_ttl_and_budget_are_per_dm(self):
        path = self.root / "photo.png"
        path.write_bytes(b"picture")
        for role in ("friend", "owner"):
            media.keep_reply(self.root, role, "p", path)
        self.assertNotEqual(media.saved_reply(self.root, "owner", "p"), media.saved_reply(self.root, "friend", "p"))
        old = media.saved_reply(self.root, "friend", "p")
        media.os.utime(old, (media.time.time() - 60,) * 2)
        with patch.object(media, "REPLY_BUDGET", 7):
            media.keep_reply(self.root, "friend", "q", path)
        self.assertFalse(old.exists())
        self.assertTrue(media.saved_reply(self.root, "owner", "p").exists())
        with patch.object(media.time, "time", return_value=media.time.time() + media.REPLY_TTL + 1):
            self.assertIsNone(media.saved_reply(self.root, "friend", "q"))
            media.prune_replies(self.root)
        self.assertIsNone(media.saved_reply(self.root, "owner", "p"))

    def test_local_pdf_and_audio_conversion(self):
        from PIL import Image
        import shutil
        if not all(shutil.which(tool) for tool in ("pdftoppm", "ffmpeg", "ffprobe")):
            self.skipTest("media tools unavailable")
        Image.new("RGB", (32, 32), "green").save(self.root / "a.pdf", save_all=True,
                                               append_images=[Image.new("RGB", (32, 32), "red")])
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "sine=duration=0.5",
                        self.root / "a.wav"], check=True)
        first, second, clip = self.prepare("a.pdf", "a.wav")
        with Image.open(first) as one, Image.open(second) as two:
            self.assertGreater(one.getpixel((1, 1))[1], two.getpixel((1, 1))[1])
        self.assertEqual(media._stream_info(clip, "video"), ("mp4", "present"))
        with patch.object(media, "MAX_PHOTOS", 1), self.assertRaises(ValueError):
            self.prepare("a.pdf")

    def test_bad_files_never_look_ready(self):
        for name in ("bad.pdf", "bad.mp4", "bad.png", "bad.wav"):
            (self.root / name).write_bytes(b"bad")
            with self.subTest(name=name), self.assertRaises((ValueError, OSError, subprocess.SubprocessError)):
                self.prepare(name)

    def test_oversized_movie_is_compressed_to_an_uploadable_mp4(self):
        import shutil
        if not all(shutil.which(tool) for tool in ("ffmpeg", "ffprobe")):
            self.skipTest("media tools unavailable")
        path = self.root / "large.mp4"
        subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=red:s=32x32:d=0.5",
                        "-c:v", "mpeg4", path], check=True)
        # A legal free box pads a tiny movie without a large fixture.
        with path.open("ab") as movie:
            movie.write(media.VIDEO_REPLY_LIMIT.to_bytes(4, "big") + b"free")
            movie.truncate(movie.tell() + media.VIDEO_REPLY_LIMIT - 8)
        (clip,) = self.prepare("large.mp4")
        self.assertLess(clip.stat().st_size, media.VIDEO_REPLY_LIMIT)
        self.assertEqual(media._stream_info(clip, "video"), ("mp4", "absent"))

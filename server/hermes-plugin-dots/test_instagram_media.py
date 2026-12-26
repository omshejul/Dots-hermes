import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch

from . import instagram_media as media


class InstagramMedia(TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(TemporaryDirectory()))
        self.enterContext(patch.dict(media.os.environ, APIFY_TOKEN="fake-token"))
        self.run = self.enterContext(patch.object(media, "_run"))
        self.open = self.enterContext(patch.object(media, "_opener")).return_value.open
        self.url = "https://www.instagram.com/reel/ABC123/"

    def test_primary_success_and_nonreel_skip_actor(self):
        (self.root / "reel.mp4").write_bytes(b"video")
        self.run.return_value = "primary"
        self.assertEqual(media.download(self.root, self.url), "primary")
        (self.root / "reel.mp4").unlink()
        self.run.side_effect = TimeoutError
        media.download(self.root, self.url.replace("/reel/", "/p/"))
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

    def test_post_photos_use_largest_cdn_images_in_order_and_skip_video_posters(self):
        tiny = "https://scontent.cdninstagram.com/small.jpg"
        large = "https://scontent.cdninstagram.com/large.jpg"
        other = "https://photos.fbcdn.net/next.jpg"
        info = dict(entries=[
            dict(thumbnails=[dict(url=large, width=1080), dict(url=tiny, width=320)]),
            dict(formats=[dict(url="movie")], thumbnails=[dict(url=tiny)]),
            dict(thumbnails=[dict(url="https://invalid.example/photo", width=2048), dict(url=other)])])
        photos = media._post_photos(info)
        self.assertEqual(photos, [large, other])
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
        from contextlib import chdir
        from PIL import Image
        import subprocess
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
        from contextlib import chdir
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
        from contextlib import chdir
        cdn = "https://media.fbcdn.net/example"
        short = io.BytesIO(b"short")
        short.length = 99
        self.open.side_effect = [short, io.BytesIO(b"oversized")]
        with chdir(self.root), patch.object(media.subprocess, "run") as probe:
            self.assertFalse(media._stream(cdn, "audio", 0, 100))
            self.assertFalse(media._stream(cdn, "video", 0, 4))
            probe.assert_not_called()
        self.assertEqual(list(self.root.iterdir()), [])

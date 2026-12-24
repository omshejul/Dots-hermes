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

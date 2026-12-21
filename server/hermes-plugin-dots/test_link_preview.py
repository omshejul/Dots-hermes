import asyncio
import base64
import io
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

import aiohttp
from PIL import Image

from . import link_preview as lp
from .adapter import DotsAdapter


URL = "https://example.com/article"
META = dict(title="Example", description="Details", image="")


def png(size=(500, 250), color="blue"):
    out = io.BytesIO()
    Image.new("RGB", size, color).save(out, format="PNG")
    return out.getvalue()


class Response:
    def __init__(self, data=b"", mime="text/html", status=200, **headers):
        self.data, self.content_type, self.status, self.headers = data, mime, status, headers
        self.content_length = len(data)
        self.content = self

    async def iter_chunked(self, size):
        for i in range(0, len(self.data), size):
            yield self.data[i:i + size]

    async def __aenter__(self):
        return self

    async def __aexit__(self, *args):
        pass


class PreviewTests(IsolatedAsyncioTestCase):
    def test_nested_quotes_fallback_and_text_bounds(self):
        page = lp.checked(URL)
        self.assertEqual(lp.metadata(b"""<title>Fallback</title>
            <META content=" The &amp; title " PROPERTY="OG:TITLE">
            <meta name="description" content="Excerpt">
            <meta name="og:image" content="./image.png">
            <body><meta property="og:description" content="ignore">""", page),
            ("The & title", "Excerpt", [lp.checked("https://example.com/image.png")]))
        self.assertEqual(lp.metadata(b"<title>A &amp; B</title>", page), ("A & B", "", []))
        title, description, _ = lp.metadata(('<meta name="twitter:title" content="\u202e' + "x"*500 +
            '"><meta property="og:description" content="' + "y"*500 + '">').encode(), page)
        self.assertEqual((title, description), ("x"*180, "y"*320))

    def test_only_public_https_domains(self):
        for bad in ("http://example.com", "file:///tmp/x", "https://localhost", "https://internal.local",
                    "https://x.internal", "https://127.1", "https://[::1]", "https://0x7f000001", "https://2130706433",
                    "https://169.254.169.254", "https://example.com:444", "https://a:b@example.com",
                    "https://@example.com", "https://example.com\\@host.co", URL + "?access_token=x",
                    "https://App.T3.codes/thread/private", URL + "?%6bey=secret", URL + "\n", URL + "x"*2048):
            with self.subTest(bad=bad[:50]), self.assertRaises(ValueError):
                lp.checked(bad)
        self.assertEqual(str(lp.checked(URL + "#never-send")), URL)

    async def test_pinned_dns_rejects_mixed_answers(self):
        resolver = lp.PublicResolver()
        with patch.object(aiohttp.ThreadedResolver, "resolve", new_callable=AsyncMock) as dns:
            for bad in ("127.0.0.1", "10.1.2.3", "169.254.169.254", "100.64.0.1", "168.63.129.16", "192.168.1.2", "224.0.0.1",
                        "::1", "::ffff:127.0.0.1", "fe80::1", "fc00::1", "64:ff9b::7f00:1", "2002:7f00:1::"):
                dns.return_value = [dict(host="8.8.8.8"), dict(host=bad)]
                with self.subTest(bad=bad), self.assertRaises(OSError):
                    await resolver.resolve("example.com", 443)
            dns.reset_mock()
            dns.return_value = [dict(host="8.8.8.8"), dict(host="2606:4700:4700::1111")]
            self.assertEqual(await resolver.resolve("example.com", 443),
                             [dict(host=ip, hostname="example.com") for ip in ("8.8.8.8", "2606:4700:4700::1111")])
            self.assertEqual(dns.await_args.args[0], "example.com.")
            self.assertEqual(dns.await_count, 1)

    async def test_relative_image_and_redirects(self):
        with patch.object(aiohttp.ClientSession, "get", side_effect=[
            Response(status=302, Location="/next/"), Response(b'<title>Title</title><meta property="og:image" content="pic">'),
            Response(png(), "image/png"),
        ]) as get:
            result = await lp.fetch(lp.checked(URL))
            self.assertEqual(result["title"], "Title")
            self.assertEqual(str(get.call_args.args[0]), "https://example.com/next/pic")
            self.assertTrue(all(not c.kwargs["allow_redirects"] for c in get.call_args_list))
            jpeg = base64.b64decode(result["image"].removeprefix("data:image/jpeg;base64,"), validate=True)
            self.assertLessEqual(len(jpeg), lp.THUMB_BYTES)
            self.assertEqual(Image.open(io.BytesIO(jpeg)).size, (256, 128))

    async def test_ordered_distinct_checked_image_fallbacks(self):
        page = Response(b"""<title>Site</title>
            <meta itemprop="image" content="/unused">
            <meta name="twitter:image:src" content="/good">
            <meta property="og:image" content="https://127.0.0.1/private">
            <meta property="og:image" content="https://app.t3.codes/thread/private">
            <meta property="og:image" content="/pic#again">
            <meta property="og:image" content="/bad">
            <meta property="og:image:secure_url" content="https://example.com/pic">
            <meta property="og:image:url" content="/bad">""")
        with patch.object(aiohttp.ClientSession, "get", side_effect=[
            page, Response(status=302, Location="https://app.t3.codes/private"), Response(b"bad", "image/jpeg"),
            Response(png(), "image/png"),
        ]) as get:
            data = await lp.fetch(lp.checked(URL))
            self.assertTrue(data["image"].startswith("data:image/jpeg;base64,"))
            self.assertEqual([c.args[0].path for c in get.call_args_list], ["/article", "/pic", "/bad", "/good"])

    async def test_alternate_image_sources_and_attempt_limit(self):
        page = Response(b"""<title>Site</title>
            <link rel="icon" href="/ignore"><link rel="image_src" href="/legacy">
            <meta itemprop="image" content="/schema">
            <meta name="twitter:image" content="/social"><meta name="og:image:url" content="/main">""")
        with patch.object(aiohttp.ClientSession, "get", side_effect=[
            page, Response(status=404), Response(status=403), Response(status=404),
        ]) as get:
            self.assertEqual(await lp.fetch(lp.checked(URL)), dict(title="Site", description="", image=""))
            self.assertEqual([c.args[0].path for c in get.call_args_list], ["/article", "/main", "/social", "/schema"])
        self.assertEqual(lp.metadata(b'<link rel="image_src" href="/legacy">', lp.checked(URL))[2],
                         [lp.checked("https://example.com/legacy")])

    async def test_image_byte_and_time_budgets_preserve_text(self):
        page = Response(b'<title>Site</title><meta name="og:image" content="/a"><meta name="og:image" content="/b">')
        for first, expected in ((Response(bytes(lp.IMAGE_BYTES), "image/jpeg"), 2),
                                (Response(bytes(lp.IMAGE_BYTES+1), "image/jpeg"), 3)):
            with patch.object(aiohttp.ClientSession, "get", side_effect=[page, first, Response(status=404)]) as get:
                self.assertEqual(await lp.fetch(lp.checked(URL)), dict(title="Site", description="", image=""))
                self.assertEqual(get.call_count, expected)

        class Slow(Response):
            async def __aenter__(self):
                await asyncio.Event().wait()

        with patch.object(lp, "IMAGE_SECONDS", .05), patch.object(aiohttp.ClientSession, "get",
                side_effect=[page, Slow(), Slow()]) as get:
            self.assertEqual(await asyncio.wait_for(lp.fetch(lp.checked(URL)), 1),
                             dict(title="Site", description="", image=""))
            self.assertEqual(get.call_count, 3)

    async def test_maps_redirects_only_return_recognized_place_and_route_fields(self):
        final = "https://www.google.co.in/maps/dir/Station/Park/data=!4m1!3e2?destination=Elm+Park"
        for source in ("https://maps.app.goo.gl/Abcd12", "https://goo.gl/maps/Abcd12", "https://maps.google.com/?q=Elm"):
            with patch.object(aiohttp.ClientSession, "get", side_effect=[
                Response(status=302, Location=final + "&utm_source=ignored#private"), Response(),
            ]):
                self.assertEqual(await lp.fetch(lp.checked(source)), dict(title="", description="", image="", resolved_url=final))
        short = "https://maps.app.goo.gl/Abcd12"
        for source, target in ((URL, final), ("https://goo.gl/Abcd12", final),
                               ("https://maps.app.goo.gl.evil.example/Abcd12", final), (short, URL),
                               (short, "https://www.google.com/url?q=private"), (short, "https://google.com/maps/api/key"),
                               (short, "https://www.google.com.evil.example/maps/place/Elm")):
            with patch.object(aiohttp.ClientSession, "get", side_effect=[
                Response(status=302, Location=target), Response(b"<title>Site</title>"),
            ]):
                self.assertNotIn("resolved_url", await lp.fetch(lp.checked(source)))
        with patch.object(aiohttp.ClientSession, "get", return_value=Response(b"<title>Site</title>")):
            self.assertNotIn("resolved_url", await lp.fetch(lp.checked(final)))

    async def test_maps_uses_public_photo_and_skips_logos_and_keys(self):
        page = Response(b"""<meta property="og:image" content="https://www.gstatic.com/images/branding/maps.png">
            <meta property="og:image" content="https://maps.googleapis.com/maps/api/staticmap?key=private">
            <meta property="og:image" content="https://maps.gstatic.com/images/maps_logo.png">
            <meta name="twitter:image" content="https://lh3.googleusercontent.com/p/photo">""")
        with patch.object(aiohttp.ClientSession, "get", side_effect=[page, Response(png(), "image/png")]) as get:
            data = await lp.fetch(lp.checked("https://www.google.com/maps/place/Park"))
            self.assertTrue(data["image"].startswith("data:image/jpeg;base64,"))
            self.assertEqual(str(get.call_args.args[0]), "https://lh3.googleusercontent.com/p/photo")
            self.assertEqual(get.call_count, 2)

    def test_only_explicit_map_destinations_are_pins(self):
        maps = "https://www.google.com/maps"
        for suffix in ("?q=12.3,-45.6", "/search/?query=12.3%2C-45.6", "/place/12.3,-45.6/@1,2,3z",
                       "/place/Park/@1,2,3z/data=!4m1!3d12.3!4d-45.6!6s", "/dir/1,2/12.3,-45.6/@1,2,3z",
                       "/dir/?origin=1,2&destination=12.3,-45.6", "?saddr=1,2&daddr=12.3,-45.6"):
            self.assertEqual(lp.maps_pin(lp.checked(maps + suffix)), (12.3, -45.6))
        for suffix in ("?center=1,2", "?ll=1,2", "/place/Park/@1,2,3z", "/dir/1,2/",
                       "/dir/1,2/Park/data=!3d1!4d2", "/dir/?origin=1,2", "?q=1,2&q=3,4",
                       "/place/Park/data=!3d1!4d2!3d3!4d4", "?query=Park", "?q=95.1,1", "?q=1,181"):
            self.assertIsNone(lp.maps_pin(lp.checked(maps + suffix)))
        self.assertIsNone(lp.maps_pin(lp.checked(URL + "?q=1,2")))

    async def test_map_tiles_are_centered_bounded_cached_and_opt_in(self):
        short = lp.checked("https://maps.app.goo.gl/Abcd12")
        final = "https://www.google.com/maps/place/0,0"
        seen = []

        def respond(url, **options):
            if url == short:
                return Response(status=302, Location=final)
            if str(url) == final:
                return Response(b"<title>Google Maps</title>")
            self.assertFalse(options["allow_redirects"])
            self.assertIn("Menaka", options["headers"]["User-Agent"])
            self.assertRegex(str(url), r"^https://tile\.openstreetmap\.org/15/1638[34]/1638[34]\.png$")
            seen.append(url)
            color = "red" if url.path.startswith("/15/16383/") else "blue"
            return Response(png((256, 256), color), "image/png")

        with TemporaryDirectory() as home, patch.object(lp, "get_hermes_home", return_value=Path(home)), \
                patch.object(aiohttp.ClientSession, "get", side_effect=respond):
            (Path(home) / "platforms" / "dots").mkdir(parents=True)
            for large, include in ((True, False), (False, True)):
                self.assertNotIn("map_image", await lp.fetch(short, large, include))
            self.assertFalse(seen)
            result = await lp.fetch(short, True, True)
            jpeg = base64.b64decode(result["map_image"].split(",")[1])
            self.assertLessEqual(len(jpeg), lp.THUMB_BYTES)
            image = Image.open(io.BytesIO(jpeg))
            self.assertEqual(image.size, (512, 256))
            self.assertGreater(image.getpixel((248, 128))[0], 240)
            self.assertGreater(image.getpixel((264, 128))[2], 240)
            self.assertEqual(len(seen), 4)
            now = lp.time.time()
            with patch.object(lp.time, "time", return_value=now + 7*86400 - 60):
                self.assertEqual(await lp.fetch(short, True, True), result)
                self.assertEqual(len(seen), 4)
            with patch.object(lp.time, "time", return_value=now + 7*86400 + 60):
                self.assertEqual(await lp.fetch(short, True, True), result)
                self.assertEqual(len(seen), 8)

    async def test_blocked_maps_page_keeps_the_explicit_destination_only(self):
        with patch.object(aiohttp.ClientSession, "get", return_value=Response(status=403)), \
                patch.object(lp, "map_image", AsyncMock(return_value="map")) as tile:
            result = await lp.fetch(lp.checked("https://maps.google.com/?q=12.3,45.6"), True, True)
            self.assertEqual(result["map_image"], "map")
            self.assertEqual(tile.await_args.args[1], (12.3, 45.6))
            with self.assertRaises(ValueError):
                await lp.fetch(lp.checked("https://maps.google.com/?ll=12.3,45.6"), True, True)
            tile.assert_awaited_once()

    async def test_map_failure_preserves_metadata_and_never_follows_tile_redirect(self):
        url = lp.checked("https://maps.google.com/?q=12.3,45.6")
        with patch.object(lp, "tile_cache", return_value=None), patch.object(aiohttp.ClientSession, "get", side_effect=[
            Response(b"<title>Park</title>"), Response(status=302, Location="https://example.org/"),
        ]) as get:
            self.assertEqual(await lp.fetch(url, True, True), dict(title="Park", description="", image=""))
            self.assertEqual(get.call_count, 2)

    def test_large_thumbnail_falls_back_to_fit_byte_cap(self):
        out = io.BytesIO()
        Image.effect_noise((560, 560), 100).save(out, format="PNG")
        jpeg = base64.b64decode(lp.thumbnail(out.getvalue(), True).split(",")[1])
        self.assertLessEqual(len(jpeg), lp.THUMB_BYTES)
        self.assertEqual(Image.open(io.BytesIO(jpeg)).size, (256, 256))

    async def test_no_ambient_credentials_or_cookies_and_image_url_checked_before_io(self):
        def inspect(session, url, **options):
            self.assertFalse(session.trust_env)
            self.assertIsInstance(session.cookie_jar, aiohttp.DummyCookieJar)
            self.assertFalse(session.auto_decompress)
            self.assertEqual(session.headers["Accept-Encoding"], "identity")
            self.assertFalse(options["allow_redirects"])
            for header in ("Authorization", "Cookie", "Referer"):
                self.assertNotIn(header, session.headers)
                self.assertNotIn(header, options["headers"])
            return Response(b'<title>OK</title><meta property="og:image" content="https://user:pw@example.org/a">')

        with patch.object(aiohttp.ClientSession, "get", autospec=True, side_effect=inspect) as get:
            self.assertEqual(await lp.fetch(lp.checked(URL)), dict(title="OK", description="", image=""))
            get.assert_called_once()

    async def test_direct_images_and_failed_images(self):
        with patch.object(aiohttp.ClientSession, "get", return_value=Response(png(), "image/png")):
            data = await lp.fetch(lp.checked(URL))
            self.assertEqual(data["title"], "")
            self.assertTrue(data["image"].startswith("data:image/jpeg;base64,"))
        for response in (Response(status=307, Location="https://127.0.0.1/"),
                         Response(status=302, Location="https://www.google.com/maps/?session=private"),
                         Response(b"<svg/>", "image/svg+xml"), Response(b"bad", "image/jpeg")):
            with patch.object(aiohttp.ClientSession, "get", side_effect=[
                Response(b'<title>Site</title><meta name="og:image" content="/pic">'), response
            ]) as get:
                self.assertEqual(await lp.fetch(lp.checked(URL)), dict(title="Site", description="", image=""))
                self.assertEqual(get.call_count, 2)

    async def test_mime_redirect_and_size_limits(self):
        for response in (Response(status=302, Location="https://127.0.0.1/path"),
                         Response(status=302, Location="https://app.t3.codes/thread/private"),
                         Response(status=302, Location="http://example.com"),
                         Response(status=301, Location="/loop"), Response(status=404),
                         Response(b"<title>A</title>", **{"Content-Encoding": "gzip"}),
                         Response(b"z"*lp.PAGE_BYTES + b"<title>late</title>"),
                         Response(b"<svg/>", "image/svg+xml"), Response(png((4100, 1)), "image/png"),
                         Response(png() + bytes(lp.IMAGE_BYTES), "image/png")):
            with patch.object(aiohttp.ClientSession, "get", return_value=response) as get:
                with self.assertRaises(ValueError):
                    await lp.fetch(lp.checked(URL))
                self.assertLessEqual(get.call_count, 4)


class ProtocolTests(IsolatedAsyncioTestCase):
    def setUp(self):
        self.phone, self.browser = object(), object()
        self.service = lp.LinkPreviews()
        self.addAsyncCleanup(self.service.close)
        self.adapter = NS(_clients={self.phone: {}, self.browser: {"web": "one"}}, _push=AsyncMock(),
                          _link_previews=self.service, handle_message=AsyncMock())
        self.frame = dict(type="link_preview", ref="1", url=URL)

    async def request(self, **fields):
        await DotsAdapter._on_frame(self.adapter, {**self.frame, **fields}, self.phone)

    async def drain(self):
        await asyncio.gather(*self.service.replies)

    async def test_requester_only_nonblocking_coalesced_and_cached(self):
        gate = asyncio.Event()

        async def fetch(url, large_image, include_map):
            await gate.wait()
            return META

        with patch.object(lp, "fetch", side_effect=fetch) as lookup:
            await DotsAdapter._on_frame(self.adapter, self.frame, object())
            self.assertFalse(self.service.jobs)
            await self.request()
            second = dict(self.frame, ref="2")
            await DotsAdapter._on_frame(self.adapter, second, self.browser)
            self.adapter._push.assert_not_called()
            gate.set()
            await self.drain()
            self.adapter._push.assert_any_await({**self.frame, **META}, self.phone)
            self.adapter._push.assert_any_await({**second, **META}, self.browser)
            await self.request(ref="3")
            self.adapter._push.assert_awaited_with(dict(self.frame, ref="3", **META), self.phone)
            self.assertEqual(self.adapter._push.await_count, 3)
            lookup.assert_awaited_once()
            self.adapter.handle_message.assert_not_awaited()

    async def test_timeout_negative_cache_and_invalid_requests(self):
        async def hang(url, large_image, include_map):
            await asyncio.Event().wait()

        with patch.object(lp, "DEADLINE", .01), patch.object(lp, "fetch", side_effect=hang) as lookup:
            await self.request()
            await self.drain()
            await self.request()
            self.assertEqual(lookup.await_count, 1)
            self.adapter._push.assert_awaited_with(dict(self.frame, error="unavailable"), self.phone)
            await self.request(url="http://example.com")
            self.adapter._push.assert_awaited_with(dict(self.frame, url="http://example.com", error="unavailable"), self.phone)
            for bad in (None, [], {}, 1, "x"*2049):
                await self.request(url=bad)
            self.assertEqual(self.adapter._push.await_count, 3)

    async def test_cache_bounded_and_expiry(self):
        with patch.object(lp, "fetch", return_value=META) as lookup:
            for i in range(65):
                await self.service.lookup(lp.checked(URL + str(i)))
            self.assertEqual(len(self.service.cache), 64)
            self.assertNotIn((lp.checked(URL + "0"), False, False), self.service.cache)
            self.service.cache[(lp.checked(URL), False, False)] = (0, META)
            await self.request()
            await self.drain()
            self.assertEqual(lookup.await_count, 66)

    async def test_large_image_is_opt_in_and_cached_separately(self):
        with patch.object(aiohttp.ClientSession, "get", return_value=Response(png((800, 400)), "image/png")) as get:
            for fields, edge in (({}, 256), ({"large_image": True}, 560), ({"large_image": "true"}, 256),
                                 ({"large_image": True}, 560)):
                await self.request(**fields)
                await self.drain()
                image = self.adapter._push.await_args.args[0]["image"]
                jpeg = base64.b64decode(image.split(",")[1])
                self.assertLessEqual(len(jpeg), lp.THUMB_BYTES)
                self.assertEqual(Image.open(io.BytesIO(jpeg)).size, (edge, edge // 2))
            self.assertEqual(get.call_count, 2)

    async def test_explicit_retry_bypasses_only_failures(self):
        with patch.object(lp, "fetch", side_effect=[OSError(), META]) as lookup:
            await self.request()
            await self.drain()
            await self.request(retry="true")
            self.assertEqual(lookup.await_count, 1)
            await self.request(retry=True)
            await self.drain()
            await self.request(retry=True)
            self.assertEqual(lookup.await_count, 2)
            self.adapter._push.assert_awaited_with({**self.frame, **META}, self.phone)

    async def test_bounded_work_and_rate(self):
        with patch.object(lp, "fetch", return_value=META) as lookup:
            for i in range(5):
                await self.request(url=URL + str(i))
            self.assertEqual(len(self.service.jobs), 4)
            await self.drain()
            self.assertEqual(lookup.await_count, 4)
            for _ in range(26):
                await self.request(url=URL + "0")
            self.adapter._push.assert_awaited_with(dict(self.frame, url=URL + "0", error="unavailable"), self.phone)

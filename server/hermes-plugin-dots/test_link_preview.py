import asyncio
import base64
import io
from types import SimpleNamespace as NS
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

import aiohttp
from PIL import Image

from . import link_preview as lp
from .adapter import DotsAdapter


URL = "https://example.com/article"
META = dict(title="Example", description="Details", image="")


def png(size=(500, 250)):
    out = io.BytesIO()
    Image.new("RGB", size, "blue").save(out, format="PNG")
    return out.getvalue()


class Response:
    def __init__(self, data=b"", mime="text/html", status=200, **headers):
        self.data, self.content_type, self.status, self.headers = data, mime, status, headers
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
        self.assertEqual(lp.metadata(b"""<title>Fallback</title>
            <META content=" The &amp; title " PROPERTY="OG:TITLE">
            <meta name="description" content="Excerpt">
            <meta name="og:image" content="./image.png">
            <body><meta property="og:description" content="ignore">"""),
            ("The & title", "Excerpt", "./image.png"))
        self.assertEqual(lp.metadata(b"<title>A &amp; B</title>"), ("A & B", "", ""))
        title, description, _ = lp.metadata(('<meta name="twitter:title" content="\u202e' + "x"*500 +
            '"><meta property="og:description" content="' + "y"*500 + '">').encode())
        self.assertEqual((title, description), ("x"*180, "y"*320))

    def test_only_public_https_domains(self):
        for bad in ("http://example.com", "file:///tmp/x", "https://localhost", "https://internal.local",
                    "https://x.internal", "https://127.1", "https://[::1]", "https://0x7f000001", "https://2130706433",
                    "https://169.254.169.254", "https://example.com:444", "https://a:b@example.com",
                    "https://@example.com", "https://example.com\\@host.co", URL + "?access_token=x",
                    URL + "?%6bey=secret", URL + "\n", URL + "x"*2048):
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
                         Response(b"<svg/>", "image/svg+xml"), Response(b"bad", "image/jpeg")):
            with patch.object(aiohttp.ClientSession, "get", side_effect=[
                Response(b'<title>Site</title><meta name="og:image" content="/pic">'), response
            ]) as get:
                self.assertEqual(await lp.fetch(lp.checked(URL)), dict(title="Site", description="", image=""))
                self.assertEqual(get.call_count, 2)

    async def test_mime_redirect_and_size_limits(self):
        for response in (Response(status=302, Location="https://127.0.0.1/path"),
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

        async def fetch(url):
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
        async def hang(url):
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
            self.assertNotIn(lp.checked(URL + "0"), self.service.cache)
            self.service.cache[lp.checked(URL)] = (0, META)
            await self.request()
            await self.drain()
            self.assertEqual(lookup.await_count, 66)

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

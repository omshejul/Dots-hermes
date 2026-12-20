import unittest
from unittest.mock import Mock, call, patch

import map_links as maps

SHORT = "https://maps.app.goo.gl/Abc123XY?g_st=ac"
TARGET = "https://www.google.com/maps/dir/12.34,56.78/Elm+Park/data=!4m2!4m1!3e3?skid=discard"


def response(status, location=None):
    return Mock(status=status, getheader=Mock(return_value=location))


@patch.object(maps, "HTTPSConnection")
class MapLinks(unittest.TestCase):
    def test_phone_share_without_tracking_or_fetching_target(self, connection):
        client = connection.return_value
        client.getresponse.return_value = response(302, TARGET)
        self.assertEqual(maps.read_maps_link(SHORT), dict(kind="directions", origin="12.34,56.78",
            destination="Elm Park", waypoints=[], travel_mode_hint="transit"))
        connection.assert_called_once_with("maps.app.goo.gl", timeout=4)
        client.request.assert_called_once_with("HEAD", "/Abc123XY")
        client.close.assert_called_once()

    def test_head_unavailable_tries_get_once(self, connection):
        client = connection.return_value
        client.getresponse.side_effect = [response(405), response(307, TARGET)]
        self.assertEqual(maps.read_maps_link("https://goo.gl/maps/XYZ789")["destination"], "Elm Park")
        self.assertEqual(client.request.call_args_list, [call("HEAD", "/maps/XYZ789"), call("GET", "/maps/XYZ789")])
        self.assertEqual(client.close.call_count, 2)

    def test_timeouts_and_denials_are_bounded(self, connection):
        client = connection.return_value
        client.getresponse.side_effect = [TimeoutError(), TimeoutError(), response(403)]
        self.assertIn("error", maps.read_maps_link(SHORT))
        self.assertEqual(client.request.call_count, 2)
        self.assertIn("error", maps.read_maps_link(SHORT))
        self.assertEqual(client.request.call_count, 3)

    def test_other_origins_and_malformed_urls_never_contacted(self, connection):
        for url in ("http://maps.app.goo.gl/Abc123", "https://maps.app.goo.gl.evil.example/Abc123",
                    "https://maps.app.goo.gl@other.example/Abc123", "https://goo.gl/other/123456",
                    "https://maps.app.goo.gl:80/Abc123", "https://maps.app.goo.gl/a/../Abc123",
                    "https://maps.app.goo.gl/Abc123\n/x", "https://[", "https://www.google.com/url?q=home"):
            self.assertIn("error", maps.read_maps_link(url))
        connection.assert_not_called()

    def test_invalid_redirects_are_not_followed(self, connection):
        for url in (None, "https://other.example/maps/place/Test", "https://127.0.0.1/maps/place/Test",
                    SHORT, "http://www.google.com/maps/place/Test", "https://accounts.google.com/login"):
            connection.reset_mock()
            connection.return_value.getresponse.return_value = response(302, url)
            self.assertIn("error", maps.read_maps_link(SHORT))
            connection.assert_called_once_with("maps.app.goo.gl", timeout=4)

    def test_full_links_and_missing_origin(self, connection):
        url = "https://www.google.com/maps/dir/?api=1&destination=Town+Centre&waypoints=A%7CB&travelmode=walking"
        self.assertEqual(maps.read_maps_link(url), dict(kind="directions", origin=None,
            destination="Town Centre", waypoints=["A", "B"], travel_mode="walking"))
        info = maps.read_maps_link("https://www.google.com/maps/dir//Library/Market/@12,14,17z/data=!1m4")
        self.assertIsNone(info["origin"])
        self.assertEqual(info["waypoints"], ["Library"])
        self.assertEqual(info["destination"], "Market")
        self.assertIn("error", maps.read_maps_link("https://www.google.com/maps/dir/From/"))
        self.assertEqual(maps.read_maps_link("https://www.google.com/maps/place/Caf%C3%A9+One/@0,0,5z"),
                         {"kind": "place", "place": "Café One"})
        self.assertEqual(maps.read_maps_link("https://maps.google.com/?q=Tower")["place"], "Tower")
        connection.assert_not_called()

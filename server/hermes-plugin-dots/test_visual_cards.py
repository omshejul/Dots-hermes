"""Synthetic model replies exercise the same static document used for history and export."""
import unittest
from xml.etree import ElementTree

from . import initiative
from .adapter import MAX_MESSAGE_LENGTH, _notification_card, _search_text


def card(source, **kwargs):
    return initiative.render_card(source, MAX_MESSAGE_LENGTH, **kwargs)


ESTIMATE = """~~~menaka-estimate
Study nook estimate
Desk and drawers | ₹18,500
Wall shelves | ₹6,200
Task lighting | ₹2,300
Installation | ₹3,000
Total | ₹30,000
~~~"""
PLAN = """~~~menaka-timeline jaipur
Jaipur before lunch
7:30 am | Hawa Mahal | Photos before the crowds
8:15 am | Breakfast | Kachori and chai
9:30 am | Jantar Mantar | Allow 45 minutes
10:30 am | City Palace | Walk over from next door
~~~"""
COMPARE = """~~~menaka-compare train,taxi
Pune to Mumbai
Train | Cab
Journey | 3 h 15 m | 3 h 40 m
For two | ₹1,200 | ₹3,600
Drop-off | Dadar | At the door
I’d take the train. It saves you ₹2,400 and 25 minutes.
~~~"""


class Cards(unittest.TestCase):
    def test_one_complete_display_only_estimate(self):
        result = card(ESTIMATE)
        self.assertTrue(result.startswith("```html-preview\n<!doctype html>"))
        self.assertEqual(result.count("```"), 2)
        self.assertTrue(result.endswith("</html>\n```"))
        self.assertNotIn("<svg", result)
        self.assertIn("₹18,500", result)
        self.assertIn("₹30,000", result)
        self.assertIn("var(--accent)", result)
        self.assertNotIn("menaka-estimate", result)
        self.assertTrue(_notification_card(dict(type="message", role="agent", chat="owner",
                                               text=result, final=True), "owner"))
        self.assertEqual(result, card(result))
        self.assertIn("<svg", card(ESTIMATE.replace("estimate\nStudy", "estimate desk\nStudy")))

    def test_illustrations_are_static_and_local(self):
        for name, src in initiative._ART.items():
            with self.subTest(name):
                root = ElementTree.fromstring(src)
                for node in root.iter():
                    self.assertIn(node.tag, ("svg","g","defs","use","circle","path","rect","ellipse","linearGradient","stop"))
                    self.assertFalse(any(k.startswith("on") for k in node.attrib))
                    self.assertTrue(node.attrib.get("href", "#").startswith("#"))

    def test_timeline_keeps_caption_sources_search_and_optional_note(self):
        result = card("Bring water.\n\n" + PLAN.replace(" | Kachori and chai", "") + "\n\nSource name")
        self.assertTrue(result.startswith("Bring water.\n\n```html-preview"))
        self.assertTrue(result.endswith("\n```\n\nSource name"))
        self.assertEqual(result.count('class="stop"'), 4)
        self.assertIn("<svg", result)
        visible = _search_text(dict(type="message", role="agent", id="test", text=result))
        self.assertIn("Hawa Mahal", visible)
        self.assertNotIn("stroke-width", visible)

    def test_index_and_postcard_keep_the_same_data_and_search_text(self):
        template = """~~~menaka-index
A weekend
Food | Tea & cake
Museum | Studio | 4 pm
~~~"""
        plain = card(template)
        illustrated = card(template.replace("menaka-index", "menaka-index postcard"))
        self.assertNotIn("<svg", plain)
        self.assertIn('class="art scene"', illustrated)
        self.assertIn('class="lid postcard"', illustrated)
        self.assertEqual(plain.split('<h1>')[1], illustrated.split('<h1>')[1])
        for text in (plain, illustrated):
            self.assertIn("Tea &amp; cake", text)
            self.assertIn("<aside>4 pm</aside>", text)
            self.assertNotIn("stop:before", text)
            self.assertEqual(_search_text(dict(type="message", role="agent", id="test", text=text)),
                             "A weekend Food Tea & cake Museum Studio 4 pm")
            self.assertLessEqual(len(text), MAX_MESSAGE_LENGTH)
        self.assertEqual(card(template[:-3], streaming=True), "…")
        self.assertNotIn("html-preview", card(template.replace("4 pm", "4 pm | extra")))
        self.assertIn("art scene", card(COMPARE.replace("train,taxi", "postcard")))

    def test_compare_keeps_both_columns_and_optional_advice(self):
        value = card(COMPARE)
        self.assertEqual(value.count("<svg"), 2)
        self.assertIn("<td>₹1,200</td><td>₹3,600</td>", value)
        self.assertIn("₹2,400", value)
        self.assertIn("₹3,600", card(COMPARE.split("I’d")[0] + "~~~"))
        self.assertNotIn("<svg", card(COMPARE.replace(" train,taxi", "")))

    def test_inert_content_and_unrecognized_artwork(self):
        data = ESTIMATE.replace("estimate\nStudy", 'estimate <script>\nStudy').replace(
            "Wall shelves", "आकार & <script>alert('x')</script> `A`")
        result = card(data)
        self.assertIn("आकार &amp; &lt;script&gt;", result)
        self.assertNotIn("<svg", result)
        self.assertNotRegex(result, r"<(?:script|button|a |input|iframe|img|form)")

    def test_no_render_for_incomplete_quoted_or_literal_examples(self):
        for source in (ESTIMATE[:-3], ESTIMATE[:-3] + "```", "    " + PLAN,
                       "> " + PLAN.replace("\n", "\n> "), "````text\n" + COMPARE + "\n````",
                       "```html-preview\n<b>Existing</b>\n```", "Ordinary text"):
            self.assertEqual(card(source), source)
        self.assertEqual(card(PLAN[:-3], streaming=True), "…")

    def test_bad_shape_and_oversize_keep_original_cells(self):
        for source in (ESTIMATE.replace("Wall shelves", "Wrong | columns"),
                       PLAN.replace("Breakfast", "Breakfast | Extra"),
                       COMPARE.replace(" | Cab", ""), PLAN.replace("Breakfast", "आ"*6100)):
            result = card(source)
            self.assertNotIn("html-preview", result)
            self.assertIn(source.split("\n", 1)[1].rsplit("\n", 1)[0], result)
        self.assertIn("Total | ₹30,000", initiative.render_card(ESTIMATE, len(ESTIMATE)))

    def test_tickets_only_through_verified_path(self):
        fake = "~~~menaka-ticket\nShow\nSeat | 5\n~~~"
        self.assertEqual(card(fake), fake)
        fields = dict(title="Jazz in the Garden", venue="Empress Garden, Pune",
                      starts_at="2030-01-05T19:30+05:30", seats="12 & 13", row="G",
                      gates_open="6:45 pm", illustration="music")
        stamp = initiative.datetime.fromisoformat(fields["starts_at"]).timestamp()
        text, until = initiative.ticket_card(fields, stamp)
        self.assertIn("<svg", text)
        self.assertIn("12 &amp; 13", text)
        self.assertIn("6:45 pm", text)
        self.assertIn("Row</aside>G", text)
        self.assertEqual(until, int(stamp+21600)*1000)
        self.assertNotIn("<svg", initiative.ticket_card(dict(fields, illustration="minimal"), stamp)[0])
        for bad in (dict(row="1234567"), dict(gates_open="www.test"), dict(illustration="<img>")):
            with self.assertRaises(ValueError):
                initiative.ticket_card(dict(fields, **bad), stamp)

package app.dotshermes.ui.chat

import org.junit.Assert.*
import org.junit.Test

class CardTextTest {
    @Test fun plainAndIllustratedCardsCopyJustTheReadableRows() {
        val body = """<h1>Field notes</h1><div class="stops"><aside>Food</aside><div class="stop">Chai &amp; toast</div><aside>Art</aside><div class="stop"><strong>चित्र</strong><aside>At 4 pm</aside></div></div>"""
        val text = "Private intro\n\n~~~html-preview\n<style>.a{}</style><svg aria-hidden='true'><title>Skyline</title></svg>$body\n~~~\n\nPrivate footer"
        assertEquals("*Field notes*\n\n*Food*  Chai & toast\n*Art*  चित्र\n  At 4 pm", whatsAppText(text))
    }

    @Test fun estimateKeepsBothAmountsAndTotal() {
        val text = cardWhatsAppText("""<h1>Office</h1><div class="line"><div>Desk</div><data>₹1,000</data></div><div class="line"><div>Chair</div><data>₹800</data></div><div class="line sum"><div>Total</div><data>₹1,800</data></div>""")
        assertEquals("*Office*\n\n*Desk*  ₹1,000\n*Chair*  ₹800\n\n*Total*  ₹1,800", text)
    }

    @Test fun comparisonKeepsPricesWithOptionsAndAdvice() {
        val text = cardWhatsAppText("""<h1>Journey</h1><table><thead><tr><th></th><th>Train</th><th>Cab</th></tr></thead><tbody><tr><th><aside>Time</aside></th><td>3 h</td><td>4 h</td></tr><tr><th>Price</th><td>₹501</td><td>₹901</td></tr></tbody></table><div class="take">Take the train.</div>""")
        assertEquals("*Journey*\n\n*Train*\nTime  3 h\nPrice  ₹501\n\n*Cab*\nTime  4 h\nPrice  ₹901\n\nTake the train.", text)
    }

    @Test fun ticketsRetainTheirVenueDateTimeAndAllFacts() {
        val text = cardWhatsAppText("""<h1>Music</h1><address>Park</address><div class="when"><time>12 Apr</time><time>5 pm IST</time></div><div class="facts"><div><aside>Row</aside>A</div><div><aside>Seats</aside>1 &amp; 2</div></div>""")
        for (part in listOf("*Music*", "Park", "12 Apr  5 pm IST", "*Row*  A", "*Seats*  1 & 2")) assertTrue(text, part in text)
    }

    @Test fun noRawHtmlOrPrivateFallbackForEmptyCards() {
        assertEquals("", whatsAppText("~~~html\n<script>oops()</script><svg></svg><span hidden>hidden</span>\n~~~"))
        assertEquals("Keep\n• A\n• B", cardWhatsAppText("<p>Keep</p><ul><li>A</li><li>B</li></ul>"))
    }
}

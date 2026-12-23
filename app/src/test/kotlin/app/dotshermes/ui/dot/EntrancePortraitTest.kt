package app.dotshermes.ui.dot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EntrancePortraitTest {
    @Test fun launchesAreDistinctAndSettleBeforeTheEnd() {
        assertEquals(8, (0..7).map { entrancePose(it, .42f) }.distinct().size)
        for (variant in 0..7) {
            val end = entrancePose(variant, 1f)
            assertEquals(entrancePose(variant, .97f), end)
            assertEquals(0f, end.blink)
            assertEquals(0f, end.wink)
            assertTrue(end.smile > 0f)
        }
    }

    @Test fun winkLeavesTheOtherEyeOpenAndSleepStartsWithBothClosed() {
        val wink = entrancePose(1, .3f)
        assertEquals(0f, wink.blink)
        assertEquals(1f, wink.wink)
        assertEquals(1f, entrancePose(2, 0f).blink)
        assertEquals(1f, entrancePose(0, .33f).blink)
    }

    @Test fun settingsPeeksBlinksAndReturnsToItsInitialSmile() {
        fun at(ms: Int) = entrancePose(8, ms / 1650f)
        assertEquals(-19f, at(394).gazeX)
        assertEquals(1f, at(505).blink)
        assertEquals(.94f, at(865).smile)
        assertEquals(at(0), at(1600))
        assertEquals(at(0), at(1650))
    }
}

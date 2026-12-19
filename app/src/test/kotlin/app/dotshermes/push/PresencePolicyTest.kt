package app.dotshermes.push

import org.junit.Assert.*
import org.junit.Test

class PresencePolicyTest {
    @Test fun noTaskNoWake() = assertNull(nextCheck(0, 0, 100))
    @Test fun dueWhileUsingPhone() {
        assertEquals(500L, nextCheck(1500, 0, 1000))
        assertEquals(0L, nextCheck(1500, 0, 1600))
    }
    @Test fun repeatedUnlockAndClockChange() {
        assertEquals(119900L, nextCheck(100, 200, 300))
        assertEquals(0L, nextCheck(100, 200, 150))
        assertEquals(0L, nextCheck(100, 200, 120200))
    }
    @Test fun disconnectedPhoneStopsAfterServerFallback() {
        assertEquals(0L, nextCheck(100, 0, 1_800_099))
        assertNull(nextCheck(100, 0, 1_800_100))
    }
    @Test fun requestOnlyMissingAccess() {
        assertEquals(Access.entries.toList(), missingAccess(false, false, false))
        assertEquals(listOf(Access.BATTERY), missingAccess(true, true, false))
        assertEquals(listOf(Access.ALERTS), missingAccess(false, true, true))
        assertTrue(missingAccess(true, true, true).isEmpty())
    }
}

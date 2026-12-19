package app.dotshermes.push

import org.junit.Assert.*
import org.junit.Test

class PresencePolicyTest {
    @Test fun personalCheckTiming() {
        assertNull(careDelay(0, 14_399_999))
        assertEquals(900_000L, careDelay(0, 14_400_000))
        assertEquals(90_000L, careDelay(14, Long.MAX_VALUE))
        for (hour in listOf(4, 8, 21, 23)) assertNull(careDelay(hour, Long.MAX_VALUE))
    }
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
    @Test fun newDueTimeDoesNotInheritPreviousCooldown() {
        assertEquals(0L, nextCheck(2000, 1000, 2000))
        assertEquals(500L, nextCheck(2000, 1000, 1500))
    }
    @Test fun offlineWorkRechecksLatestDueTime() {
        fun run(due: Long) = canRunCheck(due, 2_000_000, true, false, true)
        assertFalse(run(0))
        assertFalse(run(200_000))
        assertFalse(run(2_000_001))
        assertTrue(run(2_000_000))
    }
    @Test fun delayedCheckRespectsLockPauseAndNotificationAccess() {
        assertFalse(canRunCheck(100, 101, false, true, true))
        assertFalse(canRunCheck(100, 101, true, false, false))
        assertTrue(canRunCheck(100, 101, true, true, false))
    }
    @Test fun requestOnlyMissingAccess() {
        assertEquals(Access.entries.toList(), missingAccess(false, false, false))
        assertEquals(listOf(Access.BATTERY), missingAccess(true, true, false))
        assertEquals(listOf(Access.ALERTS), missingAccess(false, true, true))
        assertTrue(missingAccess(true, true, true).isEmpty())
    }
}

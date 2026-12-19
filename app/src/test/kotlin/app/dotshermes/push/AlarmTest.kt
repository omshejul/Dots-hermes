package app.dotshermes.push

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
class AlarmTest {
    @Test fun offlineRecoveryRespectsGraceAndDismissal() {
        val c = RuntimeEnvironment.getApplication()
        val now = System.currentTimeMillis()/1000*1000
        val yesterday = now - 86400000L - 300000
        val old = Ring("alarm-77-${yesterday/1000}", "test", "Keys", "", yesterday, period=1)
        Alarms.deliver(c, old)
        val today = old.following(now-7200000L)!!
        assertEquals(today, Alarms.current.value)
        Alarms.action(c, today.id, today.at, "stop")
        Alarms.deliver(c, old)
        assertNull(Alarms.current.value)
        val late = yesterday - 10800000
        Alarms.deliver(c, old.copy(id="alarm-78-${late/1000}", at=late))
        assertNull(Alarms.current.value)
    }
    @Test fun snoozeSurvivesDuplicateAndStop() {
        val c = RuntimeEnvironment.getApplication()
        val now = System.currentTimeMillis()
        val r = Ring("a","test","Keys","Pick them up",now,local=true)
        Alarms.deliver(c,r)
        assertEquals(r,Alarms.current.value)
        Alarms.action(c,r.id,now,"snooze")
        Alarms.deliver(c,r)
        assertNull(Alarms.current.value)
        val raw = c.getSharedPreferences("menaka_alarms",0).getString("ring:a",null)!!
        val later = Ring.decode(raw)
        assertTrue(later.at-now in 540000L..541000L)
        Alarms.action(c,r.id,now,"stop")
        assertEquals(raw,c.getSharedPreferences("menaka_alarms",0).getString("ring:a",null))
        Alarms.action(c,r.id,later.at,"stop")
        Alarms.deliver(c,r)
        assertNull(Alarms.current.value)
    }
    @Test fun cancelledAlarmStaysCancelled() {
        val c = RuntimeEnvironment.getApplication()
        val r = Ring("b","test","Keys","",System.currentTimeMillis()+60000)
        Alarms.sync(c,"test",listOf(r))
        Alarms.sync(c,"test",emptyList())
        Alarms.deliver(c,r.copy(at=0))
        assertNull(Alarms.current.value)
        assertNull(alarmChoice(.3f))
    }

    @Test fun dailyContinuesOfflineAfterStopAndSnooze() {
        androidx.work.WorkManager.initialize(RuntimeEnvironment.getApplication(), androidx.work.Configuration.Builder().build())
        val c = RuntimeEnvironment.getApplication()
        val now = System.currentTimeMillis()/1000*1000
        val ring = Ring("alarm-pills-"+now/1000,"test","Tablets","",now,period=1)
        val tomorrow = ring.following(now)!!
        assertEquals(now+86400000L,tomorrow.at)
        assertEquals(now+604800000L,ring.copy(period=7).following(now)!!.at)
        Alarms.sync(c,"test",listOf(ring))
        Alarms.action(c,ring.id,now,"snooze")
        val store = c.getSharedPreferences("menaka_alarms",0)
        val later = Ring.decode(store.getString("ring:"+ring.id,null)!!)
        assertEquals(tomorrow,later.following(now))
        Alarms.action(c,ring.id,later.at,"stop")
        Alarms.sync(c,"test",listOf(ring))
        assertNull(Alarms.current.value)
        assertEquals(tomorrow,Ring.decode(store.getString("ring:"+tomorrow.id,null)!!))
        Alarms.sync(c,"test",emptyList())
        assertFalse(store.contains("ring:"+tomorrow.id))
    }
}

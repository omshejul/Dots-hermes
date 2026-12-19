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
}

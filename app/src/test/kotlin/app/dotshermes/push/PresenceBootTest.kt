package app.dotshermes.push

import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PresenceBootTest {
    @Test fun personalChecksDefaultOnAndRespectSavedChoice() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("reminders", 0)
        assertTrue(PersonalCheck.enabled(prefs))
        assertFalse(PresenceService.enabled(app))
        for (choice in listOf(false, true)) {
            prefs.edit().putBoolean("personal", choice).commit()
            assertEquals(choice, PersonalCheck.enabled(app.getSharedPreferences("reminders", 0)))
        }
    }

    @Test fun bootAndUpgradeRespectConsentAndPause() {
        val app = RuntimeEnvironment.getApplication()
        val boot = PresenceBoot()
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        boot.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(shadowOf(app).nextStartedService)
        PresenceService.enable(app, true)
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            boot.onReceive(app, Intent(action))
            assertEquals(PresenceService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
        }
        PresenceService.enable(app, false)
        boot.onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun noBackgroundServiceWhenAlertsAreBlocked() {
        val app = RuntimeEnvironment.getApplication()
        PresenceService.enable(app, true)
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        assertFalse(PresenceService.ensure(app))
        assertNull(shadowOf(app).nextStartedService)
    }
}

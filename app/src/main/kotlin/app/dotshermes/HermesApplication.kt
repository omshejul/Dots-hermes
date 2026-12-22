package app.dotshermes

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.dotshermes.push.Notifications
import app.dotshermes.update.UpdateNotifications
import app.dotshermes.update.UpdateWorker
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging

/**
 * Point d'entrée du processus, y compris quand FCM le réveille en arrière-plan sans activité :
 * on y prépare le conteneur, le canal de notifications, la présence et le jeton push.
 */
class HermesApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppContainer.init(this)
        Notifications.createChannel(this)
        UpdateNotifications.createChannel(this)
        UpdateWorker.schedule(this)
        app.dotshermes.push.ReminderHints.register(this)

        // Premier plan = au moins une activité visible. Le gateway ne pousse que quand l'app est cachée.
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = onVisibility(true)
            override fun onStop(owner: LifecycleOwner) = onVisibility(false)
        })

        // Construite sans google-services.json, l'app n'a pas Firebase : tout marche, sans push.
        if (FirebaseApp.getApps(this).isNotEmpty()) {
            FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                AppContainer.chatRepository.setPushToken(token)
            }
        }
    }

    private fun onVisibility(foreground: Boolean) {
        if (!foreground) {
            // Some launchers close an activity if its alias changes while it's on screen.
            try {
                LauncherIcon.sync(this, AppContainer.agents.activeAppearance.value.palette.id)
            } catch (e: RuntimeException) {
                android.util.Log.w("Menaka", "Launcher update deferred", e)
            }
            try {
                app.dotshermes.widget.TaskWidget.render(this, onlyIfThemeChanged = true)
            } catch (e: RuntimeException) {
                android.util.Log.w("Menaka", "Widget update deferred", e)
            }
        }
        AppContainer.inForeground = foreground
        AppContainer.chatRepository.setForeground(foreground)
        if (foreground) {
            app.dotshermes.device.MotionSignals.refresh(this)
            app.dotshermes.push.QuietReminders.recheck(this)
            app.dotshermes.push.ReminderHints.check(this)
            android.view.Choreographer.getInstance().postFrameCallback {
                android.os.Handler(mainLooper).post {
                    if (AppContainer.inForeground) {
                        AppContainer.checkOnOpen()
                        app.dotshermes.widget.TaskWidget.refresh(this)
                    }
                }
            }
        }
    }
}

package app.dotshermes.voice

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.view.Display
import android.view.WindowInsets
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.dotshermes.R
import java.util.UUID

// A static app may never produce another image after a busy socket rejects a send.
// Retain only that frame and drop it on every content or lifecycle transition.
internal class FrameDelivery(private val main: Handler, private val send: (ByteArray) -> Boolean) {
    private var pending: ByteArray? = null
    private val retry = Runnable { pending?.let(::submit) }

    fun submit(bytes: ByteArray) {
        clear()
        if (!send(bytes)) {
            pending = bytes
            main.postDelayed(retry, 1000)
        }
    }

    fun clear() {
        main.removeCallbacks(retry)
        pending = null
    }
}

/** All state transitions and callbacks run on the main thread. A new grant owns one display. */
internal class ScreenProjection(
    private val activity: VoiceCallActivity,
    private val onFrame: (ByteArray) -> Boolean,
    private val onContentChanged: (CaptureState) -> Unit,
    private val onStopped: (String?) -> Unit,
    private val onStarted: () -> Unit = {},
) {
    private val manager get() = activity.getSystemService(MediaProjectionManager::class.java)
    private var current: Capture? = null
    private var inCall = true
    val isActive get() = current != null
    val contentBounds: Rect? get() = current?.bounds?.let { Rect(it) }
    var overlayMask: () -> Region? = { null }

    fun requestIntent(): Intent = manager.createScreenCaptureIntent()

    // The one-app picker can open the chosen app before returning a grant.
    // Establish microphone access while the call is still visible.
    fun prepare(choose: () -> Unit) {
        if (isActive) return
        if (ScreenShareService.pending != null) return onStopped("Another share is starting")
        val capture = Capture()
        current = capture
        ScreenShareService.pending = ShareStart(capture.id, { service ->
            capture.attach(service)
            choose()
        }, { capture.finish(FAILED) })
        try {
            ContextCompat.startForegroundService(activity, Intent(activity, ScreenShareService::class.java)
                .setAction(capture.id))
        } catch (_: Exception) {
            capture.finish(FAILED)
        }
    }

    // A grant is never saved or reused on service restart.
    fun start(data: Intent) { current?.start(data) }

    fun setInCall(visible: Boolean) {
        if (visible == inCall) return
        inCall = visible
        current?.refresh()
    }

    fun stop() { current?.finish(null) }

    fun updateStatus(text: String) { current?.updateStatus(text) }

    private inner class Capture : MediaProjection.Callback(), DisplayManager.DisplayListener {
        val id = UUID.randomUUID().toString()
        private val main = Handler(Looper.getMainLooper())
        private val delivery = FrameDelivery(main, onFrame)
        private val displays = activity.getSystemService(DisplayManager::class.java)
        private var service: ScreenShareService? = null
        private var projection: MediaProjection? = null
        private var display: VirtualDisplay? = null
        private var thread: HandlerThread? = null
        private var pump: ScreenFrames? = null
        private var visible = true
        private var width = 0
        private var height = 0
        var bounds: Rect? = null

        fun attach(host: ScreenShareService) {
            service = host
            host.end = { finish(null) }
        }

        fun updateStatus(text: String) {
            if (projection != null) service?.updateStatus(text)
        }

        private fun invalidate(state: CaptureState = CaptureState.Waiting) {
            delivery.clear()
            onContentChanged(state)
        }

        fun start(data: Intent) {
            if (projection != null) return
            try {
                requireNotNull(service).share(id)
                val source = requireNotNull(manager.getMediaProjection(Activity.RESULT_OK, data))
                projection = source
                source.registerCallback(this, main)
                val full = displayBounds()
                width = full.width()
                height = full.height()
                val size = projectionSize(width, height)
                display = requireNotNull(source.createVirtualDisplay("Menaka", size.x, size.y,
                    activity.resources.configuration.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    null, null, main))
                thread = HandlerThread("Menaka screen", android.os.Process.THREAD_PRIORITY_BACKGROUND).also { it.start() }
                displays.registerDisplayListener(this, main)
                refresh()
            } catch (_: Exception) {
                finish(FAILED)
            }
            if (current === this) onStarted()
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            if (visible != isVisible) {
                visible = isVisible
                refresh()
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (this.width == width && this.height == height) return
            this.width = width
            this.height = height
            refresh()
        }

        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || current !== this) return
            val full = displayBounds()
            if (Build.VERSION.SDK_INT < 34 && (width != full.width() || height != full.height()))
                onCapturedContentResize(full.width(), full.height())
        }

        @Suppress("DEPRECATION")
        private fun displayBounds(): Rect {
            if (Build.VERSION.SDK_INT >= 30) return activity.windowManager.maximumWindowMetrics.bounds
            val size = Point()
            activity.windowManager.defaultDisplay.getRealSize(size)
            return Rect(0, 0, size.x, size.y)
        }

        private fun region(): Rect? {
            val full = displayBounds()
            if (width == full.width() && height == full.height()) return full
            if (Build.VERSION.SDK_INT < 34) return null
            val insets = activity.windowManager.maximumWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val app = Rect(full.left + insets.left, full.top + insets.top,
                full.right - insets.right, full.bottom - insets.bottom)
            return app.takeIf { width == it.width() && height == it.height() }
        }

        fun refresh() {
            val output = display ?: return
            if (current !== this) return
            try {
                pump?.close()
                pump = null
                bounds = null
                invalidate(when {
                    inCall -> CaptureState.Paused
                    !visible -> CaptureState.Hidden
                    else -> CaptureState.Waiting
                })
                if (current !== this) return
                if (width <= 0 || height <= 0) {
                    output.surface = null
                    return
                }
                // Keep a surface attached so Android can report when a hidden shared
                // app reappears. No image is read while hidden or on the call screen.
                val sharing = visible && !inCall
                val region = if (sharing) runCatching { region() }.getOrNull() else null
                bounds = region
                val size = projectionSize(width, height)
                output.resize(size.x, size.y, activity.resources.configuration.densityDpi)
                val worker = Handler(requireNotNull(thread).looper)
                val reader = ImageReader.newInstance(size.x, size.y, PixelFormat.RGBA_8888, 3)
                // Never reuse an image across a pause, resize, stop, or change in visibility.
                val frames = ScreenFrames(worker, reader, region, overlayMask, { from, state ->
                    main.post { if (current === this && pump === from) invalidate(state) }
                }) { from, bytes ->
                    main.post {
                        if (current === this && pump === from) {
                            if (bytes.isEmpty()) finish(FAILED)
                            else delivery.submit(bytes)
                        }
                    }
                }
                pump = frames
                output.surface = reader.surface
                if (sharing) worker.post(frames)
            } catch (_: Exception) {
                finish(FAILED)
            }
        }

        override fun onStop() = finish(null)

        fun finish(reason: String?) {
            if (current !== this) return
            current = null
            if (ScreenShareService.pending?.id == id) ScreenShareService.pending = null
            runCatching { displays.unregisterDisplayListener(this) }
            runCatching { display?.release() }
            pump?.close()
            thread?.quitSafely()
            runCatching { projection?.unregisterCallback(this) }
            runCatching { projection?.stop() }
            service?.let {
                it.end = null
                it.stopForeground(Service.STOP_FOREGROUND_REMOVE)
                it.stopSelf()
            }
            invalidate()
            onStopped(reason)
        }
    }
}

private const val FAILED = "Couldn’t share the screen. Try sharing again."
internal class ShareStart(val id: String, val begin: (ScreenShareService) -> Unit, val fail: () -> Unit)

class ScreenShareService : Service() {
    companion object { internal var pending: ShareStart? = null }
    private var active: String? = null
    private var sharingNotice: NotificationCompat.Builder? = null
    internal var end: (() -> Unit)? = null
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val request = pending
        if (active != null && action == "stop-$active") {
            end?.invoke()
        } else if (request != null && action == request.id) {
            pending = null
            try {
                foreground(request.id, sharing = false)
                active = request.id
                request.begin(this)
            } catch (_: Exception) {
                request.fail()
                stopSelfResult(startId)
            }
        } else if (end == null) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    internal fun share(id: String) {
        check(active == id)
        foreground(id, sharing = true)
    }

    internal fun updateStatus(text: String) {
        val notification = sharingNotice ?: return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(710, notification.setContentTitle(text).build())
        }
    }

    private fun foreground(id: String, sharing: Boolean) {
        val channel = "screen-sharing"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "Screen sharing", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, VoiceCallActivity::class.java)
            .setAction("call-${id}")
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, ScreenShareService::class.java)
            .setAction("stop-${id}"), PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_stat_hermes).setContentTitle(
                if (sharing) "Waiting for a visible screen" else "In a call with Menaka")
            .setOnlyAlertOnce(true)
            .setContentText("Tap to return to your call").setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true).addAction(0, if (sharing) "Stop sharing" else "Cancel sharing", stop)
        sharingNotice = builder.takeIf { sharing }
        val notification = builder.build()
        if (Build.VERSION.SDK_INT >= 29) {
            val mic = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            val screen = if (sharing) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            startForeground(710, notification, mic or screen)
        } else startForeground(710, notification)
    }

    override fun onDestroy() {
        end?.invoke()
        super.onDestroy()
    }
}

package com.example.spinoverlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Foreground service that owns the overlay window and, optionally, the screen-capture
 * pipeline used for automatic tracking.
 *
 * Overlay: a [SpinningImageView] added through WindowManager with TYPE_APPLICATION_OVERLAY.
 * It is non-focusable, takes no touches outside its own bounds and, outside calibration mode,
 * is FLAG_NOT_TOUCHABLE so every touch goes to the app underneath.
 *
 * Auto-tracking (optional, started by the user after Android's own consent dialog):
 * a [ScreenCaptureSession] captures frames through MediaProjection and follows the character
 * the user selected. The overlay is then centred on the tracked position (plus a user offset).
 *
 * Everything here runs on the main thread, except bitmap decoding (single worker thread) and
 * the capture/tracking pipeline (its own HandlerThread inside [ScreenCaptureSession]).
 */
class OverlayService : Service(), ScreenCaptureSession.Listener {

    companion object {
        const val ACTION_START = "com.example.spinoverlay.action.START"
        const val ACTION_STOP = "com.example.spinoverlay.action.STOP"
        const val ACTION_TOGGLE = "com.example.spinoverlay.action.TOGGLE"
        const val ACTION_START_TRACKING = "com.example.spinoverlay.action.START_TRACKING"
        const val ACTION_STOP_TRACKING = "com.example.spinoverlay.action.STOP_TRACKING"
        const val ACTION_SELECT_TARGET = "com.example.spinoverlay.action.SELECT_TARGET"

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

        private const val CHANNEL_ID = "overlay_service"
        private const val NOTIFICATION_ID = 1001

        /** The overlay is drawn this far ahead of the measured position (capture latency). */
        private const val LATENCY_COMPENSATION_S = 0.07f
        private const val SNAPSHOT_DELAY_MS = 350L
        private const val SNAPSHOT_TIMEOUT_MS = 3500L
        private const val STALE_CHECK_MS = 500L
        private const val STALE_AFTER_MS = 1500L
        private const val STATUS_UI_INTERVAL_MS = 250L
        private const val LOSS_EVENTS_FOR_HINT = 3
        private const val LOSS_WINDOW_MS = 15_000L

        /** True while the service exists. Read/written on the main thread only. */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** True while a screen-capture session (auto-tracking) is active. */
        @Volatile
        var isTracking: Boolean = false
            private set

        @Volatile
        var trackingStatus: TrackingStatus = TrackingStatus.OFF
            private set

        /** Match score of the latest frame, 0..1. Real value from the tracker, never faked. */
        @Volatile
        var trackingConfidence: Float = 0f
            private set

        /** Set by the activity while it is visible, to refresh its Start/Stop button. */
        var stateListener: ((Boolean) -> Unit)? = null

        /** Set by the activity while it is visible, to refresh the tracking status line. */
        var trackingListener: (() -> Unit)? = null

        fun start(context: Context) {
            val intent = Intent(context, OverlayService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }

        /** [resultData] is the Intent returned by Android's screen-capture consent dialog. */
        fun startTracking(context: Context, resultCode: Int, resultData: Intent) {
            val intent = Intent(context, OverlayService::class.java)
                .setAction(ACTION_START_TRACKING)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopTracking(context: Context) {
            context.startService(
                Intent(context, OverlayService::class.java).setAction(ACTION_STOP_TRACKING)
            )
        }
    }

    private lateinit var repo: SettingsRepository
    private lateinit var windowManager: WindowManager
    private lateinit var displayManager: DisplayManager
    private lateinit var notificationManager: NotificationManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private var worker: ExecutorService? = null

    private var overlayView: SpinningImageView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var bitmap: Bitmap? = null
    private var lastSnapshot: SettingsRepository.Snapshot? = null

    private var screenW = 1
    private var screenH = 1

    private var destroyed = false
    private var dragging = false
    private var imageGeneration = 0
    private var notificationKey = -1

    private var downRawX = 0f
    private var downRawY = 0f
    private var startCenterX = 0f
    private var startCenterY = 0f

    // ---- auto-tracking state (main thread) -----------------------------------------------------

    private var projection: MediaProjection? = null
    private var session: ScreenCaptureSession? = null
    private var trackActive = false
    private var haveTrack = false
    private var selectionPending = false
    private var selectionActive = false
    private var staleHidden = false
    private var selection: TargetSelectionOverlay? = null
    private var sessionScreenW = 0
    private var sessionScreenH = 0

    /** Tracked target centre in screen pixels, before the user's offset is added. */
    private var trackBaseX = 0f
    private var trackBaseY = 0f

    private var lastSampleUptime = 0L
    private var lastStatusUiUptime = 0L
    private val lossTimes = LongArray(LOSS_EVENTS_FOR_HINT)
    private var lossCount = 0
    private var lossHintShown = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // The user stopped sharing from Android's own UI.
            if (trackActive) stopTracking()
        }
    }

    private val snapshotRunnable = Runnable {
        session?.requestSnapshot { frame -> onSnapshot(frame) }
    }

    private val snapshotTimeout = Runnable {
        session?.cancelSnapshot()
        endSelection()
        toast(R.string.toast_no_frames)
    }

    private val staleCheck = object : Runnable {
        override fun run() {
            if (!trackActive || destroyed) return
            val stale = haveTrack && SystemClock.uptimeMillis() - lastSampleUptime > STALE_AFTER_MS
            if (stale != staleHidden) {
                staleHidden = stale
                applyTrackedPosition()
            }
            mainHandler.postDelayed(this, STALE_CHECK_MS)
        }
    }

    // Must stay referenced in a field: SharedPreferences holds listeners weakly.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SettingsRepository.KEY_IMAGE_REVISION) loadImageAsync()
        if (!dragging) applySettings()
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (!dragging) applySettings()
        }
    }

    private val touchListener = View.OnTouchListener { _, event ->
        val lp = layoutParams ?: return@OnTouchListener false
        val view = overlayView ?: return@OnTouchListener false
        if (!repo.calibration) return@OnTouchListener false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                downRawX = event.rawX
                downRawY = event.rawY
                startCenterX = lp.x + lp.width / 2f
                startCenterY = lp.y + lp.height / 2f
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return@OnTouchListener false
                val cx = (startCenterX + event.rawX - downRawX).coerceIn(0f, screenW.toFloat())
                val cy = (startCenterY + event.rawY - downRawY).coerceIn(0f, screenH.toFloat())
                lp.x = (cx - lp.width / 2f).roundToInt()
                lp.y = (cy - lp.height / 2f).roundToInt()
                updateLayoutSafely(view, lp)
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    val cx = lp.x + lp.width / 2f
                    val cy = lp.y + lp.height / 2f
                    if (trackActive && haveTrack) {
                        // While tracking, dragging sets the offset from the tracked character.
                        repo.setTrackOffset(
                            (cx - trackBaseX) / screenW * 100f,
                            (cy - trackBaseY) / screenH * 100f
                        )
                    } else {
                        repo.setPosition(cx / screenW * 100f, cy / screenH * 100f)
                    }
                }
                true
            }
            else -> true
        }
    }

    // ---- lifecycle ---------------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        repo = SettingsRepository.getInstance(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        worker = Executors.newSingleThreadExecutor()
        createNotificationChannel()
        isRunning = true
        stateListener?.invoke(true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                if (overlayView == null) {
                    stopSelf()
                } else {
                    repo.visible = !repo.visible
                    applySettings()
                }
                return START_NOT_STICKY
            }
            ACTION_STOP_TRACKING -> {
                stopTracking()
                return START_NOT_STICKY
            }
            ACTION_SELECT_TARGET -> {
                beginSelection()
                return START_NOT_STICKY
            }
            ACTION_START_TRACKING -> {
                handleStartTracking(intent)
                return START_NOT_STICKY
            }
        }

        // ACTION_START (or a null intent): promote to foreground immediately, before anything
        // else, so the 5 second foreground-service deadline can never be missed.
        if (!ensureOverlayRunning(withProjection = false)) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation: the percentages stay the same, the pixel position is recomputed.
        if (!dragging) applySettings()
    }

    override fun onDestroy() {
        destroyed = true
        stopTracking()

        isRunning = false
        stateListener?.invoke(false)

        repo.unregisterListener(prefsListener)
        displayManager.unregisterDisplayListener(displayListener)
        mainHandler.removeCallbacksAndMessages(null)
        worker?.shutdownNow()
        worker = null

        overlayView?.let { view ->
            view.setOnTouchListener(null)
            view.setBitmap(null)
            try {
                windowManager.removeViewImmediate(view)
            } catch (e: IllegalArgumentException) {
                // View was already removed by the system.
            }
        }
        overlayView = null
        layoutParams = null

        bitmap?.recycle()
        bitmap = null

        super.onDestroy()
    }

    // ---- overlay window ----------------------------------------------------------------------

    /** Promotes to foreground, checks the permission and makes sure the overlay window exists. */
    private fun ensureOverlayRunning(withProjection: Boolean): Boolean {
        if (!startInForeground(withProjection)) return false
        if (!Settings.canDrawOverlays(this)) return false
        if (overlayView == null && !createOverlay()) return false
        return true
    }

    private fun createOverlay(): Boolean {
        readScreenSize()
        val snapshot = repo.snapshot()
        lastSnapshot = snapshot

        val lp = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            baseFlags(),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "SpinOverlay"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        fillLayout(lp, snapshot)

        val view = SpinningImageView(this)
        view.setOnTouchListener(touchListener)
        applyViewSettings(view, snapshot)

        try {
            windowManager.addView(view, lp)
        } catch (e: RuntimeException) {
            // BadTokenException / SecurityException: permission revoked or window refused.
            return false
        }

        overlayView = view
        layoutParams = lp

        repo.registerListener(prefsListener)
        displayManager.registerDisplayListener(displayListener, mainHandler)

        loadImageAsync()
        updateNotificationIfNeeded(snapshot.visible)
        return true
    }

    private fun baseFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

    private fun centerX(s: SettingsRepository.Snapshot): Float =
        if (trackActive && haveTrack) {
            trackBaseX + s.trackOffsetXPercent / 100f * screenW
        } else {
            s.posXPercent / 100f * screenW
        }

    private fun centerY(s: SettingsRepository.Snapshot): Float =
        if (trackActive && haveTrack) {
            trackBaseY + s.trackOffsetYPercent / 100f * screenH
        } else {
            s.posYPercent / 100f * screenH
        }

    /** Computes window size, pixel position and touch flags from the settings. */
    private fun fillLayout(lp: WindowManager.LayoutParams, s: SettingsRepository.Snapshot) {
        val side = s.sizePercent / 100f * min(screenW, screenH)
        val window = max(1, (side * SpinningImageView.WINDOW_FACTOR).roundToInt())
        lp.width = window
        lp.height = window
        lp.x = (centerX(s) - window / 2f).roundToInt()
        lp.y = (centerY(s) - window / 2f).roundToInt()

        var flags = baseFlags()
        if (!s.calibration) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        lp.flags = flags
    }

    private fun hiddenByTracking(): Boolean =
        trackActive && (selectionActive || staleHidden || trackingStatus == TrackingStatus.LOST)

    private fun applyViewSettings(view: SpinningImageView, s: SettingsRepository.Snapshot) {
        view.setSpinSpeed(s.spinDegPerSec)
        view.setOpacityPercent(s.opacityPercent)
        view.setBobbing(s.bobbing)
        view.setCalibrationMode(s.calibration)
        view.visibility = if (s.visible && !hiddenByTracking()) View.VISIBLE else View.GONE
    }

    private fun applySettings() {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        if (destroyed) return

        readScreenSize()
        if (trackActive && (screenW != sessionScreenW || screenH != sessionScreenH)) {
            onScreenGeometryChanged()
        }

        val snapshot = repo.snapshot()
        lastSnapshot = snapshot
        fillLayout(lp, snapshot)
        applyViewSettings(view, snapshot)
        updateLayoutSafely(view, lp)
        updateNotificationIfNeeded(snapshot.visible)
    }

    /** Light update used for every tracker sample: only moves the window when needed. */
    private fun applyTrackedPosition() {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        val s = lastSnapshot ?: return
        if (dragging || destroyed) return

        var moved = false
        if (trackActive && haveTrack) {
            val x = (centerX(s) - lp.width / 2f).roundToInt()
            val y = (centerY(s) - lp.height / 2f).roundToInt()
            if (x != lp.x || y != lp.y) {
                lp.x = x
                lp.y = y
                moved = true
            }
        }
        val visibility = if (s.visible && !hiddenByTracking()) View.VISIBLE else View.GONE
        if (view.visibility != visibility) view.visibility = visibility
        if (moved) updateLayoutSafely(view, lp)
    }

    private fun updateLayoutSafely(view: View, lp: WindowManager.LayoutParams) {
        try {
            windowManager.updateViewLayout(view, lp)
        } catch (e: IllegalArgumentException) {
            // View is no longer attached (service is being torn down).
        }
    }

    @Suppress("DEPRECATION")
    private fun readScreenSize() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            screenW = max(1, bounds.width())
            screenH = max(1, bounds.height())
        } else {
            val dm = DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(dm)
            screenW = max(1, dm.widthPixels)
            screenH = max(1, dm.heightPixels)
        }
    }

    // ---- bitmap loading ------------------------------------------------------------------------

    private fun loadImageAsync() {
        val executor = worker ?: return
        val generation = ++imageGeneration
        val maxSide = min(min(screenW, screenH), ImageStorage.MAX_STORED_SIDE).coerceAtLeast(256)
        val appContext = applicationContext
        try {
            executor.execute {
                val loaded = ImageStorage.loadBitmap(appContext, maxSide)
                mainHandler.post { deliverBitmap(loaded, generation) }
            }
        } catch (e: RejectedExecutionException) {
            // Service is shutting down.
        }
    }

    private fun deliverBitmap(loaded: Bitmap?, generation: Int) {
        val view = overlayView
        if (destroyed || view == null || generation != imageGeneration) {
            loaded?.recycle()
            return
        }
        val old = bitmap
        bitmap = loaded
        view.setBitmap(loaded)
        old?.recycle() // the view no longer references it
    }

    // ---- auto-tracking: session lifecycle --------------------------------------------------------

    private fun handleStartTracking(intent: Intent) {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)

        if (!ensureOverlayRunning(withProjection = true)) {
            stopSelf()
            return
        }
        if (trackActive) return
        if (resultCode != Activity.RESULT_OK || data == null || !beginTracking(resultCode, data)) {
            toast(R.string.toast_tracking_failed)
            startInForeground(withProjection = false)
        }
    }

    private fun beginTracking(resultCode: Int, data: Intent): Boolean {
        var newProjection: MediaProjection? = null
        var newSession: ScreenCaptureSession? = null
        return try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val granted = manager.getMediaProjection(resultCode, data) ?: return false
            newProjection = granted
            // Android 14 requires a callback to be registered before creating the display.
            granted.registerCallback(projectionCallback, mainHandler)

            readScreenSize()
            val created = ScreenCaptureSession(
                granted,
                screenW,
                screenH,
                resources.displayMetrics.densityDpi,
                mainHandler,
                this
            )
            newSession = created
            created.start()

            projection = granted
            session = created
            sessionScreenW = screenW
            sessionScreenH = screenH
            trackActive = true
            isTracking = true
            haveTrack = false
            staleHidden = false
            selectionActive = false
            selectionPending = false
            lossCount = 0
            lossHintShown = false
            lastSampleUptime = SystemClock.uptimeMillis()
            setStatus(TrackingStatus.WAITING_FOR_TARGET, 0f, force = true)
            mainHandler.postDelayed(staleCheck, STALE_CHECK_MS)
            applySettings()
            true
        } catch (e: RuntimeException) {
            newSession?.stop()
            newProjection?.let {
                try {
                    it.unregisterCallback(projectionCallback)
                    it.stop()
                } catch (ignored: RuntimeException) {
                    // Nothing more to clean up.
                }
            }
            false
        }
    }

    private fun stopTracking() {
        if (!trackActive && session == null && projection == null) return

        trackActive = false
        isTracking = false
        haveTrack = false
        staleHidden = false
        mainHandler.removeCallbacks(staleCheck)
        cancelSelection()

        session?.stop()
        session = null
        projection?.let {
            try {
                it.unregisterCallback(projectionCallback)
                it.stop()
            } catch (e: RuntimeException) {
                // Already stopped by the system.
            }
        }
        projection = null
        setStatus(TrackingStatus.OFF, 0f, force = true)

        if (!destroyed) {
            startInForeground(withProjection = false)
            applySettings()
        }
    }

    // ---- auto-tracking: target selection -------------------------------------------------------

    private fun beginSelection() {
        if (!trackActive || session == null || selectionPending || selection != null) return
        selectionPending = true
        selectionActive = true // hides the spinning image so it is not part of the snapshot
        applySettings()
        mainHandler.postDelayed(snapshotRunnable, SNAPSHOT_DELAY_MS)
        mainHandler.postDelayed(snapshotTimeout, SNAPSHOT_TIMEOUT_MS)
    }

    private fun onSnapshot(frame: Bitmap?) {
        mainHandler.removeCallbacks(snapshotTimeout)
        if (frame == null || !trackActive || destroyed) {
            frame?.recycle()
            endSelection()
            return
        }
        val picker = TargetSelectionOverlay(
            this,
            windowManager,
            frame,
            screenW,
            screenH,
            onConfirm = { l, t, r, b ->
                selection?.dismiss()
                selection = null
                session?.initializeTarget(l, t, r, b)
            },
            onCancel = { endSelection() }
        )
        if (picker.show()) {
            selection = picker
        } else {
            frame.recycle()
            endSelection()
            toast(R.string.toast_tracking_failed)
        }
    }

    private fun cancelSelection() {
        mainHandler.removeCallbacks(snapshotRunnable)
        mainHandler.removeCallbacks(snapshotTimeout)
        session?.cancelSnapshot()
        selection?.dismiss()
        selection = null
        selectionPending = false
        selectionActive = false
    }

    private fun endSelection() {
        cancelSelection()
        if (!destroyed) applySettings()
    }

    // ---- auto-tracking: results from the capture thread (delivered on the main thread) ---------

    override fun onTargetInitialized(success: Boolean) {
        if (destroyed || !trackActive) return
        selectionPending = false
        selectionActive = false
        haveTrack = false
        if (success) {
            setStatus(TrackingStatus.TRACKING, 1f, force = true)
            toast(R.string.toast_target_ok)
        } else {
            setStatus(TrackingStatus.WAITING_FOR_TARGET, 0f, force = true)
            toast(R.string.toast_target_failed)
        }
        applySettings()
    }

    override fun onTrackSample(sample: TrackSample) {
        if (!trackActive || destroyed) return
        lastSampleUptime = SystemClock.uptimeMillis()
        staleHidden = false

        setStatus(sample.status, sample.confidence, force = false)

        if (sample.status == TrackingStatus.TRACKING || sample.status == TrackingStatus.SEARCHING) {
            val scaleX = screenW.toFloat() / sample.frameWidth
            val scaleY = screenH.toFloat() / sample.frameHeight
            trackBaseX = ((sample.x + sample.vx * LATENCY_COMPENSATION_S) * scaleX)
                .coerceIn(0f, screenW.toFloat())
            trackBaseY = ((sample.y + sample.vy * LATENCY_COMPENSATION_S) * scaleY)
                .coerceIn(0f, screenH.toFloat())
            haveTrack = true
        }
        applyTrackedPosition()
    }

    private fun onScreenGeometryChanged() {
        sessionScreenW = screenW
        sessionScreenH = screenH
        session?.onScreenSizeChanged(screenW, screenH)
        haveTrack = false
        setStatus(TrackingStatus.WAITING_FOR_TARGET, 0f, force = true)
        toast(R.string.toast_resized)
    }

    private fun setStatus(status: TrackingStatus, confidence: Float, force: Boolean) {
        val previous = trackingStatus
        val changed = previous != status
        if (changed && previous == TrackingStatus.TRACKING && status == TrackingStatus.SEARCHING) {
            recordLossEvent()
        }
        trackingStatus = status
        trackingConfidence = confidence

        val now = SystemClock.uptimeMillis()
        if (force || changed || now - lastStatusUiUptime >= STATUS_UI_INTERVAL_MS) {
            lastStatusUiUptime = now
            trackingListener?.invoke()
        }
        if (changed && !destroyed) {
            updateNotificationIfNeeded(repo.visible)
        }
    }

    /**
     * If the overlay is part of the captured picture (the user shared the whole screen), the
     * tracker keeps losing the character right after it is covered. Detect that pattern and
     * tell the user what to change.
     */
    private fun recordLossEvent() {
        val now = SystemClock.uptimeMillis()
        if (lossCount < LOSS_EVENTS_FOR_HINT) {
            lossTimes[lossCount++] = now
        } else {
            for (i in 1 until LOSS_EVENTS_FOR_HINT) lossTimes[i - 1] = lossTimes[i]
            lossTimes[LOSS_EVENTS_FOR_HINT - 1] = now
        }
        if (!lossHintShown && lossCount == LOSS_EVENTS_FOR_HINT &&
            now - lossTimes[0] <= LOSS_WINDOW_MS
        ) {
            lossHintShown = true
            toast(R.string.toast_overlay_in_capture)
        }
    }

    private fun toast(resId: Int) {
        Toast.makeText(applicationContext, resId, Toast.LENGTH_LONG).show()
    }

    // ---- notification --------------------------------------------------------------------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun foregroundType(withProjection: Boolean): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                (if (withProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
        } else if (withProjection && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
    }

    private fun startInForeground(withProjection: Boolean): Boolean {
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(repo.visible),
                foregroundType(withProjection)
            )
            notificationKey = notificationKeyFor(repo.visible)
            true
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun notificationKeyFor(visible: Boolean): Int =
        (if (visible) 1 else 0) + (if (trackActive) 2 else 0)

    private fun updateNotificationIfNeeded(visible: Boolean) {
        val key = notificationKeyFor(visible)
        if (notificationKey == key) return
        notificationKey = key
        notificationManager.notify(NOTIFICATION_ID, buildNotification(visible))
    }

    private fun buildNotification(visible: Boolean): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggle = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).setAction(ACTION_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this,
            2,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val select = PendingIntent.getService(
            this,
            3,
            Intent(this, OverlayService::class.java).setAction(ACTION_SELECT_TARGET),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        var text = getString(
            if (visible) R.string.notification_text_visible else R.string.notification_text_hidden
        )
        if (trackActive) text += getString(R.string.notification_tracking_suffix)

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_overlay)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (trackActive) {
            builder.addAction(0, getString(R.string.action_select_target), select)
        }
        builder
            .addAction(
                0,
                getString(if (visible) R.string.action_hide else R.string.action_show),
                toggle
            )
            .addAction(0, getString(R.string.action_stop), stop)
        return builder.build()
    }
}

package com.example.spinoverlay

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
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Foreground service that owns the overlay window.
 *
 * The overlay is a [SpinningImageView] added through WindowManager with
 * TYPE_APPLICATION_OVERLAY. It is non-focusable and does not take touch events outside its
 * own bounds. Outside calibration mode it is also FLAG_NOT_TOUCHABLE, so every touch goes
 * to the app underneath. In calibration mode it becomes draggable.
 *
 * All settings come from [SettingsRepository] and are applied live through a
 * SharedPreferences listener. Everything here runs on the main thread, except the bitmap
 * decoding, which runs on a single worker thread.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.example.spinoverlay.action.START"
        const val ACTION_STOP = "com.example.spinoverlay.action.STOP"
        const val ACTION_TOGGLE = "com.example.spinoverlay.action.TOGGLE"

        private const val CHANNEL_ID = "overlay_service"
        private const val NOTIFICATION_ID = 1001

        /** True while the service exists. Read/written on the main thread only. */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** Set by the activity while it is visible, to refresh its Start/Stop button. */
        var stateListener: ((Boolean) -> Unit)? = null

        fun start(context: Context) {
            val intent = Intent(context, OverlayService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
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

    private var screenW = 1
    private var screenH = 1

    private var destroyed = false
    private var dragging = false
    private var imageGeneration = 0
    private var notificationShowsVisible: Boolean? = null

    private var downRawX = 0f
    private var downRawY = 0f
    private var startCenterX = 0f
    private var startCenterY = 0f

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
                    repo.setPosition(cx / screenW * 100f, cy / screenH * 100f)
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
        }

        // ACTION_START (or a null intent): promote to foreground immediately, before anything
        // else, so the 5 second foreground-service deadline can never be missed.
        if (!startInForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (overlayView == null && !createOverlay()) {
            stopSelf()
            return START_NOT_STICKY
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

    private fun createOverlay(): Boolean {
        readScreenSize()
        val snapshot = repo.snapshot()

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

    /** Computes window size, pixel position and touch flags from the settings. */
    private fun fillLayout(lp: WindowManager.LayoutParams, s: SettingsRepository.Snapshot) {
        val side = s.sizePercent / 100f * min(screenW, screenH)
        val window = max(1, (side * SpinningImageView.WINDOW_FACTOR).roundToInt())
        lp.width = window
        lp.height = window
        lp.x = (s.posXPercent / 100f * screenW - window / 2f).roundToInt()
        lp.y = (s.posYPercent / 100f * screenH - window / 2f).roundToInt()

        var flags = baseFlags()
        if (!s.calibration) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        lp.flags = flags
    }

    private fun applyViewSettings(view: SpinningImageView, s: SettingsRepository.Snapshot) {
        view.setSpinSpeed(s.spinDegPerSec)
        view.setOpacityPercent(s.opacityPercent)
        view.setBobbing(s.bobbing)
        view.setCalibrationMode(s.calibration)
        view.visibility = if (s.visible) View.VISIBLE else View.GONE
    }

    private fun applySettings() {
        val view = overlayView ?: return
        val lp = layoutParams ?: return
        if (destroyed) return

        readScreenSize()
        val snapshot = repo.snapshot()
        fillLayout(lp, snapshot)
        applyViewSettings(view, snapshot)
        updateLayoutSafely(view, lp)
        updateNotificationIfNeeded(snapshot.visible)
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

    private fun startInForeground(): Boolean {
        return try {
            val type =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(repo.visible), type)
            notificationShowsVisible = repo.visible
            true
        } catch (e: RuntimeException) {
            false
        }
    }

    private fun updateNotificationIfNeeded(visible: Boolean) {
        if (notificationShowsVisible == visible) return
        notificationShowsVisible = visible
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_overlay)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(
                getString(if (visible) R.string.notification_text_visible else R.string.notification_text_hidden)
            )
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                0,
                getString(if (visible) R.string.action_hide else R.string.action_show),
                toggle
            )
            .addAction(0, getString(R.string.action_stop), stop)
            .build()
    }
}

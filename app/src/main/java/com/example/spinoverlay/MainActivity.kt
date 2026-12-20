package com.example.spinoverlay

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.roundToInt

/**
 * Main screen: permissions flow, image picking, all settings and the auto-tracking controls.
 * It only talks to [SettingsRepository] and [OverlayService]; the overlay picks changes up live.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var repo: SettingsRepository

    private lateinit var btnToggleService: MaterialButton
    private lateinit var tvStatus: TextView
    private lateinit var imagePreview: ImageView
    private lateinit var tvNoImage: TextView
    private lateinit var switchVisible: MaterialSwitch
    private lateinit var sliderSize: Slider
    private lateinit var sliderSpeed: Slider
    private lateinit var sliderOpacity: Slider
    private lateinit var switchBobbing: MaterialSwitch
    private lateinit var switchCalibration: MaterialSwitch
    private lateinit var sliderPosX: Slider
    private lateinit var sliderPosY: Slider
    private lateinit var tvSize: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var tvOpacity: TextView
    private lateinit var tvPosX: TextView
    private lateinit var tvPosY: TextView

    private lateinit var btnTracking: MaterialButton
    private lateinit var tvTrackStatus: TextView
    private lateinit var sliderTrackOffX: Slider
    private lateinit var sliderTrackOffY: Slider
    private lateinit var tvTrackOffX: TextView
    private lateinit var tvTrackOffY: TextView

    private var executor: ExecutorService? = null
    private var previewBitmap: Bitmap? = null
    private var previewGeneration = 0

    /** True after we sent the user to the overlay-permission screen; continue on return. */
    private var awaitingOverlayPermission = false

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) importImage(uri)
        }

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(this, R.string.toast_notifications_denied, Toast.LENGTH_LONG).show()
            }
            // The overlay works without the notification being visible, so continue anyway.
            launchService()
        }

    /** Result of Android's own "start recording or casting?" consent dialog. */
    private val screenCaptureConsent =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                OverlayService.startTracking(this, result.resultCode, data)
            } else {
                Toast.makeText(this, R.string.toast_capture_denied, Toast.LENGTH_LONG).show()
            }
        }

    // ---- lifecycle ---------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        repo = SettingsRepository.getInstance(this)
        executor = Executors.newSingleThreadExecutor()

        bindViews()
        setupListeners()
        refreshControlsFromSettings()
        loadPreviewAsync()
    }

    override fun onStart() {
        super.onStart()
        OverlayService.stateListener = { running ->
            updateServiceUi(running)
            updateTrackingUi()
        }
        OverlayService.trackingListener = { updateTrackingUi() }
        updateServiceUi(OverlayService.isRunning)
        updateTrackingUi()
    }

    override fun onResume() {
        super.onResume()
        // Position, offsets or visibility may have changed through dragging / the notification.
        refreshControlsFromSettings()
        if (awaitingOverlayPermission) {
            awaitingOverlayPermission = false
            if (Settings.canDrawOverlays(this)) startOverlayFlow()
        }
    }

    override fun onStop() {
        OverlayService.stateListener = null
        OverlayService.trackingListener = null
        super.onStop()
    }

    override fun onDestroy() {
        executor?.shutdown()
        executor = null
        imagePreview.setImageDrawable(null)
        previewBitmap?.recycle()
        previewBitmap = null
        super.onDestroy()
    }

    // ---- view wiring -------------------------------------------------------------------------

    private fun bindViews() {
        btnToggleService = findViewById(R.id.btnToggleService)
        tvStatus = findViewById(R.id.tvStatus)
        imagePreview = findViewById(R.id.imagePreview)
        tvNoImage = findViewById(R.id.tvNoImage)
        switchVisible = findViewById(R.id.switchVisible)
        sliderSize = findViewById(R.id.sliderSize)
        sliderSpeed = findViewById(R.id.sliderSpeed)
        sliderOpacity = findViewById(R.id.sliderOpacity)
        switchBobbing = findViewById(R.id.switchBobbing)
        switchCalibration = findViewById(R.id.switchCalibration)
        sliderPosX = findViewById(R.id.sliderPosX)
        sliderPosY = findViewById(R.id.sliderPosY)
        tvSize = findViewById(R.id.tvSize)
        tvSpeed = findViewById(R.id.tvSpeed)
        tvOpacity = findViewById(R.id.tvOpacity)
        tvPosX = findViewById(R.id.tvPosX)
        tvPosY = findViewById(R.id.tvPosY)
        btnTracking = findViewById(R.id.btnTracking)
        tvTrackStatus = findViewById(R.id.tvTrackStatus)
        sliderTrackOffX = findViewById(R.id.sliderTrackOffX)
        sliderTrackOffY = findViewById(R.id.sliderTrackOffY)
        tvTrackOffX = findViewById(R.id.tvTrackOffX)
        tvTrackOffY = findViewById(R.id.tvTrackOffY)
    }

    private fun setupListeners() {
        btnToggleService.setOnClickListener {
            if (OverlayService.isRunning) OverlayService.stop(this) else startOverlayFlow()
        }
        findViewById<MaterialButton>(R.id.btnChooseImage).setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<MaterialButton>(R.id.btnResetPosition).setOnClickListener {
            repo.setPosition(SettingsRepository.DEFAULT_POS, SettingsRepository.DEFAULT_POS)
            repo.setTrackOffset(0f, 0f)
            refreshControlsFromSettings()
        }
        btnTracking.setOnClickListener {
            if (OverlayService.isTracking) {
                OverlayService.stopTracking(this)
            } else {
                startTrackingFlow()
            }
        }

        // Click listeners fire only for user input, so programmatic isChecked changes in
        // refreshControlsFromSettings() never write back to the repository.
        switchVisible.setOnClickListener { repo.visible = switchVisible.isChecked }
        switchBobbing.setOnClickListener { repo.bobbing = switchBobbing.isChecked }
        switchCalibration.setOnClickListener { repo.calibration = switchCalibration.isChecked }

        sliderSize.addOnChangeListener { _, value, fromUser ->
            tvSize.text = getString(R.string.label_size, value.roundToInt())
            if (fromUser) repo.sizePercent = value.roundToInt()
        }
        sliderSpeed.addOnChangeListener { _, value, fromUser ->
            tvSpeed.text = speedLabel(value.roundToInt())
            if (fromUser) repo.speedPercent = value.roundToInt()
        }
        sliderOpacity.addOnChangeListener { _, value, fromUser ->
            tvOpacity.text = getString(R.string.label_opacity, value.roundToInt())
            if (fromUser) repo.opacityPercent = value.roundToInt()
        }
        sliderPosX.addOnChangeListener { _, value, fromUser ->
            tvPosX.text = getString(R.string.label_pos_x, value)
            if (fromUser) repo.posXPercent = value
        }
        sliderPosY.addOnChangeListener { _, value, fromUser ->
            tvPosY.text = getString(R.string.label_pos_y, value)
            if (fromUser) repo.posYPercent = value
        }
        sliderTrackOffX.addOnChangeListener { _, value, fromUser ->
            tvTrackOffX.text = getString(R.string.label_track_off_x, value)
            if (fromUser) repo.trackOffsetXPercent = value
        }
        sliderTrackOffY.addOnChangeListener { _, value, fromUser ->
            tvTrackOffY.text = getString(R.string.label_track_off_y, value)
            if (fromUser) repo.trackOffsetYPercent = value
        }
    }

    private fun speedLabel(percent: Int): String = when {
        percent > 0 -> getString(R.string.label_speed_forward, percent)
        percent < 0 -> getString(R.string.label_speed_reverse, -percent)
        else -> getString(R.string.label_speed_stopped)
    }

    /** Pushes stored values into the controls. Programmatic changes never write back. */
    private fun refreshControlsFromSettings() {
        val s = repo.snapshot()
        sliderSize.value = s.sizePercent.toFloat()
        sliderSpeed.value = s.speedPercent.toFloat()
        sliderOpacity.value = s.opacityPercent.toFloat()
        sliderPosX.value = roundToHalf(s.posXPercent, 0f, 100f)
        sliderPosY.value = roundToHalf(s.posYPercent, 0f, 100f)
        sliderTrackOffX.value = roundToHalf(
            s.trackOffsetXPercent,
            -SettingsRepository.TRACK_OFFSET_LIMIT,
            SettingsRepository.TRACK_OFFSET_LIMIT
        )
        sliderTrackOffY.value = roundToHalf(
            s.trackOffsetYPercent,
            -SettingsRepository.TRACK_OFFSET_LIMIT,
            SettingsRepository.TRACK_OFFSET_LIMIT
        )
        switchBobbing.isChecked = s.bobbing
        switchCalibration.isChecked = s.calibration
        switchVisible.isChecked = s.visible

        tvSize.text = getString(R.string.label_size, s.sizePercent)
        tvSpeed.text = speedLabel(s.speedPercent)
        tvOpacity.text = getString(R.string.label_opacity, s.opacityPercent)
        tvPosX.text = getString(R.string.label_pos_x, sliderPosX.value)
        tvPosY.text = getString(R.string.label_pos_y, sliderPosY.value)
        tvTrackOffX.text = getString(R.string.label_track_off_x, sliderTrackOffX.value)
        tvTrackOffY.text = getString(R.string.label_track_off_y, sliderTrackOffY.value)
    }

    /** The slider step is 0.5, so a stored value must be snapped to it before it is shown. */
    private fun roundToHalf(value: Float, min: Float, max: Float): Float =
        ((value * 2f).roundToInt() / 2f).coerceIn(min, max)

    private fun updateServiceUi(running: Boolean) {
        btnToggleService.setText(if (running) R.string.button_stop else R.string.button_start)
        tvStatus.setText(if (running) R.string.status_running else R.string.status_stopped)
    }

    private fun updateTrackingUi() {
        val active = OverlayService.isTracking
        btnTracking.setText(if (active) R.string.button_tracking_stop else R.string.button_tracking_start)
        val percent = (OverlayService.trackingConfidence * 100f).roundToInt()
        tvTrackStatus.text = when (OverlayService.trackingStatus) {
            TrackingStatus.OFF -> getString(R.string.track_status_off)
            TrackingStatus.WAITING_FOR_TARGET -> getString(R.string.track_status_waiting)
            TrackingStatus.TRACKING -> getString(R.string.track_status_tracking, percent)
            TrackingStatus.SEARCHING -> getString(R.string.track_status_searching, percent)
            TrackingStatus.LOST -> getString(R.string.track_status_lost)
        }
    }

    // ---- permissions flow --------------------------------------------------------------------

    private fun startOverlayFlow() {
        if (!ImageStorage.hasImage(this)) {
            Toast.makeText(this, R.string.toast_choose_image_first, Toast.LENGTH_LONG).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            showOverlayPermissionDialog()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchService()
    }

    private fun showOverlayPermissionDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_overlay_title)
            .setMessage(R.string.dialog_overlay_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.dialog_overlay_open_settings) { _, _ ->
                awaitingOverlayPermission = true
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
            .show()
    }

    private fun launchService() {
        try {
            OverlayService.start(this)
        } catch (e: RuntimeException) {
            Toast.makeText(this, R.string.toast_start_failed, Toast.LENGTH_LONG).show()
        }
    }

    /** Explains screen capture first, then shows Android's own consent dialog. */
    private fun startTrackingFlow() {
        if (!OverlayService.isRunning) {
            Toast.makeText(this, R.string.toast_start_overlay_first, Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_capture_title)
            .setMessage(R.string.dialog_capture_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.dialog_capture_continue) { _, _ ->
                val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                try {
                    screenCaptureConsent.launch(manager.createScreenCaptureIntent())
                } catch (e: RuntimeException) {
                    Toast.makeText(this, R.string.toast_tracking_failed, Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    // ---- image import and preview ------------------------------------------------------------

    private fun importImage(uri: Uri) {
        val appContext = applicationContext
        try {
            executor?.execute {
                val ok = ImageStorage.importFromUri(appContext, uri)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (ok) {
                        repo.bumpImageRevision()
                        loadPreviewAsync()
                    } else {
                        Toast.makeText(this, R.string.toast_image_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            // Activity is being destroyed.
        }
    }

    private fun loadPreviewAsync() {
        val generation = ++previewGeneration
        val appContext = applicationContext
        try {
            executor?.execute {
                val bmp = ImageStorage.loadBitmap(appContext, PREVIEW_MAX_SIDE)
                runOnUiThread {
                    if (isDestroyed || generation != previewGeneration) {
                        bmp?.recycle()
                        return@runOnUiThread
                    }
                    val old = previewBitmap
                    previewBitmap = bmp
                    imagePreview.setImageBitmap(bmp)
                    old?.recycle()
                    tvNoImage.visibility = if (bmp == null) android.view.View.VISIBLE else android.view.View.GONE
                }
            }
        } catch (e: RejectedExecutionException) {
            // Activity is being destroyed.
        }
    }

    private companion object {
        const val PREVIEW_MAX_SIDE = 512
    }
}

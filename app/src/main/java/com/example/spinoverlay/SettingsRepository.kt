package com.example.spinoverlay

import android.content.Context
import android.content.SharedPreferences

/**
 * Single source of truth for all user settings, backed by SharedPreferences.
 *
 * Position is stored as a percentage (0..100) of the screen width / height, so it
 * survives rotation and works on screens of any size. Both the activity and the
 * overlay service read and write through this class; the service listens for changes
 * so slider moves in the UI are applied to the overlay live.
 */
class SettingsRepository private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Immutable copy of every setting, read in one go. */
    data class Snapshot(
        val sizePercent: Int,
        val speedPercent: Int,
        val opacityPercent: Int,
        val bobbing: Boolean,
        val calibration: Boolean,
        val posXPercent: Float,
        val posYPercent: Float,
        val trackOffsetXPercent: Float,
        val trackOffsetYPercent: Float,
        val visible: Boolean
    ) {
        /** Degrees per second; negative values spin in the opposite direction. */
        val spinDegPerSec: Float get() = speedPercent * DEG_PER_SEC_PER_PERCENT
    }

    /** Overlay size as a percentage of the shorter screen side. */
    var sizePercent: Int
        get() = prefs.getInt(KEY_SIZE, DEFAULT_SIZE).coerceIn(MIN_SIZE, MAX_SIZE)
        set(value) {
            prefs.edit().putInt(KEY_SIZE, value.coerceIn(MIN_SIZE, MAX_SIZE)).apply()
        }

    /** Spin speed in -100..100 (percent of the maximum speed); 0 = stopped, negative = reverse. */
    var speedPercent: Int
        get() = prefs.getInt(KEY_SPEED, DEFAULT_SPEED).coerceIn(-MAX_SPEED, MAX_SPEED)
        set(value) {
            prefs.edit().putInt(KEY_SPEED, value.coerceIn(-MAX_SPEED, MAX_SPEED)).apply()
        }

    var opacityPercent: Int
        get() = prefs.getInt(KEY_OPACITY, DEFAULT_OPACITY).coerceIn(MIN_OPACITY, 100)
        set(value) {
            prefs.edit().putInt(KEY_OPACITY, value.coerceIn(MIN_OPACITY, 100)).apply()
        }

    var bobbing: Boolean
        get() = prefs.getBoolean(KEY_BOBBING, false)
        set(value) {
            prefs.edit().putBoolean(KEY_BOBBING, value).apply()
        }

    /** When true the overlay can be dragged; otherwise it is fully touch-through. */
    var calibration: Boolean
        get() = prefs.getBoolean(KEY_CALIBRATION, false)
        set(value) {
            prefs.edit().putBoolean(KEY_CALIBRATION, value).apply()
        }

    /** Horizontal centre of the image, percent of screen width. */
    var posXPercent: Float
        get() = prefs.getFloat(KEY_POS_X, DEFAULT_POS).coerceIn(0f, 100f)
        set(value) {
            prefs.edit().putFloat(KEY_POS_X, value.coerceIn(0f, 100f)).apply()
        }

    /** Vertical centre of the image, percent of screen height. */
    var posYPercent: Float
        get() = prefs.getFloat(KEY_POS_Y, DEFAULT_POS).coerceIn(0f, 100f)
        set(value) {
            prefs.edit().putFloat(KEY_POS_Y, value.coerceIn(0f, 100f)).apply()
        }

    /**
     * While auto-tracking is on, the image is centred on the tracked character plus this
     * offset (percent of screen width). Lets the user shift the image onto the "body".
     */
    var trackOffsetXPercent: Float
        get() = prefs.getFloat(KEY_TRACK_OFF_X, 0f).coerceIn(-TRACK_OFFSET_LIMIT, TRACK_OFFSET_LIMIT)
        set(value) {
            prefs.edit().putFloat(KEY_TRACK_OFF_X, value.coerceIn(-TRACK_OFFSET_LIMIT, TRACK_OFFSET_LIMIT)).apply()
        }

    /** Vertical tracking offset, percent of screen height. */
    var trackOffsetYPercent: Float
        get() = prefs.getFloat(KEY_TRACK_OFF_Y, 0f).coerceIn(-TRACK_OFFSET_LIMIT, TRACK_OFFSET_LIMIT)
        set(value) {
            prefs.edit().putFloat(KEY_TRACK_OFF_Y, value.coerceIn(-TRACK_OFFSET_LIMIT, TRACK_OFFSET_LIMIT)).apply()
        }

    /** Quick-toggle state: false means the overlay is hidden (service keeps running). */
    var visible: Boolean
        get() = prefs.getBoolean(KEY_VISIBLE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_VISIBLE, value).apply()
        }

    /** Incremented every time a new image is imported, so the service knows to reload it. */
    var imageRevision: Int
        get() = prefs.getInt(KEY_IMAGE_REVISION, 0)
        private set(value) {
            prefs.edit().putInt(KEY_IMAGE_REVISION, value).apply()
        }

    fun setPosition(xPercent: Float, yPercent: Float) {
        prefs.edit()
            .putFloat(KEY_POS_X, xPercent.coerceIn(0f, 100f))
            .putFloat(KEY_POS_Y, yPercent.coerceIn(0f, 100f))
            .apply()
    }

    fun setTrackOffset(xPercent: Float, yPercent: Float) {
        prefs.edit()
            .putFloat(KEY_TRACK_OFF_X, xPercent.coerceIn(-TRACK_OFFSET_LIMIT, TRACK_OFFSET_LIMIT))
            .putFloat(KEY_TRACK_OFF_Y, yPercent.coerceIn(-TRACK_OFFSET_LIMIT, TRACK_OFFSET_LIMIT))
            .apply()
    }

    fun bumpImageRevision() {
        imageRevision = imageRevision + 1
    }

    fun snapshot(): Snapshot = Snapshot(
        sizePercent = sizePercent,
        speedPercent = speedPercent,
        opacityPercent = opacityPercent,
        bobbing = bobbing,
        calibration = calibration,
        posXPercent = posXPercent,
        posYPercent = posYPercent,
        trackOffsetXPercent = trackOffsetXPercent,
        trackOffsetYPercent = trackOffsetYPercent,
        visible = visible
    )

    /**
     * SharedPreferences keeps only a weak reference to listeners, so callers MUST hold
     * the listener in a field for as long as they want callbacks.
     */
    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        private const val PREFS_NAME = "spin_overlay_settings"

        const val KEY_SIZE = "size_percent"
        const val KEY_SPEED = "speed_percent"
        const val KEY_OPACITY = "opacity_percent"
        const val KEY_BOBBING = "bobbing"
        const val KEY_CALIBRATION = "calibration"
        const val KEY_POS_X = "pos_x_percent"
        const val KEY_POS_Y = "pos_y_percent"
        const val KEY_TRACK_OFF_X = "track_offset_x_percent"
        const val KEY_TRACK_OFF_Y = "track_offset_y_percent"
        const val KEY_VISIBLE = "visible"
        const val KEY_IMAGE_REVISION = "image_revision"

        const val MIN_SIZE = 5
        const val MAX_SIZE = 100
        const val DEFAULT_SIZE = 30
        const val MAX_SPEED = 100
        const val DEFAULT_SPEED = 30
        const val MIN_OPACITY = 10
        const val DEFAULT_OPACITY = 100
        const val DEFAULT_POS = 50f
        const val TRACK_OFFSET_LIMIT = 30f

        /** 100 % speed = 360 °/s (one full turn per second). */
        const val DEG_PER_SEC_PER_PERCENT = 3.6f

        @Volatile
        private var instance: SettingsRepository? = null

        fun getInstance(context: Context): SettingsRepository =
            instance ?: synchronized(this) {
                instance ?: SettingsRepository(context.applicationContext).also { instance = it }
            }
    }
}

package com.example.spinoverlay

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Owns the whole capture-and-track pipeline of one MediaProjection session:
 *
 *   MediaProjection -> VirtualDisplay -> ImageReader -> (capture HandlerThread)
 *       -> BGR Mat -> BrawlerTracker -> TrackSample -> main thread
 *
 * Everything heavy runs on the dedicated "SpinCapture" HandlerThread. The ImageReader is read
 * with acquireLatestImage(), so outdated frames are dropped instead of queued, and results
 * are handed to the main thread through a single-slot mailbox, so at most one callback is
 * pending at any time (the main thread always sees the newest sample). Frames are processed in
 * memory only; nothing is stored or sent anywhere.
 *
 * The capture is downscaled to [CAPTURE_LONG_SIDE] pixels on its long side, which keeps the
 * template matching cheap. The caller maps capture coordinates back to screen coordinates.
 */
class ScreenCaptureSession(
    private val projection: MediaProjection,
    private var screenW: Int,
    private var screenH: Int,
    private val densityDpi: Int,
    private val mainHandler: Handler,
    private val listener: Listener
) {

    /** Both callbacks arrive on the main thread. */
    interface Listener {
        fun onTrackSample(sample: TrackSample)
        fun onTargetInitialized(success: Boolean)
    }

    companion object {
        const val CAPTURE_LONG_SIDE = 720
        private const val TAG = "ScreenCaptureSession"
        private const val MAX_IMAGES = 3
    }

    private val thread = HandlerThread("SpinCapture", Process.THREAD_PRIORITY_DISPLAY)
    private lateinit var handler: Handler

    private var reader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private lateinit var tracker: BrawlerTracker
    private lateinit var bgr: Mat
    private var snapshotMat: Mat? = null

    private var captureW = 0
    private var captureH = 0

    private val latest = AtomicReference<TrackSample?>(null)
    private val postPending = AtomicBoolean(false)
    private var lastPublished: TrackingStatus? = null

    @Volatile
    private var snapshotCallback: ((Bitmap?) -> Unit)? = null

    @Volatile
    private var stopped = false
    private var started = false

    // ---- lifecycle ---------------------------------------------------------------------------

    /** Starts the capture thread and the virtual display. Throws if capture cannot start. */
    fun start() {
        check(OpenCVLoader.initLocal()) { "OpenCV native library failed to load" }
        tracker = BrawlerTracker()
        bgr = Mat()

        thread.start()
        handler = Handler(thread.looper)

        computeCaptureSize(screenW, screenH)
        val newReader = createReader(captureW, captureH)
        reader = newReader
        val display = projection.createVirtualDisplay(
            "SpinOverlayCapture",
            captureW,
            captureH,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            newReader.surface,
            null,
            handler
        ) ?: throw IllegalStateException("Could not create the capture display")
        virtualDisplay = display
        started = true
    }

    /** Stops everything and frees native memory. Safe to call more than once. */
    fun stop() {
        if (stopped) return
        stopped = true
        snapshotCallback = null

        if (!started && !thread.isAlive) return
        if (!::handler.isInitialized) {
            thread.quitSafely()
            return
        }
        // Tear down on the capture thread so no frame is being processed while resources close.
        handler.post {
            virtualDisplay?.release()
            virtualDisplay = null
            reader?.setOnImageAvailableListener(null, null)
            reader?.close()
            reader = null
            if (::tracker.isInitialized) tracker.destroy()
            if (::bgr.isInitialized) bgr.release()
            snapshotMat?.release()
            snapshotMat = null
            thread.quitSafely()
        }
    }

    // ---- requests from the main thread ---------------------------------------------------------

    /** The next captured frame is delivered as a Bitmap (main thread) for target selection. */
    fun requestSnapshot(callback: (Bitmap?) -> Unit) {
        snapshotCallback = callback
    }

    fun cancelSnapshot() {
        snapshotCallback = null
    }

    /**
     * Locks the tracker onto a box drawn on the last snapshot. The box is given as fractions
     * (0..1) of the snapshot's width and height. The result arrives in onTargetInitialized().
     */
    fun initializeTarget(left: Float, top: Float, right: Float, bottom: Float) {
        if (stopped) return
        handler.post {
            val snap = snapshotMat
            var ok = false
            if (snap != null && !stopped) {
                ok = tracker.initialize(
                    snap,
                    (left * snap.cols()).roundToInt(),
                    (top * snap.rows()).roundToInt(),
                    (right * snap.cols()).roundToInt(),
                    (bottom * snap.rows()).roundToInt()
                )
            }
            snapshotMat?.release()
            snapshotMat = null
            lastPublished = null
            mainHandler.post { if (!stopped) listener.onTargetInitialized(ok) }
        }
    }

    /** Forgets the current target (the next frames report WAITING_FOR_TARGET). */
    fun clearTarget() {
        if (stopped) return
        handler.post { tracker.reset() }
    }

    /**
     * The screen size changed (rotation). The capture display is resized; the tracked target
     * is dropped because all coordinates changed, so the user has to select it again.
     */
    fun onScreenSizeChanged(newW: Int, newH: Int) {
        if (stopped) return
        handler.post { resizeInternal(newW, newH) }
    }

    // ---- capture thread ------------------------------------------------------------------------

    private fun computeCaptureSize(w: Int, h: Int) {
        val scale = min(1f, CAPTURE_LONG_SIDE.toFloat() / max(w, h))
        captureW = max(16, (w * scale).roundToInt())
        captureH = max(16, (h * scale).roundToInt())
    }

    private fun createReader(w: Int, h: Int): ImageReader {
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, MAX_IMAGES)
        r.setOnImageAvailableListener({ source -> onFrame(source) }, handler)
        return r
    }

    private fun resizeInternal(newW: Int, newH: Int) {
        if (stopped || (newW == screenW && newH == screenH)) return
        screenW = newW
        screenH = newH
        computeCaptureSize(newW, newH)

        val newReader = createReader(captureW, captureH)
        val oldReader = reader
        reader = newReader
        virtualDisplay?.resize(captureW, captureH, densityDpi)
        virtualDisplay?.surface = newReader.surface
        oldReader?.setOnImageAvailableListener(null, null)
        oldReader?.close()

        tracker.reset()
        snapshotMat?.release()
        snapshotMat = null
        lastPublished = null
        publish(TrackSample(TrackingStatus.WAITING_FOR_TARGET, 0f, 0f, 0f, 0f, 0f, captureW, captureH))
    }

    private fun onFrame(source: ImageReader) {
        if (stopped) return
        val image = try {
            source.acquireLatestImage()
        } catch (e: IllegalStateException) {
            null
        } ?: return

        val timestampNs = image.timestamp
        var converted = false
        try {
            val plane = image.planes[0]
            val wrapped = Mat(
                image.height,
                image.width,
                CvType.CV_8UC4,
                plane.buffer,
                plane.rowStride.toLong()
            )
            Imgproc.cvtColor(wrapped, bgr, Imgproc.COLOR_RGBA2BGR)
            wrapped.release()
            converted = true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Dropping frame: ${e.message}")
        } finally {
            image.close()
        }
        if (!converted) return

        try {
            serveSnapshotIfRequested()
            publish(tracker.update(bgr, timestampNs))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Tracking step failed: ${e.message}")
        }
    }

    private fun serveSnapshotIfRequested() {
        val callback = snapshotCallback ?: return
        snapshotCallback = null

        snapshotMat?.release()
        snapshotMat = bgr.clone()

        val rgba = Mat()
        Imgproc.cvtColor(bgr, rgba, Imgproc.COLOR_BGR2RGBA)
        val bitmap = Bitmap.createBitmap(bgr.cols(), bgr.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, bitmap)
        rgba.release()

        mainHandler.post {
            if (stopped) {
                bitmap.recycle()
            } else {
                callback(bitmap)
            }
        }
    }

    /** Single-slot mailbox: the main thread only ever processes the newest sample. */
    private fun publish(sample: TrackSample) {
        if (sample.status == TrackingStatus.WAITING_FOR_TARGET &&
            lastPublished == TrackingStatus.WAITING_FOR_TARGET
        ) {
            return
        }
        lastPublished = sample.status
        latest.set(sample)
        if (postPending.compareAndSet(false, true)) {
            mainHandler.post {
                postPending.set(false)
                val newest = latest.get()
                if (newest != null && !stopped) listener.onTrackSample(newest)
            }
        }
    }
}

package com.example.spinoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.Choreographer
import android.view.View
import kotlin.math.min
import kotlin.math.sin

/**
 * Draws a bitmap as a flat cutout spinning around the vertical axis in pseudo-3D.
 *
 * The rotation uses android.graphics.Camera + Matrix, which is a real 3D rotation with
 * perspective. Because the card is simply rotated (no back-face culling), once it turns
 * past 90 degrees the transformation mirrors the image horizontally, so the back side is
 * shown as a mirrored copy of the front.
 *
 * The view is larger than the drawn image by [WINDOW_FACTOR] so the perspective
 * enlargement and the optional bobbing never get clipped.
 *
 * Animation runs from a Choreographer frame callback (vsync, time-based, so speed is the
 * same at 60 or 120 Hz). onDraw and the frame callback allocate nothing.
 */
class SpinningImageView(context: Context) : View(context) {

    companion object {
        /** Ratio between the view (window) size and the size of the drawn image. */
        const val WINDOW_FACTOR = 1.4f

        private const val CAMERA_DISTANCE_FACTOR = 2.5f
        private const val BOB_AMPLITUDE_FACTOR = 0.03f
        private const val BOB_PERIOD_SECONDS = 2.2f
        private const val MAX_FRAME_DELTA_SECONDS = 0.1f
        private const val TWO_PI = 6.2831855f
        private const val CAMERA_UNITS_PER_PIXEL = 1f / 72f
    }

    private var bitmap: Bitmap? = null

    private val srcRect = Rect()
    private val dstRect = RectF()
    private val outlineRect = RectF()
    private val camera = Camera()
    private val drawMatrix = Matrix()

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        val density = context.resources.displayMetrics.density
        style = Paint.Style.STROKE
        color = 0xFF00E5FF.toInt()
        strokeWidth = 2f * density
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 6f * density), 0f)
    }

    private val choreographer: Choreographer = Choreographer.getInstance()

    private var spinDegPerSec = 0f
    private var bobbing = false
    private var calibration = false

    private var angleDeg = 0f
    private var bobPhase = 0f
    private var bobAmplitudePx = 0f
    private var lastFrameNanos = 0L

    private var attached = false
    private var windowVisible = true
    private var animating = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!animating) return
            if (lastFrameNanos != 0L) {
                var dt = (frameTimeNanos - lastFrameNanos) / 1_000_000_000f
                if (dt < 0f) dt = 0f
                if (dt > MAX_FRAME_DELTA_SECONDS) dt = MAX_FRAME_DELTA_SECONDS

                angleDeg += spinDegPerSec * dt
                if (angleDeg >= 360f) angleDeg -= 360f
                else if (angleDeg < 0f) angleDeg += 360f

                bobPhase += dt * (TWO_PI / BOB_PERIOD_SECONDS)
                if (bobPhase >= TWO_PI) bobPhase -= TWO_PI
            }
            lastFrameNanos = frameTimeNanos
            invalidate()
            choreographer.postFrameCallback(this)
        }
    }

    // ---- public API (all called on the main thread) -------------------------------------

    /** The view only draws [bitmap]; whoever owns the bitmap is responsible for recycling it. */
    fun setBitmap(bitmap: Bitmap?) {
        this.bitmap = bitmap
        updateGeometry()
        updateAnimation()
        invalidate()
    }

    /** Degrees per second; negative reverses the direction. */
    fun setSpinSpeed(degPerSec: Float) {
        spinDegPerSec = degPerSec
    }

    fun setOpacityPercent(percent: Int) {
        bitmapPaint.alpha = (percent.coerceIn(0, 100) * 255 / 100)
        invalidate()
    }

    fun setBobbing(enabled: Boolean) {
        bobbing = enabled
        invalidate()
    }

    /** In calibration mode a dashed outline shows the draggable area. */
    fun setCalibrationMode(enabled: Boolean) {
        calibration = enabled
        invalidate()
    }

    // ---- lifecycle ---------------------------------------------------------------------------

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        updateAnimation()
    }

    override fun onDetachedFromWindow() {
        attached = false
        updateAnimation()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateAnimation()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisible = visibility == VISIBLE
        updateAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGeometry()
    }

    private fun updateAnimation() {
        val shouldRun = attached && windowVisible && isShown && bitmap != null
        if (shouldRun && !animating) {
            animating = true
            lastFrameNanos = 0L
            choreographer.postFrameCallback(frameCallback)
        } else if (!shouldRun && animating) {
            animating = false
            choreographer.removeFrameCallback(frameCallback)
        }
    }

    private fun updateGeometry() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val side = min(w, h) / WINDOW_FACTOR
        bobAmplitudePx = side * BOB_AMPLITUDE_FACTOR

        // Camera.setLocation takes inches (1 unit = 72 px); a distance of 2.5x the image
        // size gives a natural, not-too-fisheye perspective at any overlay size.
        camera.setLocation(0f, 0f, -(side * CAMERA_DISTANCE_FACTOR) * CAMERA_UNITS_PER_PIXEL)

        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            val scale = min(side / bmp.width, side / bmp.height)
            val dw = bmp.width * scale
            val dh = bmp.height * scale
            srcRect.set(0, 0, bmp.width, bmp.height)
            dstRect.set((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f)
        }

        val half = outlinePaint.strokeWidth / 2f
        outlineRect.set(half, half, w - half, h - half)
    }

    // ---- drawing (no allocations) ------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val bob = if (bobbing) sin(bobPhase) * bobAmplitudePx else 0f

            camera.save()
            camera.rotateY(angleDeg)
            camera.getMatrix(drawMatrix)
            camera.restore()

            // Rotate around the centre of the view, not its top-left corner.
            drawMatrix.preTranslate(-cx, -cy)
            drawMatrix.postTranslate(cx, cy + bob)

            canvas.save()
            canvas.concat(drawMatrix)
            canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
            canvas.restore()
        }

        if (calibration) {
            canvas.drawRect(outlineRect, outlinePaint)
        }
    }
}

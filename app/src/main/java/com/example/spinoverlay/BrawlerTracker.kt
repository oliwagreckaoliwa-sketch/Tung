package com.example.spinoverlay

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Follows ONE user-selected target (the user's own character) through a video stream.
 *
 * The user draws a box around the target once; the pixels inside become a template. Each new
 * frame, OpenCV normalised template matching (TM_CCOEFF_NORMED) is run only inside a search
 * window around where a Kalman filter predicts the target to be. The match score (0..1) is
 * reported unchanged as the confidence - it is never faked.
 *
 * Safety rules:
 *  - The search window is small, so a similar-looking character elsewhere on the screen can
 *    not take over; only the originally selected target is followed.
 *  - Weak matches are rejected. While the target is not found, the position is extrapolated
 *    for a short time with decaying velocity and then frozen; the status becomes LOST.
 *  - To resume after a loss a stricter score is required, and the search stays near the last
 *    known position.
 *
 * Two templates are used: the original selection (never changes, stops drift) and an adaptive
 * copy that is blended slowly with confident matches (follows the character's animation).
 *
 * All methods must be called from one thread (the capture thread). OpenCV's native library
 * must be loaded before an instance is created.
 */
class BrawlerTracker {

    companion object {
        const val ACCEPT_SCORE = 0.60f
        const val REACQUIRE_SCORE = 0.72f
        const val LOST_REACQUIRE_SCORE = 0.78f
        const val TEMPLATE_UPDATE_SCORE = 0.85f
        const val TEMPLATE_BLEND = 0.08

        const val SEARCHING_TIMEOUT_S = 1.5f

        const val MIN_TEMPLATE_SIDE = 16
        const val MIN_TEMPLATE_STDDEV = 8.0
        const val MAX_TEMPLATE_FRACTION = 0.6

        private const val DEFAULT_DT = 1f / 30f
        private const val MAX_SEARCH_FRACTION = 0.35f
        private const val VELOCITY_DECAY_PER_S = 3f
    }

    var status: TrackingStatus = TrackingStatus.WAITING_FOR_TARGET
        private set
    var confidence = 0f
        private set

    private var baseTemplate: Mat? = null
    private var adaptiveTemplate: Mat? = null
    private var templateW = 0
    private var templateH = 0

    private val kx = AxisKalman()
    private val ky = AxisKalman()

    private var lastTimestampNs = 0L
    private var missTime = 0f
    private var missFrames = 0

    private val result = Mat()
    private val searchRect = Rect()
    private val patchRect = Rect()

    // Output of matchBest(); kept in fields to avoid allocating a result object per call.
    private var bestScore = 0f
    private var bestX = 0
    private var bestY = 0

    /**
     * Selects the target. [left], [top], [right], [bottom] are pixel coordinates in [frame].
     * Returns false (and stays in WAITING_FOR_TARGET) when the box is invalid or does not
     * contain enough detail to be tracked reliably.
     */
    fun initialize(frame: Mat, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        release()
        status = TrackingStatus.WAITING_FOR_TARGET
        confidence = 0f

        val fw = frame.cols()
        val fh = frame.rows()
        if (fw <= 0 || fh <= 0) return false

        val l = left.coerceIn(0, fw - 1)
        val t = top.coerceIn(0, fh - 1)
        val r = right.coerceIn(l + 1, fw)
        val b = bottom.coerceIn(t + 1, fh)
        val w = r - l
        val h = b - t
        if (w < MIN_TEMPLATE_SIDE || h < MIN_TEMPLATE_SIDE) return false
        if (w > fw * MAX_TEMPLATE_FRACTION || h > fh * MAX_TEMPLATE_FRACTION) return false

        val sub = Mat(frame, Rect(l, t, w, h))
        val patch = sub.clone()
        sub.release()

        val mean = MatOfDouble()
        val std = MatOfDouble()
        Core.meanStdDev(patch, mean, std)
        val deviation = std.toArray().average()
        mean.release()
        std.release()
        if (deviation < MIN_TEMPLATE_STDDEV) {
            patch.release()
            return false
        }

        baseTemplate = patch
        adaptiveTemplate = patch.clone()
        templateW = w
        templateH = h

        kx.reset(l + w / 2f)
        ky.reset(t + h / 2f)
        lastTimestampNs = 0L
        missTime = 0f
        missFrames = 0
        confidence = 1f
        status = TrackingStatus.TRACKING
        return true
    }

    /** Processes one BGR frame. [timestampNs] is the frame time in nanoseconds. */
    fun update(frame: Mat, timestampNs: Long): TrackSample {
        val fw = frame.cols()
        val fh = frame.rows()
        val adaptive = adaptiveTemplate
        val base = baseTemplate
        if (status == TrackingStatus.WAITING_FOR_TARGET || adaptive == null || base == null) {
            return sample(fw, fh)
        }

        val dt = if (lastTimestampNs == 0L) {
            DEFAULT_DT
        } else {
            ((timestampNs - lastTimestampNs) / 1_000_000_000f).coerceIn(0.004f, 0.25f)
        }
        lastTimestampNs = timestampNs

        kx.predict(dt)
        ky.predict(dt)

        val wasLost = status == TrackingStatus.LOST
        val maxRadius = MAX_SEARCH_FRACTION * max(fw, fh)
        val speed = hypot(kx.velocity, ky.velocity)
        val baseRadius = max(templateW, templateH) * 0.8f + speed * dt * 2f
        val radius = if (wasLost) maxRadius else min(baseRadius * (1f + 3f * missTime), maxRadius)

        val centerX = kx.position
        val centerY = ky.position
        val x0 = (centerX - templateW / 2f - radius).roundToInt().coerceAtLeast(0)
        val y0 = (centerY - templateH / 2f - radius).roundToInt().coerceAtLeast(0)
        val x1 = (centerX + templateW / 2f + radius).roundToInt().coerceAtMost(fw)
        val y1 = (centerY + templateH / 2f + radius).roundToInt().coerceAtMost(fh)

        var found = false
        var score = 0f
        if (x1 - x0 >= templateW && y1 - y0 >= templateH) {
            searchRect.x = x0
            searchRect.y = y0
            searchRect.width = x1 - x0
            searchRect.height = y1 - y0
            val roi = Mat(frame, searchRect)

            matchBest(roi, adaptive)
            val adaptiveScore = bestScore
            val adaptiveX = bestX
            val adaptiveY = bestY

            matchBest(roi, base)
            val useAdaptive = adaptiveScore >= bestScore
            score = if (useAdaptive) adaptiveScore else bestScore
            val matchX = if (useAdaptive) adaptiveX else bestX
            val matchY = if (useAdaptive) adaptiveY else bestY
            roi.release()

            val required = when {
                wasLost -> LOST_REACQUIRE_SCORE
                missFrames > 0 -> REACQUIRE_SCORE
                else -> ACCEPT_SCORE
            }
            if (score >= required) {
                found = true
                kx.update(x0 + matchX + templateW / 2f)
                ky.update(y0 + matchY + templateH / 2f)
                if (score >= TEMPLATE_UPDATE_SCORE) {
                    blendTemplate(frame, x0 + matchX, y0 + matchY, adaptive)
                }
            }
        }

        confidence = score
        if (found) {
            missTime = 0f
            missFrames = 0
            status = TrackingStatus.TRACKING
        } else {
            missTime += dt
            missFrames++
            if (missTime >= SEARCHING_TIMEOUT_S) {
                status = TrackingStatus.LOST
                kx.freeze()
                ky.freeze()
            } else {
                status = TrackingStatus.SEARCHING
                val decay = exp(-VELOCITY_DECAY_PER_S * dt)
                kx.decayVelocity(decay)
                ky.decayVelocity(decay)
            }
        }
        return sample(fw, fh)
    }

    /** Forgets the target; the next update() reports WAITING_FOR_TARGET. */
    fun reset() {
        release()
        status = TrackingStatus.WAITING_FOR_TARGET
        confidence = 0f
        lastTimestampNs = 0L
        missTime = 0f
        missFrames = 0
    }

    /** Frees native memory. The tracker must not be used afterwards. */
    fun release() {
        baseTemplate?.release()
        adaptiveTemplate?.release()
        baseTemplate = null
        adaptiveTemplate = null
    }

    fun destroy() {
        release()
        result.release()
    }

    private fun matchBest(roi: Mat, template: Mat) {
        Imgproc.matchTemplate(roi, template, result, Imgproc.TM_CCOEFF_NORMED)
        Core.patchNaNs(result, 0.0)
        val mm = Core.minMaxLoc(result)
        bestScore = mm.maxVal.toFloat()
        bestX = mm.maxLoc.x.toInt()
        bestY = mm.maxLoc.y.toInt()
    }

    private fun blendTemplate(frame: Mat, x: Int, y: Int, adaptive: Mat) {
        patchRect.x = x
        patchRect.y = y
        patchRect.width = templateW
        patchRect.height = templateH
        val patch = Mat(frame, patchRect)
        Core.addWeighted(adaptive, 1.0 - TEMPLATE_BLEND, patch, TEMPLATE_BLEND, 0.0, adaptive)
        patch.release()
    }

    private fun sample(frameW: Int, frameH: Int): TrackSample {
        if (status == TrackingStatus.WAITING_FOR_TARGET) {
            return TrackSample(status, 0f, 0f, 0f, 0f, 0f, frameW, frameH)
        }
        return TrackSample(
            status,
            confidence,
            kx.position.coerceIn(0f, frameW.toFloat()),
            ky.position.coerceIn(0f, frameH.toFloat()),
            kx.velocity,
            ky.velocity,
            frameW,
            frameH
        )
    }
}

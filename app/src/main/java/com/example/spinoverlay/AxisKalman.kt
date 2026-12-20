package com.example.spinoverlay

/**
 * Constant-velocity Kalman filter for one axis (state = position and velocity), written
 * without allocations so it can run on every camera frame. Two instances (x and y) smooth
 * the tracked position and provide a velocity for dead reckoning while the target is hidden.
 *
 * @param accelNoise process noise: how strongly the target may accelerate (px^2 / s^3).
 * @param measNoise measurement noise variance of the template matcher (px^2).
 */
class AxisKalman(
    private val accelNoise: Float = 300_000f,
    private val measNoise: Float = 9f
) {
    var position = 0f
        private set
    var velocity = 0f
        private set

    private var p00 = 0f
    private var p01 = 0f
    private var p10 = 0f
    private var p11 = 0f

    fun reset(initialPosition: Float) {
        position = initialPosition
        velocity = 0f
        p00 = measNoise
        p01 = 0f
        p10 = 0f
        p11 = 10_000f
    }

    /** Moves the state forward by [dt] seconds (P = F P F^T + Q). */
    fun predict(dt: Float) {
        position += velocity * dt

        val dt2 = dt * dt
        val dt3 = dt2 * dt
        val n00 = p00 + dt * (p10 + p01) + dt2 * p11 + accelNoise * dt3 / 3f
        val n01 = p01 + dt * p11 + accelNoise * dt2 / 2f
        val n10 = p10 + dt * p11 + accelNoise * dt2 / 2f
        val n11 = p11 + accelNoise * dt
        p00 = n00
        p01 = n01
        p10 = n10
        p11 = n11
    }

    /** Corrects the state with a measured position. */
    fun update(measurement: Float) {
        val s = p00 + measNoise
        val k0 = p00 / s
        val k1 = p10 / s
        val innovation = measurement - position

        position += k0 * innovation
        velocity += k1 * innovation

        val n00 = (1f - k0) * p00
        val n01 = (1f - k0) * p01
        val n10 = p10 - k1 * p00
        val n11 = p11 - k1 * p01
        p00 = n00
        p01 = n01
        p10 = n10
        p11 = n11
    }

    /** Gradually slows the extrapolated motion while the target is not visible. */
    fun decayVelocity(factor: Float) {
        velocity *= factor
    }

    /** Stops extrapolating completely (target lost). */
    fun freeze() {
        velocity = 0f
    }
}

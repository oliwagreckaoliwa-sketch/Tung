package com.example.spinoverlay

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AxisKalmanTest {

    private val dt = 1f / 30f

    @Test
    fun predictOnlyKeepsAStationaryTargetInPlace() {
        val k = AxisKalman()
        k.reset(100f)
        repeat(60) { k.predict(dt) }
        assertEquals(100f, k.position, 0.001f)
        assertEquals(0f, k.velocity, 0.001f)
    }

    @Test
    fun learnsVelocityOfAConstantlyMovingTarget() {
        val k = AxisKalman()
        k.reset(0f)
        val speed = 300f // px per second
        var truth = 0f
        repeat(90) {
            truth += speed * dt
            k.predict(dt)
            k.update(truth)
        }
        assertEquals(speed, k.velocity, speed * 0.1f)
        assertEquals(truth, k.position, 3f)
    }

    @Test
    fun smoothsJitterAroundAStationaryTarget() {
        val k = AxisKalman()
        k.reset(100f)
        var sign = 1f
        repeat(120) {
            k.predict(dt)
            k.update(100f + 3f * sign) // measurement jitter of +-3 px
            sign = -sign
        }
        assertTrue("filtered error should be smaller than the raw jitter", abs(k.position - 100f) < 2.5f)
    }

    @Test
    fun extrapolatesAndThenFreezesWhenTheTargetIsHidden() {
        val k = AxisKalman()
        k.reset(0f)
        var truth = 0f
        repeat(60) {
            truth += 200f * dt
            k.predict(dt)
            k.update(truth)
        }
        val before = k.position
        k.predict(dt)
        assertTrue("position keeps moving while coasting", k.position > before)

        k.freeze()
        val frozen = k.position
        repeat(30) { k.predict(dt) }
        assertEquals(frozen, k.position, 0.001f)
    }
}

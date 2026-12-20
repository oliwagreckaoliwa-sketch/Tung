package com.example.spinoverlay

/** High-level state of the automatic tracker. */
enum class TrackingStatus {
    /** Auto-tracking is not running (no screen capture). */
    OFF,

    /** Screen capture runs but no target has been selected yet. */
    WAITING_FOR_TARGET,

    /** Target found in the latest frame. */
    TRACKING,

    /** Target not found for a short while; the position is extrapolated. */
    SEARCHING,

    /** Target not found for too long; the overlay is hidden until it is found again. */
    LOST
}

/**
 * One tracker result, in pixels of the capture frame. Immutable so it can be handed from the
 * capture thread to the main thread safely.
 */
class TrackSample(
    val status: TrackingStatus,
    val confidence: Float,
    val x: Float,
    val y: Float,
    val vx: Float,
    val vy: Float,
    val frameWidth: Int,
    val frameHeight: Int
)

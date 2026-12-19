package com.aipro.camera.stabilizer

import kotlin.math.abs

/**
 * Conservative vision assist for the IMU horizon estimate.
 *
 * Angles from the image estimators describe the visible line in image coordinates (positive is
 * clockwise in the Y-down image). The IMU convention is positive clockwise device roll, so the
 * rear-camera mapping is inverted; a mirrored front-camera image reverses it again.
 *
 * Vision never replaces the IMU. It contributes a small, bounded correction only while its
 * timestamp is fresh and its confidence/angle are inside the estimator's accepted range.
 */
object HorizonFusion {
    data class VisionEstimate(
        val angleDegrees: Float,
        val confidence: Float,
        val timestampNanos: Long,
    )

    fun fuse(
        imuRollDegrees: Float,
        visual: VisualHorizonEstimator.Estimate?,
        neural: VisionEstimate?,
        timestampNanos: Long,
        mirrored: Boolean,
    ): Float {
        if (!imuRollDegrees.isFinite()) return 0f
        var weightedCorrection = 0f
        var totalWeight = 0f

        if (visual != null && visual.isUsable &&
            isFresh(visual.timestampNanos, timestampNanos, VISUAL_MAX_AGE_NANOS)
        ) {
            val candidate = imageAngleToDeviceRoll(visual.angleDegrees, mirrored)
            val weight = VISUAL_WEIGHT * visual.confidence.coerceIn(0f, 1f)
            weightedCorrection += shortestDelta(imuRollDegrees, candidate) * weight
            totalWeight += weight
        }

        if (neural != null && neural.angleDegrees.isFinite() &&
            neural.confidence.isFinite() && neural.confidence >= MIN_AI_CONFIDENCE &&
            abs(neural.angleDegrees) <= MAX_AI_ANGLE_DEGREES &&
            isFresh(neural.timestampNanos, timestampNanos, AI_MAX_AGE_NANOS)
        ) {
            val candidate = imageAngleToDeviceRoll(neural.angleDegrees, mirrored)
            val weight = AI_WEIGHT * neural.confidence.coerceIn(0f, 1f)
            weightedCorrection += shortestDelta(imuRollDegrees, candidate) * weight
            totalWeight += weight
        }

        if (totalWeight <= 0f) return normalize(imuRollDegrees)
        // A dominant non-horizon line must never be able to pull the level away from the IMU.
        val correction = (weightedCorrection / (1f + totalWeight))
            .coerceIn(-MAX_VISION_CORRECTION_DEGREES, MAX_VISION_CORRECTION_DEGREES)
        return normalize(imuRollDegrees + correction)
    }

    private fun imageAngleToDeviceRoll(angle: Float, mirrored: Boolean): Float =
        if (mirrored) angle else -angle

    private fun isFresh(sampleNanos: Long, nowNanos: Long, maxAgeNanos: Long): Boolean =
        sampleNanos > 0L && nowNanos >= sampleNanos && nowNanos - sampleNanos <= maxAgeNanos

    private fun shortestDelta(from: Float, to: Float): Float {
        var delta = (to - from) % 360f
        if (delta > 180f) delta -= 360f
        if (delta < -180f) delta += 360f
        return delta
    }

    private fun normalize(value: Float): Float {
        var result = value % 360f
        if (result > 180f) result -= 360f
        if (result < -180f) result += 360f
        return result
    }

    private const val VISUAL_WEIGHT = 0.12f
    private const val AI_WEIGHT = 0.18f
    private const val MIN_AI_CONFIDENCE = 0.70f
    private const val MAX_AI_ANGLE_DEGREES = 15f
    private const val VISUAL_MAX_AGE_NANOS = 350_000_000L
    private const val AI_MAX_AGE_NANOS = 500_000_000L
    private const val MAX_VISION_CORRECTION_DEGREES = 2.5f
}

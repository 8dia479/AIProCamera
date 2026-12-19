package com.aipro.camera.stabilizer

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Estimates the dominant near-horizontal line direction from the camera's luma plane.
 *
 * This is a lightweight classical-vision assist, not a neural-network result. Its image-space
 * angle uses clockwise-positive coordinates with Y pointing down; HorizonFusion maps it to the
 * IMU convention and applies only a confidence-gated, bounded correction.
 */
class VisualHorizonEstimator {
    data class Estimate(
        val angleDegrees: Float = 0f,
        val confidence: Float = 0f,
        val edgeSamples: Int = 0,
        val timestampNanos: Long = 0L,
    ) {
        val isUsable: Boolean get() = confidence >= MIN_CONFIDENCE &&
            edgeSamples >= MIN_EDGE_SAMPLES && abs(angleDegrees) <= MAX_ANGLE_DEGREES
    }

    private data class EdgePoint(val x: Double, val y: Double, val weight: Double)

    fun estimate(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        timestampNanos: Long = 0L,
    ): Estimate {
        if (width < 16 || height < 16 || rowStride <= 0 || pixelStride <= 0) return Estimate()
        val limit = buffer.limit()
        val points = ArrayList<EdgePoint>(2048)
        var weightSum = 0.0
        var sumX = 0.0
        var sumY = 0.0

        // Sample every 3 pixels. Require a strong vertical luma gradient so texture and
        // vertical edges contribute less to the dominant horizontal-line direction.
        val step = 3
        // Keep full vertical sampling: a one-pixel horizon can fall between stepped rows.
        // Horizontal decimation still bounds the work while avoiding phase-dependent misses.
        for (y in 2 until height - 2) {
            for (x in 2 until width - 2 step step) {
                val gx = sobelX(buffer, x, y, rowStride, pixelStride, limit)
                val gy = sobelY(buffer, x, y, rowStride, pixelStride, limit)
                val magnitude = sqrt((gx * gx + gy * gy).toDouble()).toFloat()
                if (magnitude < EDGE_THRESHOLD || abs(gy) < abs(gx) * HORIZONTAL_EDGE_RATIO) continue
                val weight = magnitude.toDouble()
                val px = x.toDouble() / width
                val py = y.toDouble() / height
                points += EdgePoint(px, py, weight)
                weightSum += weight
                sumX += px * weight
                sumY += py * weight
            }
        }

        if (points.size < MIN_EDGE_SAMPLES || weightSum <= 0.0) {
            return Estimate(edgeSamples = points.size, timestampNanos = timestampNanos)
        }
        val meanX = sumX / weightSum
        val meanY = sumY / weightSum
        var xx = 0.0
        var yy = 0.0
        var xy = 0.0
        for (point in points) {
            val dx = point.x - meanX
            val dy = point.y - meanY
            // Use the same gradient-magnitude weights for centroid and covariance.
            xx += dx * dx * point.weight
            yy += dy * dy * point.weight
            xy += dx * dy * point.weight
        }
        val trace = xx + yy
        if (trace <= 1e-9) return Estimate(edgeSamples = points.size, timestampNanos = timestampNanos)
        val discriminant = sqrt(((xx - yy) * (xx - yy) + 4.0 * xy * xy).coerceAtLeast(0.0))
        val major = (trace + discriminant) * 0.5
        val minor = (trace - discriminant) * 0.5
        val confidence = ((major - minor) / major.coerceAtLeast(1e-9)).toFloat()
        val angle = Math.toDegrees(0.5 * atan2(2.0 * xy, xx - yy)).toFloat()
        return Estimate(
            angleDegrees = angle.coerceIn(-45f, 45f),
            confidence = confidence.coerceIn(0f, 1f),
            edgeSamples = points.size,
            timestampNanos = timestampNanos,
        )
    }

    private fun sample(buffer: ByteBuffer, x: Int, y: Int, rowStride: Int, pixelStride: Int, limit: Int): Int {
        val index = y * rowStride + x * pixelStride
        if (index < 0 || index >= limit) return 0
        return buffer.get(index).toInt() and 0xFF
    }

    private fun sobelX(b: ByteBuffer, x: Int, y: Int, row: Int, pixel: Int, limit: Int): Int =
        -sample(b, x - 1, y - 1, row, pixel, limit) + sample(b, x + 1, y - 1, row, pixel, limit) -
            2 * sample(b, x - 1, y, row, pixel, limit) + 2 * sample(b, x + 1, y, row, pixel, limit) -
            sample(b, x - 1, y + 1, row, pixel, limit) + sample(b, x + 1, y + 1, row, pixel, limit)

    private fun sobelY(b: ByteBuffer, x: Int, y: Int, row: Int, pixel: Int, limit: Int): Int =
        -sample(b, x - 1, y - 1, row, pixel, limit) - 2 * sample(b, x, y - 1, row, pixel, limit) -
            sample(b, x + 1, y - 1, row, pixel, limit) + sample(b, x - 1, y + 1, row, pixel, limit) +
            2 * sample(b, x, y + 1, row, pixel, limit) + sample(b, x + 1, y + 1, row, pixel, limit)

    private companion object {
        const val EDGE_THRESHOLD = 48f
        const val HORIZONTAL_EDGE_RATIO = 1.25f
        const val MIN_EDGE_SAMPLES = 24
        const val MIN_CONFIDENCE = 0.72f
        const val MAX_ANGLE_DEGREES = 12f
    }
}

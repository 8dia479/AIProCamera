package com.aipro.camera

import com.aipro.camera.stabilizer.VisualHorizonEstimator
import java.nio.ByteBuffer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualHorizonEstimatorTest {
    @Test
    fun `horizontal boundary returns near zero angle and preserves timestamp`() {
        val image = syntheticLuma(160, 120, 0f)
        val estimate = VisualHorizonEstimator().estimate(image, 160, 120, 160, 1, 1234L)
        assertTrue("angle=${estimate.angleDegrees}", kotlin.math.abs(estimate.angleDegrees) < 2f)
        assertTrue("samples=${estimate.edgeSamples}", estimate.edgeSamples >= 24)
        assertTrue("timestamp=${estimate.timestampNanos}", estimate.timestampNanos == 1234L)
        assertTrue("confidence=${estimate.confidence}", estimate.isUsable)
    }

    @Test
    fun `horizontal boundaries at different row phases are detected`() {
        for (offset in -3..3) {
            val image = syntheticLuma(160, 120, 0f, offset.toFloat())
            val estimate = VisualHorizonEstimator().estimate(image, 160, 120, 160, 1)
            assertTrue("offset=$offset samples=${estimate.edgeSamples}", estimate.edgeSamples >= 24)
            assertTrue("offset=$offset confidence=${estimate.confidence}", estimate.isUsable)
        }
    }

    @Test
    fun `diagonal boundary estimates its tilt`() {
        val expected = 7f
        val image = syntheticLuma(160, 120, expected)
        val estimate = VisualHorizonEstimator().estimate(image, 160, 120, 160, 1)
        assertTrue("angle=${estimate.angleDegrees}", kotlin.math.abs(estimate.angleDegrees - expected) < 3f)
    }

    @Test
    fun `blank frame is rejected`() {
        val image = ByteBuffer.allocate(160 * 120)
        val estimate = VisualHorizonEstimator().estimate(image, 160, 120, 160, 1, 99L)
        assertFalse(estimate.isUsable)
        assertTrue(estimate.edgeSamples == 0)
        assertTrue(estimate.timestampNanos == 99L)
    }

    @Test
    fun `vertical boundary is not mistaken for horizon`() {
        val width = 160
        val height = 120
        val bytes = ByteArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            bytes[y * width + x] = if (x > width / 2) 220.toByte() else 30.toByte()
        }
        val estimate = VisualHorizonEstimator().estimate(ByteBuffer.wrap(bytes), width, height, width, 1)
        assertFalse(estimate.isUsable)
    }

    private fun syntheticLuma(width: Int, height: Int, angleDegrees: Float, verticalOffset: Float = 0f): ByteBuffer {
        val bytes = ByteArray(width * height)
        val slope = kotlin.math.tan(Math.toRadians(angleDegrees.toDouble()))
        for (y in 0 until height) for (x in 0 until width) {
            val boundary = height * 0.5 + verticalOffset + (x - width * 0.5) * slope
            bytes[y * width + x] = if (y > boundary) 220.toByte() else 30.toByte()
        }
        return ByteBuffer.wrap(bytes)
    }
}

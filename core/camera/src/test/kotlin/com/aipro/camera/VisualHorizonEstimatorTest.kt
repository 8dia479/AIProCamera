package com.aipro.camera

import com.aipro.camera.stabilizer.VisualHorizonEstimator
import java.nio.ByteBuffer
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualHorizonEstimatorTest {
    @Test
    fun `horizontal boundary returns near zero angle`() {
        val image = syntheticLuma(160, 120, 0f)
        val estimate = VisualHorizonEstimator().estimate(image, 160, 120, 160, 1)
        assertTrue("angle=${estimate.angleDegrees}", kotlin.math.abs(estimate.angleDegrees) < 2f)
        assertTrue("samples=${estimate.edgeSamples}", estimate.edgeSamples >= 24)
    }

    @Test
    fun `diagonal boundary estimates its tilt`() {
        val expected = 7f
        val image = syntheticLuma(160, 120, expected)
        val estimate = VisualHorizonEstimator().estimate(image, 160, 120, 160, 1)
        assertTrue("angle=${estimate.angleDegrees}", kotlin.math.abs(estimate.angleDegrees - expected) < 3f)
    }

    private fun syntheticLuma(width: Int, height: Int, angleDegrees: Float): ByteBuffer {
        val bytes = ByteArray(width * height)
        val slope = kotlin.math.tan(Math.toRadians(angleDegrees.toDouble()))
        for (y in 0 until height) for (x in 0 until width) {
            val boundary = height * 0.5 + (x - width * 0.5) * slope
            bytes[y * width + x] = if (y > boundary) 220.toByte() else 30.toByte()
        }
        return ByteBuffer.wrap(bytes)
    }
}

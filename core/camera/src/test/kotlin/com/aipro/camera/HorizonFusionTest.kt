package com.aipro.camera

import com.aipro.camera.stabilizer.HorizonFusion
import com.aipro.camera.stabilizer.VisualHorizonEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HorizonFusionTest {
    @Test
    fun `rear camera converts image slope to opposite device roll`() {
        val visual = VisualHorizonEstimator.Estimate(5f, 0.95f, 100, NOW)
        val fused = HorizonFusion.fuse(0f, visual, null, NOW, mirrored = false)
        assertEquals(-0.51f, fused, 0.04f)
    }

    @Test
    fun `mirrored front camera reverses image slope mapping`() {
        val visual = VisualHorizonEstimator.Estimate(5f, 0.95f, 100, NOW)
        val fused = HorizonFusion.fuse(0f, visual, null, NOW, mirrored = true)
        assertEquals(0.51f, fused, 0.04f)
    }

    @Test
    fun `stale visual estimate cannot move imu`() {
        val visual = VisualHorizonEstimator.Estimate(8f, 0.99f, 100, NOW - 1_000_000_000L)
        assertEquals(12f, HorizonFusion.fuse(12f, visual, null, NOW, false), 0.0001f)
    }

    @Test
    fun `low confidence neural estimate is ignored`() {
        val ai = HorizonFusion.VisionEstimate(8f, 0.4f, NOW)
        assertEquals(12f, HorizonFusion.fuse(12f, null, ai, NOW, false), 0.0001f)
    }

    @Test
    fun `neural estimate contributes bounded correction`() {
        val ai = HorizonFusion.VisionEstimate(-12f, 0.95f, NOW)
        val fused = HorizonFusion.fuse(0f, null, ai, NOW, false)
        assertEquals(1.75f, fused, 0.03f)
    }

    @Test
    fun `vision cannot override a large imu disagreement`() {
        val visual = VisualHorizonEstimator.Estimate(-90f, 1f, 100, NOW)
        val fused = HorizonFusion.fuse(40f, visual, null, NOW, false)
        assertEquals(40f, fused, 0.0001f)
    }

    private companion object {
        const val NOW = 10_000_000_000L
    }
}

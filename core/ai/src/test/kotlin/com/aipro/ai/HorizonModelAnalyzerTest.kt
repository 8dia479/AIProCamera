package com.aipro.ai

import com.aipro.ai.scene.HorizonModelAnalyzer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HorizonModelAnalyzerTest {
    @Test
    fun `high confidence bounded angle is usable`() {
        assertTrue(HorizonModelAnalyzer.Estimate(4.5f, 0.91f, 100L).isUsable)
    }

    @Test
    fun `low confidence is rejected`() {
        assertFalse(HorizonModelAnalyzer.Estimate(1f, 0.2f, 100L).isUsable)
    }

    @Test
    fun `out of range angle is rejected`() {
        assertFalse(HorizonModelAnalyzer.Estimate(22f, 0.99f, 100L).isUsable)
    }

    @Test
    fun `non finite values are rejected`() {
        assertFalse(HorizonModelAnalyzer.Estimate(Float.NaN, 0.99f, 100L).isUsable)
    }
}

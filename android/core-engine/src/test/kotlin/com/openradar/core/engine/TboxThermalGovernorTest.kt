package com.openradar.core.engine

import com.openradar.core.engine.ar.TboxThermalGovernor
import com.openradar.core.engine.ar.ThermalThrottleTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TboxThermalGovernorTest {

    @Test
    fun parseRawSysfsTempHandlesMillidegreesAndInvalidSentinels() {
        assertEquals(56.7f, TboxThermalGovernor.parseRawSysfsTempC("56700\n"), 0.01f)
        assertEquals(50.2f, TboxThermalGovernor.parseRawSysfsTempC("50157"), 0.05f)
        assertEquals(61.0f, TboxThermalGovernor.parseRawSysfsTempC("61"), 0.01f)
        assertTrue(TboxThermalGovernor.parseRawSysfsTempC("-273000").isNaN())
        assertTrue(TboxThermalGovernor.parseRawSysfsTempC("-40000").isNaN())
        assertTrue(TboxThermalGovernor.parseRawSysfsTempC("invalid").isNaN())
    }

    @Test
    fun escalatesImmediatelyAndRequiresHysteresisPlusHoldToRecover() {
        val gov = TboxThermalGovernor(minCooldownHoldMs = 8_000L)

        // Nominal cruising temps (57C SoC, 56C NPU, 50C skin)
        val s0 = gov.update(57f, 56f, 50f, 0, governorEnabled = true, nowMs = 1_000L)
        assertEquals(ThermalThrottleTier.NOMINAL, s0.tier)
        assertEquals(200L, s0.targetVisionIntervalMs)
        assertTrue(s0.signOcrAllowed)
        assertTrue(s0.pathPlotAllowed)

        // Escalates immediately to WARM at 69C SoC
        val s1 = gov.update(69f, 67f, 52f, 0, governorEnabled = true, nowMs = 3_000L)
        assertEquals(ThermalThrottleTier.WARM, s1.tier)
        assertEquals(300L, s1.targetVisionIntervalMs)

        // Drops slightly to 65C (above 62C exit hysteresis) -> stays WARM
        val s2 = gov.update(65f, 64f, 51f, 0, governorEnabled = true, nowMs = 20_000L)
        assertEquals(ThermalThrottleTier.WARM, s2.tier)

        // Escalates straight to CRITICAL on 84C SoC
        val s3 = gov.update(84f, 82f, 62f, 0, governorEnabled = true, nowMs = 25_000L)
        assertEquals(ThermalThrottleTier.CRITICAL, s3.tier)
        assertEquals(1_000L, s3.targetVisionIntervalMs)
        assertFalse(s3.signOcrAllowed)
        assertFalse(s3.pathPlotAllowed)

        // Drops to cool 58C -> starts cooldown timer, does NOT drop immediately before 8s hold
        val s4 = gov.update(58f, 57f, 47f, 0, governorEnabled = true, nowMs = 30_000L)
        assertEquals(ThermalThrottleTier.CRITICAL, s4.tier)

        // After 8.5s sustained cool, steps down one tier cleanly (CRITICAL -> THROTTLED)
        val s5 = gov.update(58f, 57f, 47f, 0, governorEnabled = true, nowMs = 38_500L)
        assertEquals(ThermalThrottleTier.THROTTLED, s5.tier)
        assertEquals(500L, s5.targetVisionIntervalMs)
        assertTrue(s5.signOcrAllowed)
    }

    @Test
    fun androidThermalHalStatusOverridesWhenSysfsUnavailable() {
        val gov = TboxThermalGovernor()
        val s = gov.update(Float.NaN, Float.NaN, Float.NaN, androidThermalStatus = 2, nowMs = 1_000L)
        assertEquals(ThermalThrottleTier.THROTTLED, s.tier)
        assertTrue(s.throttlingActive)
    }

    @Test
    fun enclosedAutomotiveTboxSkinCruiseTempDoesNotTrapCritical() {
        val gov = TboxThermalGovernor()
        // Typical enclosed console Tbox: 66C SoC, 65C NPU, 63C internal PCB/skin, ThermalHAL=0
        val s = gov.update(66f, 65f, 63f, androidThermalStatus = 0, governorEnabled = true, nowMs = 1_000L)
        assertEquals(ThermalThrottleTier.NOMINAL, s.tier)
        assertTrue(s.pathPlotAllowed)
        assertTrue(s.signOcrAllowed)
    }
}

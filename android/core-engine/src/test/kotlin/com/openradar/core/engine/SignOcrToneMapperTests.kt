package com.openradar.core.engine

import com.openradar.core.engine.ar.SignOcrToneMapper
import com.openradar.core.engine.ar.SignOcrToneMapper.LumaStats
import com.openradar.core.engine.ar.SignOcrToneMapper.ToneMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SignOcrToneMapperTests {

    private fun grayOf(argb: Int): Int = argb and 0xFF

    @Test
    fun nightShadowLiftBoostsDimSignsWhileKeepingDarkNoiseFloorAndHighlightsUncrushed() {
        // Dark HEVC sky/tree noise floor (y <= 14) stays near black
        assertTrue(grayOf(SignOcrToneMapper.NIGHT_SHADOW_LIFT_LUT[0]) == 0)
        assertTrue(grayOf(SignOcrToneMapper.NIGHT_SHADOW_LIFT_LUT[10]) <= 5)

        // Dim off-axis sign (white face y=45 vs black digits y=18) gets strong contrast boost
        val dimDigit = grayOf(SignOcrToneMapper.NIGHT_SHADOW_LIFT_LUT[18])
        val dimFace = grayOf(SignOcrToneMapper.NIGHT_SHADOW_LIFT_LUT[45])
        assertTrue("Expected dim sign white face lifted >= 80, got $dimFace", dimFace >= 80)
        assertTrue("Expected dim sign contrast >= 50, got ${dimFace - dimDigit}", (dimFace - dimDigit) >= 50)

        // Bright retroreflective headlight sign (y=235) is smoothly compressed, NOT clipped to 255
        val brightFace = grayOf(SignOcrToneMapper.NIGHT_SHADOW_LIFT_LUT[235])
        assertTrue("Expected y=235 preserved below 255, got $brightFace", brightFace in 235..252)
    }

    @Test
    fun nightGlareRecoveryExpandsHeadlightBloomedSignContrast() {
        // Dark surroundings (y <= 85) stay suppressed near black
        assertTrue(grayOf(SignOcrToneMapper.NIGHT_GLARE_RECOVERY_LUT[40]) <= 10)
        assertTrue(grayOf(SignOcrToneMapper.NIGHT_GLARE_RECOVERY_LUT[85]) <= 14)

        // Glare-bloomed black digits (y=155) vs bright retroreflective face (y=240) gain crisp separation
        val glareDigit = grayOf(SignOcrToneMapper.NIGHT_GLARE_RECOVERY_LUT[155])
        val glareFace = grayOf(SignOcrToneMapper.NIGHT_GLARE_RECOVERY_LUT[240])
        assertTrue("Expected glare contrast >= 120, got ${glareFace - glareDigit}", (glareFace - glareDigit) >= 120)
        assertTrue("Expected glare digit pulled darker (< 120), got $glareDigit", glareDigit < 120)
    }

    @Test
    fun modeSelectionAlternatesShadowLiftAndGlareRecoveryOnlyWhenHighlightsExist() {
        val daylight = LumaStats(meanLuma = 110, p95Luma = 210, maxLuma = 245)
        for (slot in 0..7) {
            assertEquals(ToneMode.DAYLIGHT, SignOcrToneMapper.selectMode(daylight, slot))
        }

        // Pitch-dark rural road with no bright sign/headlight pixels stays on SHADOW_LIFT
        val pitchDark = LumaStats(meanLuma = 16, p95Luma = 38, maxLuma = 92)
        for (slot in 0..7) {
            assertEquals(ToneMode.NIGHT_SHADOW_LIFT, SignOcrToneMapper.selectMode(pitchDark, slot))
        }

        // Night highway with bright headlight-lit sign (max >= 120) alternates shadow-lift and glare-recovery
        val nightWithBrightSign = LumaStats(meanLuma = 24, p95Luma = 70, maxLuma = 225)
        assertEquals(ToneMode.NIGHT_SHADOW_LIFT, SignOcrToneMapper.selectMode(nightWithBrightSign, 0))
        assertEquals(ToneMode.NIGHT_GLARE_RECOVERY, SignOcrToneMapper.selectMode(nightWithBrightSign, 1))
        assertEquals(ToneMode.NIGHT_SHADOW_LIFT, SignOcrToneMapper.selectMode(nightWithBrightSign, 2))
        assertEquals(ToneMode.NIGHT_SHADOW_LIFT, SignOcrToneMapper.selectMode(nightWithBrightSign, 3))
        assertEquals(ToneMode.NIGHT_GLARE_RECOVERY, SignOcrToneMapper.selectMode(nightWithBrightSign, 7))
    }

    @Test
    fun applyToArgbInPlaceLiftsSyntheticDarkNightSignBitmap() {
        val w = 32
        val h = 32
        val px = IntArray(w * h) { (0xFF shl 24) or (12 shl 16) or (12 shl 8) or 12 }
        // Place a dim 8x8 white sign patch at luma=52 in the center
        for (y in 12 until 20) {
            for (x in 12 until 20) {
                px[y * w + x] = (0xFF shl 24) or (52 shl 16) or (52 shl 8) or 52
            }
        }
        val (stats, mode) = SignOcrToneMapper.applyToArgbInPlace(px, w, h, slotIndex = 0)
        assertTrue(stats.isNightScene)
        assertEquals(ToneMode.NIGHT_SHADOW_LIFT, mode)
        assertTrue(grayOf(px[0]) <= 5) // dark background stays black
        assertTrue(grayOf(px[15 * w + 15]) >= 95) // dim sign patch lifted strongly
    }
}

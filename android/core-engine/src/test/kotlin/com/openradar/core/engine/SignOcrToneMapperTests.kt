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

        // Moderate night frame (120..184) keeps 25% glare recovery / 75% shadow lift
        val moderateNight = LumaStats(meanLuma = 24, p95Luma = 65, maxLuma = 150)
        assertEquals(ToneMode.NIGHT_SHADOW_LIFT, SignOcrToneMapper.selectMode(moderateNight, 0))
        assertEquals(ToneMode.NIGHT_GLARE_RECOVERY, SignOcrToneMapper.selectMode(moderateNight, 1))
        assertEquals(ToneMode.NIGHT_SHADOW_LIFT, SignOcrToneMapper.selectMode(moderateNight, 2))
        assertEquals(ToneMode.NIGHT_SHADOW_LIFT, SignOcrToneMapper.selectMode(moderateNight, 3))
        assertEquals(ToneMode.NIGHT_GLARE_RECOVERY, SignOcrToneMapper.selectMode(moderateNight, 7))

        // Bright headlight-illuminated sign (max >= 185) alternates 50% glare recovery on every odd slot
        val nightWithBrightSign = LumaStats(meanLuma = 24, p95Luma = 70, maxLuma = 225)
        assertEquals(ToneMode.NIGHT_SHADOW_LIFT, SignOcrToneMapper.selectMode(nightWithBrightSign, 0))
        assertEquals(ToneMode.NIGHT_GLARE_RECOVERY, SignOcrToneMapper.selectMode(nightWithBrightSign, 1))
        assertEquals(ToneMode.NIGHT_SHADOW_LIFT, SignOcrToneMapper.selectMode(nightWithBrightSign, 2))
        assertEquals(ToneMode.NIGHT_GLARE_RECOVERY, SignOcrToneMapper.selectMode(nightWithBrightSign, 3))
        assertEquals(ToneMode.NIGHT_GLARE_RECOVERY, SignOcrToneMapper.selectMode(nightWithBrightSign, 7))
    }

    @Test
    fun findBrightSignCropLocatesShoulderSignAndIgnoresInnerLaneHeadlights() {
        val w = 400
        val h = 240
        val px = IntArray(w * h) { (0xFF shl 24) or (14 shl 16) or (14 shl 8) or 14 }
        // Inner-lane oncoming headlight blob at left edge of right-side ROI (x = 8..28, y = 110..130) -> must be ignored
        for (y in 110 until 130) {
            for (x in 8 until 28) {
                px[y * w + x] = (0xFF shl 24) or (255 shl 16) or (255 shl 8) or 255
            }
        }
        // Compact bright retroreflective speed sign on right shoulder (x = 290..312, y = 80..112)
        for (y in 80 until 112) {
            for (x in 290 until 312) {
                px[y * w + x] = (0xFF shl 24) or (220 shl 16) or (220 shl 8) or 220
            }
        }
        val stats = SignOcrToneMapper.analyzeArgbLuma(px, w, h)
        val crop = SignOcrToneMapper.findBrightSignCrop(px, w, h, stats, scanLeftSide = false)
        assertTrue("Expected bright shoulder sign crop to be found", crop != null)
        assertTrue("Crop must contain sign X=300 (got ${crop!!.x0}..${crop.x0 + crop.width})", 300 in crop.x0..(crop.x0 + crop.width))
        assertTrue("Crop must contain sign Y=96 (got ${crop.y0}..${crop.y0 + crop.height})", 96 in crop.y0..(crop.y0 + crop.height))
        assertTrue("Crop must NOT center on inner-lane headlight X=18", crop.x0 > 60)

        // Post-LUT overrideBrightThresh produces the exact same region on mapped grayscale frames
        val mode = ToneMode.NIGHT_GLARE_RECOVERY
        SignOcrToneMapper.applyLutInPlace(px, w, h, mode)
        val rawThresh = maxOf(95, (stats.p95Luma + 35).coerceAtMost(175))
        val mappedThresh = SignOcrToneMapper.lutFor(mode)[rawThresh] and 0xFF
        val mappedCrop = SignOcrToneMapper.findBrightSignCrop(px, w, h, stats, scanLeftSide = false, overrideBrightThresh = mappedThresh)
        assertTrue("Expected post-LUT bright sign crop to match", mappedCrop != null)
        assertTrue(300 in mappedCrop!!.x0..(mappedCrop.x0 + mappedCrop.width))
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

    @Test
    fun fillAdaptiveLutStretchesCompressedWdrAtlasDaylightWhilePreservingBrightSun() {
        // Real 12-bit WDR overcast Atlas frame stats observed on Comma Four: mean=92, p95=165, max=182
        val wdrStats = LumaStats(meanLuma = 92, p95Luma = 165, maxLuma = 182)
        val lut = IntArray(256)
        SignOcrToneMapper.fillAdaptiveLut(ToneMode.DAYLIGHT, wdrStats, lut)
        val stretchedWhite = grayOf(lut[175])
        val staticWhite = grayOf(SignOcrToneMapper.DAYLIGHT_LUT[175])
        assertTrue(
            "Adaptive WDR LUT should boost white sign y=175 well above static LUT ($stretchedWhite vs $staticWhite)",
            stretchedWhite >= 225 && stretchedWhite > staticWhite + 35,
        )
        assertTrue("Dark ink y=28 should stay dark (< 35), got ${grayOf(lut[28])}", grayOf(lut[28]) < 35)

        // Bright sunny daylight keeps full highlight headroom without blowing out
        val sunnyStats = LumaStats(meanLuma = 140, p95Luma = 225, maxLuma = 250)
        SignOcrToneMapper.fillAdaptiveLut(ToneMode.DAYLIGHT, sunnyStats, lut)
        assertEquals(grayOf(SignOcrToneMapper.DAYLIGHT_LUT[180]), grayOf(lut[180]))
    }
}

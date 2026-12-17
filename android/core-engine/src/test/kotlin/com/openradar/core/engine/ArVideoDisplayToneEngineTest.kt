package com.openradar.core.engine

import com.openradar.core.engine.ar.ArVideoDisplayToneEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArVideoDisplayToneEngineTest {

    private fun evalNeutral(matrix: FloatArray, v: Float): Float {
        // For neutral gray RGB=(v, v, v), R' = (m0+m1+m2)*v + m4
        val out = (matrix[0] + matrix[1] + matrix[2]) * v + matrix[4]
        return out.coerceIn(0f, 255f)
    }

    @Test
    fun washedOut4kAtlasDaylightLiftsToNaturalContrastAndPeelsGrayVeil() {
        // Exact live 4K Atlas overcast parking-lot histogram (p5=29, p50=55, p95=89)
        val t = ArVideoDisplayToneEngine.computeTarget(p5 = 29, p50 = 55, p95 = 89)
        val m = t.toColorMatrixArray()
        assertEquals(20, m.size)
        assertEquals(1f, m[18], 1e-5f) // Alpha preserved
        assertEquals(0f, m[19], 1e-5f)

        assertTrue("Washed-out daylight must remove lifted gray floor (b=${t.blackCut})", t.blackCut in 16f..24f)
        assertTrue("Washed-out 4K Atlas must stretch gain cleanly (g=${t.gain})", t.gain in 2.2f..2.85f)
        val outP5 = evalNeutral(m, 29f)
        val outP50 = evalNeutral(m, 55f)
        val outP95 = evalNeutral(m, 89f)
        assertTrue("Dark tires must become crisp rich shadow (outP5=$outP5)", outP5 in 14f..34f)
        assertTrue("Midtones must lift out of muddy gray (outP50=$outP50)", outP50 in 85f..120f)
        assertTrue("Overcast sky & white cars must lift near 190..215 (outP95=$outP95)", outP95 in 185f..218f)
    }

    @Test
    fun brightDaylightOrFixedUpstreamStreamRelaxesGainWithoutBlowout() {
        // Standard WIDE daylight (p5=39, p50=137, p95=178)
        val wide = ArVideoDisplayToneEngine.computeTarget(p5 = 39, p50 = 137, p95 = 178)
        val wideOut95 = evalNeutral(wide.toColorMatrixArray(), 178f)
        assertTrue("WIDE daylight gain must stay modest (g=${wide.gain})", wide.gain in 1.15f..1.45f)
        assertTrue("WIDE highlights must stay clean below 215 (out95=$wideOut95)", wideOut95 in 190f..215f)

        // Bright sunny / already-bright upstream stream (p5=20, p50=135, p95=225)
        val sunny = ArVideoDisplayToneEngine.computeTarget(p5 = 20, p50 = 135, p95 = 225)
        val sunnyOut95 = evalNeutral(sunny.toColorMatrixArray(), 225f)
        assertTrue("Bright sunny stream must relax gain near unity (g=${sunny.gain})", sunny.gain <= 1.12f)
        assertTrue("Bright sunny highlights must not clip to 255 (out95=$sunnyOut95)", sunnyOut95 <= 232f)
    }

    @Test
    fun nightScenesCapGainAndNeverCrushTrueBlacks() {
        // Unexpanded limited-range night highway (p5=16, p50=22, p95=52)
        val nightLimited = ArVideoDisplayToneEngine.computeTarget(p5 = 16, p50 = 22, p95 = 52)
        assertEquals(0f, nightLimited.dayFactor, 1e-4f)
        assertTrue("Night gain must stay capped <= 1.40x (g=${nightLimited.gain})", nightLimited.gain <= 1.40f + 1e-4f)
        val nightBlackOut = evalNeutral(nightLimited.toColorMatrixArray(), 16f)
        assertTrue("Unexpanded Y=16 night sky must drop to clean dark black (out=$nightBlackOut)", nightBlackOut <= 10f)

        // Already-expanded true-black night scene (p5=2, p50=14, p95=48)
        val nightExpanded = ArVideoDisplayToneEngine.computeTarget(p5 = 2, p50 = 14, p95 = 48)
        assertEquals("Already-black night shadows must have zero blackCut", 0f, nightExpanded.blackCut, 1e-4f)
        assertTrue("Night gain must stay capped <= 1.40x", nightExpanded.gain <= 1.40f + 1e-4f)
    }

    @Test
    fun updateFromArgbAndEmaSmoothingAdaptCleanlyAcrossCameraSwitches() {
        val engine = ArVideoDisplayToneEngine(emaAlpha = 0.25f)
        val w = 160
        val h = 90
        // Synthetic washed-out 4K Atlas frame: bottom half gray 32, top half overcast sky 90
        val dimAtlas = IntArray(w * h) { idx ->
            val y = idx / w
            val v = if (y < h / 2) 90 else 32
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val first = engine.updateFromArgb(dimAtlas, w, h)
        assertTrue("First frame snaps immediately to washed-out target (g=${first.gain})", first.gain >= 2.2f)
        assertFalse("Identical steady frame must not trigger unnecessary GPU paint churn", first.differsMateriallyFrom(engine.updateFromArgb(dimAtlas, w, h)))

        // Sudden bright daylight frame (road 30, bright sky 195) must smooth gradually via EMA
        val brightFrame = IntArray(w * h) { idx ->
            val y = idx / w
            val v = if (y < h / 2) 195 else 30
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val step1 = engine.updateFromArgb(brightFrame, w, h)
        assertTrue("EMA must smooth transitions smoothly instead of snapping", step1.gain > 1.8f && step1.gain < first.gain)

        // Reset on camera switch snaps immediately on next frame
        engine.reset()
        val snapped = engine.updateFromArgb(brightFrame, w, h)
        assertTrue("After camera-switch reset, bright frame must snap immediately (g=${snapped.gain})", snapped.gain <= 1.25f)
    }
}

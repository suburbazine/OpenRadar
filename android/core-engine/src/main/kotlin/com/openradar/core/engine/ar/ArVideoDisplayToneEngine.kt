package com.openradar.core.engine.ar

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Real-time adaptive GPU display tone, black-level, contrast, and saturation engine for live
 * Comma Four video rendered into Android's hardware `TextureView`.
 *
 * Solves two root causes of washed-out / gray-tinted video on automotive T-Box displays:
 * 1. **Limited-Range (`Y = 16..235`) Gray Veil:** When hardware HEVC streams omit VUI color-range
 *    flags, black floors render as lifted milky gray (`RGB 16..32`) instead of rich black.
 * 2. **Compressed 4K WDR / Overcast Dynamic Range:** When an incoming stream arrives with crushed
 *    highlights (`p95 ~ 85..110`) and low contrast compared to the Comma OLED or windshield view,
 *    smoothly stretches dynamic range toward crisp natural brightness (`p95 ~ 200..212`) in
 *    daylight/overcast while strictly capping gain at night (`<= 1.40x`) to keep night skies clean.
 *
 * Because tone parameters adapt continuously to live frame percentiles `(p5, p50, p95)`, any future
 * upstream brightness improvements on Comma Four automatically relax display gain back toward unity
 * without over-exposure or clipping.
 *
 * Outputs a standard 20-float Android `ColorMatrix` (`4x5` RGBA) applied on the GPU by HWUI at
 * 60 FPS with zero CPU per-pixel rendering overhead and zero mutation of the raw pixels read by
 * `TboxVisionEngine` or Sign OCR.
 */
data class ArVideoDisplayToneParams(
    val blackCut: Float = 0f,
    val gain: Float = 1f,
    val saturation: Float = 1f,
    val inP5: Int = 0,
    val inP50: Int = 128,
    val inP95: Int = 220,
    val dayFactor: Float = 1f,
) {
    /** Builds the exact 20-element Android `ColorMatrix` combining black-cut, contrast gain, and saturation. */
    fun toColorMatrixArray(): FloatArray {
        val g = gain.coerceIn(0.85f, 3.0f)
        val b = blackCut.coerceIn(0f, 32f)
        val s = saturation.coerceIn(0.85f, 1.35f)
        val inv = 1f - s
        // Standard Android ColorMatrix BT.709 luminance weights
        val rw = 0.213f * inv
        val gw = 0.715f * inv
        val bw = 0.072f * inv
        val offset = -g * b
        return floatArrayOf(
            (rw + s) * g, gw * g, bw * g, 0f, offset,
            rw * g, (gw + s) * g, bw * g, 0f, offset,
            rw * g, gw * g, (bw + s) * g, 0f, offset,
            0f, 0f, 0f, 1f, 0f,
        )
    }

    fun differsMateriallyFrom(other: ArVideoDisplayToneParams?): Boolean {
        if (other == null) return true
        return abs(gain - other.gain) >= 0.025f ||
            abs(blackCut - other.blackCut) >= 0.6f ||
            abs(saturation - other.saturation) >= 0.015f
    }
}

class ArVideoDisplayToneEngine(
    private val emaAlpha: Float = DEFAULT_EMA_ALPHA,
) {
    private val hist = IntArray(256)
    private var initialized = false
    private var curBlackCut = 0f
    private var curGain = 1f
    private var curSaturation = 1f
    private var lastParams = ArVideoDisplayToneParams()

    fun reset() {
        initialized = false
        curBlackCut = 0f
        curGain = 1f
        curSaturation = 1f
        lastParams = ArVideoDisplayToneParams()
    }

    fun current(): ArVideoDisplayToneParams = lastParams

    /**
     * Samples the central road/sky viewport of an ARGB frame (excluding HUD borders and hood reflection),
     * computes robust `(p5, p50, p95)` luma percentiles, and smoothly updates display tone parameters.
     */
    fun updateFromArgb(argb: IntArray, width: Int, height: Int): ArVideoDisplayToneParams {
        if (width < 16 || height < 16 || argb.size < width * height) return lastParams
        hist.fill(0)

        // Central 76% x 68% viewport avoids top/bottom HUD vignettes and hood glare
        val x0 = (width * 0.12f).toInt().coerceIn(0, width - 2)
        val x1 = (width * 0.88f).toInt().coerceIn(x0 + 1, width)
        val y0 = (height * 0.14f).toInt().coerceIn(0, height - 2)
        val y1 = (height * 0.82f).toInt().coerceIn(y0 + 1, height)
        val stepX = max(1, (x1 - x0) / 48)
        val stepY = max(1, (y1 - y0) / 32)

        var total = 0
        var y = y0
        while (y < y1) {
            val rowOff = y * width
            var x = x0
            while (x < x1) {
                val px = argb[rowOff + x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val luma = ((r * 77 + g * 150 + b * 29) ushr 8).coerceIn(0, 255)
                hist[luma]++
                total++
                x += stepX
            }
            y += stepY
        }
        if (total < 16) return lastParams

        val p5 = percentileFromHist(hist, total, 0.05f)
        val p50 = percentileFromHist(hist, total, 0.50f)
        val p95 = percentileFromHist(hist, total, 0.95f)
        return updateFromPercentiles(p5, p50, p95)
    }

    /** Updates and EMA-smooths display tone parameters directly from measured `(p5, p50, p95)` luma percentiles. */
    fun updateFromPercentiles(p5: Int, p50: Int, p95: Int): ArVideoDisplayToneParams {
        val target = computeTarget(p5, p50, p95)
        if (!initialized) {
            curBlackCut = target.blackCut
            curGain = target.gain
            curSaturation = target.saturation
            initialized = true
        } else {
            val a = emaAlpha.coerceIn(0.05f, 1.0f)
            curBlackCut += (target.blackCut - curBlackCut) * a
            curGain += (target.gain - curGain) * a
            curSaturation += (target.saturation - curSaturation) * a
        }
        lastParams = ArVideoDisplayToneParams(
            blackCut = curBlackCut,
            gain = curGain,
            saturation = curSaturation,
            inP5 = p5,
            inP50 = p50,
            inP95 = p95,
            dayFactor = target.dayFactor,
        )
        return lastParams
    }

    companion object {
        const val DEFAULT_EMA_ALPHA = 0.16f

        /**
         * Pure target-curve calculation from frame luma percentiles `(p5, p50, p95)`:
         * - **Black floor (`blackCut`):** Adapts directly to `p5` so already-black shadows (`p5 <= 6`)
         *   are never crushed while unexpanded limited-range (`p5 ~ 16`) and washed-out daylight gray
         *   veils (`p5 ~ 26..39`) are cleanly peeled off.
         * - **Day/Night split (`dayFactor`):** Overcast/daylight scenes (even crushed 4K Atlas at
         *   `p50 ~ 55, p95 ~ 89`) map to `dayFactor = 1.0` (`targetP95 = 212`, `maxGain = 2.85x`);
         *   dark night scenes (`p50 <= 30`) smoothly taper to `dayFactor = 0.0` (`maxGain = 1.40x`).
         */
        fun computeTarget(p5: Int, p50: Int, p95: Int): ArVideoDisplayToneParams {
            val sp5 = p5.coerceIn(0, 255).toFloat()
            val sp50 = p50.coerceIn(0, 255).toFloat()
            val sp95 = max(sp50, p95.coerceIn(0, 255).toFloat())

            val dayFactor = ((sp50 - 30f) / 18f).coerceIn(0f, 1f)

            val rawBlackCut = when {
                sp5 <= 6f -> 0f
                sp5 <= 18f -> (sp5 - 4f) * 0.85f
                else -> 14f + ((sp5 - 18f) * 0.55f).coerceAtMost(13f) * (0.40f + 0.60f * dayFactor)
            }
            val blackCut = rawBlackCut.coerceIn(0f, (sp5 - 4f).coerceAtLeast(0f))

            val targetP95 = 115f + 97f * dayFactor
            val effSpan = max(sp95 - blackCut, 32f)
            val rawGain = (targetP95 - 8f) / effSpan
            val maxGain = 1.40f + 1.45f * dayFactor
            val gain = rawGain.coerceIn(1.04f, maxGain)

            val saturation = (1.08f + (gain - 1.0f) * 0.08f).coerceIn(1.08f, 1.22f)

            return ArVideoDisplayToneParams(
                blackCut = blackCut,
                gain = gain,
                saturation = saturation,
                inP5 = p5.coerceIn(0, 255),
                inP50 = p50.coerceIn(0, 255),
                inP95 = p95.coerceIn(0, 255),
                dayFactor = dayFactor,
            )
        }

        private fun percentileFromHist(hist: IntArray, total: Int, fraction: Float): Int {
            val targetCount = (total * fraction).toInt().coerceIn(0, total - 1)
            var acc = 0
            for (v in 0..255) {
                acc += hist[v]
                if (acc > targetCount) return v
            }
            return 255
        }
    }
}

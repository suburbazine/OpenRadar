package com.openradar.core.engine.ar

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Adaptive night/day tone-mapping LUTs for road speed-limit sign OCR on 8-bit HEVC camera frames.
 *
 * Comma's `camerad` intentionally exposes night frames dark (~10% median grey) to protect `modeld`
 * and avoid motion blur / headlight clipping. At night, retroreflective speed signs land at two
 * opposite extremes:
 * - Dim / off-axis / distant signs sit in luma `20..110` -> [ToneMode.NIGHT_SHADOW_LIFT] lifts
 *   shadows ~2-3.5x with a clean dark noise floor (`y <= 14`) while smoothly compressing highlights.
 * - Close signs directly in headlights bloom into `110..255` -> [ToneMode.NIGHT_GLARE_RECOVERY]
 *   expands the upper luma range (`90..252`) to pull black numerals back out of headlight glare.
 *
 * Zero per-frame heap allocations; all 256-entry ARGB grayscale LUTs are precomputed once.
 */
object SignOcrToneMapper {

    enum class ToneMode {
        DAYLIGHT,
        NIGHT_SHADOW_LIFT,
        NIGHT_GLARE_RECOVERY,
    }

    data class LumaStats(
        val meanLuma: Int,
        val p95Luma: Int,
        val maxLuma: Int,
    ) {
        val isNightScene: Boolean get() = meanLuma < NIGHT_MEAN_LUMA_THRESHOLD
    }

    const val NIGHT_MEAN_LUMA_THRESHOLD = 58
    const val GLARE_PASS_MIN_MAX_LUMA = 120
    const val BRIGHT_HEADLIGHT_SIGN_MAX_LUMA = 185

    data class BrightSignCrop(
        val x0: Int,
        val y0: Int,
        val width: Int,
        val height: Int,
        val peakLuma: Int,
    )

    /**
     * Daylight studio-range contrast stretch (`14..240 -> 0..255`).
     */
    val DAYLIGHT_LUT: IntArray = IntArray(256) { y ->
        val v = (((y - 14) * 255) / 226).coerceIn(0, 255)
        packGray(v)
    }

    /**
     * Night shadow-lift gamma LUT:
     * - Suppresses HEVC dark-sky noise floor (`y <= 14 -> 0..5`)
     * - Strongly boosts dim off-axis signs (`y = 20..110`) via `gamma = 0.50`
     * - Smoothly compresses highlights (`y = 200..255`) without hard-clipping bright signs
     */
    val NIGHT_SHADOW_LIFT_LUT: IntArray = IntArray(256) { y ->
        val v = if (y <= 14) {
            (y * 5) / 14
        } else {
            val t = ((y - 14).toDouble() / 241.0).coerceIn(0.0, 1.0)
            (5.0 + 250.0 * t.pow(0.50)).roundToInt().coerceIn(0, 255)
        }
        packGray(v)
    }

    /**
     * Night headlight-glare recovery LUT:
     * - Suppresses dark background (`y <= 85 -> 0..12`) so ML Kit ignores sky/tree noise
     * - Stretches `y = 85..250 -> 12..255` so glare-lifted black digits (`y = 135..185`) pop
     *   sharply against bright retroreflective sign faces (`y = 225..255`).
     */
    val NIGHT_GLARE_RECOVERY_LUT: IntArray = IntArray(256) { y ->
        val v = if (y <= 85) {
            (y * 12) / 85
        } else {
            (12 + ((y - 85) * 243) / 165).coerceIn(0, 255)
        }
        packGray(v)
    }

    /**
     * Selects the optimal tone-mapping pass for the current ROI slot:
     * - Daylight frames always use [ToneMode.DAYLIGHT].
     * - When headlights hit a bright retroreflective sign (`maxLuma >= 185`), alternate
     *   [ToneMode.NIGHT_GLARE_RECOVERY] every other slot (50% cadence) so black numerals don't
     *   get washed out by shadow lift during a brief 78 mph sign pass.
     * - Moderate night frames (`120..184`) keep 25% glare recovery and 75% shadow lift.
     */
    fun selectMode(stats: LumaStats, slotIndex: Int): ToneMode {
        if (!stats.isNightScene) return ToneMode.DAYLIGHT
        if (stats.maxLuma >= BRIGHT_HEADLIGHT_SIGN_MAX_LUMA) {
            return if ((slotIndex and 1) == 1) ToneMode.NIGHT_GLARE_RECOVERY else ToneMode.NIGHT_SHADOW_LIFT
        }
        val isGlareSlot = when (slotIndex and 3) {
            1 -> true
            3 -> ((slotIndex ushr 2) and 1) == 1
            else -> false
        }
        return if (isGlareSlot && stats.maxLuma >= GLARE_PASS_MIN_MAX_LUMA) {
            ToneMode.NIGHT_GLARE_RECOVERY
        } else {
            ToneMode.NIGHT_SHADOW_LIFT
        }
    }

    /**
     * Locates the strongest bright retroreflective sign candidate inside a night sign ROI so
     * [TboxVisionEngine] can crop and 2x-upscale the sign into ML Kit's readable glyph height (>=16 px).
     * Ignores center-lane oncoming headlights and bottom road reflections.
     */
    fun findBrightSignCrop(
        argb: IntArray,
        width: Int,
        height: Int,
        stats: LumaStats,
        scanLeftSide: Boolean,
        overrideBrightThresh: Int? = null,
    ): BrightSignCrop? {
        if (!stats.isNightScene || stats.maxLuma < 105 || width < 96 || height < 64) return null
        val cellW = 16
        val cellH = 16
        val cols = width / cellW
        val rows = height / cellH
        if (cols < 4 || rows < 3) return null

        val brightThresh = overrideBrightThresh ?: maxOf(95, (stats.p95Luma + 35).coerceAtMost(175))
        // Skip inner lane headlights and very bottom bumper/road edge
        val cMin = if (scanLeftSide) 0 else (cols * 0.18f).toInt().coerceAtLeast(1)
        val cMax = if (scanLeftSide) (cols * 0.82f).toInt().coerceAtMost(cols - 1) else (cols - 1)
        val rMin = 0
        val rMax = (rows * 0.85f).toInt().coerceIn(1, rows - 1)

        var bestScore = 0
        var bestC = -1
        var bestR = -1
        var bestPeak = 0

        for (r in rMin..rMax) {
            for (c in cMin..cMax) {
                var hits = 0
                var peak = 0
                val y0 = r * cellH
                val x0 = c * cellW
                var py = y0
                while (py < y0 + cellH) {
                    val rowOff = py * width
                    var px = x0
                    while (px < x0 + cellW) {
                        val idx = rowOff + px
                        if (idx < argb.size) {
                            val rgb = argb[idx]
                            val red = (rgb ushr 16) and 0xFF
                            val grn = (rgb ushr 8) and 0xFF
                            val blu = rgb and 0xFF
                            val y = ((77 * red + 150 * grn + 29 * blu) ushr 8)
                            if (y >= brightThresh) {
                                hits++
                                if (y > peak) peak = y
                            }
                        }
                        px += 2
                    }
                    py += 2
                }
                if (hits >= 3) {
                    val score = hits * peak
                    if (score > bestScore) {
                        bestScore = score
                        bestC = c
                        bestR = r
                        bestPeak = peak
                    }
                }
            }
        }
        if (bestC < 0 || bestR < 0) return null

        // Build a generous padded crop (~160x160 px around the bright sign) ready for 2x upscaling
        val cx = bestC * cellW + cellW / 2
        val cy = bestR * cellH + cellH / 2
        val cropW = (width * 0.34f).toInt().coerceIn(128, minOf(260, width))
        val cropH = (height * 0.52f).toInt().coerceIn(112, minOf(220, height))
        val x0 = (cx - cropW / 2).coerceIn(0, (width - cropW).coerceAtLeast(0))
        val y0 = (cy - cropH / 2).coerceIn(0, (height - cropH).coerceAtLeast(0))
        return BrightSignCrop(
            x0 = x0,
            y0 = y0,
            width = cropW.coerceAtMost(width - x0),
            height = cropH.coerceAtMost(height - y0),
            peakLuma = bestPeak,
        )
    }

    fun lutFor(mode: ToneMode): IntArray = when (mode) {
        ToneMode.DAYLIGHT -> DAYLIGHT_LUT
        ToneMode.NIGHT_SHADOW_LIFT -> NIGHT_SHADOW_LIFT_LUT
        ToneMode.NIGHT_GLARE_RECOVERY -> NIGHT_GLARE_RECOVERY_LUT
    }

    /**
     * Populates a reusable 256-entry ARGB grayscale LUT optimized for the live scene:
     * - For night modes, copies the precomputed shadow-lift or glare-recovery LUT.
     * - For daylight / overcast 12-bit WDR Atlas scenes (where highlight roll-off often caps
     *   `maxLuma` around `175..205`), dynamically stretches `lo..hi -> 0..255` so dull grey sign
     *   faces snap to crisp white (`235..255`) while keeping dark numerals deep black.
     */
    fun fillAdaptiveLut(mode: ToneMode, stats: LumaStats, outLut: IntArray) {
        if (outLut.size < 256) return
        if (mode != ToneMode.DAYLIGHT) {
            val base = lutFor(mode)
            System.arraycopy(base, 0, outLut, 0, 256)
            return
        }
        val lo = if (stats.meanLuma < 85) 10 else 14
        val wdrCeiling = maxOf(stats.p95Luma + 26, stats.maxLuma - 4)
        val hi = wdrCeiling.coerceIn(172, 240)
        val span = (hi - lo).coerceAtLeast(64)
        for (y in 0..255) {
            val v = (((y - lo) * 255) / span).coerceIn(0, 255)
            outLut[y] = packGray(v)
        }
    }

    /**
     * Computes coarse luma statistics (`mean`, `p95`, `max`) directly from an ARGB pixel buffer
     * (used by the live AR TextureView bitmap OCR path).
     */
    fun analyzeArgbLuma(argb: IntArray, width: Int, height: Int, stride: Int = 8): LumaStats {
        if (width <= 0 || height <= 0 || argb.isEmpty()) return LumaStats(0, 0, 0)
        val hist = IntArray(256)
        val step = stride.coerceAtLeast(1)
        var sum = 0L
        var count = 0
        var maxY = 0
        var y = 0
        while (y < height) {
            val rowOff = y * width
            var x = 0
            while (x < width) {
                val idx = rowOff + x
                if (idx < argb.size) {
                    val px = argb[idx]
                    val r = (px ushr 16) and 0xFF
                    val g = (px ushr 8) and 0xFF
                    val b = px and 0xFF
                    // Fast BT.601 integer luma approximation
                    val luma = ((77 * r + 150 * g + 29 * b) ushr 8).coerceIn(0, 255)
                    hist[luma]++
                    sum += luma
                    if (luma > maxY) maxY = luma
                    count++
                }
                x += step
            }
            y += step
        }
        return finalizeHistogram(hist, sum, count, maxY)
    }

    /**
     * Applies the chosen [mode] grayscale LUT in-place to an ARGB pixel buffer when [LumaStats]
     * has already been computed (avoids scanning the frame twice when combining with [findBrightSignCrop]).
     */
    fun applyLutInPlace(
        argb: IntArray,
        width: Int,
        height: Int,
        mode: ToneMode,
    ) {
        val lut = lutFor(mode)
        val total = (width * height).coerceAtMost(argb.size)
        for (i in 0 until total) {
            val px = argb[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val luma = ((77 * r + 150 * g + 29 * b) ushr 8).coerceIn(0, 255)
            argb[i] = lut[luma]
        }
    }

    /**
     * Applies the selected night/day grayscale LUT in-place to an ARGB pixel buffer.
     * Returns `(stats, mode)` for diagnostic telemetry.
     */
    fun applyToArgbInPlace(
        argb: IntArray,
        width: Int,
        height: Int,
        slotIndex: Int,
    ): Pair<LumaStats, ToneMode> {
        val stats = analyzeArgbLuma(argb, width, height)
        val mode = selectMode(stats, slotIndex)
        applyLutInPlace(argb, width, height, mode)
        return stats to mode
    }

    fun finalizeHistogram(hist: IntArray, sum: Long, count: Int, maxLuma: Int): LumaStats {
        if (count <= 0) return LumaStats(0, 0, 0)
        val mean = (sum / count).toInt().coerceIn(0, 255)
        val target95 = ((count * 95L) / 100L).toInt().coerceAtLeast(1)
        var acc = 0
        var p95 = maxLuma
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= target95) {
                p95 = v
                break
            }
        }
        return LumaStats(meanLuma = mean, p95Luma = p95, maxLuma = maxLuma.coerceIn(0, 255))
    }

    private fun packGray(v: Int): Int {
        val c = v.coerceIn(0, 255)
        return (0xFF shl 24) or (c shl 16) or (c shl 8) or c
    }
}

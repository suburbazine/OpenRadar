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
     * - Night frames alternate [ToneMode.NIGHT_SHADOW_LIFT] and [ToneMode.NIGHT_GLARE_RECOVERY]
     *   (slots 1 and every other left-side scan run glare recovery ONLY when bright specular/sign
     *   pixels `maxLuma >= 120` actually exist in the ROI; pitch-dark frames stay in shadow lift).
     */
    fun selectMode(stats: LumaStats, slotIndex: Int): ToneMode {
        if (!stats.isNightScene) return ToneMode.DAYLIGHT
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

    fun lutFor(mode: ToneMode): IntArray = when (mode) {
        ToneMode.DAYLIGHT -> DAYLIGHT_LUT
        ToneMode.NIGHT_SHADOW_LIFT -> NIGHT_SHADOW_LIFT_LUT
        ToneMode.NIGHT_GLARE_RECOVERY -> NIGHT_GLARE_RECOVERY_LUT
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

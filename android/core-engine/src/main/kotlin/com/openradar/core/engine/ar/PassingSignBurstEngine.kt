package com.openradar.core.engine.ar

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Compact raw grayscale snapshot of a bright passing roadside sign captured at native resolution
 * (`1344x760` stream -> ~200x200 crop = ~40 KB in RAM) for asynchronous multi-pass OCR post-processing.
 */
class SignBurstFrame(
    val rawLuma: ByteArray,
    val width: Int,
    val height: Int,
    val capturedAtMs: Long,
    val side: String,
    val signCenterXNorm: Float,
    val signAreaPx: Int,
    val peakLuma: Int,
    val qualityScore: Float,
    val signRelX0: Int = 0,
    val signRelY0: Int = 0,
    val signRelW: Int = width,
    val signRelH: Int = height,
    val isWhiteR21Plate: Boolean = false,
)

/**
 * Finalized burst of up to 3 sharpest golden frames captured as a roadside sign passed the vehicle,
 * handed off to a low-priority background OCR worker for 2–6 s multi-exposure post-processing.
 */
data class SignBurstJob(
    val jobId: Long,
    val side: String,
    val frames: List<SignBurstFrame>,
    val peakAreaPx: Int,
    val peakLuma: Int,
    val createdAtMs: Long,
)

enum class SignEnhancementBracket(val label: String) {
    LOCAL_ADAPTIVE_SHARP("LOCAL_ADAPT"),
    GLARE_HIGH_SHARP("GLARE_HI"),
    GLARE_MID_SHARP("GLARE_MID"),
    SHADOW_LIFT_SHARP("SHADOW_LIFT"),
}

/**
 * Pure-Kotlin passing-sign burst detector, golden-frame selector, multi-exposure unsharp enhancer,
 * and cross-frame consensus voter.
 *
 * At 78 mph (35 m/s), a 24"x30" US speed-limit sign is only large enough to OCR for ~0.4–0.6 s
 * before leaving the right edge of the frame. Rather than burning CPU running blind live OCR on
 * empty dark highway, this engine:
 * 1. Runs a sub-millisecond bright retroreflective shoulder sign probe on native frames.
 * 2. Buffers the top-3 largest/sharpest raw crops in RAM (~150 KB total) as the sign approaches.
 * 3. Freezes the burst once the sign exits (or hits peak maturity) for asynchronous multi-bracket
 *    OCR (local adaptive contrast + high/mid glare recovery + shadow lift + 3x3 unsharp mask +
 *    2.5x–3x upscale) with strict cross-pass consensus voting.
 */
object PassingSignBurstDetector {

    const val MIN_NIGHT_PEAK_LUMA = 128
    const val MIN_SIGN_AREA_PX = 64
    const val MAX_SIGN_ROI_AREA_FRAC = 0.16f

    /**
     * Scans a raw grayscale luma ROI (`width x height`, e.g. 790x410 right-shoulder crop from
     * native 1344x760 stream) for a compact bright retroreflective roadside sign candidate.
     *
     * Rejects inner-lane oncoming headlights, bottom road glare, giant billboards, and featureless
     * smooth orbs; scores candidates by area x internal dark/light stroke contrast so the sharpest
     * text-bearing frames win the top-3 burst slots.
     */
    fun extractCandidateFromLuma(
        roiLuma: ByteArray,
        width: Int,
        height: Int,
        stats: SignOcrToneMapper.LumaStats,
        scanLeftSide: Boolean,
        nowMs: Long,
        roiArgbForChroma: IntArray? = null,
        isNeutralWhiteChromaAt: ((roiX: Int, roiY: Int) -> Boolean)? = null,
    ): SignBurstFrame? {
        if (!stats.isNightScene || stats.maxLuma < MIN_NIGHT_PEAK_LUMA) return null
        if (width < 96 || height < 64 || roiLuma.size < width * height) return null

        val cellW = 16
        val cellH = 16
        val cols = width / cellW
        val rows = height / cellH
        if (cols < 4 || rows < 3) return null

        val brightThresh = max(108, (stats.p95Luma + 42).coerceAtMost(185))
        // Ignore inner-lane oncoming headlights and bottom bumper/road reflections
        val cMin = if (scanLeftSide) 0 else (cols * 0.22f).toInt().coerceAtLeast(1)
        val cMax = if (scanLeftSide) (cols * 0.78f).toInt().coerceAtMost(cols - 1) else (cols - 1)
        val rMin = 0
        val rMax = (rows * 0.80f).toInt().coerceIn(1, rows - 1)

        // Coarse cell scan: gather all bright shoulder cells and pick up to 3 spatially separated
        // cluster peaks so a bright streetlight/headlight orb can NEVER mask a real passing speed
        // sign in the exact same frame!
        val hotCells = ArrayList<Long>(16) // packed: (score shl 32) | (peak shl 16) | (r shl 8) | c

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
                        val y = roiLuma[rowOff + px].toInt() and 0xFF
                        if (y >= brightThresh) {
                            hits++
                            if (y > peak) peak = y
                        }
                        px += 2
                    }
                    py += 2
                }
                if (hits >= 3 && peak >= MIN_NIGHT_PEAK_LUMA) {
                    val score = (hits * peak).toLong()
                    hotCells.add((score shl 32) or (peak.toLong() shl 16) or (r.toLong() shl 8) or c.toLong())
                }
            }
        }
        if (hotCells.isEmpty()) return null
        hotCells.sortDescending()

        val selectedC = IntArray(3)
        val selectedR = IntArray(3)
        val selectedPeak = IntArray(3)
        var clusterCount = 0
        for (packed in hotCells) {
            val c = (packed and 0xFFL).toInt()
            val r = ((packed ushr 8) and 0xFFL).toInt()
            val peak = ((packed ushr 16) and 0xFFFFL).toInt()
            var tooClose = false
            for (k in 0 until clusterCount) {
                if (abs(c - selectedC[k]) < 3 && abs(r - selectedR[k]) < 3) {
                    tooClose = true
                    break
                }
            }
            if (!tooClose) {
                selectedC[clusterCount] = c
                selectedR[clusterCount] = r
                selectedPeak[clusterCount] = peak
                clusterCount++
                if (clusterCount >= 3) break
            }
        }

        var bestCandidate: SignBurstFrame? = null
        for (k in 0 until clusterCount) {
            val cand = evaluateClusterCandidate(
                roiLuma = roiLuma,
                width = width,
                height = height,
                scanLeftSide = scanLeftSide,
                nowMs = nowMs,
                bestC = selectedC[k],
                bestR = selectedR[k],
                bestPeak = selectedPeak[k],
                cellW = cellW,
                cellH = cellH,
                roiArgbForChroma = roiArgbForChroma,
                isNeutralWhiteChromaAt = isNeutralWhiteChromaAt,
            ) ?: continue
            if (bestCandidate == null || cand.qualityScore > bestCandidate.qualityScore) {
                bestCandidate = cand
            }
        }
        return bestCandidate
    }

    private fun evaluateClusterCandidate(
        roiLuma: ByteArray,
        width: Int,
        height: Int,
        scanLeftSide: Boolean,
        nowMs: Long,
        bestC: Int,
        bestR: Int,
        bestPeak: Int,
        cellW: Int,
        cellH: Int,
        roiArgbForChroma: IntArray?,
        isNeutralWhiteChromaAt: ((roiX: Int, roiY: Int) -> Boolean)?,
    ): SignBurstFrame? {
        // Refine exact sign bounding box via 3-px-radius connected-component flood-fill seeded at
        // the brightest pixel inside the peak cell (connects white sheeting around dark numerals
        // while NEVER sweeping in stray lane stripes or distant reflectors 60 px away!).
        val cellX0 = bestC * cellW
        val cellY0 = bestR * cellH
        var seedX = cellX0 + cellW / 2
        var seedY = cellY0 + cellH / 2
        var seedMax = -1
        for (py in cellY0 until min(height, cellY0 + cellH)) {
            val rowOff = py * width
            for (px in cellX0 until min(width, cellX0 + cellW)) {
                val yv = roiLuma[rowOff + px].toInt() and 0xFF
                if (yv > seedMax) {
                    seedMax = yv
                    seedX = px
                    seedY = py
                }
            }
        }
        if (seedMax < MIN_NIGHT_PEAK_LUMA) return null

        val winX0 = (seedX - 64).coerceIn(0, width - 1)
        val winY0 = (seedY - 64).coerceIn(0, height - 1)
        val winX1 = (seedX + 64).coerceIn(winX0 + 1, width)
        val winY1 = (seedY + 64).coerceIn(winY0 + 1, height)
        val winW = winX1 - winX0
        val winH = winY1 - winY0
        val tightThresh = max(86, (bestPeak * 0.56f).roundToInt()).coerceAtMost(185)

        val visited = ByteArray(winW * winH)
        val stack = IntArray(min(winW * winH, 4096))
        val startLx = (seedX - winX0).coerceIn(0, winW - 1)
        val startLy = (seedY - winY0).coerceIn(0, winH - 1)
        val startIdx = startLy * winW + startLx
        visited[startIdx] = 1
        var sp = 0
        stack[sp++] = startIdx

        var bx0 = seedX
        var bx1 = seedX
        var by0 = seedY
        var by1 = seedY
        var brightPx = 0

        while (sp > 0) {
            val idx = stack[--sp]
            val ly = idx / winW
            val lx = idx - ly * winW
            val gx = winX0 + lx
            val gy = winY0 + ly
            brightPx++
            if (gx < bx0) bx0 = gx
            if (gx > bx1) bx1 = gx
            if (gy < by0) by0 = gy
            if (gy > by1) by1 = gy

            val ny0 = max(0, ly - 3)
            val ny1 = min(winH - 1, ly + 3)
            val nx0 = max(0, lx - 3)
            val nx1 = min(winW - 1, lx + 3)
            for (ny in ny0..ny1) {
                val nVisRow = ny * winW
                val nImgRow = (winY0 + ny) * width + winX0
                for (nx in nx0..nx1) {
                    val nIdx = nVisRow + nx
                    if (visited[nIdx].toInt() == 0) {
                        val yVal = roiLuma[nImgRow + nx].toInt() and 0xFF
                        if (yVal >= tightThresh) {
                            visited[nIdx] = 1
                            if (sp < stack.size) {
                                stack[sp++] = nIdx
                            }
                        }
                    }
                }
            }
        }
        if (brightPx < MIN_SIGN_AREA_PX || bx1 <= bx0 + 4 || by1 <= by0 + 4) return null

        val bw = (bx1 - bx0 + 1)
        val bh = (by1 - by0 + 1)
        val boxArea = bw * bh
        // Reject giant full-width overhead gantries / flare washouts and ultra-thin horizontal streaks
        if (boxArea > (width * height * MAX_SIGN_ROI_AREA_FRAC).toInt()) return null
        val aspect = bw.toFloat() / bh.toFloat()
        if (aspect !in 0.35f..2.60f) return null

        // Reject smooth unimodal headlight / streetlight / reflector orbs!
        // Any circular/Gaussian light source rises monotonically to its center and falls monotonically
        // to its edge, so min(leftMax, rightMax) - cur == 0 everywhere (and same vertically).
        // By contrast, EVERY text-bearing sign (both dark-ink-on-white "SPEED LIMIT 60" AND
        // bright-glyphs-on-dark backlit signs) has crisp internal dark valleys bounded on BOTH
        // sides by brighter sign pixels!
        val valleyDipThresh = max(14, (bestPeak * 0.07f).roundToInt())
        val rightMaxBuf = IntArray(bw)
        var horizValleyPx = 0
        for (y in by0..by1) {
            val rowOff = y * width
            var rMax = 0
            for (dx in (bw - 1) downTo 0) {
                val v = roiLuma[rowOff + bx0 + dx].toInt() and 0xFF
                if (v > rMax) rMax = v
                rightMaxBuf[dx] = rMax
            }
            var lMax = 0
            for (dx in 0 until bw) {
                val v = roiLuma[rowOff + bx0 + dx].toInt() and 0xFF
                if (v > lMax) lMax = v
                val env = min(lMax, rightMaxBuf[dx])
                if (env >= tightThresh && (env - v) >= valleyDipThresh) {
                    horizValleyPx++
                }
            }
        }
        val botMaxBuf = IntArray(bh)
        var vertValleyPx = 0
        for (x in bx0..bx1) {
            var bMax = 0
            for (dy in (bh - 1) downTo 0) {
                val v = roiLuma[(by0 + dy) * width + x].toInt() and 0xFF
                if (v > bMax) bMax = v
                botMaxBuf[dy] = bMax
            }
            var tMax = 0
            for (dy in 0 until bh) {
                val v = roiLuma[(by0 + dy) * width + x].toInt() and 0xFF
                if (v > tMax) tMax = v
                val env = min(tMax, botMaxBuf[dy])
                if (env >= tightThresh && (env - v) >= valleyDipThresh) {
                    vertValleyPx++
                }
            }
        }
        val totalValleyPx = horizValleyPx + vertValleyPx
        val valleyFrac = totalValleyPx.toFloat() / (boxArea * 2).coerceAtLeast(1).toFloat()
        if (totalValleyPx < 8 || valleyFrac < 0.025f) return null

        // Measure horizontal-stroke sharpness (|I(x+1,y) - I(x,y)| = vertical digit edges, which
        // horizontal highway motion blur directly destroys!) separately from vertical gradients.
        var horizGradSum = 0L
        var vertGradSum = 0L
        var gradSamples = 0
        for (y in (by0 + 1) until by1) {
            val rowOff = y * width
            for (x in (bx0 + 1) until bx1) {
                val cur = roiLuma[rowOff + x].toInt() and 0xFF
                val right = roiLuma[rowOff + x + 1].toInt() and 0xFF
                val down = roiLuma[rowOff + width + x].toInt() and 0xFF
                horizGradSum += abs(cur - right)
                vertGradSum += abs(cur - down)
                gradSamples++
            }
        }
        val meanHorizGrad = if (gradSamples > 0) horizGradSum.toFloat() / gradSamples.toFloat() else 0f
        val meanVertGrad = if (gradSamples > 0) vertGradSum.toFloat() / gradSamples.toFloat() else 0f
        // Penalize horizontally motion-smeared close-up frames (strong horizontal bands, weak vertical digit strokes)
        val motionBlurFactor = if (meanVertGrad > 8f && meanHorizGrad < meanVertGrad * 0.65f) 0.55f else 1.0f
        val textBoost = (1.0f + (meanHorizGrad / 18f).coerceAtMost(2.8f) + (valleyFrac * 2.5f).coerceAtMost(1.2f)) * motionBlurFactor
        // Prefer crisp unclipped headlight illumination (155..238) over glare-saturated close-ups (>=250)
        // and dim exiting smears (<140).
        val lumaSweetSpot = when {
            bestPeak in 155..238 -> 1.30f
            bestPeak >= 250 -> 0.70f
            bestPeak >= 140 -> 1.0f
            else -> 0.72f
        }
        // Sublinear area weight capped around the 28x34 (~950 px) mid-range sweet spot so giant
        // blurry close-ups NEVER outscore razor-sharp mid-range signs!
        val areaWeight = kotlin.math.sqrt(brightPx.toFloat().coerceIn(64f, 950f)) * 24f
        val qualityScore = areaWeight * textBoost * lumaSweetSpot

        // Evaluate US MUTCD R2-1 White Speed-Limit Plate fingerprint on the exact sign rectangle:
        // 1) Portrait R2-1 aspect ratio (24"x30" = 0.80 -> allow 0.52..1.05; rejects wide billboards)
        // 2) Positive black-ink-on-white polarity + dark header strokes in upper 45% ("SPEED / LIMIT")
        // 3) Neutral achromatic white retroreflective sheeting (rejects yellow advisory, green exit, blue/red shields!)
        val isPortraitR21 = aspect in 0.52f..1.05f && bw >= 12 && bh >= 16 && brightPx >= 110
        val isWhiteR21Plate = if (isPortraitR21) {
            evaluateWhiteR21Plate(
                roiLuma = roiLuma,
                roiArgb = roiArgbForChroma,
                isNeutralWhiteChromaAt = isNeutralWhiteChromaAt,
                width = width,
                bx0 = bx0,
                by0 = by0,
                bw = bw,
                bh = bh,
                bestPeak = bestPeak,
            )
        } else {
            false
        }

        // Extract generous padded raw grayscale crop (~112..256 px) around the connected sign rectangle
        // (generous dark margin around the sign lets ML Kit Latin v2 locate 2-digit speed numbers reliably!)
        val padX = max(36, (bw * 0.90f).roundToInt())
        val padY = max(30, (bh * 0.80f).roundToInt())
        val cropW = (bw + padX * 2).coerceIn(112, min(256, width))
        val cropH = (bh + padY * 2).coerceIn(96, min(232, height))
        val signCx = (bx0 + bx1) / 2
        val signCy = (by0 + by1) / 2
        val cx0 = (signCx - cropW / 2).coerceIn(0, (width - cropW).coerceAtLeast(0))
        val cy0 = (signCy - cropH / 2).coerceIn(0, (height - cropH).coerceAtLeast(0))
        val actualW = cropW.coerceAtMost(width - cx0)
        val actualH = cropH.coerceAtMost(height - cy0)
        if (actualW < 48 || actualH < 48) return null

        val cropBytes = ByteArray(actualW * actualH)
        for (row in 0 until actualH) {
            System.arraycopy(roiLuma, (cy0 + row) * width + cx0, cropBytes, row * actualW, actualW)
        }

        return SignBurstFrame(
            rawLuma = cropBytes,
            width = actualW,
            height = actualH,
            capturedAtMs = nowMs,
            side = if (scanLeftSide) "L" else "R",
            signCenterXNorm = signCx.toFloat() / width.toFloat(),
            signAreaPx = brightPx,
            peakLuma = bestPeak,
            qualityScore = qualityScore * (if (isWhiteR21Plate) 1.50f else 1.0f),
            signRelX0 = (bx0 - cx0).coerceIn(0, actualW - 1),
            signRelY0 = (by0 - cy0).coerceIn(0, actualH - 1),
            signRelW = bw.coerceIn(1, actualW - (bx0 - cx0).coerceIn(0, actualW - 1)),
            signRelH = bh.coerceIn(1, actualH - (by0 - cy0).coerceIn(0, actualH - 1)),
            isWhiteR21Plate = isWhiteR21Plate,
        )
    }

    /**
     * Verifies whether the detected sign rectangle matches a US MUTCD R2-1 white speed-limit plate:
     * - Neutral achromatic white retroreflective face (chroma check rejects yellow curve/advisory signs,
     *   green exit/highway signs, and blue/red interstate shields!).
     * - Dark ink strokes on a bright white face in BOTH the upper header zone ("SPEED / LIMIT")
     *   and lower numeral zone ("40", "55", "70").
     */
    private fun evaluateWhiteR21Plate(
        roiLuma: ByteArray,
        roiArgb: IntArray?,
        isNeutralWhiteChromaAt: ((roiX: Int, roiY: Int) -> Boolean)?,
        width: Int,
        bx0: Int,
        by0: Int,
        bw: Int,
        bh: Int,
        bestPeak: Int,
    ): Boolean {
        // Must have color chroma evidence (either RGB or YUV) to certify neutral white sheeting!
        if (roiArgb == null && isNeutralWhiteChromaAt == null) return false

        val faceBrightThresh = max(105, (bestPeak * 0.72f).roundToInt())
        // 4-inch "SPEED LIMIT" header letters bloom brighter than 10-inch digits under headlights
        val upperInkThresh = (bestPeak * 0.86f).roundToInt()
        val lowerInkThresh = (bestPeak * 0.82f).roundToInt()
        val upperEndY = by0 + (bh * 0.48f).roundToInt().coerceIn(2, bh - 2)

        var brightFaceSamples = 0
        var neutralWhiteSamples = 0
        var upperTotal = 0
        var upperDark = 0
        var lowerTotal = 0
        var lowerDark = 0

        val inY0 = by0 + max(1, bh / 12)
        val inY1 = (by0 + bh - max(1, bh / 12)).coerceAtLeast(inY0 + 1)

        // Only evaluate interior pixels strictly between each row's leftmost & rightmost bright face
        // pixels so black sky corners around a circular streetlight orb NEVER count as sign text ink!
        for (y in inY0 until inY1) {
            val rowOff = y * width
            val isUpper = y < upperEndY
            var firstBrightX = -1
            var lastBrightX = -1
            for (x in bx0 until (bx0 + bw)) {
                val luma = roiLuma[rowOff + x].toInt() and 0xFF
                if (luma >= faceBrightThresh) {
                    if (firstBrightX < 0) firstBrightX = x
                    lastBrightX = x
                }
            }
            if (firstBrightX < 0 || lastBrightX <= firstBrightX + 2) continue
            for (x in firstBrightX..lastBrightX) {
                val idx = rowOff + x
                val luma = roiLuma[idx].toInt() and 0xFF
                if (isUpper) {
                    upperTotal++
                    if (luma < upperInkThresh) upperDark++
                } else {
                    lowerTotal++
                    if (luma < lowerInkThresh) lowerDark++
                }
                if (luma >= faceBrightThresh) {
                    brightFaceSamples++
                    val isNeutral = when {
                        roiArgb != null -> {
                            val px = roiArgb[idx]
                            val r = (px ushr 16) and 0xFF
                            val g = (px ushr 8) and 0xFF
                            val b = px and 0xFF
                            val maxC = max(r, max(g, b)).coerceAtLeast(1)
                            val minC = min(r, min(g, b))
                            val sat = (maxC - minC).toFloat() / maxC.toFloat()
                            val warmYellowExcess = ((r + g) / 2) - b
                            // Allow warm 3500K-6500K headlights on white sheeting (sat <= 0.42) while
                            // strictly rejecting yellow advisory (sat > 0.55, yellowExcess > 110),
                            // green exit (g - r > 18), and blue/red interstate shields (b - r > 42).
                            sat <= 0.42f && warmYellowExcess <= 68 && (g - r) <= 18 && (b - r) <= 42
                        }
                        isNeutralWhiteChromaAt != null -> isNeutralWhiteChromaAt(x, y)
                        else -> false
                    }
                    if (isNeutral) neutralWhiteSamples++
                }
            }
        }
        if (brightFaceSamples < 14 || upperTotal < 8 || lowerTotal < 8) return false
        val whitePurity = neutralWhiteSamples.toFloat() / brightFaceSamples.toFloat()
        val upperDarkFrac = upperDark.toFloat() / upperTotal.toFloat()
        val lowerDarkFrac = lowerDark.toFloat() / lowerTotal.toFloat()
        // Neutral white face (>= 68% achromatic under headlights), black text strokes in BOTH upper & lower halves
        return whitePurity >= 0.68f &&
            upperDarkFrac in 0.02f..0.80f &&
            lowerDarkFrac in 0.04f..0.80f
    }

    /**
     * Convenience wrapper for AR TextureView ARGB pixel buffers (`roiPixels`), converting to compact
     * BT.601 luma bytes and delegating to [extractCandidateFromLuma] with full RGB chroma verification.
     */
    fun extractCandidateFromArgb(
        roiArgb: IntArray,
        width: Int,
        height: Int,
        stats: SignOcrToneMapper.LumaStats,
        scanLeftSide: Boolean,
        nowMs: Long,
    ): SignBurstFrame? {
        if (!stats.isNightScene || stats.maxLuma < MIN_NIGHT_PEAK_LUMA) return null
        if (width < 96 || height < 64 || roiArgb.size < width * height) return null
        val luma = ByteArray(width * height)
        for (i in 0 until (width * height)) {
            val px = roiArgb[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            luma[i] = ((77 * r + 150 * g + 29 * b) ushr 8).toByte()
        }
        return extractCandidateFromLuma(
            roiLuma = luma,
            width = width,
            height = height,
            stats = stats,
            scanLeftSide = scanLeftSide,
            nowMs = nowMs,
            roiArgbForChroma = roiArgb,
        )
    }
}

/**
 * Tracks an approaching roadside sign pass and emits a frozen [SignBurstJob] containing the top-3
 * sharpest golden frames right as the sign exits the frame or peaks in size.
 */
class PassingSignBurstTracker {

    private var activeSide: String? = null
    private var burstStartMs: Long = 0L
    private var lastHitMs: Long = 0L
    private var lastCenterX: Float = 0f
    private var peakAreaPx: Int = 0
    private var peakLuma: Int = 0
    private var lastDispatchedAtMs: Long = 0L
    private var lastDispatchedSide: String? = null
    private var nextJobId: Long = 1L
    // Stratified golden pools: protect the top-2 sharpest mid-range frames (zero close-range
    // horizontal motion blur!) while allowing close-up exit frames to occupy AT MOST 1 slot!
    private val midRangeFrames = ArrayList<SignBurstFrame>(MAX_BURST_FRAMES + 1)
    private val closeUpFrames = ArrayList<SignBurstFrame>(2)
    private var totalCapturedFrames: Int = 0

    val isBurstActive: Boolean get() = totalCapturedFrames > 0

    @Synchronized
    fun reset() {
        activeSide = null
        burstStartMs = 0L
        lastHitMs = 0L
        lastCenterX = 0f
        peakAreaPx = 0
        peakLuma = 0
        midRangeFrames.clear()
        closeUpFrames.clear()
        totalCapturedFrames = 0
    }

    /**
     * Feeds the current frame's optional [candidate] (from [PassingSignBurstDetector]) and returns
     * a finalized [SignBurstJob] when the sign has finished passing (or hit burst maturity).
     */
    @Synchronized
    fun update(candidate: SignBurstFrame?, nowMs: Long): SignBurstJob? {
        if (candidate != null) {
            // Respect brief post-dispatch cooldown on the exact same side so a departing sign
            // doesn't immediately re-trigger a duplicate burst job.
            if (totalCapturedFrames == 0 &&
                lastDispatchedSide == candidate.side &&
                (nowMs - lastDispatchedAtMs) < SAME_SIDE_COOLDOWN_MS
            ) {
                return null
            }

            // If side switched mid-burst OR a brand-new sign jumped back toward the vanishing point
            // after the previous sign moved outward toward the edge, flush the departing sign first
            // and immediately begin tracking the new sign on this exact frame (zero blackout!).
            var flushedPrev: SignBurstJob? = null
            val jumpedToNewSign = totalCapturedFrames > 0 && activeSide == candidate.side && (
                (candidate.side == "R" && candidate.signCenterXNorm < lastCenterX - NEW_SIGN_JUMP_X) ||
                    (candidate.side == "L" && candidate.signCenterXNorm > lastCenterX + NEW_SIGN_JUMP_X)
                )
            if (totalCapturedFrames > 0 && ((activeSide != null && activeSide != candidate.side) || jumpedToNewSign)) {
                flushedPrev = finalizeLocked(nowMs, applyCooldown = false)
            }

            if (totalCapturedFrames == 0) {
                activeSide = candidate.side
                burstStartMs = nowMs
                peakAreaPx = candidate.signAreaPx
                peakLuma = candidate.peakLuma
            } else {
                if (candidate.signAreaPx > peakAreaPx) peakAreaPx = candidate.signAreaPx
                if (candidate.peakLuma > peakLuma) peakLuma = candidate.peakLuma
            }
            lastHitMs = nowMs
            lastCenterX = candidate.signCenterXNorm

            // Insert into protected mid-range vs close-up pool so horizontally blurred close-ups
            // right before the windshield edge can NEVER evict our sharpest mid-range frames!
            insertGoldenFrameLocked(candidate)

            val nearExitEdge = if (candidate.side == "R") candidate.signCenterXNorm >= 0.84f else candidate.signCenterXNorm <= 0.16f
            val elapsed = nowMs - burstStartMs
            if (flushedPrev != null) return flushedPrev
            if ((nearExitEdge && totalCapturedFrames >= 2) ||
                (elapsed >= MAX_BURST_WINDOW_MS && totalCapturedFrames >= 2)
            ) {
                return finalizeLocked(nowMs, applyCooldown = true)
            }
            return null
        }

        // No candidate on this frame: if a burst was active and the sign exited >= 280 ms ago, flush!
        if (totalCapturedFrames > 0 && (nowMs - lastHitMs) >= EXIT_FLUSH_GAP_MS) {
            return finalizeLocked(nowMs, applyCooldown = true)
        }
        return null
    }

    private fun insertGoldenFrameLocked(frame: SignBurstFrame) {
        totalCapturedFrames++
        val isCloseUp = if (frame.side == "R") frame.signCenterXNorm >= CLOSE_UP_EDGE_X else frame.signCenterXNorm <= (1.0f - CLOSE_UP_EDGE_X)
        if (isCloseUp) {
            closeUpFrames.add(frame)
            closeUpFrames.sortByDescending { it.qualityScore }
            while (closeUpFrames.size > MAX_BURST_FRAMES) {
                closeUpFrames.removeAt(closeUpFrames.lastIndex)
            }
        } else {
            midRangeFrames.add(frame)
            midRangeFrames.sortByDescending { it.qualityScore }
            while (midRangeFrames.size > MAX_BURST_FRAMES) {
                midRangeFrames.removeAt(midRangeFrames.lastIndex)
            }
        }
    }

    private fun finalizeLocked(nowMs: Long, applyCooldown: Boolean): SignBurstJob? {
        // Assemble top-3 frames: ALWAYS guarantee up to 2 sharpest mid-range frames (immune to
        // close-range horizontal smear!), plus the single sharpest close-up frame (or 3rd mid-range).
        val snapshot = ArrayList<SignBurstFrame>(MAX_BURST_FRAMES)
        if (midRangeFrames.isNotEmpty() && closeUpFrames.isNotEmpty()) {
            val midTake = min(2, midRangeFrames.size)
            for (i in 0 until midTake) snapshot.add(midRangeFrames[i])
            val closeTake = min(MAX_BURST_FRAMES - snapshot.size, closeUpFrames.size)
            for (i in 0 until closeTake) snapshot.add(closeUpFrames[i])
            if (snapshot.size < MAX_BURST_FRAMES && midRangeFrames.size > midTake) {
                snapshot.add(midRangeFrames[midTake])
            }
        } else if (midRangeFrames.isNotEmpty()) {
            for (i in 0 until min(MAX_BURST_FRAMES, midRangeFrames.size)) snapshot.add(midRangeFrames[i])
        } else {
            for (i in 0 until min(MAX_BURST_FRAMES, closeUpFrames.size)) snapshot.add(closeUpFrames[i])
        }
        snapshot.sortByDescending { it.qualityScore }

        // Require >= 2 captured frames and readable peak sign area (>= 140 px) so single-frame
        // oncoming headlight flashes never waste OCR queue slots or CPU thermal budget!
        if (snapshot.size < MIN_BURST_FRAMES || peakAreaPx < MIN_JOB_PEAK_AREA_PX) {
            reset()
            return null
        }
        val side = activeSide ?: "R"
        val pArea = peakAreaPx
        val pLuma = peakLuma
        reset()
        if (applyCooldown) {
            lastDispatchedAtMs = nowMs
            lastDispatchedSide = side
        }
        return SignBurstJob(
            jobId = nextJobId++,
            side = side,
            frames = snapshot,
            peakAreaPx = pArea,
            peakLuma = pLuma,
            createdAtMs = nowMs,
        )
    }

    companion object {
        const val MAX_BURST_FRAMES = 3
        private const val MIN_BURST_FRAMES = 2
        private const val MIN_JOB_PEAK_AREA_PX = 140
        private const val EXIT_FLUSH_GAP_MS = 280L
        private const val MAX_BURST_WINDOW_MS = 2_800L
        private const val SAME_SIDE_COOLDOWN_MS = 350L
        private const val NEW_SIGN_JUMP_X = 0.14f
        private const val CLOSE_UP_EDGE_X = 0.78f
    }
}

/**
 * Generates multi-exposure, unsharp-masked ARGB images from a raw grayscale [SignBurstFrame]
 * for thorough asynchronous OCR post-processing.
 */
object SignBurstEnhancer {

    data class EnhancedCrop(
        val argb: IntArray,
        val width: Int,
        val height: Int,
    )

    /**
     * Renders a tight crop directly around the sign rectangle (+ 32% margin so borders stay intact
     * while the sign fills ~55-65% of the image, letting 4-inch "SPEED LIMIT" words scale up 5x-6x
     * into ML Kit's ideal 22-36 px glyph height!) using [bracket] + 3x3 unsharp mask.
     */
    fun renderTightBracket(frame: SignBurstFrame, bracket: SignEnhancementBracket): EnhancedCrop {
        val fw = frame.width
        val fh = frame.height
        if (fw < 8 || fh < 8 || frame.rawLuma.size < fw * fh) return EnhancedCrop(IntArray(0), 0, 0)

        val sw = frame.signRelW.coerceIn(8, fw)
        val sh = frame.signRelH.coerceIn(8, fh)
        val marginX = max(8, (sw * 0.35f).roundToInt())
        val marginY = max(8, (sh * 0.30f).roundToInt())
        val tx0 = (frame.signRelX0 - marginX).coerceIn(0, (fw - 16).coerceAtLeast(0))
        val ty0 = (frame.signRelY0 - marginY).coerceIn(0, (fh - 16).coerceAtLeast(0))
        val tx1 = (frame.signRelX0 + sw + marginX).coerceIn(tx0 + 16, fw)
        val ty1 = (frame.signRelY0 + sh + marginY).coerceIn(ty0 + 16, fh)
        val tw = tx1 - tx0
        val th = ty1 - ty0

        val tightBytes = ByteArray(tw * th)
        for (row in 0 until th) {
            System.arraycopy(frame.rawLuma, (ty0 + row) * fw + tx0, tightBytes, row * tw, tw)
        }
        val tightFrame = SignBurstFrame(
            rawLuma = tightBytes,
            width = tw,
            height = th,
            capturedAtMs = frame.capturedAtMs,
            side = frame.side,
            signCenterXNorm = frame.signCenterXNorm,
            signAreaPx = frame.signAreaPx,
            peakLuma = frame.peakLuma,
            qualityScore = frame.qualityScore,
            signRelX0 = (frame.signRelX0 - tx0).coerceIn(0, tw - 1),
            signRelY0 = (frame.signRelY0 - ty0).coerceIn(0, th - 1),
            signRelW = sw.coerceAtMost(tw),
            signRelH = sh.coerceAtMost(th),
            isWhiteR21Plate = frame.isWhiteR21Plate,
        )
        return EnhancedCrop(renderBracketArgb(tightFrame, bracket), tw, th)
    }

    /**
     * Renders [frame] using the requested exposure [bracket] + 3x3 unsharp mask into a freshly
     * allocated ARGB pixel buffer (`frame.width x frame.height`), ready for upscaling.
     */
    fun renderBracketArgb(frame: SignBurstFrame, bracket: SignEnhancementBracket): IntArray {
        val w = frame.width
        val h = frame.height
        val n = w * h
        if (w < 8 || h < 8 || frame.rawLuma.size < n) return IntArray(0)

        val mapped = IntArray(n)
        val sharpAmount: Float

        when (bracket) {
            SignEnhancementBracket.LOCAL_ADAPTIVE_SHARP -> {
                // Build histogram strictly over the detected sign rectangle's own pixels (ignoring dark
                // street/tree background!) so black numerals hit ~0..25 and white sign face hits ~240..255!
                val hist = IntArray(256)
                var illumCount = 0
                val sx0 = frame.signRelX0.coerceIn(0, w - 1)
                val sy0 = frame.signRelY0.coerceIn(0, h - 1)
                val sx1 = (sx0 + frame.signRelW).coerceIn(sx0 + 1, w)
                val sy1 = (sy0 + frame.signRelH).coerceIn(sy0 + 1, h)
                for (y in sy0 until sy1) {
                    val rowOff = y * w
                    for (x in sx0 until sx1) {
                        val yVal = frame.rawLuma[rowOff + x].toInt() and 0xFF
                        if (yVal >= 28) {
                            hist[yVal]++
                            illumCount++
                        }
                    }
                }
                val (lowY, highY) = if (illumCount >= 16) {
                    val tLow = (illumCount * 12) / 100
                    val tHigh = (illumCount * 94) / 100
                    var acc = 0
                    var lo = 45
                    var hi = 235
                    var foundLo = false
                    for (v in 28..255) {
                        acc += hist[v]
                        if (!foundLo && acc >= tLow) {
                            lo = v
                            foundLo = true
                        }
                        if (acc >= tHigh) {
                            hi = v
                            break
                        }
                    }
                    // Ensure at least a 36-luma span so noise isn't amplified into speckles
                    val safeLo = (lo - 6).coerceIn(24, 195)
                    val safeHi = max(hi, safeLo + 36).coerceAtMost(255)
                    safeLo to safeHi
                } else {
                    55 to 230
                }
                val span = (highY - lowY).coerceAtLeast(1)
                for (i in 0 until n) {
                    val y = frame.rawLuma[i].toInt() and 0xFF
                    mapped[i] = if (y <= lowY) 0 else (((y - lowY) * 255) / span).coerceIn(0, 255)
                }
                sharpAmount = 0.48f
            }

            SignEnhancementBracket.GLARE_HIGH_SHARP -> {
                if (frame.peakLuma >= 210) {
                    // Rescues high-beam / close headlight bloom (stretches 132..252 -> 0..255)
                    for (i in 0 until n) {
                        val y = frame.rawLuma[i].toInt() and 0xFF
                        mapped[i] = if (y <= 132) {
                            (y * 8) / 132
                        } else {
                            (8 + ((y - 132) * 247) / 120).coerceIn(0, 255)
                        }
                    }
                    sharpAmount = 0.45f
                } else {
                    // Low-beam / dimmer night signs (peakLuma 130..209): fixed 132..252 glare crush
                    // turns the sign black! Switch to a clean zero-ringing local adaptive stretch
                    // strictly over the connected sign bounds so dim "45"/"50" digits pop crisply!
                    val hist = IntArray(256)
                    var illumCount = 0
                    val sx0 = frame.signRelX0.coerceIn(0, w - 1)
                    val sy0 = frame.signRelY0.coerceIn(0, h - 1)
                    val sx1 = (sx0 + frame.signRelW).coerceIn(sx0 + 1, w)
                    val sy1 = (sy0 + frame.signRelH).coerceIn(sy0 + 1, h)
                    for (y in sy0 until sy1) {
                        val rowOff = y * w
                        for (x in sx0 until sx1) {
                            val yVal = frame.rawLuma[rowOff + x].toInt() and 0xFF
                            if (yVal >= 20) {
                                hist[yVal]++
                                illumCount++
                            }
                        }
                    }
                    val (lowY, highY) = if (illumCount >= 16) {
                        val tLow = (illumCount * 10) / 100
                        val tHigh = (illumCount * 92) / 100
                        var acc = 0
                        var lo = 32
                        var hi = frame.peakLuma.coerceIn(96, 220)
                        var foundLo = false
                        for (v in 20..255) {
                            acc += hist[v]
                            if (!foundLo && acc >= tLow) {
                                lo = v
                                foundLo = true
                            }
                            if (acc >= tHigh) {
                                hi = v
                                break
                            }
                        }
                        val safeLo = (lo - 4).coerceIn(18, 160)
                        val safeHi = max(hi, safeLo + 28).coerceAtMost(255)
                        safeLo to safeHi
                    } else {
                        30 to frame.peakLuma.coerceIn(96, 220)
                    }
                    val span = (highY - lowY).coerceAtLeast(1)
                    for (i in 0 until n) {
                        val y = frame.rawLuma[i].toInt() and 0xFF
                        mapped[i] = if (y <= lowY) 0 else (((y - lowY) * 255) / span).coerceIn(0, 255)
                    }
                    sharpAmount = 0.0f
                }
            }

            SignEnhancementBracket.GLARE_MID_SHARP -> {
                val lut = SignOcrToneMapper.NIGHT_GLARE_RECOVERY_LUT
                for (i in 0 until n) {
                    mapped[i] = lut[frame.rawLuma[i].toInt() and 0xFF] and 0xFF
                }
                sharpAmount = 0.0f // Clean zero-ringing glare recovery (highest hit rate on night numerals!)
            }

            SignEnhancementBracket.SHADOW_LIFT_SHARP -> {
                val lut = SignOcrToneMapper.NIGHT_SHADOW_LIFT_LUT
                for (i in 0 until n) {
                    mapped[i] = lut[frame.rawLuma[i].toInt() and 0xFF] and 0xFF
                }
                sharpAmount = 0.0f // Clean zero-ringing shadow lift for dim signs
            }
        }

        val out = IntArray(n)
        if (sharpAmount <= 0.01f) {
            for (i in 0 until n) {
                val v = mapped[i]
                out[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
            return out
        }

        // Gentle 3x3 unsharp mask to counteract 78 mph highway motion blur without ringing halos
        for (y in 0 until h) {
            val rowOff = y * w
            val yUp = max(0, y - 1) * w
            val yDn = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                val xL = max(0, x - 1)
                val xR = min(w - 1, x + 1)
                val center = mapped[rowOff + x]
                // 3x3 box-weighted blur approximation
                val blur = (
                    mapped[yUp + xL] + 2 * mapped[yUp + x] + mapped[yUp + xR] +
                        2 * mapped[rowOff + xL] + 4 * center + 2 * mapped[rowOff + xR] +
                        mapped[yDn + xL] + 2 * mapped[yDn + x] + mapped[yDn + xR]
                    ) ushr 4
                val sharp = (center + ((center - blur) * sharpAmount).roundToInt()).coerceIn(0, 255)
                out[rowOff + x] = (0xFF shl 24) or (sharp shl 16) or (sharp shl 8) or sharp
            }
        }
        return out
    }
}

/**
 * Cross-frame x multi-bracket consensus voter for a single [SignBurstJob].
 *
 * Aggregates raw ML Kit OCR reads across up to 3 snapshots x 4 exposure brackets (= 12 passes):
 * - Immediately confirms if any pass reads an explicit high-confidence `"SPEED LIMIT <N>"` (`conf >= 0.88`)
 *   and is either corroborated by a 2nd pass OR read cleanly at `>= 0.91`.
 * - Confirms glare-degraded `"LIMIT <N>"` / `"SPEED <N>"` (`conf >= 0.80`) once corroborated by a 2nd
 *   matching `"LIMIT/SPEED <N>"` pass OR a clean standalone `<N>` pass (with NO `MINIMUM`/`TRUCKS`/`EXIT`/
 *   `INTERSTATE` disqualifier words) from the exact same sign burst!
 */
class SignBurstConsensusVoter {

    private val fullHeaderVotes = HashMap<Int, Int>()
    private val partialHeaderVotes = HashMap<Int, Int>()
    private val standaloneDigitVotes = HashMap<Int, Int>()
    private val whitePlateDigitVotes = HashMap<Int, Int>()
    private val whitePlateFramesForMph = HashMap<Int, MutableSet<Int>>()
    private val workZoneFlags = HashMap<Int, Boolean>()
    private val distinctFramesForMph = HashMap<Int, MutableSet<Int>>()
    private var sawAnyDisqualifierInBurst: Boolean = false
    private var sawNonSpeedWordInBurst: Boolean = false
    var totalPassesRun: Int = 0
        private set

    fun recordPass(
        frameIndex: Int,
        rawBlocks: List<String>,
        isWhiteR21Plate: Boolean = false,
    ): ParsedSpeedSign? {
        totalPassesRun++
        if (rawBlocks.isEmpty()) return null

        val joinedUpper = rawBlocks.joinToString("\n").uppercase(java.util.Locale.US)
            .replace(Regex("[^A-Z0-9\\s]"), " ")
            .trim()
        if (DISQUALIFIER_REGEX.containsMatchIn(joinedUpper)) {
            sawAnyDisqualifierInBurst = true
        }

        val parsed = SpeedLimitSignOcrParser.parse(rawBlocks)
        if (parsed != null) {
            val mph = parsed.speedMph
            if (parsed.isWorkZone) workZoneFlags[mph] = true
            distinctFramesForMph.getOrPut(mph) { HashSet() }.add(frameIndex)
            if (parsed.confidence >= 0.88f) {
                fullHeaderVotes[mph] = (fullHeaderVotes[mph] ?: 0) + 1
            } else {
                partialHeaderVotes[mph] = (partialHeaderVotes[mph] ?: 0) + 1
            }
            return checkEarlyConsensus(mph)
        }

        // Check for a clean standalone highway speed numeral (e.g. "40" on a 24"x30" night R2-1 plate
        // where the 10-inch digits read cleanly across all 3 frames while the 4-inch header blurs)
        val standalone = parseCleanStandaloneMph(rawBlocks)
        if (standalone != null) {
            standaloneDigitVotes[standalone] = (standaloneDigitVotes[standalone] ?: 0) + 1
            distinctFramesForMph.getOrPut(standalone) { HashSet() }.add(frameIndex)
            if (isWhiteR21Plate) {
                whitePlateDigitVotes[standalone] = (whitePlateDigitVotes[standalone] ?: 0) + 1
                whitePlateFramesForMph.getOrPut(standalone) { HashSet() }.add(frameIndex)
            }
            return checkEarlyConsensus(standalone)
        } else if (hasLongNonSpeedWord(joinedUpper)) {
            sawNonSpeedWordInBurst = true
        }
        return null
    }

    /**
     * Checks whether [mph] already has enough cross-pass agreement to stop post-processing early.
     */
    private fun checkEarlyConsensus(mph: Int): ParsedSpeedSign? {
        val full = fullHeaderVotes[mph] ?: 0
        val partial = partialHeaderVotes[mph] ?: 0
        val digits = standaloneDigitVotes[mph] ?: 0
        val frames = distinctFramesForMph[mph]?.size ?: 0
        val wz = workZoneFlags[mph] == true

        // 1. Two explicit full-header reads ("SPEED LIMIT 70") OR 1 full-header + any corroborating read
        if (full >= 2 || (full >= 1 && (partial >= 1 || digits >= 1))) {
            return ParsedSpeedSign(speedMph = mph, isWorkZone = wz, confidence = 0.96f)
        }
        // 2. Two partial-header reads ("LIMIT 70" / "SPEED 70") OR 1 partial + >= 2 standalone corroborations across >= 2 frames
        if (partial >= 2 || (partial >= 1 && digits >= 2 && frames >= 2)) {
            return ParsedSpeedSign(speedMph = mph, isWorkZone = wz, confidence = 0.92f)
        }
        return null
    }

    /**
     * Final decision after all burst passes finish:
     * 1) Explicit SPEED/LIMIT header reads (highest priority).
     * 2) Certified White R2-1 Speed-Limit Plate fallback: when ALL checks hold (achromatic white
     *    retroreflective face + portrait 24"x30" aspect + black-on-white polarity + upper header ink
     *    bands + ZERO disqualifiers/non-speed words in the burst + unanimous >= 4 passes across >= 2
     *    distinct frames reading the exact same multiple-of-5 speed 15..75 mph), confirm at 0.89f!
     */
    fun finalizeDecision(): ParsedSpeedSign? {
        // 1. Explicit header-backed candidates
        val headerMph = (fullHeaderVotes.keys + partialHeaderVotes.keys).toSet()
        if (headerMph.isNotEmpty()) {
            var bestMph = 0
            var bestScore = -1
            for (mph in headerMph) {
                val full = fullHeaderVotes[mph] ?: 0
                val partial = partialHeaderVotes[mph] ?: 0
                val digits = standaloneDigitVotes[mph] ?: 0
                val frames = distinctFramesForMph[mph]?.size ?: 0
                val qualified = full >= 1 || partial >= 2 || (partial >= 1 && digits >= 1 && frames >= 2)
                if (!qualified) continue
                val score = full * 10 + partial * 4 + min(digits, 3) * 2 + frames * 2
                if (score > bestScore) {
                    bestScore = score
                    bestMph = mph
                }
            }
            if (bestMph > 0) {
                val full = fullHeaderVotes[bestMph] ?: 0
                return ParsedSpeedSign(
                    speedMph = bestMph,
                    isWorkZone = workZoneFlags[bestMph] == true,
                    confidence = if (full >= 1) 0.93f else 0.90f,
                )
            }
        }

        // 2. Certified White R2-1 Portrait Speed Plate + Unanimous Multi-Frame Consensus
        if (!sawAnyDisqualifierInBurst && !sawNonSpeedWordInBurst && standaloneDigitVotes.size == 1) {
            val (mph, plateVotes) = whitePlateDigitVotes.entries.singleOrNull() ?: return null
            val totalVotes = standaloneDigitVotes[mph] ?: 0
            val totalFrames = distinctFramesForMph[mph]?.size ?: 0
            val plateFrames = whitePlateFramesForMph[mph]?.size ?: 0
            val qualifiedPlate = (plateVotes >= 4 && plateFrames >= 2) ||
                (plateVotes >= 2 && totalVotes >= 3 && totalFrames >= 2)
            if (mph in 15..75 && qualifiedPlate) {
                return ParsedSpeedSign(
                    speedMph = mph,
                    isWorkZone = false,
                    confidence = if (plateFrames >= 2 && plateVotes >= 4) 0.90f else 0.88f,
                )
            }
        }
        return null
    }

    companion object {
        private val DISQUALIFIER_REGEX = Regex(
            "\\b(MINIMUM|MIN|TRUCK|TRUCKS|EXIT|MILE|ROUTE|HWY|INTERSTATE|BUS|WEIGHT|TONS|NIGHT|ADVISORY|RAMP|NORTH|SOUTH|EAST|WEST|US|SR|CR|TOLL|STATE|COUNTY|STREET|AVE|BLVD|RD|DR|NEXT|ONLY|LEFT|RIGHT|AHEAD)\\b",
        )
        private val SPEED_HEADER_FRAGMENT_REGEX = Regex("\\b(SPEED|5PEED|SPEE|PEED|SPED|LIMIT|L1MIT|LIMI|IMIT|LIM|MPH|MAX)\\b")
        private val STANDALONE_NUM_REGEX = Regex("^\\s*([1-8S][05OS])\\s*(?:MPH)?\\s*$")

        private fun hasLongNonSpeedWord(joinedUpper: String): Boolean {
            if (joinedUpper.isEmpty()) return false
            for (tok in joinedUpper.split(Regex("\\s+"))) {
                if (tok.length >= 5 && tok.all { it in 'A'..'Z' } && !SPEED_HEADER_FRAGMENT_REGEX.containsMatchIn(tok)) {
                    return true
                }
            }
            return false
        }

        private fun parseCleanStandaloneMph(blocks: List<String>): Int? {
            val joined = blocks.joinToString("\n").uppercase(java.util.Locale.US)
                .replace(Regex("[^A-Z0-9\\s]"), " ")
                .trim()
            if (joined.isEmpty() || DISQUALIFIER_REGEX.containsMatchIn(joined)) return null
            // Must contain a standalone 2-digit multiple-of-5 line without competing highway numbers
            var found: Int? = null
            for (line in joined.lines()) {
                val m = STANDALONE_NUM_REGEX.find(line.trim()) ?: continue
                val cleaned = m.groupValues[1].replace('O', '0').replace('S', '5')
                val mph = cleaned.toIntOrNull() ?: continue
                if (mph in 15..85 && mph % 5 == 0) {
                    if (found != null && found != mph) return null // Ambiguous two numbers -> ignore
                    found = mph
                }
            }
            return found
        }
    }
}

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

        // Coarse cell scan to find the strongest bright retroreflective shoulder cluster
        var bestCellScore = 0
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
                        val y = roiLuma[rowOff + px].toInt() and 0xFF
                        if (y >= brightThresh) {
                            hits++
                            if (y > peak) peak = y
                        }
                        px += 2
                    }
                    py += 2
                }
                if (hits >= 3) {
                    val score = hits * peak
                    if (score > bestCellScore) {
                        bestCellScore = score
                        bestC = c
                        bestR = r
                        bestPeak = peak
                    }
                }
            }
        }
        if (bestC < 0 || bestR < 0 || bestPeak < MIN_NIGHT_PEAK_LUMA) return null

        // Refine exact bright sign bounding box in a local 140x140 window around the peak cell
        val seedCx = bestC * cellW + cellW / 2
        val seedCy = bestR * cellH + cellH / 2
        val winX0 = (seedCx - 72).coerceIn(0, width - 1)
        val winY0 = (seedCy - 72).coerceIn(0, height - 1)
        val winX1 = (seedCx + 72).coerceIn(winX0 + 1, width)
        val winY1 = (seedCy + 72).coerceIn(winY0 + 1, height)

        val tightThresh = max(92, (bestPeak * 0.56f).roundToInt()).coerceAtMost(190)
        var bx0 = winX1
        var bx1 = winX0
        var by0 = winY1
        var by1 = winY0
        var brightPx = 0
        for (y in winY0 until winY1) {
            val rowOff = y * width
            for (x in winX0 until winX1) {
                val yVal = roiLuma[rowOff + x].toInt() and 0xFF
                if (yVal >= tightThresh) {
                    brightPx++
                    if (x < bx0) bx0 = x
                    if (x > bx1) bx1 = x
                    if (y < by0) by0 = y
                    if (y > by1) by1 = y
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

        // Measure internal stroke gradient energy (black numerals on bright sign face have high
        // internal edge gradients, whereas blank headlight orbs are smooth!)
        var gradSum = 0L
        var gradSamples = 0
        var darkInsideCount = 0
        val darkThresh = (bestPeak * 0.72f).roundToInt()
        for (y in (by0 + 1) until by1) {
            val rowOff = y * width
            for (x in (bx0 + 1) until bx1) {
                val cur = roiLuma[rowOff + x].toInt() and 0xFF
                val right = roiLuma[rowOff + x + 1].toInt() and 0xFF
                val down = roiLuma[rowOff + width + x].toInt() and 0xFF
                gradSum += abs(cur - right) + abs(cur - down)
                gradSamples++
                if (cur < darkThresh) darkInsideCount++
            }
        }
        val meanGrad = if (gradSamples > 0) gradSum.toFloat() / gradSamples.toFloat() else 0f
        val darkFrac = if (gradSamples > 0) darkInsideCount.toFloat() / gradSamples.toFloat() else 0f
        // Smooth headlight orbs have near-zero dark interior fraction & low internal gradient
        val textBoost = if (darkFrac in 0.04f..0.75f) 1.0f + (meanGrad / 35f).coerceAtMost(2.5f) else 0.55f
        val qualityScore = brightPx.toFloat().coerceAtMost(3_200f) * textBoost

        // Extract generous padded raw grayscale crop (~140..256 px) around the sign rectangle
        val padX = max(36, (bw * 0.85f).roundToInt())
        val padY = max(32, (bh * 0.75f).roundToInt())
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
            qualityScore = qualityScore,
        )
    }

    /**
     * Convenience wrapper for AR TextureView ARGB pixel buffers (`roiPixels`), converting to compact
     * BT.601 luma bytes and delegating to [extractCandidateFromLuma].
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
        return extractCandidateFromLuma(luma, width, height, stats, scanLeftSide, nowMs)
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
    private val goldenFrames = ArrayList<SignBurstFrame>(MAX_BURST_FRAMES + 1)

    val isBurstActive: Boolean get() = goldenFrames.isNotEmpty()

    @Synchronized
    fun reset() {
        activeSide = null
        burstStartMs = 0L
        lastHitMs = 0L
        lastCenterX = 0f
        peakAreaPx = 0
        peakLuma = 0
        goldenFrames.clear()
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
            if (goldenFrames.isEmpty() &&
                lastDispatchedSide == candidate.side &&
                (nowMs - lastDispatchedAtMs) < SAME_SIDE_COOLDOWN_MS
            ) {
                return null
            }

            // If side switched mid-burst, finalize the previous side's burst first
            var flushedPrev: SignBurstJob? = null
            if (activeSide != null && activeSide != candidate.side && goldenFrames.isNotEmpty()) {
                flushedPrev = finalizeLocked(nowMs)
            }

            if (goldenFrames.isEmpty()) {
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

            // Keep the top-3 highest quality frames (largest + sharpest text strokes!)
            insertGoldenFrameLocked(candidate)

            // Finalize immediately if the sign reached the outer exit edge after growing, OR max burst window elapsed
            val nearExitEdge = if (candidate.side == "R") candidate.signCenterXNorm >= 0.84f else candidate.signCenterXNorm <= 0.16f
            val elapsed = nowMs - burstStartMs
            if (flushedPrev != null) return flushedPrev
            if ((nearExitEdge && goldenFrames.size >= 2) ||
                (elapsed >= MAX_BURST_WINDOW_MS && goldenFrames.isNotEmpty()) ||
                (goldenFrames.size >= MAX_BURST_FRAMES && elapsed >= MATURE_BURST_MS)
            ) {
                return finalizeLocked(nowMs)
            }
            return null
        }

        // No candidate on this frame: if a burst was active and the sign exited >= 300 ms ago, flush!
        if (goldenFrames.isNotEmpty() && (nowMs - lastHitMs) >= EXIT_FLUSH_GAP_MS) {
            return finalizeLocked(nowMs)
        }
        return null
    }

    private fun insertGoldenFrameLocked(frame: SignBurstFrame) {
        goldenFrames.add(frame)
        goldenFrames.sortByDescending { it.qualityScore }
        while (goldenFrames.size > MAX_BURST_FRAMES) {
            goldenFrames.removeAt(goldenFrames.lastIndex)
        }
    }

    private fun finalizeLocked(nowMs: Long): SignBurstJob? {
        // Require >= 2 captured frames and readable peak sign area (>= 140 px) so single-frame
        // oncoming headlight flashes never waste OCR queue slots or CPU thermal budget!
        if (goldenFrames.size < MIN_BURST_FRAMES || peakAreaPx < MIN_JOB_PEAK_AREA_PX) {
            reset()
            return null
        }
        val side = activeSide ?: "R"
        val snapshot = ArrayList(goldenFrames)
        val pArea = peakAreaPx
        val pLuma = peakLuma
        reset()
        lastDispatchedAtMs = nowMs
        lastDispatchedSide = side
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
        private const val EXIT_FLUSH_GAP_MS = 300L
        private const val MATURE_BURST_MS = 750L
        private const val MAX_BURST_WINDOW_MS = 1_450L
        private const val SAME_SIDE_COOLDOWN_MS = 2_000L
    }
}

/**
 * Generates multi-exposure, unsharp-masked ARGB images from a raw grayscale [SignBurstFrame]
 * for thorough asynchronous OCR post-processing.
 */
object SignBurstEnhancer {

    /**
     * Renders [frame] using the requested exposure [bracket] + 3x3 unsharp mask into a freshly
     * allocated ARGB pixel buffer (`frame.width x frame.height`), ready for 2.5x–3x upscaling.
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
                // Build histogram strictly over illuminated pixels (y >= 36) so black night sky never
                // skews the contrast stretch; map [faceLow..faceHigh] -> [0..255]!
                val hist = IntArray(256)
                var illumCount = 0
                for (i in 0 until n) {
                    val y = frame.rawLuma[i].toInt() and 0xFF
                    if (y >= 36) {
                        hist[y]++
                        illumCount++
                    }
                }
                val (lowY, highY) = if (illumCount >= 24) {
                    val tLow = (illumCount * 14) / 100
                    val tHigh = (illumCount * 96) / 100
                    var acc = 0
                    var lo = 45
                    var hi = 235
                    var foundLo = false
                    for (v in 36..255) {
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
                    // Ensure at least a 45-luma span so noise isn't amplified into speckles
                    val safeLo = (lo - 10).coerceIn(28, 195)
                    val safeHi = max(hi, safeLo + 48).coerceAtMost(255)
                    safeLo to safeHi
                } else {
                    55 to 230
                }
                val span = (highY - lowY).coerceAtLeast(1)
                for (i in 0 until n) {
                    val y = frame.rawLuma[i].toInt() and 0xFF
                    mapped[i] = if (y <= lowY) 0 else (((y - lowY) * 255) / span).coerceIn(0, 255)
                }
                sharpAmount = 0.85f
            }

            SignEnhancementBracket.GLARE_HIGH_SHARP -> {
                // Rescues high-beam / close headlight bloom (stretches 132..252 -> 0..255)
                for (i in 0 until n) {
                    val y = frame.rawLuma[i].toInt() and 0xFF
                    mapped[i] = if (y <= 132) {
                        (y * 8) / 132
                    } else {
                        (8 + ((y - 132) * 247) / 120).coerceIn(0, 255)
                    }
                }
                sharpAmount = 0.75f
            }

            SignEnhancementBracket.GLARE_MID_SHARP -> {
                val lut = SignOcrToneMapper.NIGHT_GLARE_RECOVERY_LUT
                for (i in 0 until n) {
                    mapped[i] = lut[frame.rawLuma[i].toInt() and 0xFF] and 0xFF
                }
                sharpAmount = 0.65f
            }

            SignEnhancementBracket.SHADOW_LIFT_SHARP -> {
                val lut = SignOcrToneMapper.NIGHT_SHADOW_LIFT_LUT
                for (i in 0 until n) {
                    mapped[i] = lut[frame.rawLuma[i].toInt() and 0xFF] and 0xFF
                }
                sharpAmount = 0.55f
            }
        }

        // Fast 3x3 unsharp mask to counteract 78 mph highway motion blur & crisp up glyph edges
        val out = IntArray(n)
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
    private val workZoneFlags = HashMap<Int, Boolean>()
    private val distinctFramesForMph = HashMap<Int, MutableSet<Int>>()
    var totalPassesRun: Int = 0
        private set

    fun recordPass(frameIndex: Int, rawBlocks: List<String>): ParsedSpeedSign? {
        totalPassesRun++
        if (rawBlocks.isEmpty()) return null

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

        // Check for a clean standalone highway speed numeral (e.g. "70") with ZERO disqualifier words
        // (only ever used to corroborate an explicit SPEED/LIMIT header already seen in THIS burst!)
        val standalone = parseCleanStandaloneMph(rawBlocks)
        if (standalone != null) {
            standaloneDigitVotes[standalone] = (standaloneDigitVotes[standalone] ?: 0) + 1
            distinctFramesForMph.getOrPut(standalone) { HashSet() }.add(frameIndex)
            return checkEarlyConsensus(standalone)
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
     * Final decision after all burst passes finish (allows a single crystal-clear full-header
     * `"SPEED LIMIT 70"` read when no conflicting higher-vote limit exists).
     */
    fun finalizeDecision(): ParsedSpeedSign? {
        // First check if any mph already met strong consensus
        val allMph = (fullHeaderVotes.keys + partialHeaderVotes.keys).toSet()
        if (allMph.isEmpty()) return null

        var bestMph = 0
        var bestScore = -1
        for (mph in allMph) {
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
        if (bestMph <= 0) return null
        val full = fullHeaderVotes[bestMph] ?: 0
        val conf = if (full >= 1) 0.93f else 0.90f
        return ParsedSpeedSign(
            speedMph = bestMph,
            isWorkZone = workZoneFlags[bestMph] == true,
            confidence = conf,
        )
    }

    companion object {
        private val DISQUALIFIER_REGEX = Regex(
            "\\b(MINIMUM|MIN|TRUCK|TRUCKS|EXIT|MILE|ROUTE|HWY|INTERSTATE|BUS|WEIGHT|TONS|NIGHT|ADVISORY|RAMP|NORTH|SOUTH|EAST|WEST|US|SR|CR|TOLL)\\b",
        )
        private val STANDALONE_NUM_REGEX = Regex("^\\s*([1-8S][05O])\\s*(?:MPH)?\\s*$")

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

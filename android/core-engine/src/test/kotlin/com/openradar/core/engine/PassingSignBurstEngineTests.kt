package com.openradar.core.engine

import com.openradar.core.engine.ar.PassingSignBurstDetector
import com.openradar.core.engine.ar.PassingSignBurstTracker
import com.openradar.core.engine.ar.SignBurstConsensusVoter
import com.openradar.core.engine.ar.SignBurstEnhancer
import com.openradar.core.engine.ar.SignBurstFrame
import com.openradar.core.engine.ar.SignEnhancementBracket
import com.openradar.core.engine.ar.SignOcrToneMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PassingSignBurstEngineTests {

    private fun makeNightSignLuma(
        w: Int,
        h: Int,
        signX0: Int,
        signY0: Int,
        signW: Int,
        signH: Int,
        faceLuma: Int,
        digitLuma: Int,
        includeInnerHeadlight: Boolean = true,
    ): ByteArray {
        val buf = ByteArray(w * h) { 14.toByte() }
        if (includeInnerHeadlight) {
            // Bright oncoming headlight at inner-left edge of right-shoulder ROI -> must be ignored!
            for (y in (h / 2 - 12) until (h / 2 + 12)) {
                for (x in 6 until 30) {
                    buf[y * w + x] = 255.toByte()
                }
            }
        }
        // Retroreflective white speed sign face with dark horizontal/vertical numeral bars inside
        for (y in signY0 until (signY0 + signH).coerceAtMost(h)) {
            for (x in signX0 until (signX0 + signW).coerceAtMost(w)) {
                val relX = x - signX0
                val relY = y - signY0
                val isDigitBar = (relY in (signH / 4)..(signH * 3 / 4)) &&
                    ((relX % 5) in 1..2) && (relX in 3..(signW - 4))
                buf[y * w + x] = (if (isDigitBar) digitLuma else faceLuma).toByte()
            }
        }
        return buf
    }

    @Test
    fun detectorExtractsCompactSignCropAndRejectsBlankStreetlightOrb() {
        val w = 480
        val h = 260
        val stats = SignOcrToneMapper.LumaStats(meanLuma = 24, p95Luma = 52, maxLuma = 235)

        val textSign = makeNightSignLuma(w, h, signX0 = 330, signY0 = 85, signW = 28, signH = 36, faceLuma = 232, digitLuma = 120)
        val blankOrb = makeNightSignLuma(w, h, signX0 = 330, signY0 = 85, signW = 28, signH = 36, faceLuma = 232, digitLuma = 232)

        val candText = PassingSignBurstDetector.extractCandidateFromLuma(textSign, w, h, stats, scanLeftSide = false, nowMs = 1_000L)
        val candOrb = PassingSignBurstDetector.extractCandidateFromLuma(blankOrb, w, h, stats, scanLeftSide = false, nowMs = 1_000L)

        assertNotNull("Expected retroreflective shoulder sign candidate to be detected", candText)
        assertNull("Smooth unimodal blank headlight/streetlight orb must be rejected outright", candOrb)
        assertEquals("R", candText!!.side)
        assertTrue("Sign crop should be centered on shoulder sign (got ${candText.signCenterXNorm})", candText.signCenterXNorm in 0.65f..0.78f)

        // Empty dark highway must return null
        val emptyDark = ByteArray(w * h) { 14.toByte() }
        val darkStats = SignOcrToneMapper.LumaStats(meanLuma = 14, p95Luma = 16, maxLuma = 22)
        assertNull(PassingSignBurstDetector.extractCandidateFromLuma(emptyDark, w, h, darkStats, scanLeftSide = false, nowMs = 1_200L))
    }

    @Test
    fun detectorSkipsBrightGaussianStreetlightOrbAndCapturesCoexisting60MphSign() {
        val w = 480
        val h = 260
        fun packRgb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        val buf = IntArray(w * h) { packRgb(12, 12, 14) }
        // 1. Brighter Gaussian round streetlight orb at (240, 60) -> peak=255!
        val orbCx = 240; val orbCy = 60
        for (y in (orbCy - 16)..(orbCy + 16)) {
            for (x in (orbCx - 16)..(orbCx + 16)) {
                val distSq = (x - orbCx) * (x - orbCx) + (y - orbCy) * (y - orbCy)
                val v = (255.0 * kotlin.math.exp(-distSq / 64.0)).toInt().coerceIn(12, 255)
                buf[y * w + x] = packRgb(v, v, v)
            }
        }
        // Only the streetlight orb -> MUST return null!
        val orbStats = SignOcrToneMapper.LumaStats(meanLuma = 22, p95Luma = 48, maxLuma = 255)
        assertNull(
            "Gaussian streetlight orb alone must NEVER queue a SignBurst job",
            PassingSignBurstDetector.extractCandidateFromArgb(buf, w, h, orbStats, scanLeftSide = false, nowMs = 1_000L),
        )

        // 2. Add a real dimmer 26x34 white 60 mph sign at (370, 95) in the exact same frame!
        val sx0 = 370; val sy0 = 95; val sw = 26; val sh = 34
        for (y in sy0 until (sy0 + sh)) {
            for (x in sx0 until (sx0 + sw)) {
                val rx = x - sx0; val ry = y - sy0
                val isUpper = (ry in 5..11) && (rx in 4..(sw - 5)) && ((rx % 3) == 0)
                val isLower = (ry in 17..29) && (rx in 5..(sw - 6)) && ((rx % 4) in 1..2)
                buf[y * w + x] = if (isUpper || isLower) packRgb(90, 88, 84) else packRgb(215, 208, 195)
            }
        }
        val cand = PassingSignBurstDetector.extractCandidateFromArgb(buf, w, h, orbStats, scanLeftSide = false, nowMs = 1_100L)
        assertNotNull("Detector must skip brighter streetlight orb and capture coexisting 60 mph sign", cand)
        assertTrue("Selected candidate must be centered on the 60 mph sign at x~0.80 (got ${cand!!.signCenterXNorm})", cand.signCenterXNorm in 0.74f..0.85f)
        assertTrue("Coexisting 60 mph sign must certify isWhiteR21Plate=true", cand.isWhiteR21Plate)
    }

    @Test
    fun burstTrackerCapturesTop3GoldenFramesAndFlushesUponSignExitWithCooldown() {
        val tracker = PassingSignBurstTracker()
        fun frame(cx: Float, area: Int, quality: Float, ts: Long) = SignBurstFrame(
            rawLuma = ByteArray(112 * 96) { 20.toByte() },
            width = 112,
            height = 96,
            capturedAtMs = ts,
            side = "R",
            signCenterXNorm = cx,
            signAreaPx = area,
            peakLuma = 225,
            qualityScore = quality,
        )

        // Sign approaches across 3 frames growing in size/quality
        assertNull(tracker.update(frame(cx = 0.58f, area = 120, quality = 150f, ts = 1_000L), 1_000L))
        assertNull(tracker.update(frame(cx = 0.67f, area = 260, quality = 420f, ts = 1_160L), 1_160L))
        assertNull(tracker.update(frame(cx = 0.76f, area = 420, quality = 780f, ts = 1_320L), 1_320L))
        // Sign passes right edge -> 4th frame hits outer exit edge -> immediately emits top-3 golden job!
        val job = tracker.update(frame(cx = 0.87f, area = 380, quality = 650f, ts = 1_480L), 1_480L)
        assertNotNull("Approaching sign reaching exit edge must finalize a SignBurstJob", job)
        assertEquals(3, job!!.frames.size)
        assertEquals(780f, job.frames[0].qualityScore, 1e-3f) // Best frame ranked #1!
        assertEquals(650f, job.frames[1].qualityScore, 1e-3f)
        assertEquals(420f, job.frames[2].qualityScore, 1e-3f)
        assertEquals(420, job.peakAreaPx)

        // Immediate trailing frame within cooldown must NOT trigger a duplicate job
        assertNull(tracker.update(frame(cx = 0.90f, area = 180, quality = 200f, ts = 1_650L), 1_650L))
    }

    @Test
    fun burstEnhancerExpandsGlareBloomedDigitsAcrossAll4Brackets() {
        val w = 120
        val h = 100
        val luma = makeNightSignLuma(
            w = w,
            h = h,
            signX0 = 40,
            signY0 = 25,
            signW = 40,
            signH = 50,
            faceLuma = 242,
            digitLuma = 172,
            includeInnerHeadlight = false,
        )
        val frame = SignBurstFrame(luma, w, h, 1_000L, "R", 0.5f, 1_200, 242, 900f)

        for (bracket in SignEnhancementBracket.entries) {
            val argb = SignBurstEnhancer.renderBracketArgb(frame, bracket)
            assertEquals(w * h, argb.size)
        }

        // Check LOCAL_ADAPTIVE_SHARP and GLARE_HIGH_SHARP pull glare-washed digit (172) sharply below white face (242)
        val localOut = SignBurstEnhancer.renderBracketArgb(frame, SignEnhancementBracket.LOCAL_ADAPTIVE_SHARP)
        val glareOut = SignBurstEnhancer.renderBracketArgb(frame, SignEnhancementBracket.GLARE_HIGH_SHARP)
        // Find a known digit pixel vs face pixel inside the sign
        val digitIdx = (25 + 25) * w + (40 + 6) // relX=6 -> 6%5=1 -> digitBar
        val faceIdx = (25 + 25) * w + (40 + 4)  // relX=4 -> 4%5=4 -> white face
        val localContrast = (localOut[faceIdx] and 0xFF) - (localOut[digitIdx] and 0xFF)
        val glareContrast = (glareOut[faceIdx] and 0xFF) - (glareOut[digitIdx] and 0xFF)
        assertTrue("LOCAL_ADAPTIVE_SHARP must restore strong digit contrast (got $localContrast)", localContrast >= 90)
        assertTrue("GLARE_HIGH_SHARP must restore strong digit contrast (got $glareContrast)", glareContrast >= 110)
    }

    @Test
    fun consensusVoterConfirmsCorroboratedSpeedSignsAndRejectsInterstateOrExitNumbers() {
        // 1. Full header + standalone digit corroboration across brackets triggers fast early exit!
        val v1 = SignBurstConsensusVoter()
        assertNull("Single full-header pass waits for corroboration or finalization", v1.recordPass(0, listOf("SPEED", "LIMIT", "70")))
        val early = v1.recordPass(1, listOf("70"))
        assertNotNull("Full header + standalone 70 corroboration must confirm immediately", early)
        assertEquals(70, early!!.speedMph)
        assertTrue(early.confidence >= 0.94f)

        // 2. Glare-degraded "LIMIT 65" on frame 0 + standalone "65" on frame 1 confirms on finalize!
        val v2 = SignBurstConsensusVoter()
        assertNull(v2.recordPass(0, listOf("LIMIT 65")))
        assertNull(v2.recordPass(1, listOf("65")))
        val final2 = v2.finalizeDecision()
        assertNotNull("Partial LIMIT 65 corroborated on a second frame must confirm", final2)
        assertEquals(65, final2!!.speedMph)

        // 3. Standalone interstate / route numbers WITHOUT any SPEED/LIMIT header MUST NEVER confirm!
        val v3 = SignBurstConsensusVoter()
        v3.recordPass(0, listOf("75"))
        v3.recordPass(1, listOf("75"))
        v3.recordPass(2, listOf("INTERSTATE 75"))
        assertNull("Standalone route/interstate number without SPEED/LIMIT header must never confirm", v3.finalizeDecision())

        // 4. Exit / Minimum / Trucks signs MUST NEVER confirm!
        val v4 = SignBurstConsensusVoter()
        v4.recordPass(0, listOf("EXIT 55"), isWhiteR21Plate = true)
        v4.recordPass(1, listOf("MINIMUM 40"), isWhiteR21Plate = true)
        v4.recordPass(2, listOf("TRUCKS 65"), isWhiteR21Plate = true)
        assertNull("EXIT / MINIMUM / TRUCKS signs must never confirm as car speed limit", v4.finalizeDecision())

        // 5. Certified White R2-1 portrait plate reading [40] unanimously across >= 2 frames / >= 4 passes
        //    (mirrors live 24"x30" 40 mph sign where 10" digits read cleanly while 4" header blurs at night) -> CONFIRMS 40!
        val v5 = SignBurstConsensusVoter()
        v5.recordPass(0, listOf("40"), isWhiteR21Plate = true)
        v5.recordPass(0, listOf("40"), isWhiteR21Plate = true)
        v5.recordPass(1, listOf("40"), isWhiteR21Plate = true)
        v5.recordPass(2, listOf("40"), isWhiteR21Plate = true)
        val confirmed40 = v5.finalizeDecision()
        assertNotNull("Unanimous multi-frame [40] on certified White R2-1 plate must confirm 40 mph", confirmed40)
        assertEquals(40, confirmed40!!.speedMph)
        assertTrue(confirmed40.confidence >= 0.88f)

        // 6. Yellow curve sign / blue shield (isWhiteR21Plate = false) reading [40] 6 times -> MUST NEVER confirm!
        val v6 = SignBurstConsensusVoter()
        for (f in 0..2) {
            v6.recordPass(f, listOf("40"), isWhiteR21Plate = false)
            v6.recordPass(f, listOf("40"), isWhiteR21Plate = false)
        }
        assertNull("Non-white sign (yellow advisory / blue shield) reading standalone [40] must NEVER confirm", v6.finalizeDecision())

        // 7. White commercial sign containing non-speed words ("LOUDON") + "40" -> MUST NEVER confirm!
        val v7 = SignBurstConsensusVoter()
        v7.recordPass(0, listOf("LOUDON"), isWhiteR21Plate = true)
        v7.recordPass(0, listOf("40"), isWhiteR21Plate = true)
        v7.recordPass(1, listOf("40"), isWhiteR21Plate = true)
        v7.recordPass(1, listOf("40"), isWhiteR21Plate = true)
        v7.recordPass(2, listOf("40"), isWhiteR21Plate = true)
        assertNull("White billboard with non-speed text + standalone 40 must NEVER confirm", v7.finalizeDecision())
    }

    @Test
    fun whiteR21PlateVerifierCertifiesWhitePortraitSignAndRejectsYellowCurveAndGreenExitSigns() {
        val w = 480
        val h = 260
        fun packRgb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        fun makeColoredSignArgb(faceR: Int, faceG: Int, faceB: Int): IntArray {
            val buf = IntArray(w * h) { packRgb(14, 14, 16) }
            val x0 = 330; val y0 = 80; val sw = 26; val sh = 34 // 0.76 portrait MUTCD R2-1 ratio
            for (y in y0 until (y0 + sh)) {
                for (x in x0 until (x0 + sw)) {
                    val rx = x - x0
                    val ry = y - y0
                    // Upper dark "SPEED / LIMIT" header bars + lower bold "40" bars
                    val isUpperInk = (ry in 5..12) && (rx in 4..(sw - 5)) && ((rx % 3) == 0)
                    val isLowerInk = (ry in 18..29) && (rx in 5..(sw - 6)) && ((rx % 4) in 1..2)
                    buf[y * w + x] = if (isUpperInk || isLowerInk) packRgb(60, 60, 62) else packRgb(faceR, faceG, faceB)
                }
            }
            return buf
        }

        val stats = SignOcrToneMapper.LumaStats(meanLuma = 24, p95Luma = 52, maxLuma = 225)
        // 1. Neutral white 24"x30" R2-1 speed limit sign -> certified isWhiteR21Plate = true + tight crop works!
        val whiteArgb = makeColoredSignArgb(215, 215, 212)
        val whiteCand = PassingSignBurstDetector.extractCandidateFromArgb(whiteArgb, w, h, stats, scanLeftSide = false, nowMs = 1_000L)
        assertNotNull(whiteCand)
        assertTrue("Neutral white portrait R2-1 speed sign must certify isWhiteR21Plate=true", whiteCand!!.isWhiteR21Plate)
        val tight = SignBurstEnhancer.renderTightBracket(whiteCand, SignEnhancementBracket.LOCAL_ADAPTIVE_SHARP)
        assertTrue("Tight crop must zoom tightly around the sign (${tight.width}x${tight.height})", tight.width in 32..70 && tight.height in 38..80)

        // 2. Yellow curve advisory sign (R=235, G=205, B=45) -> MUST NOT certify as White R2-1!
        val yellowArgb = makeColoredSignArgb(235, 205, 45)
        val yellowCand = PassingSignBurstDetector.extractCandidateFromArgb(yellowArgb, w, h, stats, scanLeftSide = false, nowMs = 1_200L)
        assertNotNull(yellowCand)
        assertTrue("Yellow advisory sign must NOT certify as White R2-1 plate", !yellowCand!!.isWhiteR21Plate)

        // 3. Green highway/exit sign (R=45, G=195, B=95) -> MUST NOT certify as White R2-1!
        val greenArgb = makeColoredSignArgb(45, 195, 95)
        val greenCand = PassingSignBurstDetector.extractCandidateFromArgb(greenArgb, w, h, stats, scanLeftSide = false, nowMs = 1_400L)
        if (greenCand != null) {
            assertTrue("Green exit sign must NOT certify as White R2-1 plate", !greenCand.isWhiteR21Plate)
        }

        // 4. Warm-headlight white R2-1 speed limit sign (RGB 190, 170, 136) -> MUST certify White R2-1!
        val warmWhiteArgb = makeColoredSignArgb(190, 170, 136)
        val warmWhiteCand = PassingSignBurstDetector.extractCandidateFromArgb(warmWhiteArgb, w, h, stats, scanLeftSide = false, nowMs = 1_600L)
        assertNotNull(warmWhiteCand)
        assertTrue("Warm-headlight white R2-1 sign must certify isWhiteR21Plate=true", warmWhiteCand!!.isWhiteR21Plate)

        // 5. Washed-out yellow curve advisory (RGB 245, 225, 110) -> MUST still reject!
        val washedYellowArgb = makeColoredSignArgb(245, 225, 110)
        val washedYellowCand = PassingSignBurstDetector.extractCandidateFromArgb(washedYellowArgb, w, h, stats, scanLeftSide = false, nowMs = 1_800L)
        if (washedYellowCand != null) {
            assertTrue("Washed-out yellow advisory must NOT certify as White R2-1 plate", !washedYellowCand.isWhiteR21Plate)
        }
    }

    @Test
    fun connectedComponentIgnoresStrayLaneReflectorAndConsensusConfirms60MphSign() {
        val w = 480
        val h = 260
        fun packRgb(r: Int, g: Int, b: Int): Int =
            (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        val buf = IntArray(w * h) { packRgb(14, 14, 16) }
        // Real 26x34 warm-white 60 mph sign at (330, 80)
        val x0 = 330; val y0 = 80; val sw = 26; val sh = 34
        for (y in y0 until (y0 + sh)) {
            for (x in x0 until (x0 + sw)) {
                val rx = x - x0
                val ry = y - y0
                // Glare-washed 4" header strokes (luma ~165 vs ~198 face = 0.83) + bold lower "60" strokes
                val isUpperInk = (ry in 5..11) && (rx in 4..(sw - 5)) && ((rx % 3) == 0)
                val isLowerInk = (ry in 17..29) && (rx in 5..(sw - 6)) && ((rx % 4) in 1..2)
                buf[y * w + x] = when {
                    isLowerInk -> packRgb(95, 90, 82)
                    isUpperInk -> packRgb(162, 152, 134)
                    else -> packRgb(205, 188, 158)
                }
            }
        }
        // Stray bright roadside reflector / lane-paint patch 42 px away (inside the old naive 144x144 sweep!)
        for (y in 132 until 144) {
            for (x in 280 until 318) {
                buf[y * w + x] = packRgb(240, 235, 225)
            }
        }

        val stats = SignOcrToneMapper.LumaStats(meanLuma = 24, p95Luma = 52, maxLuma = 240)
        val cand = PassingSignBurstDetector.extractCandidateFromArgb(buf, w, h, stats, scanLeftSide = false, nowMs = 2_000L)
        assertNotNull("Expected white 60 mph sign candidate", cand)
        assertTrue(
            "Connected-component bounds must stay tight around the 26x34 sign (got ${cand!!.signRelW}x${cand.signRelH})",
            cand.signRelW in 24..28 && cand.signRelH in 32..36,
        )
        assertTrue(
            "Padded crop must keep generous dark context (>= 112x96, got ${cand.width}x${cand.height})",
            cand.width >= 112 && cand.height >= 96,
        )
        assertTrue("Connected-component warm-white sign with glare-washed header must certify White R2-1", cand.isWhiteR21Plate)

        // Consensus: 2 passes on certified golden frame 0 + 1 corroborating pass on distant frame 1 -> CONFIRMS 60 mph!
        val voter60 = SignBurstConsensusVoter()
        voter60.recordPass(0, listOf("60"), isWhiteR21Plate = true)
        voter60.recordPass(0, listOf("60"), isWhiteR21Plate = true)
        voter60.recordPass(1, listOf("60"), isWhiteR21Plate = false)
        val decision60 = voter60.finalizeDecision()
        assertNotNull("Unanimous 3-pass/2-frame [60] anchored by certified White R2-1 frame must confirm 60 mph", decision60)
        assertEquals(60, decision60!!.speedMph)

        // Single-frame glitch (even 3 passes on frame 0 only) -> MUST NOT confirm!
        val singleFrame = SignBurstConsensusVoter()
        singleFrame.recordPass(0, listOf("60"), isWhiteR21Plate = true)
        singleFrame.recordPass(0, listOf("60"), isWhiteR21Plate = true)
        singleFrame.recordPass(0, listOf("60"), isWhiteR21Plate = true)
        assertNull("Single-frame standalone [60] without multi-frame corroboration must NOT confirm", singleFrame.finalizeDecision())

        // Blurred "4S" -> 45 mph on certified White R2-1 multi-frame burst!
        val voter45 = SignBurstConsensusVoter()
        voter45.recordPass(0, listOf("45"), isWhiteR21Plate = true)
        voter45.recordPass(0, listOf("4S"), isWhiteR21Plate = true)
        voter45.recordPass(1, listOf("45"), isWhiteR21Plate = true)
        val decision45 = voter45.finalizeDecision()
        assertNotNull("White R2-1 45/4S multi-frame consensus must confirm 45 mph", decision45)
        assertEquals(45, decision45!!.speedMph)
    }

    @Test
    fun burstTrackerRidesFull3SecondApproachToPeakExitAndDimAdaptiveBracketRescuesLowBeamSign() {
        val tracker = PassingSignBurstTracker()
        fun frame(cx: Float, area: Int, quality: Float, ts: Long, peakLuma: Int = 185) = SignBurstFrame(
            rawLuma = ByteArray(112 * 96) { 20.toByte() },
            width = 112,
            height = 96,
            capturedAtMs = ts,
            side = "R",
            signCenterXNorm = cx,
            signAreaPx = area,
            peakLuma = peakLuma,
            qualityScore = quality,
        )

        // Long 2.4 s approach of a 50 mph sign where 3 giant close-up frames arrive at cx >= 0.78:
        // The close-up frames can NEVER evict the 2 sharpest mid-range frames (cx < 0.78)!
        assertNull(tracker.update(frame(cx = 0.42f, area = 130, quality = 180f, ts = 1_000L), 1_000L))
        assertNull(tracker.update(frame(cx = 0.55f, area = 280, quality = 520f, ts = 1_500L), 1_500L))
        // At t=1_900ms (900 ms elapsed > old 750 ms premature flush!) -> MUST STILL BE TRACKING!
        assertNull("Must NOT prematurely flush while approaching sign is still growing", tracker.update(frame(cx = 0.68f, area = 540, quality = 980f, ts = 1_900L), 1_900L))
        // Now 3 close-up frames at cx = 0.79, 0.82, 0.86 arrive with even higher raw score:
        assertNull(tracker.update(frame(cx = 0.79f, area = 820, quality = 1_100f, ts = 2_150L), 2_150L))
        assertNull(tracker.update(frame(cx = 0.82f, area = 950, quality = 1_200f, ts = 2_350L), 2_350L))
        val peakJob = tracker.update(frame(cx = 0.86f, area = 1_100, quality = 1_300f, ts = 2_550L), 2_550L)
        assertNotNull("Sign reaching exit edge must finalize one unified burst", peakJob)
        assertEquals(3, peakJob!!.frames.size)
        val midRangeKept = peakJob.frames.count { it.signCenterXNorm < 0.78f }
        assertEquals("Protected mid-range pool must guarantee 2 crisp mid-range frames even when 3 close-ups arrive", 2, midRangeKept)
        assertTrue("Must keep 0.68 mid-range frame", peakJob.frames.any { it.qualityScore == 980f })
        assertTrue("Must keep 0.55 mid-range frame", peakJob.frames.any { it.qualityScore == 520f })
        assertTrue("Must keep single best close-up frame", peakJob.frames.any { it.qualityScore == 1_300f })

        // Dim low-beam night sign (peakLuma = 148, digits = 86) must gain strong contrast on GLARE_HIGH_SHARP adaptive fallback!
        val w = 120; val h = 100
        val dimLuma = makeNightSignLuma(
            w = w, h = h, signX0 = 40, signY0 = 25, signW = 30, signH = 40,
            faceLuma = 148, digitLuma = 86, includeInnerHeadlight = false,
        )
        val dimFrame = SignBurstFrame(
            rawLuma = dimLuma, width = w, height = h, capturedAtMs = 4_000L, side = "R",
            signCenterXNorm = 0.7f, signAreaPx = 800, peakLuma = 148, qualityScore = 900f,
            signRelX0 = 40, signRelY0 = 25, signRelW = 30, signRelH = 40, isWhiteR21Plate = true,
        )
        val out = SignBurstEnhancer.renderBracketArgb(dimFrame, SignEnhancementBracket.GLARE_HIGH_SHARP)
        val digitIdx = (25 + 20) * w + (40 + 6)
        val faceIdx = (25 + 20) * w + (40 + 4)
        val contrast = (out[faceIdx] and 0xFF) - (out[digitIdx] and 0xFF)
        assertTrue("Dim low-beam sign (peak=148) must get crisp contrast on adaptive fallback (got $contrast)", contrast >= 140)
    }

    @Test
    fun fourMpTelephotoCapturesUnclippedLargeSignThroughStreetlightsAndRejectsLandscapeNeonAndSpecks() {
        val w = 1371
        val h = 760
        val stats = SignOcrToneMapper.LumaStats(meanLuma = 28, p95Luma = 58, maxLuma = 255)

        // 1. Large 148x184 4MP white R2-1 speed limit sign (previously clipped at 128 px & 4096 stack!)
        //    placed near inner-left edge of narrow_hq right-shoulder ROI (x0=140 -> ~15% from ROI left),
        //    coexisting with 4 brighter Gaussian streetlights (peak=255) across the upper sky!
        val luma4mp = ByteArray(w * h) { 14.toByte() }
        val streetLights = listOf(420 to 120, 680 to 110, 940 to 130, 1180 to 140)
        for ((ocx, ocy) in streetLights) {
            for (y in (ocy - 24)..(ocy + 24)) {
                for (x in (ocx - 24)..(ocx + 24)) {
                    val d2 = (x - ocx) * (x - ocx) + (y - ocy) * (y - ocy)
                    val v = (255.0 * kotlin.math.exp(-d2 / 140.0)).toInt().coerceIn(14, 255)
                    luma4mp[y * w + x] = v.toByte()
                }
            }
        }
        val sx0 = 140; val sy0 = 240; val sw = 148; val sh = 184
        for (y in sy0 until (sy0 + sh)) {
            for (x in sx0 until (sx0 + sw)) {
                val rx = x - sx0; val ry = y - sy0
                val isUpper = (ry in 22..68) && (rx in 16..(sw - 17)) && ((rx % 12) in 2..5)
                val isLower = (ry in 92..162) && (rx in 20..(sw - 21)) && ((rx % 18) in 3..8)
                luma4mp[y * w + x] = (if (isUpper || isLower) 92 else 224).toByte()
            }
        }
        val cand4mp = PassingSignBurstDetector.extractCandidateFromLuma(
            roiLuma = luma4mp,
            width = w,
            height = h,
            stats = stats,
            scanLeftSide = false,
            nowMs = 1_000L,
            isNeutralWhiteChromaAt = { _, _ -> true },
            innerMarginFrac = 0.06f,
        )
        assertNotNull("4MP telephoto must find approaching R2-1 sign even with 4 brighter streetlights", cand4mp)
        assertTrue("4MP R2-1 sign must NOT clip at 128 px (got ${cand4mp!!.signRelW}x${cand4mp.signRelH})", cand4mp.signRelW >= 142 && cand4mp.signRelH >= 178)
        assertTrue("4MP white R2-1 sign must certify isWhiteR21Plate=true", cand4mp.isWhiteR21Plate)
        assertTrue("4MP roiScale should reflect high-res ROI (${cand4mp.roiScale})", cand4mp.roiScale >= 1.70f)

        // 2. Wide landscape business neon sign ("WAFFLE HOUSE" 160x68, aspect=2.35) -> REJECTED outright!
        val waffleLuma = ByteArray(w * h) { 14.toByte() }
        for (y in 260 until 328) {
            for (x in 700 until 860) {
                val rx = x - 700; val ry = y - 260
                val isText = (ry in 14..54) && ((rx % 10) in 2..4)
                waffleLuma[y * w + x] = (if (isText) 80 else 236).toByte()
            }
        }
        val waffleCand = PassingSignBurstDetector.extractCandidateFromLuma(
            roiLuma = waffleLuma,
            width = w,
            height = h,
            stats = stats,
            scanLeftSide = false,
            nowMs = 2_000L,
            innerMarginFrac = 0.06f,
        )
        assertNull("Wide horizontal business neon sign (160x68) must be rejected before SignBurst queue", waffleCand)

        // 3. Tiny distant night porch-light speck (14x12 px) on 4MP 1371x760 -> REJECTED!
        val speckLuma = ByteArray(w * h) { 14.toByte() }
        for (y in 300 until 312) {
            for (x in 700 until 714) {
                speckLuma[y * w + x] = (if ((x % 3) == 0) 90 else 230).toByte()
            }
        }
        val speckCand = PassingSignBurstDetector.extractCandidateFromLuma(
            roiLuma = speckLuma,
            width = w,
            height = h,
            stats = stats,
            scanLeftSide = false,
            nowMs = 3_000L,
            innerMarginFrac = 0.06f,
        )
        assertNull("Tiny 14x12 distant light speck on 4MP ROI must be rejected", speckCand)
    }

    @Test
    fun daylightWdrAtlasDetectsWhiteR21PlateAndRejectsCloudsAndYellowSigns() {
        val w = 1371
        val h = 760
        // Simulate overcast 12-bit WDR daylight scene (mean=92, p95=165, max=185)
        val stats = SignOcrToneMapper.LumaStats(meanLuma = 92, p95Luma = 165, maxLuma = 185)

        // 1. White portrait R2-1 sign plate (72x92 px) against darker trees/road + solid top-edge white cloud
        val luma = ByteArray(w * h) { 88.toByte() }
        // Solid featureless white cloud touching top edge (y=0..80, x=200..700) -> MUST be rejected
        for (y in 0 until 80) {
            for (x in 200 until 700) {
                luma[y * w + x] = 182.toByte()
            }
        }
        // Mounted daylight white R2-1 sign at (x=760..832, y=260..352) with crisp dark upper & lower text strokes
        val sx0 = 760; val sy0 = 260; val sw = 72; val sh = 92
        for (y in sy0 until (sy0 + sh)) {
            for (x in sx0 until (sx0 + sw)) {
                val rx = x - sx0; val ry = y - sy0
                val isUpperInk = (ry in 12..34) && (rx in 10..62) && ((rx % 7) in 2..3)
                val isLowerInk = (ry in 48..80) && (rx in 14..58) && ((rx % 10) in 2..5)
                luma[y * w + x] = (if (isUpperInk || isLowerInk) 42 else 178).toByte()
            }
        }
        val dayCand = PassingSignBurstDetector.extractDaylightR21CandidateFromLuma(
            roiLuma = luma,
            width = w,
            height = h,
            stats = stats,
            scanLeftSide = false,
            nowMs = 10_000L,
            isNeutralWhiteChromaAt = { x, y -> x in sx0 until (sx0 + sw) && y in sy0 until (sy0 + sh) || y < 80 },
            innerMarginFrac = 0.06f,
        )
        assertNotNull("Daylight WDR Atlas must detect mounted white R2-1 sign plate", dayCand)
        assertTrue("Daylight R2-1 candidate must be certified white R2-1", dayCand!!.isWhiteR21Plate)
        assertTrue("Daylight R2-1 candidate must be marked isDaylight=true", dayCand.isDaylight)
        assertTrue("Detected width should cover R2-1 plate (got ${dayCand.signRelW})", dayCand.signRelW in 64..78)

        // Verify LOCAL_ADAPTIVE_CLEAN renders crisp zero-ringing daylight crop
        val cleanCrop = SignBurstEnhancer.renderTightBracket(dayCand, SignEnhancementBracket.LOCAL_ADAPTIVE_CLEAN)
        assertTrue("LOCAL_ADAPTIVE_CLEAN crop must be non-empty", cleanCrop.argb.isNotEmpty() && cleanCrop.width > 60)

        // 2. Same geometry as a YELLOW advisory sign (non-neutral chroma) -> MUST be rejected!
        val yellowReject = PassingSignBurstDetector.extractDaylightR21CandidateFromLuma(
            roiLuma = luma,
            width = w,
            height = h,
            stats = stats,
            scanLeftSide = false,
            nowMs = 11_000L,
            isNeutralWhiteChromaAt = { _, _ -> false },
            innerMarginFrac = 0.06f,
        )
        assertNull("Yellow / chromatic daylight sign must be rejected", yellowReject)
    }

    @Test
    fun speedLimitParserHandlesHighwayGothicOcrSubstitutionsAndGluedBlocks() {
        // Common ML Kit Highway Gothic digit/letter substitutions under motion & WDR
        assertEquals(45, com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("SPEED LIMIT 4S"))?.speedMph)
        assertEquals(50, com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("SPEED LIMIT 5D"))?.speedMph)
        assertEquals(60, com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("SPEED LIMIT 6Q"))?.speedMph)
        assertEquals(45, com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("SPEEDLIMIT45"))?.speedMph)
        assertEquals(45, com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("SPEED", "LIMIT", "4 5"))?.speedMph)
        assertEquals(45, com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("SPEED LIMIT A5"))?.speedMph)
        assertEquals(25, com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("SPEED", "LIMIT", "Z5"))?.speedMph)
        assertEquals(55, com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("UIMIT 55"))?.speedMph)
        assertEquals(65, com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("LIMI7 65"))?.speedMph)

        // Non-car qualifiers and ambiguous tokens must STILL be rejected!
        assertNull(com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("TRUCKS 4S")))
        assertNull(com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("MINIMUM 5D")))
        assertNull(com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("EXIT 45")))
        assertNull(com.openradar.core.engine.ar.SpeedLimitSignOcrParser.parse(listOf("LIMIT A5")))
    }
}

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
    fun detectorExtractsCompactSignCropAndScoresTextBearingSignHigherThanBlankOrb() {
        val w = 480
        val h = 260
        val stats = SignOcrToneMapper.LumaStats(meanLuma = 24, p95Luma = 52, maxLuma = 235)

        val textSign = makeNightSignLuma(w, h, signX0 = 330, signY0 = 85, signW = 28, signH = 36, faceLuma = 232, digitLuma = 120)
        val blankOrb = makeNightSignLuma(w, h, signX0 = 330, signY0 = 85, signW = 28, signH = 36, faceLuma = 232, digitLuma = 232)

        val candText = PassingSignBurstDetector.extractCandidateFromLuma(textSign, w, h, stats, scanLeftSide = false, nowMs = 1_000L)
        val candOrb = PassingSignBurstDetector.extractCandidateFromLuma(blankOrb, w, h, stats, scanLeftSide = false, nowMs = 1_000L)

        assertNotNull("Expected retroreflective shoulder sign candidate to be detected", candText)
        assertNotNull(candOrb)
        assertEquals("R", candText!!.side)
        assertTrue("Sign crop should be centered on shoulder sign (got ${candText.signCenterXNorm})", candText.signCenterXNorm in 0.65f..0.78f)
        assertTrue("Text-bearing sign quality (${candText.qualityScore}) should beat smooth blank orb (${candOrb!!.qualityScore})", candText.qualityScore > candOrb.qualityScore)

        // Empty dark highway must return null
        val emptyDark = ByteArray(w * h) { 14.toByte() }
        val darkStats = SignOcrToneMapper.LumaStats(meanLuma = 14, p95Luma = 16, maxLuma = 22)
        assertNull(PassingSignBurstDetector.extractCandidateFromLuma(emptyDark, w, h, darkStats, scanLeftSide = false, nowMs = 1_200L))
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
        v4.recordPass(0, listOf("EXIT 55"))
        v4.recordPass(1, listOf("MINIMUM 40"))
        v4.recordPass(2, listOf("TRUCKS 65"))
        assertNull("EXIT / MINIMUM / TRUCKS signs must never confirm as car speed limit", v4.finalizeDecision())
    }
}

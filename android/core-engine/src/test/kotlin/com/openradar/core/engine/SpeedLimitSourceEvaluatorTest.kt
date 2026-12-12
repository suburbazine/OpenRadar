package com.openradar.core.engine

import com.openradar.core.engine.model.SpeedLimitSource
import com.openradar.core.engine.model.SpeedLimitSourceEvaluator
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeedLimitSourceEvaluatorTest {

    @Test
    fun returnsNoneWhenNoSpeedLimitPresent() {
        assertEquals(
            SpeedLimitSource.NONE,
            SpeedLimitSourceEvaluator.resolve(
                postedSpeedLimitMps = null,
                fromOcr = false,
                ocrConfirmedAtMs = 0L,
                mapConfirmedAtMs = 10_000L,
                mapCarriedOverWithoutMatch = false,
                nowMs = 10_500L,
            ),
        )
    }

    @Test
    fun ocrSignIsFreshGreenThenTurnsStaleRedAfterThreshold() {
        val t0 = 100_000L
        assertEquals(
            SpeedLimitSource.OCR_FRESH,
            SpeedLimitSourceEvaluator.resolve(
                postedSpeedLimitMps = 24.59,
                fromOcr = true,
                ocrConfirmedAtMs = t0,
                mapConfirmedAtMs = t0,
                mapCarriedOverWithoutMatch = false,
                nowMs = t0 + 60_000L,
            ),
        )
        assertEquals(
            SpeedLimitSource.STALE,
            SpeedLimitSourceEvaluator.resolve(
                postedSpeedLimitMps = 24.59,
                fromOcr = true,
                ocrConfirmedAtMs = t0,
                mapConfirmedAtMs = t0 + 130_000L,
                mapCarriedOverWithoutMatch = false,
                nowMs = t0 + SpeedLimitSourceEvaluator.OCR_FRESH_MS + 1_000L,
            ),
        )
    }

    @Test
    fun mapLimitIsFreshYellowAndTurnsStaleRedOnTimeoutOrUnmappedCarryover() {
        val t0 = 50_000L
        assertEquals(
            SpeedLimitSource.MAP_FRESH,
            SpeedLimitSourceEvaluator.resolve(
                postedSpeedLimitMps = 29.06,
                fromOcr = false,
                ocrConfirmedAtMs = 0L,
                mapConfirmedAtMs = t0,
                mapCarriedOverWithoutMatch = false,
                nowMs = t0 + 20_000L,
            ),
        )
        // Timeout without fresh map confirmation -> STALE
        assertEquals(
            SpeedLimitSource.STALE,
            SpeedLimitSourceEvaluator.resolve(
                postedSpeedLimitMps = 29.06,
                fromOcr = false,
                ocrConfirmedAtMs = 0L,
                mapConfirmedAtMs = t0,
                mapCarriedOverWithoutMatch = false,
                nowMs = t0 + SpeedLimitSourceEvaluator.MAP_FRESH_MS + 1_000L,
            ),
        )
        // Carried over onto a road with no DB speed limit -> STALE immediately
        assertEquals(
            SpeedLimitSource.STALE,
            SpeedLimitSourceEvaluator.resolve(
                postedSpeedLimitMps = 29.06,
                fromOcr = false,
                ocrConfirmedAtMs = 0L,
                mapConfirmedAtMs = t0,
                mapCarriedOverWithoutMatch = true,
                nowMs = t0 + 2_000L,
            ),
        )
    }
}

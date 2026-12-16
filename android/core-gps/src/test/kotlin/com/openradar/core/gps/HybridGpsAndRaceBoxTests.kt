package com.openradar.core.gps

import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridGpsAndRaceBoxTests {

    @Test
    fun raceBoxUbxParser_handlesFragmentedBleChunksAndLeadingNoise() {
        val parser = RaceBoxUbxParser()
        val validFrame = RaceBoxUbxParser.encodeFrameForTest(
            latDeg = 39.9612345,
            lonDeg = -82.9988765,
            speedMps = 31.25,
            headingDeg = 182.5,
            hAccM = 0.85,
            fixStatus = 3,
            numSats = 16,
            batteryPct = 88,
            charging = true,
        )
        // Prefix garbage bytes + split into 20-byte BLE MTU chunks
        val stream = byteArrayOf(0x00, 0x13, 0xFF.toByte()) + validFrame
        val decoded = mutableListOf<RaceBoxFix>()
        var idx = 0
        while (idx < stream.size) {
            val end = minOf(idx + 20, stream.size)
            decoded += parser.append(stream.copyOfRange(idx, end))
            idx = end
        }
        assertEquals(1, decoded.size)
        val fix = decoded[0]
        assertTrue(fix.hasValidFix)
        assertEquals(39.9612345, fix.latDeg, 1e-6)
        assertEquals(-82.9988765, fix.lonDeg, 1e-6)
        assertEquals(31.25, fix.speedMps, 0.01)
        assertEquals(182.5, fix.headingDeg, 0.01)
        assertEquals(88, fix.batteryPercent)
        assertTrue(fix.isCharging)
    }

    @Test
    fun raceBoxUbxParser_rejectsCorruptChecksum() {
        val parser = RaceBoxUbxParser()
        val frame = RaceBoxUbxParser.encodeFrameForTest(40.0, -83.0, 20.0, 90.0)
        frame[frame.size - 1] = (frame[frame.size - 1].toInt() xor 0xFF).toByte()
        assertTrue(parser.append(frame).isEmpty())
    }

    @Test
    fun hybridArbitrator_prioritizesRaceBoxAndFailsOverToSystemGps() {
        val arb = HybridGpsArbitrator()
        val t0 = 10_000_000_000L

        // Direct RaceBox BLE fix accepted
        val r1 = arb.onFix(
            RawGpsFix(GpsSourceKind.RACEBOX_BLE, 40.0, -83.0, true, 25.0, true, 90.0, true, 1.0, 200.0, t0),
            t0,
        )
        assertNotNull(r1.acceptedSample)
        assertEquals(GpsHealthState.RACEBOX_LOCK, r1.health)
        assertEquals(GpsSourceKind.RACEBOX_BLE, r1.activeSource)

        // System GPS suppressed while RaceBox is fresh (zero ping-pong)
        val r2 = arb.onFix(
            RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0001, -83.0, true, 25.0, true, 90.0, true, 8.0, 200.0, t0 + 200_000_000L),
            t0 + 200_000_000L,
        )
        assertNull(r2.acceptedSample)
        assertEquals(GpsSourceKind.RACEBOX_BLE, r2.activeSource)

        // After >2s RaceBox timeout, System GPS cleanly takes over
        val tFail = t0 + 2_500_000_000L
        val r3 = arb.onFix(
            RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0005, -83.0, true, 25.0, true, 90.0, true, 8.0, 200.0, tFail),
            tFail,
        )
        assertNotNull(r3.acceptedSample)
        assertEquals(GpsHealthState.SYSTEM_LOCK, r3.health)
        assertEquals(GpsSourceKind.SYSTEM_GPS, r3.activeSource)
    }

    @Test
    fun hybridArbitrator_detectsStingerLauncherHighRateBridgeAndCoexists() {
        val arb = HybridGpsArbitrator()
        var t = 1_000_000_000L
        var lastResult: ArbitrationResult? = null

        // Stream 10 Hz crisp system fixes (like StingerLauncher feeding RaceBox via mock GPS)
        for (i in 0 until 8) {
            t += 100_000_000L
            lastResult = arb.onFix(
                RawGpsFix(
                    source = GpsSourceKind.SYSTEM_GPS,
                    lat = 40.0 + i * 0.00002,
                    lon = -83.0,
                    hasSpeed = true,
                    speedMps = 22.0,
                    hasBearing = true,
                    bearingDeg = 0.0,
                    hasAccuracy = true,
                    accuracyM = 1.2,
                    elapsedRealtimeNanos = t,
                ),
                t,
            )
        }
        assertNotNull(lastResult)
        assertTrue("Should detect external high-rate bridge", lastResult!!.externalBridgeDetected)
        assertEquals(GpsSourceKind.SYSTEM_HIGH_RATE, lastResult.activeSource)
        assertEquals(GpsHealthState.RACEBOX_LOCK, lastResult.health)
    }

    @Test
    fun highRateDerivedSpeed_worksAt20HzWhenHalOmitsSpeedAndBearing() {
        val arb = HybridGpsArbitrator()
        var t = 5_000_000_000L
        var lastAccepted: com.openradar.core.engine.model.LocationSample? = null

        // Drive due East at ~20 m/s with 50ms (20 Hz) updates and NO speed/bearing fields
        val lonStepPer50ms = 0.0002344 * 0.05
        for (i in 0 until 12) {
            t += 50_000_000L
            val res = arb.onFix(
                RawGpsFix(
                    source = GpsSourceKind.SYSTEM_GPS,
                    lat = 40.0,
                    lon = -83.0 + i * lonStepPer50ms,
                    hasSpeed = false,
                    speedMps = 0.0,
                    hasBearing = false,
                    bearingDeg = 0.0,
                    hasAccuracy = true,
                    accuracyM = 3.0,
                    elapsedRealtimeNanos = t,
                ),
                t,
            )
            lastAccepted = res.acceptedSample
        }
        assertNotNull(lastAccepted)
        assertTrue("Expected ~20 m/s derived speed at 20 Hz, got ${lastAccepted!!.speedMps}",
            lastAccepted.speedMps in 16.0..24.0)
        assertTrue("Expected ~90 deg East derived bearing, got ${lastAccepted.bearingDeg}",
            kotlin.math.abs(lastAccepted.bearingDeg - 90.0) < 3.0)
    }

    @Test
    fun rejectsNullIslandAndSingleSampleTeleportSpike() {
        val arb = HybridGpsArbitrator()
        val t0 = 1_000_000_000L
        assertNull(arb.onFix(RawGpsFix(GpsSourceKind.SYSTEM_GPS, 0.0, 0.0, true, 10.0, true, 0.0, true, 5.0, 0.0, t0), t0).acceptedSample)

        val ok = arb.onFix(RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0, -83.0, true, 20.0, true, 0.0, true, 5.0, 0.0, t0 + 1_000_000_000L), t0 + 1_000_000_000L)
        assertNotNull(ok.acceptedSample)

        // Single-sample 10km spike rejected
        val spike = arb.onFix(RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.1, -83.0, true, 20.0, true, 0.0, true, 5.0, 0.0, t0 + 2_000_000_000L), t0 + 2_000_000_000L)
        assertNull(spike.acceptedSample)
        assertFalse(spike.externalBridgeDetected)
    }

    @Test
    fun hybridArbitrator_failsOverToCommaGnssAndVisualDrOnUsb3InterferenceAndRelocksCleanly() {
        val arb = HybridGpsArbitrator()
        val t0 = 10_000_000_000L

        // 1. Crisp System GPS active initially
        val rSys = arb.onFix(
            RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0, -83.0, true, 25.0, true, 0.0, true, 6.0, 200.0, t0),
            t0,
        )
        assertNotNull(rSys.acceptedSample)
        assertEquals(GpsSourceKind.SYSTEM_GPS, rSys.activeSource)
        assertTrue(arb.hasFreshRealGnss(t0))

        // Comma GNSS suppressed while crisp System GPS is fresh (zero ping-pong)
        val rCommaSuppressed = arb.onFix(
            RawGpsFix(GpsSourceKind.COMMA_GNSS, 40.0001, -83.0, true, 25.0, true, 0.0, true, 6.0, 200.0, t0 + 500_000_000L),
            t0 + 500_000_000L,
        )
        assertNull(rCommaSuppressed.acceptedSample)
        assertEquals(GpsSourceKind.SYSTEM_GPS, rCommaSuppressed.activeSource)

        // 2. USB 3.0 jams Tbox GPS (>4s elapsed, only coarse 85m Network fix arrives) -> Comma GNSS wins!
        val tJam = t0 + 4_500_000_000L
        val rComma = arb.onFix(
            RawGpsFix(GpsSourceKind.COMMA_GNSS, 40.0010, -83.0, true, 25.0, true, 0.0, true, 6.0, 200.0, tJam),
            tJam,
        )
        assertNotNull("Comma GNSS must take over when System GPS drops", rComma.acceptedSample)
        assertEquals(GpsSourceKind.COMMA_GNSS, rComma.activeSource)
        assertEquals(GpsHealthState.SYSTEM_LOCK, rComma.health)

        val rCoarseNet = arb.onFix(
            RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0012, -83.0004, false, 0.0, false, 0.0, true, 85.0, 200.0, tJam + 200_000_000L),
            tJam + 200_000_000L,
        )
        assertNull("Coarse 85m Network fix must NOT override Comma GNSS", rCoarseNet.acceptedSample)

        // 3. Full GNSS blackout (Comma GNSS also drops > 2.5s) -> VISUAL_DR takes over & beats coarse Network!
        val tBlackout = tJam + 3_000_000_000L
        assertFalse(arb.hasFreshRealGnss(tBlackout))
        val rVisDr = arb.onFix(
            RawGpsFix(GpsSourceKind.VISUAL_DR, 40.0018, -83.0, true, 25.0, true, 0.0, true, 12.0, 200.0, tBlackout),
            tBlackout,
        )
        assertNotNull(rVisDr.acceptedSample)
        assertEquals(GpsSourceKind.VISUAL_DR, rVisDr.activeSource)
        assertEquals(GpsHealthState.VISUAL_DR, rVisDr.health)

        val rCoarseDuringDr = arb.onFix(
            RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0020, -83.0010, false, 0.0, false, 0.0, true, 90.0, 200.0, tBlackout + 300_000_000L),
            tBlackout + 300_000_000L,
        )
        assertNull("Coarse 90m Network fix must NOT override Visual DR", rCoarseDuringDr.acceptedSample)

        // 4. Real GPS returns 400 m away after long blackout -> immediate clean relock (not blocked as spike!)
        //    (Require 3 consecutive crisp <=18m fixes after jamming hysteresis!)
        val tRelock = tBlackout + 500_000_000L
        var relocked: ArbitrationResult? = null
        for (k in 0 until 3) {
            val tk = tRelock + k * 250_000_000L
            relocked = arb.onFix(
                RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0054 + k * 0.00005, -83.0, true, 25.0, true, 0.0, true, 5.0, 200.0, tk),
                tk,
            )
        }
        assertNotNull("Real GNSS returning with 3 crisp fixes after Visual DR must relock cleanly", relocked?.acceptedSample)
        assertEquals(GpsSourceKind.SYSTEM_GPS, relocked!!.activeSource)
        assertEquals(GpsHealthState.SYSTEM_LOCK, relocked.health)
    }

    @Test
    fun hybridArbitrator_rejectsPoorQualityFrozenSpeedMismatchAndMultipathFixesDespiteNormalAccuracy() {
        val arb = HybridGpsArbitrator()
        var t = 20_000_000_000L

        // Driving straight North at 22 m/s (~50 mph) per CAN wheel speed
        arb.updateCanMotionReference(speedMps = 22.0, steerDeg = 0.0, nowNanos = t)
        val init = arb.onFix(RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0, -83.0, true, 22.0, true, 0.0, true, 6.0, 200.0, t), t)
        assertNotNull(init.acceptedSample)

        // A. USB 3.0 freezes System GPS at the exact same coordinate for >2s while claiming accuracy=14m!
        var frozenReject: ArbitrationResult? = null
        for (i in 1..4) {
            t += 700_000_000L
            arb.updateCanMotionReference(speedMps = 22.0, steerDeg = 0.0, nowNanos = t)
            frozenReject = arb.onFix(
                RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0, -83.0, true, 22.0, true, 0.0, true, 14.0, 200.0, t),
                t,
            )
        }
        assertNull("Frozen System GPS while driving 50 mph must be rejected", frozenReject!!.acceptedSample)
        assertEquals("FROZEN_FIX", frozenReject.qualityRejectReason)
        assertFalse("Jammed System GPS must not report fresh real GNSS", arb.hasFreshRealGnss(t))

        // Visual DR immediately takes over cleanly!
        val drFix = arb.onFix(RawGpsFix(GpsSourceKind.VISUAL_DR, 40.0005, -83.0, true, 22.0, true, 0.0, true, 10.0, 200.0, t + 50_000_000L), t + 50_000_000L)
        assertNotNull(drFix.acceptedSample)
        assertEquals(GpsHealthState.VISUAL_DR, drFix.health)

        // B. Single lucky System fix during intermittent jamming stays suppressed (needs 3 consecutive crisp fixes!)
        t += 500_000_000L
        arb.updateCanMotionReference(speedMps = 22.0, steerDeg = 0.0, nowNanos = t)
        val singleLucky = arb.onFix(RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0006, -83.0, true, 22.0, true, 0.0, true, 8.0, 200.0, t), t)
        assertNull("Single intermittent fix must not ping-pong out of Visual DR", singleLucky.acceptedSample)

        // C. Straight-road multipath bearing zig-zag (+55 deg swing at 0 deg steering) rejected immediately!
        val arb2 = HybridGpsArbitrator()
        var t2 = 30_000_000_000L
        arb2.updateCanMotionReference(speedMps = 20.0, steerDeg = 1.0, nowNanos = t2)
        assertNotNull(arb2.onFix(RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0, -83.0, true, 20.0, true, 0.0, true, 7.0, 200.0, t2), t2).acceptedSample)
        t2 += 500_000_000L
        arb2.updateCanMotionReference(speedMps = 20.0, steerDeg = 1.0, nowNanos = t2)
        val zigzag = arb2.onFix(RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.00009, -83.0, true, 20.0, true, 55.0, true, 12.0, 200.0, t2), t2)
        assertNull("Multipath 55 deg bearing jump while driving straight must be rejected", zigzag.acceptedSample)
        assertTrue(zigzag.qualityRejectReason?.startsWith("MULTIPATH_HEADING") == true)

        // D. Degraded 28m accuracy (poor HDOP) demoted immediately in favor of Comma GNSS!
        val arb3 = HybridGpsArbitrator()
        val t3 = 40_000_000_000L
        val commaLock = arb3.onFix(RawGpsFix(GpsSourceKind.COMMA_GNSS, 40.0, -83.0, true, 20.0, true, 0.0, true, 6.0, 200.0, t3), t3)
        assertEquals(GpsSourceKind.COMMA_GNSS, commaLock.activeSource)
        val poorSys = arb3.onFix(RawGpsFix(GpsSourceKind.SYSTEM_GPS, 40.0001, -83.0001, true, 20.0, true, 0.0, true, 28.0, 200.0, t3 + 200_000_000L), t3 + 200_000_000L)
        assertNull("Degraded 28m System GPS must not override crisp Comma GNSS", poorSys.acceptedSample)
        assertEquals(GpsSourceKind.COMMA_GNSS, poorSys.activeSource)
    }
}

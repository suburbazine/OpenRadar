package com.openradar.core.engine

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.settings.AlertFilterSettings
import com.openradar.core.engine.threat.LearnedPotholeStatus
import com.openradar.core.engine.threat.PotholeAutoMapEngine
import com.openradar.core.engine.threat.PotholeAutoMapSettings
import com.openradar.core.engine.threat.PotholeEventKind
import com.openradar.core.engine.threat.PotholeMemoryCodec
import com.openradar.core.engine.threat.ThreatFusionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class PotholeAutoMapEngineTests {

    private fun poseAt(
        pos: GeoPoint,
        speedMps: Double = 20.0,
        bearingDeg: Double = 0.0,
        accM: Double = 0.6,
        nanos: Long = 0L,
    ) = KinematicPose(
        position = pos,
        speedMps = speedMps,
        bearingDeg = bearingDeg,
        accuracyM = accM,
        frameNanos = nanos,
        source = GpsSourceKind.RACEBOX_BLE,
        health = GpsHealthState.RACEBOX_LOCK,
        updateRateHz = 25.0,
    )

    /** Simulates driving straight across a target coordinate at 25 Hz (40 ms ticks). */
    private fun driveSmoothPass(
        engine: PotholeAutoMapEngine,
        potholeOrigin: GeoPoint,
        headingDeg: Double,
        lateralRightMeters: Double,
        startNowMs: Long,
        settings: PotholeAutoMapSettings,
        accM: Double = 0.6,
    ): List<PotholeEventKind> {
        val kinds = mutableListOf<PotholeEventKind>()
        var tMs = startNowMs
        // Drive from -20 m before to +20 m past at 20 m/s (0.8 m per 40 ms step -> 50 steps)
        for (step in -25..25) {
            val alongM = step * 0.8
            val pt = potholeOrigin
                .offsetBy(alongM, headingDeg)
                .offsetBy(lateralRightMeters, headingDeg + 90.0)
            val evs = engine.onImuSample(
                accelXG = 0.0,
                accelYG = 0.0,
                accelZG = 1.0 + (if (step % 2 == 0) 0.03 else -0.03),
                sampleNanos = tMs * 1_000_000L,
                nowMs = tMs,
                pose = poseAt(pt, speedMps = 20.0, bearingDeg = headingDeg, accM = accM, nanos = tMs * 1_000_000L),
                settings = settings,
            )
            evs.forEach { kinds += it.kind }
            tMs += 40L
        }
        return kinds
    }

    @Test
    fun tiltedMounting_rejectsBrakingAndDoorSlam_mergesDualWheelHitIntoSinglePothole() {
        val engine = PotholeAutoMapEngine()
        val settings = PotholeAutoMapSettings()
        val origin = GeoPoint(32.0200, -90.3700)

        // Mounted tilted 45° sideways: true gravity vector is (0, 0.7071, 0.7071)
        val invSqrt2 = 1.0 / sqrt(2.0)
        var tMs = 1_000L

        // Warm up gravity alignment for 10 ticks (400 ms)
        repeat(10) {
            engine.onImuSample(0.0, invSqrt2, invSqrt2, tMs * 1_000_000L, tMs, poseAt(origin, speedMps = 20.0), settings)
            tMs += 40L
        }

        // 1. Parked door slam (0 mph, sharp 1.2G vertical spike) -> MUST be ignored
        val doorSlam = engine.onImuSample(
            0.0, invSqrt2 * 2.2, invSqrt2 * 2.2,
            tMs * 1_000_000L, tMs, poseAt(origin, speedMps = 0.0), settings,
        )
        assertTrue("Door slam while parked must not log a pothole", doorSlam.isEmpty())
        tMs += 40L

        // 2. Hard pure horizontal braking (-0.9G along X, 0G vertical) -> MUST be ignored
        repeat(6) {
            val brakeEv = engine.onImuSample(
                -0.90, invSqrt2, invSqrt2,
                tMs * 1_000_000L, tMs, poseAt(origin, speedMps = 20.0), settings,
            )
            assertTrue("Hard horizontal braking must not log a pothole", brakeEv.isEmpty())
            tMs += 40L
        }
        assertTrue(engine.allPotholes().isEmpty())

        // 3. Real pothole hit at 45 mph: front wheel drops & rebounds (+0.78G along tilted vertical),
        //    rear wheel hits 120 ms later (+0.92G along tilted vertical) -> must merge into ONE pin!
        val hitSpot = origin.offsetBy(50.0, 0.0)
        val allEvents = mutableListOf<PotholeEventKind>()
        val verticalProfile = doubleArrayOf(
            0.0, -0.45, +0.78, +0.10, -0.35, +0.92, +0.05, 0.0, 0.0, 0.0, 0.0, 0.0,
        )
        for ((i, dv) in verticalProfile.withIndex()) {
            val pt = hitSpot.offsetBy(i * 0.8, 0.0)
            val evs = engine.onImuSample(
                accelXG = 0.0,
                accelYG = invSqrt2 * (1.0 + dv),
                accelZG = invSqrt2 * (1.0 + dv),
                sampleNanos = tMs * 1_000_000L,
                nowMs = tMs,
                pose = poseAt(pt, speedMps = 20.0, bearingDeg = 0.0),
                settings = settings,
            )
            evs.forEach { allEvents += it.kind }
            tMs += 40L
        }

        assertEquals(listOf(PotholeEventKind.NEW_LEARNED), allEvents)
        assertEquals(1, engine.allPotholes().size)
        val saved = engine.allPotholes().first()
        assertEquals(LearnedPotholeStatus.ACTIVE, saved.status)
        assertEquals(1, saved.hitCount)
        assertTrue("Dual-wheel peak should capture 0.92G rear-wheel peak", saved.peakVertG >= 0.90)

        // Verify permanent JSON round-trip preserves exact record
        val roundTripped = PotholeMemoryCodec.parse(PotholeMemoryCodec.encode(engine.exportDatabase())).getOrThrow()
        assertEquals(1, roundTripped.potholes.size)
        assertEquals(saved.id, roundTripped.potholes.first().id)
        assertEquals(saved.peakVertG, roundTripped.potholes.first().peakVertG, 1e-6)
    }

    @Test
    fun selfHealing_ignoresLaneChangeSwerve_marksFixedAfterDirectSmoothPasses_andRelearnsIfHitAgain() {
        val engine = PotholeAutoMapEngine()
        val settings = PotholeAutoMapSettings(clearPassesToRepair = 3)
        val holePos = GeoPoint(32.1000, -90.3500)
        var tMs = 10_000L

        // Warm up flat gravity (0, 0, 1.0)
        repeat(8) {
            engine.onImuSample(0.0, 0.0, 1.0, tMs * 1_000_000L, tMs, poseAt(holePos), settings)
            tMs += 40L
        }

        // Hit the pothole to learn it
        val hitEvents = mutableListOf<PotholeEventKind>()
        for (dv in doubleArrayOf(-0.4, +0.80, +0.1, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)) {
            engine.onImuSample(0.0, 0.0, 1.0 + dv, tMs * 1_000_000L, tMs, poseAt(holePos), settings)
                .forEach { hitEvents += it.kind }
            tMs += 40L
        }
        assertEquals(listOf(PotholeEventKind.NEW_LEARNED), hitEvents)
        assertEquals(LearnedPotholeStatus.ACTIVE, engine.allPotholes().first().status)

        // Verify learned pothole alerts in ThreatFusionEngine even when noisy Waze alertPotholes=false!
        val approachingPos = holePos.offsetBy(300.0, 180.0)
        val activeRecs = engine.toActiveAlertRecords(approachingPos, nowMs = tMs)
        assertEquals(1, activeRecs.size)
        val fused = ThreatFusionEngine.fuse(
            driverPos = approachingPos,
            driverBearingDeg = 0.0,
            crowdsourced = activeRecs,
            filters = AlertFilterSettings(alertPotholes = false),
            driverSpeedMph = 50.0,
            nowMs = tMs,
        )
        assertTrue(
            "Auto-learned pothole must surface ahead even with crowdsourced Waze alertPotholes=false",
            fused.any { it.kind == ThreatKind.POTHOLE && it.inPathOfTravel },
        )

        // 1. Swerve around the pothole in adjacent lane (+3.5 m right) 4 times -> MUST NOT mark fixed!
        for (pass in 1..4) {
            tMs += 60_000L
            val evs = driveSmoothPass(engine, holePos, headingDeg = 0.0, lateralRightMeters = 3.5, startNowMs = tMs, settings = settings)
            assertTrue("Adjacent-lane swerve must not mark pothole repaired", evs.isEmpty())
            tMs += 3_000L
        }
        assertEquals(0, engine.allPotholes().first().passClearCount)
        assertEquals(LearnedPotholeStatus.ACTIVE, engine.allPotholes().first().status)

        // 2. Drive southbound (opposite direction, 180°) -> MUST NOT mark northbound pothole fixed!
        tMs += 60_000L
        val oppEvs = driveSmoothPass(engine, holePos, headingDeg = 180.0, lateralRightMeters = 0.0, startNowMs = tMs, settings = settings)
        assertTrue(oppEvs.isEmpty())
        assertEquals(0, engine.allPotholes().first().passClearCount)

        // 3. Drive directly over the wheel track (0.4 m offset) smoothly 3 times -> MARKED_REPAIRED!
        val repairEvents = mutableListOf<PotholeEventKind>()
        for (pass in 1..3) {
            tMs += 60_000L
            repairEvents += driveSmoothPass(engine, holePos, headingDeg = 0.0, lateralRightMeters = 0.4, startNowMs = tMs, settings = settings)
            tMs += 3_000L
        }
        assertEquals(listOf(PotholeEventKind.MARKED_REPAIRED), repairEvents)
        val repaired = engine.allPotholes().first()
        assertEquals(LearnedPotholeStatus.REPAIRED, repaired.status)
        assertTrue("Repaired pothole must be hidden from active alerts", engine.toActiveAlertRecords(approachingPos, tMs).isEmpty())

        // 4. Patch breaks open later! Driver hits the exact "fixed" pothole again -> INSTANT RELEARNING!
        tMs += 120_000L
        val relearnEvents = mutableListOf<PotholeEventKind>()
        for (dv in doubleArrayOf(0.0, -0.45, +0.88, +0.1, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)) {
            engine.onImuSample(0.0, 0.0, 1.0 + dv, tMs * 1_000_000L, tMs, poseAt(holePos.offsetBy(2.0, 0.0)), settings)
                .forEach { relearnEvents += it.kind }
            tMs += 40L
        }
        assertEquals(listOf(PotholeEventKind.RELEARNED), relearnEvents)
        val relearned = engine.allPotholes().first()
        assertEquals(LearnedPotholeStatus.ACTIVE, relearned.status)
        assertEquals(1, relearned.reopenedCount)
        assertEquals(2, relearned.hitCount)
        assertEquals(0, relearned.passClearCount)
        assertEquals(1, engine.toActiveAlertRecords(approachingPos, tMs).size)

        // 5. Relearned pothole now requires 3 + 2 = 5 direct smooth passes (3 passes is no longer enough!)
        for (pass in 1..3) {
            tMs += 60_000L
            val evs = driveSmoothPass(engine, holePos, headingDeg = 0.0, lateralRightMeters = 0.3, startNowMs = tMs, settings = settings)
            assertTrue("Relearned pothole must stay ACTIVE after only $pass smooth passes", evs.isEmpty())
            tMs += 3_000L
        }
        assertEquals(LearnedPotholeStatus.ACTIVE, engine.allPotholes().first().status)
    }

    @Test
    fun dualImuCoUtilization_rejectsSingleSensorConsoleBump_confirmsDualChassisImpact_andSupportsC4Standalone() {
        val settings = PotholeAutoMapSettings()
        val pos = GeoPoint(32.2000, -90.3000)

        // Part A: Dual IMU (RaceBox + C4 windshield IMU)
        val dualEngine = PotholeAutoMapEngine()
        var tMs = 20_000L
        // Warm up both channels (RaceBox flat, C4 tilted 30° on windshield)
        repeat(8) {
            dualEngine.onImuSample(0.0, 0.0, 1.0, tMs * 1_000_000L, tMs, poseAt(pos), settings)
            dualEngine.onCommaImuSample(0.5, 0.0, 0.866, tMs * 1_000_000L, tMs, poseAt(pos), settings)
            tMs += 40L
        }
        assertEquals("DUAL IMU (RB+C4)", dualEngine.telemetrySnapshot(tMs).imuSource)

        // 1. Accidental console bump on RaceBox ONLY (C4 windshield stays flat!) -> MUST BE REJECTED!
        val bumpEvents = mutableListOf<PotholeEventKind>()
        for (dv in doubleArrayOf(0.0, +0.85, +0.10, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)) {
            dualEngine.onImuSample(0.0, 0.0, 1.0 + dv, tMs * 1_000_000L, tMs, poseAt(pos), settings)
                .forEach { bumpEvents += it.kind }
            dualEngine.onCommaImuSample(0.5, 0.0, 0.866, tMs * 1_000_000L, tMs, poseAt(pos), settings)
                .forEach { bumpEvents += it.kind }
            tMs += 40L
        }
        assertTrue("Single-sensor RaceBox console bump must be rejected when C4 windshield IMU stays flat", bumpEvents.isEmpty())
        assertTrue(dualEngine.allPotholes().isEmpty())

        // 2. Real pothole felt by BOTH RaceBox AND C4 windshield IMU -> CONFIRMED with boosted confidence!
        val dualHitEvents = mutableListOf<PotholeEventKind>()
        for (dv in doubleArrayOf(0.0, -0.35, +0.75, +0.10, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)) {
            dualEngine.onImuSample(0.0, 0.0, 1.0 + dv, tMs * 1_000_000L, tMs, poseAt(pos), settings)
                .forEach { dualHitEvents += it.kind }
            val c4Scale = 1.0 + dv * 0.85
            dualEngine.onCommaImuSample(0.5 * c4Scale, 0.0, 0.866 * c4Scale, tMs * 1_000_000L, tMs, poseAt(pos), settings)
                .forEach { dualHitEvents += it.kind }
            tMs += 40L
        }
        assertEquals(listOf(PotholeEventKind.NEW_LEARNED), dualHitEvents)
        assertTrue("Dual-IMU confirmation should boost initial confidence", dualEngine.allPotholes().first().confidence >= 0.77)

        // Part B: Comma Four IMU standalone (no RaceBox connected!) -> works seamlessly!
        val c4Only = PotholeAutoMapEngine()
        var c4Ms = 50_000L
        repeat(8) {
            c4Only.onCommaImuSample(0.5, 0.0, 0.866, c4Ms * 1_000_000L, c4Ms, poseAt(pos), settings)
            c4Ms += 50L
        }
        assertEquals("COMMA C4 IMU", c4Only.telemetrySnapshot(c4Ms).imuSource)
        val c4Events = mutableListOf<PotholeEventKind>()
        for (dv in doubleArrayOf(0.0, -0.40, +0.82, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)) {
            val sc = 1.0 + dv
            c4Only.onCommaImuSample(0.5 * sc, 0.0, 0.866 * sc, c4Ms * 1_000_000L, c4Ms, poseAt(pos), settings)
                .forEach { c4Events += it.kind }
            c4Ms += 50L
        }
        assertEquals(listOf(PotholeEventKind.NEW_LEARNED), c4Events)
        assertEquals(1, c4Only.allPotholes().size)
    }
}

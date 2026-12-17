package com.openradar.core.radar

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.settings.DetectorSettings
import com.openradar.core.engine.settings.SoftwareAutoMuteMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartRadarFilterEngineTest {

    private val intersectionPos = GeoPoint(33.4504, -88.8184)

    @Test
    fun laserIsNeverSuppressedAndKaIsNeverLockedOutOrFalseFiltered() {
        val store = GpsLockoutStore(storageFile = null)
        val engine = SmartRadarFilterEngine(store)
        val cfg = DetectorSettings(
            softwareAutoMuteEnabled = true,
            softwareAutoMuteKaEnabled = false,
            softwareAutoMuteMode = SoftwareAutoMuteMode.FULL_MUTE,
            softwareAutoMuteDelaySec = 2,
            bsdAutoLockoutEnabled = true,
            visionRadarCorrelationEnabled = true,
            trafficSignalKFilterEnabled = true,
        )
        val ctx = RadarVisionContext(
            driverPos = intersectionPos,
            driverSpeedMph = 45.0,
            trafficLightVisible = true,
            nearbyTrafficSignalMeters = 40.0,
            leadVehicleDistMeters = 25.0,
            leadVehicleRelSpeedMps = 0.2,
            visionVehicleCount = 2,
            closestVisionVehicleArea = 0.05f,
        )
        val kaBogey = RadarBogey(
            id = "ka1",
            band = RadarBand.KA,
            frequencyMhz = 34_720.0,
            signalStrength = 3,
            direction = RadarDirection.FRONT,
        )
        val laserBogey = RadarBogey(
            id = "las1",
            band = RadarBand.LASER,
            frequencyMhz = null,
            signalStrength = 8,
            laserGunName = "DragonEye",
        )

        val r1 = engine.evaluate(listOf(kaBogey, laserBogey), cfg, ctx, nowMs = 1_000L)
        val r2 = engine.evaluate(listOf(kaBogey, laserBogey), cfg, ctx, nowMs = 10_000L)

        assertTrue(r1.bogeys.none { it.muted })
        assertTrue(r2.bogeys.none { it.muted })
        assertTrue(r2.bogeys.all { it.duckGain == 1.0f })
        assertFalse(r2.shouldMuteHardwareSpeaker)
        assertTrue(store.activeLockouts().isEmpty())
    }

    @Test
    fun kaThreatPlaysFullInitialAlertThenHonorsAutoDuckAndFullAutoMuteEvenWhenPrioritizedAndNearPolice() {
        val store = GpsLockoutStore(storageFile = null)
        val engine = SmartRadarFilterEngine(store)
        val ctxNearPolice = RadarVisionContext(
            driverPos = intersectionPos,
            driverSpeedMph = 65.0,
            nearbyPoliceThreatMeters = 400.0, // Safety override active (Waze police nearby!)
        )
        // 34.720 GHz Ka is prioritized by defaultFrequencyRules()
        val stalkerKa = RadarBogey(
            id = "ka_347",
            band = RadarBand.KA,
            frequencyMhz = 34_720.0,
            signalStrength = 4,
            direction = RadarDirection.FRONT,
            prioritized = true,
        )

        // 1. Auto-Duck mode (default): full volume initially, ducks after 4s, breaks out at strength 7
        val duckCfg = DetectorSettings(
            softwareAutoMuteEnabled = true,
            softwareAutoMuteKaEnabled = true,
            softwareAutoMuteMode = SoftwareAutoMuteMode.DUCK,
            softwareAutoMuteDelaySec = 4,
            softwareAutoDuckGain = 0.30f,
            softwareAutoMuteMaxStrength = 5,
        )
        val d0 = engine.evaluate(listOf(stalkerKa), duckCfg, ctxNearPolice, nowMs = 1_000L)
        assertFalse(d0.bogeys.single().muted)
        assertEquals(1.0f, d0.bogeys.single().duckGain, 0.001f)

        val d1 = engine.evaluate(listOf(stalkerKa), duckCfg, ctxNearPolice, nowMs = 5_500L)
        assertFalse(d1.bogeys.single().muted)
        assertEquals("Prioritized 34.7 GHz Ka must auto-duck after delay even near Waze police", 0.30f, d1.bogeys.single().duckGain, 0.001f)
        assertTrue("Physical detector speaker mute should sync when Ka enters Auto-Duck", d1.shouldMuteHardwareSpeaker)
        assertFalse(d1.shouldUnmuteHardwareSpeaker)
        assertTrue("Ka must NEVER be GPS/BSD locked out", store.activeLockouts().isEmpty())

        val dBreakout = engine.evaluate(listOf(stalkerKa.copy(signalStrength = 7)), duckCfg, ctxNearPolice, nowMs = 6_000L)
        assertEquals("Ka climbing above maxStrength must break out to full volume", 1.0f, dBreakout.bogeys.single().duckGain, 0.001f)
        assertFalse(dBreakout.shouldMuteHardwareSpeaker)
        assertTrue("Physical detector speaker should unmute cleanly on Ka strong-signal breakout", dBreakout.shouldUnmuteHardwareSpeaker)

        // 2. Full Auto-Mute mode with maxStrength=8 ("All Levels"): mutes even at 8/8 after delay + syncs HW mute!
        val engineFull = SmartRadarFilterEngine(store)
        val fullCfg = DetectorSettings(
            softwareAutoMuteEnabled = true,
            softwareAutoMuteKaEnabled = true,
            softwareAutoMuteMode = SoftwareAutoMuteMode.FULL_MUTE,
            softwareAutoMuteDelaySec = 3,
            softwareAutoMuteMaxStrength = 8,
            syncHardwareMuteOnFilter = true,
        )
        val strongKa = stalkerKa.copy(signalStrength = 8)
        val f0 = engineFull.evaluate(listOf(strongKa), fullCfg, ctxNearPolice, nowMs = 1_000L)
        assertFalse("Initial Ka alert must ALWAYS sound at full volume", f0.bogeys.single().muted)

        val f1 = engineFull.evaluate(listOf(strongKa), fullCfg, ctxNearPolice, nowMs = 4_500L)
        assertTrue("Ka must honor FULL_MUTE after delay", f1.bogeys.single().muted)
        assertEquals(MuteReason.AUTO_MUTE_TIMER, f1.bogeys.single().muteReason)
        assertTrue("Physical detector speaker mute should sync on Ka FULL_MUTE", f1.shouldMuteHardwareSpeaker)
        assertFalse("Ka must NEVER be marked lockedOut", f1.bogeys.single().lockedOut)
    }

    @Test
    fun trafficSignalKBandSensorSilencedImmediatelyAndPersistedPermanently() {
        val store = GpsLockoutStore(storageFile = null)
        val engine = SmartRadarFilterEngine(store)
        val cfg = DetectorSettings(
            trafficSignalKFilterEnabled = true,
            trafficSignalFastLearnEnabled = true,
            syncHardwareMuteOnFilter = true,
        )
        val kSensor = RadarBogey(
            id = "k_sig",
            band = RadarBand.K,
            frequencyMhz = 24_125.0,
            signalStrength = 4,
            direction = RadarDirection.FRONT,
        )
        val ctxAtLight = RadarVisionContext(
            driverPos = intersectionPos,
            driverSpeedMph = 32.0,
            trafficLightVisible = true,
            nearbyTrafficSignalMeters = 85.0,
            streetName = "Hwy 12",
        )

        val res = engine.evaluate(listOf(kSensor), cfg, ctxAtLight, nowMs = 10_000L)
        val filtered = res.bogeys.single()
        assertTrue(filtered.muted)
        assertTrue(filtered.lockedOut)
        assertEquals(MuteReason.TRAFFIC_SENSOR_LOCKOUT, filtered.muteReason)
        assertTrue(res.shouldMuteHardwareSpeaker)
        assertNotNull(res.learnedTrafficSensor)
        assertEquals(LockoutCategory.TRAFFIC_SENSOR, res.learnedTrafficSensor?.category)
        assertTrue(res.learnedTrafficSensor?.isLockedActive == true)

        // Future pass at the same intersection (even at night with NO camera visibility) stays silent via GpsLockoutStore!
        val futureEvaluated = store.evaluateAndLearn(kSensor, intersectionPos, nowEpochMs = 500_000L)
        assertTrue(futureEvaluated.muted)
        assertEquals(MuteReason.TRAFFIC_SENSOR_LOCKOUT, futureEvaluated.muteReason)
    }

    @Test
    fun emergencyVehicleOrNearbyPoliceSuspendsTemporaryKFilters() {
        val store = GpsLockoutStore(storageFile = null)
        val engine = SmartRadarFilterEngine(store)
        val cfg = DetectorSettings(
            bsdAutoLockoutEnabled = true,
            visionRadarCorrelationEnabled = true,
            trafficSignalKFilterEnabled = true,
        )
        val kBogey = RadarBogey(
            id = "k_cop",
            band = RadarBand.K,
            frequencyMhz = 24_199.0,
            signalStrength = 5,
            direction = RadarDirection.FRONT,
        )
        val emergencyCtx = RadarVisionContext(
            driverPos = intersectionPos,
            driverSpeedMph = 55.0,
            trafficLightVisible = true,
            emergencyVehicleVisible = true,
            leadVehicleDistMeters = 30.0,
            leadVehicleRelSpeedMps = 0.0,
        )
        val rEmerg = engine.evaluate(listOf(kBogey), cfg, emergencyCtx, nowMs = 5_000L)
        assertTrue(rEmerg.safetyOverrideActive)
        assertFalse(rEmerg.bogeys.single().muted)

        val policeCtx = emergencyCtx.copy(
            emergencyVehicleVisible = false,
            nearbyPoliceThreatMeters = 400.0,
        )
        val rPolice = engine.evaluate(listOf(kBogey), cfg, policeCtx, nowMs = 8_000L)
        assertTrue(rPolice.safetyOverrideActive)
        assertFalse(rPolice.bogeys.single().muted)
    }

    @Test
    fun hondaBsdWithPacingLeadCreatesTemporaryAutoLockoutThatAutoExpires() {
        val engine = SmartRadarFilterEngine()
        val cfg = DetectorSettings(
            bsdAutoLockoutEnabled = true,
            bsdTempLockoutSeconds = 60,
            visionRadarCorrelationEnabled = true,
            trafficSignalKFilterEnabled = false,
            softwareAutoMuteEnabled = false,
        )
        val bsdBogey = RadarBogey(
            id = "k_honda",
            band = RadarBand.K,
            frequencyMhz = 24_199.0,
            signalStrength = 3,
            direction = RadarDirection.FRONT,
        )
        val pacingCtx = RadarVisionContext(
            driverPos = intersectionPos,
            driverSpeedMph = 68.0,
            leadVehicleDistMeters = 35.0,
            leadVehicleRelSpeedMps = 0.5,
            visionVehicleCount = 1,
            closestVisionVehicleArea = 0.04f,
        )

        // Initial detection (< 1.5s): alerts briefly
        val t0 = engine.evaluate(listOf(bsdBogey), cfg, pacingCtx, nowMs = 1_000L)
        assertFalse(t0.bogeys.single().muted)

        // After 2.0s of OEM Honda BSM + pacing vehicle: locked out temporarily
        val t1 = engine.evaluate(listOf(bsdBogey), cfg, pacingCtx, nowMs = 3_000L)
        assertTrue(t1.bogeys.single().muted)
        assertEquals(MuteReason.BSD_AUTO_LOCKOUT, t1.bogeys.single().muteReason)
        assertEquals(1, t1.activeTempLockouts.size)
        assertTrue("First BSD lockout tick should sync hardware speaker mute", t1.shouldMuteHardwareSpeaker)

        // Immediate next BLE tick 150ms later must NOT re-fire duplicate hardware mute (prevents RDrespNAK)
        val t1Next = engine.evaluate(listOf(bsdBogey), cfg, pacingCtx, nowMs = 3_150L)
        assertTrue(t1Next.bogeys.single().muted)
        assertFalse("Consecutive tick on same temp BSD lockout must not duplicate hardware mute", t1Next.shouldMuteHardwareSpeaker)

        // After TTL expires with vehicle gone, fresh K-band on open road alerts again
        val openRoadCtx = RadarVisionContext(driverPos = GeoPoint(33.4800, -88.8184), driverSpeedMph = 68.0)
        val t2 = engine.evaluate(listOf(bsdBogey), cfg, openRoadCtx, nowMs = 70_000L)
        assertFalse(t2.bogeys.single().muted)
        assertTrue(t2.activeTempLockouts.isEmpty())
    }

    @Test
    fun autoDuckAttenuatesAfterDelayAndBreaksOutOnStrongSignal() {
        val engine = SmartRadarFilterEngine()
        val cfg = DetectorSettings(
            softwareAutoMuteEnabled = true,
            softwareAutoMuteMode = SoftwareAutoMuteMode.DUCK,
            softwareAutoMuteDelaySec = 4,
            softwareAutoDuckGain = 0.25f,
            softwareAutoMuteMaxStrength = 5,
            bsdAutoLockoutEnabled = false,
            visionRadarCorrelationEnabled = false,
            trafficSignalKFilterEnabled = false,
        )
        val weakK = RadarBogey(
            id = "k_door",
            band = RadarBand.K,
            frequencyMhz = 24_150.0,
            signalStrength = 3,
            direction = RadarDirection.FRONT,
        )
        val ctx = RadarVisionContext(driverPos = intersectionPos, driverSpeedMph = 40.0)

        val rStart = engine.evaluate(listOf(weakK), cfg, ctx, nowMs = 1_000L)
        assertEquals(1.0f, rStart.bogeys.single().duckGain, 0.001f)

        val rDucked = engine.evaluate(listOf(weakK), cfg, ctx, nowMs = 5_500L)
        assertFalse(rDucked.bogeys.single().muted)
        assertEquals(0.25f, rDucked.bogeys.single().duckGain, 0.001f)

        // Strength climbs to 7/8 (> maxStrength 5): immediately breaks out to full volume!
        val strongK = weakK.copy(signalStrength = 7)
        val rBreakout = engine.evaluate(listOf(strongK), cfg, ctx, nowMs = 6_500L)
        assertEquals(1.0f, rBreakout.bogeys.single().duckGain, 0.001f)
    }

    @Test
    fun hardwareSpeakerMuteNeverFiresWhenSimultaneousUnmutedKaIsActive() {
        val engine = SmartRadarFilterEngine()
        val cfg = DetectorSettings(
            trafficSignalKFilterEnabled = true,
            syncHardwareMuteOnFilter = true,
        )
        val kSensor = RadarBogey(id = "k1", band = RadarBand.K, frequencyMhz = 24_125.0, signalStrength = 3)
        val kaReal = RadarBogey(id = "ka1", band = RadarBand.KA, frequencyMhz = 35_500.0, signalStrength = 4)
        val ctx = RadarVisionContext(driverPos = intersectionPos, trafficLightVisible = true)

        val res = engine.evaluate(listOf(kSensor, kaReal), cfg, ctx, nowMs = 5_000L)
        // K sensor is silenced, Ka stays unmuted, and physical speaker is NOT muted!
        assertTrue(res.bogeys.first { it.id == "k1" }.muted)
        assertFalse(res.bogeys.first { it.id == "ka1" }.muted)
        assertFalse(res.shouldMuteHardwareSpeaker)
    }
}

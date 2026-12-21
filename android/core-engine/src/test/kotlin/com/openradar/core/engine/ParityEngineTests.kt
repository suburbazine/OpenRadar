package com.openradar.core.engine

import com.openradar.core.engine.manifest.ManifestCodec
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.risk.RiskScoreEstimator
import com.openradar.core.engine.settings.AlertFilterSettings
import com.openradar.core.engine.settings.LocalSightingRecord
import com.openradar.core.engine.settings.MapDisplaySettings
import com.openradar.core.engine.settings.OpenRadarSettings
import com.openradar.core.engine.settings.SettingsCodec
import com.openradar.core.engine.settings.SpeedLimitPosition
import com.openradar.core.engine.settings.SpeedingEvaluator
import com.openradar.core.engine.settings.SpeedingTier
import com.openradar.core.engine.settings.ThemeMode
import com.openradar.core.engine.threat.CrowdsourcedAlertRecord
import com.openradar.core.engine.threat.DetectorBogeyInput
import com.openradar.core.engine.threat.FixedCameraRecord
import com.openradar.core.engine.threat.ThreatFusionEngine
import com.openradar.core.engine.time.AstronomicalThemeSolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class ParityEngineTests {

    @Test
    fun astronomicalSunSolverDistinguishesMiddayFromMidnight() {
        // Columbus OH (39.96, -83.00) on June 21: 17:00 UTC (~1pm EDT) = Day; 05:00 UTC (~1am EDT) = Night
        val calDay = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.JUNE, 21, 17, 0, 0)
        }
        val calNight = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.JUNE, 21, 5, 0, 0)
        }
        assertFalse("Midday should be Day", AstronomicalThemeSolver.isNightAt(39.96, -83.00, calDay.timeInMillis))
        assertTrue("Midnight should be Night", AstronomicalThemeSolver.isNightAt(39.96, -83.00, calNight.timeInMillis))
    }

    @Test
    fun themeModeCyclesThroughNightAutoAndDay() {
        assertEquals(ThemeMode.AUTO_SUN, ThemeMode.NIGHT.nextCycle())
        assertEquals(ThemeMode.DAY, ThemeMode.AUTO_SUN.nextCycle())
        assertEquals(ThemeMode.NIGHT, ThemeMode.DAY.nextCycle())
    }

    @Test
    fun manifestAndSettingsCodecsStripLeadingUtf8Bom() {
        val bomManifest = "\uFEFF{\"schemaVersion\":1,\"name\":\"Windows Notepad Pack\"}"
        val parsed = ManifestCodec.parse(bomManifest).getOrThrow()
        assertEquals("Windows Notepad Pack", parsed.name)

        val encoded = SettingsCodec.encode(OpenRadarSettings())
        val roundTrip = SettingsCodec.parse("\uFEFF$encoded").getOrThrow()
        assertEquals(OpenRadarSettings().display.topLeftOverlayClearanceDp, roundTrip.display.topLeftOverlayClearanceDp)
    }

    @Test
    fun activationSpeedMutesNonCriticalAlertsButNeverLaser() {
        val driver = GeoPoint(39.9612, -82.9988)
        val filters = AlertFilterSettings(activationSpeedMph = 35, alertPotholes = false)

        val fused = ThreatFusionEngine.fuse(
            driverPos = driver,
            driverBearingDeg = 0.0,
            detectorBogeys = listOf(
                DetectorBogeyInput("l1", "LASER", isLaser = true, isKa = false, "DragonEye", 8, "FRONT", muted = false),
            ),
            cameras = listOf(
                FixedCameraRecord("c1", driver.offsetBy(500.0, 0.0), "speed_camera", speedLimitMph = 45),
            ),
            crowdsourced = listOf(
                CrowdsourcedAlertRecord("p1", ThreatKind.POTHOLE, driver.offsetBy(300.0, 0.0), "Pothole"),
            ),
            filters = filters,
            driverSpeedMph = 15.0, // Below activationSpeedMph=35
        )

        // Pothole filtered out completely; Laser remains unmuted; Camera muted by activation speed
        assertEquals(2, fused.size)
        val laser = fused.first { it.kind == ThreatKind.LASER }
        val cam = fused.first { it.kind == ThreatKind.CAMERA }
        assertFalse(laser.muted)
        assertEquals(5, laser.severityDots)
        assertTrue(cam.muted)
    }

    @Test
    fun riskScoreElevatesWithNearbyHistoricalSightingsAndActivePolice() {
        val pos = GeoPoint(39.9612, -82.9988)
        val now = 1_780_000_000_000L
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val base = RiskScoreEstimator.estimate(pos, emptyList(), emptyList(), now)

        val history = List(6) { idx ->
            LocalSightingRecord(
                lat = pos.offsetBy(idx * 200.0, 0.0).lat,
                lon = pos.offsetBy(idx * 200.0, 0.0).lon,
                kind = "POLICE",
                epochMs = now - 86_400_000L * (idx + 1),
                hourOfDay = cal.get(Calendar.HOUR_OF_DAY),
                dayOfWeek = cal.get(Calendar.DAY_OF_WEEK),
            )
        }
        val hot = RiskScoreEstimator.estimate(pos, emptyList(), history, now)
        assertTrue("Historical patrol corridor should increase risk score (${hot.score} > ${base.score})", hot.score > base.score + 2.0)
        assertEquals(6, hot.nearbyHistoricalCount)
    }

    @Test
    fun speedingEvaluatorClassifiesYellowAndRedTiersAndRoundTripsSettings() {
        assertEquals(SpeedingTier.NONE, SpeedingEvaluator.evaluate(75, null, cautionOffset = 5, severeOffset = 10))
        assertEquals(SpeedingTier.NONE, SpeedingEvaluator.evaluate(65, 65, cautionOffset = 5, severeOffset = 10))
        assertEquals(SpeedingTier.NONE, SpeedingEvaluator.evaluate(69, 65, cautionOffset = 5, severeOffset = 10))
        assertEquals(SpeedingTier.CAUTION_YELLOW, SpeedingEvaluator.evaluate(70, 65, cautionOffset = 5, severeOffset = 10))
        assertEquals(SpeedingTier.CAUTION_YELLOW, SpeedingEvaluator.evaluate(74, 65, cautionOffset = 5, severeOffset = 10))
        assertEquals(SpeedingTier.SEVERE_RED, SpeedingEvaluator.evaluate(75, 65, cautionOffset = 5, severeOffset = 10))
        assertEquals(SpeedingTier.SEVERE_RED, SpeedingEvaluator.evaluate(92, 65, cautionOffset = 5, severeOffset = 10))
        // Red severe always takes precedence if thresholds are equal or inverted
        assertEquals(SpeedingTier.SEVERE_RED, SpeedingEvaluator.evaluate(75, 65, cautionOffset = 12, severeOffset = 10))
        // Driving right at limit never pulses even if legacy offset is 0
        assertEquals(SpeedingTier.NONE, SpeedingEvaluator.evaluate(65, 65, cautionOffset = 0, severeOffset = 0))
        assertEquals(SpeedingTier.SEVERE_RED, SpeedingEvaluator.evaluate(66, 65, cautionOffset = 0, severeOffset = 0))

        val cfg = OpenRadarSettings(
            display = MapDisplaySettings(
                speedingCautionOffsetMph = 6,
                speedingAlertOffsetMph = 14,
                speedLimitPosition = SpeedLimitPosition.ABOVE,
            ),
        )
        val parsed = SettingsCodec.parse(SettingsCodec.encode(cfg)).getOrThrow()
        assertEquals(6, parsed.display.speedingCautionOffsetMph)
        assertEquals(14, parsed.display.speedingAlertOffsetMph)
        assertEquals(SpeedLimitPosition.ABOVE, parsed.display.speedLimitPosition)
    }
}

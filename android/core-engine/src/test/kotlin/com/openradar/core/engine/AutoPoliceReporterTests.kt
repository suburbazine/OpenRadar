package com.openradar.core.engine

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.settings.SabreSettings
import com.openradar.core.engine.threat.AutoPoliceAction
import com.openradar.core.engine.threat.AutoPoliceReporter
import com.openradar.core.engine.threat.CrowdsourcedAlertRecord
import com.openradar.core.engine.threat.DetectorBogeyInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPoliceReporterTests {

    private fun poseAt(pos: GeoPoint, heading: Double = 90.0, alt: Double = 245.0) = KinematicPose(
        position = pos,
        bearingDeg = heading,
        speedMps = 31.0,
        accuracyM = 2.0,
        frameNanos = 1_000_000L,
        source = GpsSourceKind.RACEBOX_BLE,
        health = GpsHealthState.RACEBOX_LOCK,
        updateRateHz = 25.0,
        altitudeM = alt,
    )

    @Test
    fun triggersImmediatelyOnAnyLaserDetectionAndNeverInSimulation() {
        val reporter = AutoPoliceReporter()
        val pos = GeoPoint(39.9612, -82.9988)
        val laser = DetectorBogeyInput(
            id = "l1",
            bandLabel = "LASER",
            isLaser = true,
            isKa = false,
            frequencyLabel = "904 nm",
            strength = 8,
            directionLabel = "FRONT",
            muted = false,
        )
        val cfg = SabreSettings(autoReportEnabled = true, autoReportLaser = true, dryRunTestMode = false)

        // Never fires during simulation/demo mode
        assertNull(reporter.evaluate(poseAt(pos), listOf(laser), emptyList(), cfg, isSimulation = true, nowMs = 10_000L))

        // Fires immediately in live mode
        val action = reporter.evaluate(poseAt(pos, heading = 180.0, alt = 260.0), listOf(laser), emptyList(), cfg, isSimulation = false, nowMs = 10_000L)
        assertTrue(action is AutoPoliceAction.SubmitNewPolice)
        val sub = action as AutoPoliceAction.SubmitNewPolice
        assertTrue(sub.isLaser)
        assertFalse(sub.testMode)
        assertEquals(180.0, sub.headingDeg, 0.01)
        assertEquals(260.0, sub.altitudeMeters, 0.01)

        // Immediate duplicate at same spot is suppressed
        assertNull(reporter.evaluate(poseAt(pos), listOf(laser), emptyList(), cfg, isSimulation = false, nowMs = 15_000L))
    }

    @Test
    fun strongKaWaitsForSustainWindowUnlessFullScalePeakAndIgnoresWeakKa() {
        val reporter = AutoPoliceReporter()
        val pos = GeoPoint(39.9612, -82.9988)
        val cfg = SabreSettings(autoReportKaMinStrength = 6, autoReportKaSustainMs = 1_200L)

        val weakKa = DetectorBogeyInput("k1", "KA", false, true, "34.71 GHz", strength = 5, "FRONT", muted = false)
        assertNull(reporter.evaluate(poseAt(pos), listOf(weakKa), emptyList(), cfg, false, nowMs = 10_000L))

        val strongKa6 = weakKa.copy(strength = 6)
        // First sample starts sustain timer, does not fire yet
        assertNull(reporter.evaluate(poseAt(pos), listOf(strongKa6), emptyList(), cfg, false, nowMs = 10_000L))
        assertNull(reporter.evaluate(poseAt(pos), listOf(strongKa6), emptyList(), cfg, false, nowMs = 10_900L))

        // Sustained >= 1.2 s -> fires!
        val fired = reporter.evaluate(poseAt(pos), listOf(strongKa6), emptyList(), cfg, false, nowMs = 11_300L)
        assertTrue(fired is AutoPoliceAction.SubmitNewPolice)
        assertTrue(fired!!.reason.contains("34.71 GHz"))
        assertTrue(fired.reason.contains("6/8"))

        // Full-scale 8/8 peak further down the road after global 45 s guard fires immediately
        val farPos = pos.offsetBy(1_000.0, 90.0)
        val peakKa8 = weakKa.copy(strength = 8)
        val firedPeak = reporter.evaluate(poseAt(farPos), listOf(peakKa8), emptyList(), cfg, false, nowMs = 60_000L)
        assertNotNull(firedPeak)
        assertTrue(firedPeak is AutoPoliceAction.SubmitNewPolice)
    }

    @Test
    fun confirmsExistingNearbyWzSabrePoliceInsteadOfCreatingDuplicatePin() {
        val reporter = AutoPoliceReporter()
        val pos = GeoPoint(39.9612, -82.9988)
        val existingCop = CrowdsourcedAlertRecord(
            id = "sabre_alert-999/abc",
            kind = ThreatKind.POLICE,
            position = pos.offsetBy(220.0, 0.0),
            title = "Police Ahead · I-71 N",
            sabreAlertId = "alert-999/abc",
            alertSource = "waze",
            canVote = true,
            confirmations = 2,
        )
        val laser = DetectorBogeyInput("l1", "LASER", true, false, "Laser", strength = 8, "FRONT", muted = false)
        val cfg = SabreSettings(autoConfirmNearbyPolice = true, dryRunTestMode = true)

        val action = reporter.evaluate(poseAt(pos), listOf(laser), listOf(existingCop), cfg, false, nowMs = 20_000L)
        assertTrue(action is AutoPoliceAction.ConfirmExistingPolice)
        val confirm = action as AutoPoliceAction.ConfirmExistingPolice
        assertEquals("alert-999/abc", confirm.sabreAlertId)
        assertTrue(confirm.testMode)
    }
}

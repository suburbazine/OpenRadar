package com.openradar.core.engine

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.threat.AircraftTrack
import com.openradar.core.engine.threat.CrowdsourcedAlertRecord
import com.openradar.core.engine.threat.DetectorBogeyInput
import com.openradar.core.engine.threat.FixedCameraRecord
import com.openradar.core.engine.threat.ThreatFusionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreatFusionTests {

    @Test
    fun patrolAircraftHeuristic_flagsOrbitingLowPlaneAndStateTrooperCallsign_ignoresAirliner() {
        val airliner = AircraftTrack("a1", "DAL123", "N123DL", GeoPoint(40.0, -83.0), 34_000, 460.0, 90.0, "A3")
        val orbiting = AircraftTrack("a2", "N4421A", "N4421A", GeoPoint(40.01, -83.0), 2_200, 95.0, 180.0, "A1", isOrbiting = true)
        val trooper = AircraftTrack("a3", "TROOPER4", "N400HP", GeoPoint(40.02, -83.0), 3_800, 110.0, 0.0, "A1")

        assertFalse(ThreatFusionEngine.isLikelyPatrolAircraft(airliner))
        assertTrue(ThreatFusionEngine.isLikelyPatrolAircraft(orbiting))
        assertTrue(ThreatFusionEngine.isLikelyPatrolAircraft(trooper))
    }

    @Test
    fun threatFusion_ranksLaserAndKaAbovePoliceAndCameras_andPushesMutedLast() {
        val driver = GeoPoint(40.0, -83.0)
        val fused = ThreatFusionEngine.fuse(
            driverPos = driver,
            driverBearingDeg = 0.0, // North
            detectorBogeys = listOf(
                DetectorBogeyInput("k1", "K", false, false, "24.150 GHz", 4, "FRONT", muted = true),
                DetectorBogeyInput("ka1", "KA", false, true, "34.700 GHz", 6, "FRONT", muted = false),
            ),
            cameras = listOf(
                FixedCameraRecord("c1", driver.offsetBy(600.0, 0.0), "speed_camera", speedLimitMph = 55),
            ),
            crowdsourced = listOf(
                CrowdsourcedAlertRecord("p1", ThreatKind.POLICE, driver.offsetBy(0.8 * MILE_TO_METERS, 5.0), "Police Ahead"),
            ),
            aircraft = listOf(
                AircraftTrack("hp1", "OHP1", "N81HP", driver.offsetBy(2.0 * MILE_TO_METERS, 15.0), 2_400, 95.0, 180.0, "A1", isOrbiting = true),
            ),
        )
        assertEquals(5, fused.size)
        // Highest priority unmuted Ka (CRITICAL) first, muted K-band last!
        assertEquals(ThreatKind.RADAR, fused[0].kind)
        assertEquals(ThreatSeverity.CRITICAL, fused[0].severity)
        assertTrue("Muted K-band must sort after unmuted threats", fused.last().muted)
    }
}

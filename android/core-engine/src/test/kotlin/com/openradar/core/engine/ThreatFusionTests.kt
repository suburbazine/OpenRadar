package com.openradar.core.engine

import com.openradar.core.engine.geojson.HudGeoJsonBuilder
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

    @Test
    fun sabreReports_neverNotifyWhenBehindOffPathPerpendicularOrParked_butNotifyAlongForwardPath() {
        val driver = GeoPoint(40.0, -83.0)

        val aheadInPath = CrowdsourcedAlertRecord(
            id = "ahead_ok",
            kind = ThreatKind.POLICE,
            position = driver.offsetBy(0.9 * MILE_TO_METERS, 2.0),
            title = "Police Ahead",
            headingDeg = 3.0,
            sabreAlertId = "sabre_1",
            canVote = true,
        )
        val directlyBehind = CrowdsourcedAlertRecord(
            id = "behind",
            kind = ThreatKind.POLICE,
            position = driver.offsetBy(0.35 * MILE_TO_METERS, 180.0),
            title = "Police Behind",
            headingDeg = 0.0,
            sabreAlertId = "sabre_2",
            canVote = true,
        )
        val parallelRoad = CrowdsourcedAlertRecord(
            id = "parallel",
            kind = ThreatKind.POLICE,
            position = driver.offsetBy(1.0 * MILE_TO_METERS, 0.0).offsetBy(700.0, 90.0), // 700 m east on parallel hwy
            title = "Police Parallel Hwy",
            headingDeg = 0.0,
            sabreAlertId = "sabre_3",
            canVote = true,
        )
        val crossStreet = CrowdsourcedAlertRecord(
            id = "cross",
            kind = ThreatKind.POLICE,
            position = driver.offsetBy(500.0, 0.0),
            title = "Police Overpass",
            headingDeg = 90.0, // Eastbound cross street while driving North
            sabreAlertId = "sabre_4",
            canVote = true,
        )
        val oppositeHazard = CrowdsourcedAlertRecord(
            id = "opp_car",
            kind = ThreatKind.STOPPED_VEHICLE,
            position = driver.offsetBy(600.0, 0.0),
            title = "Stopped Vehicle",
            headingDeg = 180.0, // Opposite side non-police hazard
            sabreAlertId = "sabre_5",
            canVote = true,
        )

        val movingFused = ThreatFusionEngine.fuse(
            driverPos = driver,
            driverBearingDeg = 0.0,
            crowdsourced = listOf(aheadInPath, directlyBehind, parallelRoad, crossStreet, oppositeHazard),
            driverSpeedMph = 65.0,
        )

        // Only the ahead in-path police alert should be unmuted & notification-eligible
        val notifiable = movingFused.filter { it.inPathOfTravel && !it.muted }
        assertEquals(1, notifiable.size)
        assertEquals("cs_ahead_ok", notifiable.first().id)

        // Directly behind, parallel highway, cross street, and opposite-side non-police hazard must NEVER notify
        assertTrue("Behind report must not notify", movingFused.none { it.id == "cs_behind" && (it.inPathOfTravel || !it.muted) })
        assertTrue("Parallel highway report must not notify", movingFused.none { it.id == "cs_parallel" && (it.inPathOfTravel || !it.muted) })
        assertTrue("Cross street report must not notify", movingFused.none { it.id == "cs_cross" && (it.inPathOfTravel || !it.muted) })
        assertTrue("Opposite non-police hazard must not notify", movingFused.none { it.id == "cs_opp_car" && (it.inPathOfTravel || !it.muted) })

        // While parked (< 3 mph), reports remain muted & non-notifiable
        val parkedFused = ThreatFusionEngine.fuse(
            driverPos = driver,
            driverBearingDeg = 0.0,
            crowdsourced = listOf(aheadInPath, directlyBehind),
            driverSpeedMph = 0.0,
        )
        assertTrue("Parked mode must not trigger notifications", parkedFused.none { it.inPathOfTravel || !it.muted })

        // Active curved navigation route: turns East after 500 m North -> catches cop on the East leg, rejects off-route cop
        val bend = driver.offsetBy(500.0, 0.0)
        val eastEnd = bend.offsetBy(1_000.0, 90.0)
        val route = listOf(driver, bend, eastEnd)
        val copOnEastLeg = CrowdsourcedAlertRecord(
            id = "on_route",
            kind = ThreatKind.POLICE,
            position = bend.offsetBy(600.0, 90.0),
            title = "Police Around Bend",
            headingDeg = 90.0,
            sabreAlertId = "sabre_6",
        )
        val copStraightPastBend = CrowdsourcedAlertRecord(
            id = "off_route",
            kind = ThreatKind.POLICE,
            position = bend.offsetBy(400.0, 0.0), // Straight past where our route turns right!
            title = "Police Off Route",
            headingDeg = 0.0,
            sabreAlertId = "sabre_7",
        )
        val routedFused = ThreatFusionEngine.fuse(
            driverPos = driver,
            driverBearingDeg = 0.0,
            crowdsourced = listOf(copOnEastLeg, copStraightPastBend),
            driverSpeedMph = 55.0,
            forwardPath = route,
        )
        val routedNotifiable = routedFused.filter { it.inPathOfTravel && !it.muted }
        assertEquals(1, routedNotifiable.size)
        assertEquals("cs_on_route", routedNotifiable.first().id)
    }

    @Test
    fun mapThreatPinFilter_excludesDetectorRadarAndLaserBogeys_keepsSpatialThreats() {
        val driver = GeoPoint(30.48, -90.75)
        val fused = ThreatFusionEngine.fuse(
            driverPos = driver,
            driverBearingDeg = 90.0,
            detectorBogeys = listOf(
                DetectorBogeyInput("k1", "K", isLaser = false, isKa = false, "24.150 GHz", 2, "FRONT", muted = false),
                DetectorBogeyInput("ka1", "KA", isLaser = false, isKa = true, "34.700 GHz", 6, "FRONT", muted = false),
                DetectorBogeyInput("l1", "LASER", isLaser = true, isKa = false, "904 nm", 8, "FRONT", muted = false),
            ),
            cameras = listOf(
                FixedCameraRecord("c1", driver.offsetBy(500.0, 90.0), "speed_camera", speedLimitMph = 70),
            ),
            crowdsourced = listOf(
                CrowdsourcedAlertRecord("p1", ThreatKind.POLICE, driver.offsetBy(900.0, 90.0), "Police Ahead"),
            ),
        )

        // All 5 threats stay in fused list for audio/risk/rail alerts
        assertEquals(5, fused.size)
        val spatial = fused.filter { it.isSpatialMapThreat }
        assertEquals(2, spatial.size)
        assertTrue(spatial.none { it.kind == ThreatKind.RADAR || it.kind == ThreatKind.LASER })

        // Map GeoJSON builder must never emit ego-pinned radar/laser dots
        val geoJson = HudGeoJsonBuilder.buildThreatsGeoJson(fused)
        assertFalse("RADAR bogey must not be emitted as a map marker", geoJson.contains("\"rd_k1\""))
        assertFalse("Ka RADAR bogey must not be emitted as a map marker", geoJson.contains("\"rd_ka1\""))
        assertFalse("LASER bogey must not be emitted as a map marker", geoJson.contains("\"rd_l1\""))
        assertTrue("Police threat must remain on the map", geoJson.contains("\"cs_p1\""))
        assertTrue("Camera threat must remain on the map", geoJson.contains("\"cam_c1\""))
    }

    @Test
    fun dividedInterstateOppositePolice_matchesWideMedianCorridor_andOffPathNearbyStaysQuietMapMarker() {
        val driver = GeoPoint(33.6200, -86.6000)
        val routeEnd = driver.offsetBy(5.0 * MILE_TO_METERS, 0.0)
        val route = listOf(driver, routeEnd)

        // Opposite-side trooper 95 m west across wide interstate median, 1.8 miles ahead
        val oppMedianCop = CrowdsourcedAlertRecord(
            id = "opp_interstate_cop",
            kind = ThreatKind.POLICE,
            position = driver.offsetBy(1.8 * MILE_TO_METERS, 0.0).offsetBy(95.0, 270.0),
            title = "Police Ahead · I-59 S",
            headingDeg = 180.0,
            sabreAlertId = "wz_opp_1",
            canVote = true,
        )
        // Off-route police 2.5 miles ahead on a parallel highway 1,200 m east
        val parallelNearbyCop = CrowdsourcedAlertRecord(
            id = "parallel_2_5mi",
            kind = ThreatKind.POLICE,
            position = driver.offsetBy(2.5 * MILE_TO_METERS, 0.0).offsetBy(1_200.0, 90.0),
            title = "Police Ahead · US-11",
            headingDeg = 0.0,
            sabreAlertId = "wz_par_2",
            canVote = true,
        )
        // Opposite-side stopped car 95 m across median must NOT alert
        val oppStopped = CrowdsourcedAlertRecord(
            id = "opp_stopped",
            kind = ThreatKind.STOPPED_VEHICLE,
            position = driver.offsetBy(1.2 * MILE_TO_METERS, 0.0).offsetBy(95.0, 270.0),
            title = "Stopped Vehicle",
            headingDeg = 180.0,
            sabreAlertId = "wz_opp_3",
        )

        val fused = ThreatFusionEngine.fuse(
            driverPos = driver,
            driverBearingDeg = 0.0,
            crowdsourced = listOf(oppMedianCop, parallelNearbyCop, oppStopped),
            driverSpeedMph = 75.0,
            forwardPath = route,
        )

        val fusedOppCop = fused.firstOrNull { it.id == "cs_opp_interstate_cop" }
        assertTrue("Opposite-side interstate police at 95m median must be in-path & unmuted", fusedOppCop != null && fusedOppCop.inPathOfTravel && !fusedOppCop.muted)

        val fusedParallel = fused.firstOrNull { it.id == "cs_parallel_2_5mi" }
        assertTrue("Nearby off-path police at 2.5 mi should remain visible on map as muted/off-path", fusedParallel != null && !fusedParallel.inPathOfTravel && fusedParallel.muted)

        val fusedOppStopped = fused.firstOrNull { it.id == "cs_opp_stopped" }
        assertTrue("Opposite-side non-police hazard must remain muted/off-path", fusedOppStopped == null || (!fusedOppStopped.inPathOfTravel && fusedOppStopped.muted))
    }
}

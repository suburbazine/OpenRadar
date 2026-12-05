package com.openradar.core.engine

import com.openradar.core.engine.geojson.HudGeoJsonBuilder
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.navigation.NavRoute
import com.openradar.core.engine.navigation.NavStep
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import com.openradar.core.engine.rally.RallyCalloutCategory
import com.openradar.core.engine.rally.RallyCurveModifier
import com.openradar.core.engine.rally.RallyPacenoteEngine
import com.openradar.core.engine.rally.RallyRoadSegment
import com.openradar.core.engine.rally.RallyRoadSign
import com.openradar.core.engine.rally.RallySignKind
import com.openradar.core.engine.rally.RallyTurnAngleBucket
import com.openradar.core.engine.rally.RallyTurnDirection
import com.openradar.core.engine.rally.RallyTurnSpeedTier
import com.openradar.core.engine.settings.DrivingMode
import com.openradar.core.engine.settings.NavigationSettings
import com.openradar.core.engine.settings.OpenRadarSettings
import com.openradar.core.engine.settings.RallyCopilotSettings
import com.openradar.core.engine.settings.SettingsCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationAndRallyEngineTests {

    @Test
    fun navigationGuidance_tracksProgressEmitsVoiceMilestonesDetectsOffRouteAndArrival() {
        val origin = GeoPoint(39.9600, -83.0000)
        val turnPt = origin.offsetBy(600.0, 0.0) // 600 m north
        val destPt = turnPt.offsetBy(400.0, 90.0) // 400 m east

        val geom = buildList {
            for (i in 0..12) add(origin.offsetBy(i * 50.0, 0.0))
            for (i in 1..8) add(turnPt.offsetBy(i * 50.0, 90.0))
        }
        val route = NavRoute(
            id = "test-route",
            destinationName = "Polaris Pkwy",
            destination = destPt,
            geometry = geom,
            steps = listOf(
                NavStep(0, NavManeuverType.DEPART, "Head out on High St", "High St", 600.0, 35.0, origin, 0),
                NavStep(1, NavManeuverType.RIGHT, "Turn right onto Polaris Pkwy", "Polaris Pkwy", 400.0, 25.0, turnPt, 12),
                NavStep(2, NavManeuverType.ARRIVE, "Arrive at destination", "Polaris Pkwy", 0.0, 0.0, destPt, geom.lastIndex),
            ),
            totalDistanceMeters = 1_000.0,
            totalDurationSeconds = 60.0,
        )

        val engine = NavigationGuidanceEngine()
        engine.startRoute(route)

        // 250 m before the right turn -> approach voice milestone
        val pos1 = origin.offsetBy(350.0, 0.0)
        val u1 = engine.onPositionUpdate(pos1, speedMps = 20.0, unitMetric = false, nowMs = 10_000L)
        assertTrue(u1.state.isActive)
        assertEquals(1, u1.state.currentStepIndex)
        assertEquals(250.0, u1.state.distanceToManeuverMeters, 15.0)
        assertNotNull("Expected approach voice callout", u1.announcement)
        assertTrue(u1.announcement!!.spokenText.contains("Turn right onto Polaris Pkwy"))

        // 50 m before turn -> urgent immediate callout
        val pos2 = origin.offsetBy(550.0, 0.0)
        val u2 = engine.onPositionUpdate(pos2, speedMps = 18.0, unitMetric = false, nowMs = 15_000L)
        assertNotNull(u2.announcement)
        assertTrue(u2.announcement!!.urgent)

        // Past the turn onto east leg -> step advances to ARRIVE
        val pos3 = turnPt.offsetBy(120.0, 90.0)
        val u3 = engine.onPositionUpdate(pos3, speedMps = 18.0, unitMetric = false, nowMs = 20_000L)
        assertEquals(2, u3.state.currentStepIndex)

        // 120 m off route for >= 4s -> triggers off-route reroute
        val offPos = pos3.offsetBy(120.0, 180.0)
        val off1 = engine.onPositionUpdate(offPos, speedMps = 15.0, unitMetric = false, nowMs = 25_000L)
        assertTrue(off1.state.offRoute)
        assertFalse(off1.shouldReroute)
        val off2 = engine.onPositionUpdate(offPos, speedMps = 15.0, unitMetric = false, nowMs = 29_500L)
        assertTrue("Sustained off-route should trigger reroute", off2.shouldReroute)

        // Arrival within 35 m of destination
        val arrivePos = destPt.offsetBy(12.0, 270.0)
        val arrived = engine.onPositionUpdate(arrivePos, speedMps = 5.0, unitMetric = false, nowMs = 40_000L)
        assertTrue(arrived.state.arrived)
        assertFalse(arrived.state.isActive)
        assertNotNull(arrived.announcement)
        assertTrue(arrived.announcement!!.spokenText.contains("arrived", ignoreCase = true))
    }

    @Test
    fun rallyPacenoteEngine_gradesCurvesCalculatesTurnRateAndDetectsStopSignsAndIntersections() {
        val origin = GeoPoint(39.4614, -82.5356)
        // Build a synthetic 650 m road: straight -> tight LEFT curve (R~55 m) -> straight with STOP sign & crossing road
        val mainPts = ArrayList<GeoPoint>()
        var cur = origin
        var hdg = 0.0
        mainPts.add(cur)
        for (i in 1..55) {
            if (i in 12..22) {
                // ~12.5 deg per 12m step -> R ~ 55 m (WRC Grade 2 Left!)
                hdg = (hdg - 12.5 + 360.0) % 360.0
            }
            cur = cur.offsetBy(12.0, hdg)
            mainPts.add(cur)
        }
        val mainSeg = RallyRoadSegment(
            id = 1L,
            name = "SR-374",
            highway = "secondary",
            maxSpeedMps = 24.6,
            points = mainPts,
        )
        // Two crossing side segments sharing vertex 35 to form a 3-way+ geometric intersection
        val junctionPt = mainPts[35]
        val sideA = RallyRoadSegment(2L, "Old Mans Cave Rd", points = listOf(junctionPt.offsetBy(80.0, 20.0), junctionPt))
        val sideB = RallyRoadSegment(3L, "Old Mans Cave Rd", points = listOf(junctionPt, junctionPt.offsetBy(80.0, 200.0)))
        val stopPt = mainPts[28]
        val signs = listOf(
            RallyRoadSign("stop_1", RallySignKind.STOP_SIGN, stopPt, "Stop"),
        )

        val engine = RallyPacenoteEngine()
        val settings = RallyCopilotSettings(
            enabled = true,
            voiceCalloutsEnabled = true,
            speakTurnRateDegPerSec = true,
            callStopSigns = true,
            callIntersections = true,
            lookaheadSeconds = 8.0f,
            maxCalloutGrade = 5,
        )
        val res = engine.evaluate(
            driverPos = origin,
            driverBearingDeg = 0.0,
            speedMps = 22.0, // ~49 mph
            routeAheadPoints = null,
            corridorSegments = listOf(mainSeg, sideA, sideB),
            corridorSigns = signs,
            settings = settings,
            unitMetric = false,
            dataSourceLabel = "Offline · Hocking Hills",
            nowMs = 1_000L,
        )

        assertTrue(res.state.active)
        assertEquals("SR-374", res.state.activeRoadName)
        val curve = res.state.upcomingCallouts.firstOrNull { it.category == RallyCalloutCategory.CURVE }
        assertNotNull("Expected a detected curve ahead", curve)
        assertEquals(RallyTurnDirection.LEFT, curve!!.direction)
        assertTrue("Expected sharp WRC grade <= 3, got ${curve.grade}", curve.grade in 1..3)
        assertTrue("Expected realistic turn rate > 12 deg/s at 22 m/s, got ${curve.turnRateDegPerSec}", curve.turnRateDegPerSec > 12.0)

        val stopCall = res.state.upcomingCallouts.firstOrNull { it.signKind == RallySignKind.STOP_SIGN }
        assertNotNull("Expected STOP sign callout along traced path", stopCall)
        assertEquals("STOP", stopCall!!.badgeCode)

        val jctCall = res.state.upcomingCallouts.firstOrNull { it.signKind == RallySignKind.INTERSECTION }
        assertNotNull("Expected geometric intersection callout", jctCall)

        // Voice callout should fire for the upcoming Left corner and mention degrees per second
        assertNotNull("Expected co-driver voice callout", res.voiceCallout)
        assertTrue(
            "Expected turn rate in voice callout: ${res.voiceCallout!!.spokenText}",
            res.voiceCallout!!.spokenText.contains("degrees per second", ignoreCase = true),
        )

        // Reverting a suppressed/failed TTS callout allows the same curve to be spoken on the next tick
        engine.revertAnnouncement(res.voiceCallout!!)
        val retryRes = engine.evaluate(
            driverPos = origin,
            driverBearingDeg = 0.0,
            speedMps = 22.0,
            routeAheadPoints = null,
            corridorSegments = listOf(mainSeg, sideA, sideB),
            corridorSigns = signs,
            settings = settings,
            unitMetric = false,
            dataSourceLabel = "Offline · Hocking Hills",
            nowMs = 1_500L,
        )
        assertNotNull("Reverted callout should re-fire on next evaluation", retryRes.voiceCallout)

        // While still approaching the already-spoken first curve, Co-Pilot MUST stay silent
        // and NOT prematurely call out the Stop Sign or subsequent road features ahead!
        val midApproachPos = mainPts[4] // ~48 m along road; Left curve is still ahead (~96 m)
        val silentRes = engine.evaluate(
            driverPos = midApproachPos,
            driverBearingDeg = 0.0,
            speedMps = 22.0,
            routeAheadPoints = null,
            corridorSegments = listOf(mainSeg, sideA, sideB),
            corridorSigns = signs,
            settings = settings,
            unitMetric = false,
            dataSourceLabel = "Offline · Hocking Hills",
            nowMs = 3_000L,
        )
        assertNull("Co-Pilot must stay silent while approaching already-called turn (never read entire road)", silentRes.voiceCallout)

        // Once the driver exits the Left curve (indices 12..22), the Stop Sign at index 28 becomes callouts[0] and fires cleanly
        val pastCurvePos = mainPts[22]
        val pastCurveBearing = mainPts[22].bearingDegreesTo(mainPts[23])
        val nextFeatureRes = engine.evaluate(
            driverPos = pastCurvePos,
            driverBearingDeg = pastCurveBearing,
            speedMps = 22.0,
            routeAheadPoints = null,
            corridorSegments = listOf(mainSeg, sideA, sideB),
            corridorSigns = signs,
            settings = settings,
            unitMetric = false,
            dataSourceLabel = "Offline · Hocking Hills",
            nowMs = 7_000L,
        )
        assertNotNull("After exiting first curve, the Stop Sign ahead should be called", nextFeatureRes.voiceCallout)
        assertTrue(
            "Expected Stop Sign callout after exiting first curve, got: ${nextFeatureRes.voiceCallout!!.spokenText}",
            nextFeatureRes.voiceCallout!!.spokenText.contains("Stop Sign", ignoreCase = true),
        )
    }

    @Test
    fun navigationAndRallySettings_roundTripAndRemainBackwardCompatible() {
        val legacy = SettingsCodec.parse("""{"schemaVersion":1,"activeProfileId":"default"}""").getOrThrow()
        assertEquals(DrivingMode.RADAR_ONLY, legacy.navigation.drivingMode)
        assertTrue(legacy.navigation.carPlayHudBridgeEnabled)
        assertFalse(legacy.rally.enabled)

        val custom = OpenRadarSettings(
            navigation = NavigationSettings(
                drivingMode = DrivingMode.NAV_AND_RALLY,
                voiceGuidanceEnabled = true,
                carPlayHudBridgeEnabled = true,
                autoNaviBroadcastEnabled = true,
                osrmBaseUrl = "https://osrm.example.com",
            ),
            rally = RallyCopilotSettings(
                enabled = true,
                speakTurnRateDegPerSec = true,
                callStopSigns = true,
                callIntersections = true,
                lookaheadSeconds = 9.0f,
                maxCalloutGrade = 4,
            ),
        )
        val parsed = SettingsCodec.parse(SettingsCodec.encode(custom)).getOrThrow()
        assertEquals(DrivingMode.NAV_AND_RALLY, parsed.navigation.drivingMode)
        assertEquals("https://osrm.example.com", parsed.navigation.osrmBaseUrl)
        assertTrue(parsed.rally.enabled)
        assertEquals(4, parsed.rally.maxCalloutGrade)
        assertEquals(9.0f, parsed.rally.lookaheadSeconds, 0.01f)
    }

    @Test
    fun rallyTurnArrows_classifyAnglesAndRecolorByCurrentSpeedVsEntrySpeed() {
        val curve = com.openradar.core.engine.rally.RallyCallout(
            id = "c1",
            category = RallyCalloutCategory.CURVE,
            position = GeoPoint(39.5, -82.5),
            distanceMeters = 120.0,
            badgeCode = "L2",
            title = "Left 2",
            direction = RallyTurnDirection.LEFT,
            grade = 2,
            sweepAngleDeg = 88.0,
            advisorySpeedMph = 35,
            entryBearingDeg = 42.5,
        )

        assertEquals(RallyTurnAngleBucket.SHARP, RallyPacenoteEngine.classifyTurnAngleBucket(curve))
        assertEquals(RallyTurnAngleBucket.GENTLE, RallyPacenoteEngine.classifyTurnAngleBucket(curve.copy(grade = 5, sweepAngleDeg = 24.0)))
        assertEquals(RallyTurnAngleBucket.MODERATE, RallyPacenoteEngine.classifyTurnAngleBucket(curve.copy(grade = 4, sweepAngleDeg = 52.0)))
        assertEquals(RallyTurnAngleBucket.ACUTE, RallyPacenoteEngine.classifyTurnAngleBucket(curve.copy(grade = 1, sweepAngleDeg = 122.0)))
        assertEquals(RallyTurnAngleBucket.HAIRPIN, RallyPacenoteEngine.classifyTurnAngleBucket(curve.copy(grade = 0, sweepAngleDeg = 165.0)))

        // Speed vs 35 mph target entry speed across all 5 thermal tiers
        assertEquals(RallyTurnSpeedTier.SAFE, RallyPacenoteEngine.evaluateTurnSpeedTier(28.0, curve))
        assertEquals(RallyTurnSpeedTier.OPTIMAL, RallyPacenoteEngine.evaluateTurnSpeedTier(35.0, curve))
        assertEquals(RallyTurnSpeedTier.CAUTION, RallyPacenoteEngine.evaluateTurnSpeedTier(43.0, curve))
        assertEquals(RallyTurnSpeedTier.HOT, RallyPacenoteEngine.evaluateTurnSpeedTier(51.0, curve))
        assertEquals(RallyTurnSpeedTier.CRITICAL, RallyPacenoteEngine.evaluateTurnSpeedTier(62.0, curve))

        // GeoJSON emits pure arrow icon + approach bearing (no text badge)
        val geoSafe = HudGeoJsonBuilder.buildRallyCalloutsGeoJson(listOf(curve), currentSpeedMph = 25.0)
        assertTrue(geoSafe.contains("\"icon\":\"rally_arrow_L_85_SAFE\""))
        assertTrue(geoSafe.contains("\"bearing\":42.5"))
        assertFalse(geoSafe.contains("\"badge\""))

        val geoHot = HudGeoJsonBuilder.buildRallyCalloutsGeoJson(listOf(curve), currentSpeedMph = 60.0)
        assertTrue(geoHot.contains("\"icon\":\"rally_arrow_L_85_CRITICAL\""))
    }
}

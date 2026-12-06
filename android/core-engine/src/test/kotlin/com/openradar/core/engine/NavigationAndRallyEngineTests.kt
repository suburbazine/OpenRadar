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

        // Voice callout should fire concisely (direction + sharpness, no degrees/distance; speed only because 49 mph > 0.40g entry speed)
        assertNotNull("Expected co-driver voice callout", res.voiceCallout)
        val firstSpoken = res.voiceCallout!!.spokenText
        assertTrue("Expected Left curve callout, got: $firstSpoken", firstSpoken.startsWith("Left "))
        assertFalse("Must never speak degrees per second: $firstSpoken", firstSpoken.contains("degrees", ignoreCase = true))
        assertFalse("Must not add 'Caution,' prefix on curves: $firstSpoken", firstSpoken.contains("Caution", ignoreCase = true))
        assertFalse("Must not add distance chatter on curves: $firstSpoken", firstSpoken.contains("feet", ignoreCase = true))
        assertTrue("Approaching at ~49 mph above 0.40g entry speed should warn 'slow to': $firstSpoken", firstSpoken.contains("slow to ", ignoreCase = true))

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

    @Test
    fun rallyPacenoteEngine_longOsmEdgeAccurateTurnInDistancesAndNoFarEarlyCalls() {
        val origin = GeoPoint(39.4614, -82.5356)
        // Single 400 m straight OSM edge (far > old 60 m midpoint cutoff) into a 90 deg Left curve (R = 50 m)
        val turnIn = origin.offsetBy(400.0, 0.0)
        val pts = ArrayList<GeoPoint>()
        pts.add(origin)
        pts.add(turnIn)
        var cur = turnIn
        var hdg = 0.0
        // 10 steps of ~7.85 m, turning -9 deg/step => 90 deg left arc with R = 50 m
        for (k in 1..10) {
            hdg = (hdg - 9.0 + 360.0) % 360.0
            cur = cur.offsetBy(7.85, hdg)
            pts.add(cur)
        }
        // Exit straight 200 m west
        pts.add(cur.offsetBy(200.0, hdg))
        val roadSeg = RallyRoadSegment(id = 101L, name = "Rural SR-56", highway = "secondary", points = pts)

        val engine = RallyPacenoteEngine()
        val legacySettings = RallyCopilotSettings(
            enabled = true,
            voiceCalloutsEnabled = true,
            speakTurnRateDegPerSec = false,
            lookaheadSeconds = 7.5f, // Legacy saved value must still respect severity ceiling
            maxCalloutGrade = 5,
        )

        // 1. Driver 100 m along the 400 m edge -> true distance to turn-in = 300 m
        val pos300mOut = origin.offsetBy(100.0, 0.0)
        val farRes = engine.evaluate(
            driverPos = pos300mOut,
            driverBearingDeg = 0.0,
            speedMps = 31.3, // 70 mph
            routeAheadPoints = null,
            corridorSegments = listOf(roadSeg),
            corridorSigns = emptyList(),
            settings = legacySettings,
            unitMetric = false,
            dataSourceLabel = "Offline",
            nowMs = 1_000L,
        )
        val farCurve = farRes.state.upcomingCallouts.firstOrNull { it.category == RallyCalloutCategory.CURVE }
        assertNotNull("Must stay locked on 400 m straight OSM edge", farCurve)
        assertEquals("True turn-in distance at 300 m should not be smeared early", 300.0, farCurve!!.distanceMeters, 12.0)
        assertNull("Must NOT call corner 300 m (~984 ft) away even at 70 mph", farRes.voiceCallout)

        // 2. Driver 300 m along edge -> true distance to turn-in = 100 m (~328 ft) at 55 mph with default 4.5s lead
        val defaultSettings = RallyCopilotSettings(
            enabled = true,
            voiceCalloutsEnabled = true,
            speakTurnRateDegPerSec = false,
            maxCalloutGrade = 5,
        )
        val pos100mOut = origin.offsetBy(300.0, 0.0)
        val callRes = engine.evaluate(
            driverPos = pos100mOut,
            driverBearingDeg = 0.0,
            speedMps = 24.6, // 55 mph
            routeAheadPoints = null,
            corridorSegments = listOf(roadSeg),
            corridorSigns = emptyList(),
            settings = defaultSettings,
            unitMetric = false,
            dataSourceLabel = "Offline",
            nowMs = 5_000L,
        )
        val midCurve = callRes.state.upcomingCallouts.firstOrNull { it.category == RallyCalloutCategory.CURVE }
        assertNotNull(midCurve)
        assertEquals(100.0, midCurve!!.distanceMeters, 12.0)
        assertNotNull("Expected callout inside 55 mph lead window (~111 m)", callRes.voiceCallout)
        assertTrue(
            "Expected concise Left curve + overspeed warning at 55 mph, got: ${callRes.voiceCallout!!.spokenText}",
            callRes.voiceCallout!!.spokenText.startsWith("Left ") &&
                callRes.voiceCallout!!.spokenText.contains("slow to ") &&
                !callRes.voiceCallout!!.spokenText.contains("feet") &&
                !callRes.voiceCallout!!.spokenText.contains("degrees"),
        )

        // 3. Close call at 45 m (~148 ft) at 25 mph (below corner entry speed) -> concise direction + sharpness ONLY
        val closeEngine = RallyPacenoteEngine()
        val pos45mOut = origin.offsetBy(355.0, 0.0)
        val closeRes = closeEngine.evaluate(
            driverPos = pos45mOut,
            driverBearingDeg = 0.0,
            speedMps = 11.2, // 25 mph
            routeAheadPoints = null,
            corridorSegments = listOf(roadSeg),
            corridorSigns = emptyList(),
            settings = defaultSettings,
            unitMetric = false,
            dataSourceLabel = "Offline",
            nowMs = 10_000L,
        )
        val closeCurve = closeRes.state.upcomingCallouts.firstOrNull { it.category == RallyCalloutCategory.CURVE }
        assertNotNull(closeCurve)
        assertEquals("Close call turn-in distance must match ~45 m", 45.0, closeCurve!!.distanceMeters, 10.0)
        assertNotNull(closeRes.voiceCallout)
        assertTrue(
            "Expected concise turn callout with NO speed when under entry speed, got: ${closeRes.voiceCallout!!.spokenText}",
            closeRes.voiceCallout!!.spokenText.startsWith("Left ") &&
                !closeRes.voiceCallout!!.spokenText.contains("slow to") &&
                !closeRes.voiceCallout!!.spokenText.contains("feet") &&
                !closeRes.voiceCallout!!.spokenText.contains("degrees"),
        )

        // 4. Very close call at 22 m (~72 ft) -> geometric distance accurate & concise callout
        val veryCloseEngine = RallyPacenoteEngine()
        val pos22mOut = origin.offsetBy(378.0, 0.0)
        val veryCloseRes = veryCloseEngine.evaluate(
            driverPos = pos22mOut,
            driverBearingDeg = 0.0,
            speedMps = 8.9, // 20 mph
            routeAheadPoints = null,
            corridorSegments = listOf(roadSeg),
            corridorSigns = emptyList(),
            settings = defaultSettings,
            unitMetric = false,
            dataSourceLabel = "Offline",
            nowMs = 12_000L,
        )
        val veryCloseCurve = veryCloseRes.state.upcomingCallouts.firstOrNull { it.category == RallyCalloutCategory.CURVE }
        assertNotNull(veryCloseCurve)
        assertEquals("Very close turn-in distance must match ~22 m", 22.0, veryCloseCurve!!.distanceMeters, 8.0)
        assertNotNull(veryCloseRes.voiceCallout)
        assertTrue(
            "Expected concise Left curve callout at 20 mph, got: ${veryCloseRes.voiceCallout!!.spokenText}",
            veryCloseRes.voiceCallout!!.spokenText.startsWith("Left ") &&
                !veryCloseRes.voiceCallout!!.spokenText.contains("slow to") &&
                !veryCloseRes.voiceCallout!!.spokenText.contains("feet"),
        )
    }

    @Test
    fun rallyPacenoteEngine_trimPolylineFromDriverNeverSkipsCornerVertexPastMidpoint() {
        val a = GeoPoint(39.9600, -83.0000)
        val b = a.offsetBy(200.0, 0.0) // 200 m north
        val c = b.offsetBy(200.0, 90.0) // 200 m east
        val driver = a.offsetBy(150.0, 0.0) // 75% along A->B (closer to B than A)

        val trimmed = RallyPacenoteEngine.trimPolylineFromDriver(
            driverPos = driver,
            pts = listOf(a, b, c),
            maxMeters = 500.0,
            driverBearingDeg = 0.0,
        )
        assertEquals("Expected projected start, preserved corner B, and endpoint C", 3, trimmed.size)
        assertEquals("First point should be projected on segment at driver", 0.0, trimmed[0].distanceMetersTo(driver), 1.5)
        assertEquals("Corner vertex B must NOT be skipped", 0.0, trimmed[1].distanceMetersTo(b), 1.5)
        assertEquals("Distance to corner B must be exact ~50 m", 50.0, trimmed[0].distanceMetersTo(trimmed[1]), 1.5)
    }

    @Test
    fun rallyPacenoteEngine_gentleCurveWaitsForTighterLeadWindowAndSpokenDistanceIsPrecise() {
        // Gentle Grade 5 sweeper (R ~ 230 m) 135 m ahead: must NOT fire at 135 m even at 65 mph with 7.5s setting
        val origin = GeoPoint(39.4614, -82.5356)
        val pts = ArrayList<GeoPoint>()
        var cur = origin
        var hdg = 0.0
        pts.add(cur)
        val turnIn = origin.offsetBy(135.0, 0.0)
        pts.add(turnIn)
        cur = turnIn
        // 15 steps of 10 m, +2.5 deg/step => 37.5 deg right sweep, R ~ 229 m (Grade 5)
        for (k in 1..15) {
            hdg = (hdg + 2.5) % 360.0
            cur = cur.offsetBy(10.0, hdg)
            pts.add(cur)
        }
        pts.add(cur.offsetBy(150.0, hdg))
        val seg = RallyRoadSegment(id = 202L, name = "Sweeper Rd", points = pts)

        val engine = RallyPacenoteEngine()
        val settings = RallyCopilotSettings(enabled = true, voiceCalloutsEnabled = true, lookaheadSeconds = 7.5f, maxCalloutGrade = 5)
        val farGentle = engine.evaluate(
            driverPos = origin,
            driverBearingDeg = 0.0,
            speedMps = 29.0, // 65 mph
            routeAheadPoints = null,
            corridorSegments = listOf(seg),
            corridorSigns = emptyList(),
            settings = settings,
            unitMetric = false,
            dataSourceLabel = "Offline",
            nowMs = 1_000L,
        )
        assertNull("Gentle Grade 5 sweeper at 135 m must wait until <= 110 m ceiling", farGentle.voiceCallout)

        // Advance 45 m -> now ~90 m ahead -> fires cleanly
        val inRangeGentle = engine.evaluate(
            driverPos = origin.offsetBy(45.0, 0.0),
            driverBearingDeg = 0.0,
            speedMps = 29.0,
            routeAheadPoints = null,
            corridorSegments = listOf(seg),
            corridorSigns = emptyList(),
            settings = settings,
            unitMetric = false,
            dataSourceLabel = "Offline",
            nowMs = 3_000L,
        )
        assertNotNull("Gentle Grade 5 sweeper inside 110 m window should fire", inRangeGentle.voiceCallout)

        // High-precision spoken distance formatter checks (Imperial & Metric)
        assertEquals("now", RallyPacenoteEngine.formatRallySpokenDistance(10.0, metric = false))
        assertEquals("50 feet", RallyPacenoteEngine.formatRallySpokenDistance(16.0, metric = false))
        assertEquals("75 feet", RallyPacenoteEngine.formatRallySpokenDistance(23.0, metric = false))
        assertEquals("125 feet", RallyPacenoteEngine.formatRallySpokenDistance(38.0, metric = false))
        assertEquals("150 feet", RallyPacenoteEngine.formatRallySpokenDistance(45.0, metric = false))
        assertEquals("300 feet", RallyPacenoteEngine.formatRallySpokenDistance(91.0, metric = false))
        assertEquals("0.2 miles", RallyPacenoteEngine.formatRallySpokenDistance(360.0, metric = false))
        assertEquals("a quarter mile", RallyPacenoteEngine.formatRallySpokenDistance(402.0, metric = false))
        assertEquals("0.4 miles", RallyPacenoteEngine.formatRallySpokenDistance(580.0, metric = false))

        assertEquals("now", RallyPacenoteEngine.formatRallySpokenDistance(10.0, metric = true))
        assertEquals("20 meters", RallyPacenoteEngine.formatRallySpokenDistance(21.0, metric = true))
        assertEquals("60 meters", RallyPacenoteEngine.formatRallySpokenDistance(58.0, metric = true))
        assertEquals("150 meters", RallyPacenoteEngine.formatRallySpokenDistance(150.0, metric = true))
        assertEquals("1 kilometer", RallyPacenoteEngine.formatRallySpokenDistance(1_000.0, metric = true))
    }

    @Test
    fun rallyPacenoteEngine_conciseSpeechOverspeedOnlyAndMaxLateralG110() {
        val origin = GeoPoint(39.4614, -82.5356)
        val turnIn = origin.offsetBy(200.0, 0.0)
        val pts = ArrayList<GeoPoint>()
        pts.add(origin)
        pts.add(turnIn)
        var cur = turnIn
        var hdg = 0.0
        // 10 steps of ~7.85 m, turning -9 deg/step => 90 deg left arc with R ~ 50 m (Grade 2 Left)
        for (k in 1..10) {
            hdg = (hdg - 9.0 + 360.0) % 360.0
            cur = cur.offsetBy(7.85, hdg)
            pts.add(cur)
        }
        pts.add(cur.offsetBy(180.0, hdg))
        val roadSeg = RallyRoadSegment(id = 303L, name = "Track Ridge Rd", highway = "secondary", points = pts)

        val settings110g = RallyCopilotSettings(
            enabled = true,
            voiceCalloutsEnabled = true,
            speakTurnRateDegPerSec = true, // Even if legacy JSON had true, must NEVER speak degrees
            speakAdvisorySpeed = true,
            targetLateralG = 1.10f,
            maxCalloutGrade = 5,
        )

        // At R ~ 50 m and 1.10g, entry speed = sqrt(1.10 * 9.81 * 50) * 2.23694 ~= 52 mph (far above old 0.65g clamp of ~40 mph!)
        val okEngine = RallyPacenoteEngine()
        val okRes = okEngine.evaluate(
            driverPos = origin.offsetBy(110.0, 0.0), // ~90 m before turn-in
            driverBearingDeg = 0.0,
            speedMps = 20.1, // ~45 mph -> under 1.10g target (~52 mph)
            routeAheadPoints = null,
            corridorSegments = listOf(roadSeg),
            corridorSigns = emptyList(),
            settings = settings110g,
            unitMetric = false,
            dataSourceLabel = "Offline",
            nowMs = 1_000L,
        )
        val curve = okRes.state.upcomingCallouts.firstOrNull { it.category == RallyCalloutCategory.CURVE }
        assertNotNull(curve)
        val advMph = curve!!.advisorySpeedMph!!
        assertTrue("Expected 1.10g entry speed >= 48 mph (not capped at 0.65g ~40 mph), got $advMph", advMph >= 48)
        assertNotNull(okRes.voiceCallout)
        assertEquals(
            "Under target speed must speak ONLY direction + sharpness",
            RallyPacenoteEngine.formatSpokenCurvePhrase(curve),
            okRes.voiceCallout!!.spokenText,
        )

        // Now approach the same 1.10g corner at 68 mph -> well above ~52 mph target -> MUST speak 'slow to <adv>'
        val fastEngine = RallyPacenoteEngine()
        val fastRes = fastEngine.evaluate(
            driverPos = origin.offsetBy(110.0, 0.0),
            driverBearingDeg = 0.0,
            speedMps = 30.4, // ~68 mph
            routeAheadPoints = null,
            corridorSegments = listOf(roadSeg),
            corridorSigns = emptyList(),
            settings = settings110g,
            unitMetric = false,
            dataSourceLabel = "Offline",
            nowMs = 2_000L,
        )
        assertNotNull(fastRes.voiceCallout)
        assertEquals(
            "Exceeding 1.10g corner speed must append concise 'slow to' warning",
            "${RallyPacenoteEngine.formatSpokenCurvePhrase(curve)}, slow to $advMph",
            fastRes.voiceCallout!!.spokenText,
        )
        assertFalse(fastRes.voiceCallout!!.spokenText.contains("degrees", ignoreCase = true))
        assertFalse(fastRes.voiceCallout!!.spokenText.contains("feet", ignoreCase = true))

        // Crisp comma pause before modifiers prevents TTS from slurring "three tightens" into "tidems"
        assertEquals(
            "Left 3, tightens",
            RallyPacenoteEngine.formatSpokenCurvePhrase(
                curve.copy(grade = 3, title = "Left 3 Tightens", modifier = RallyCurveModifier.TIGHTENS),
            ),
        )
        assertEquals(
            "Right 2, opens",
            RallyPacenoteEngine.formatSpokenCurvePhrase(
                curve.copy(direction = RallyTurnDirection.RIGHT, grade = 2, title = "Right 2 Opens", modifier = RallyCurveModifier.OPENS),
            ),
        )
        assertEquals(
            "Hairpin Left",
            RallyPacenoteEngine.formatSpokenCurvePhrase(
                curve.copy(grade = 0, title = "Hairpin Left", modifier = RallyCurveModifier.NONE),
            ),
        )
    }
}

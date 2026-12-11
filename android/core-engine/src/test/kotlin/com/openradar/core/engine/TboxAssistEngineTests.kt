package com.openradar.core.engine

import com.openradar.core.engine.ar.CommaArSettings
import com.openradar.core.engine.ar.EfficientDetRawDecoder
import com.openradar.core.engine.ar.EmergencyStrobeDetector
import com.openradar.core.engine.ar.SpeedLimitSignOcrParser
import com.openradar.core.engine.ar.SpeedSignTemporalFilter
import com.openradar.core.engine.ar.TboxTacticalSynthesizer
import com.openradar.core.engine.ar.TboxVisionSnapshot
import com.openradar.core.engine.ar.TrafficLightColorClassifier
import com.openradar.core.engine.ar.TrafficLightState
import com.openradar.core.engine.ar.TrafficLightTemporalFilter
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavRoute
import com.openradar.core.engine.navigation.RouteTrafficInterval
import com.openradar.core.engine.navigation.RouteTrafficSpeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TboxAssistEngineTests {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun makeTrafficLightBox(litZone: TrafficLightState): IntArray {
        val w = 30
        val h = 60
        val pixels = IntArray(w * h) { rgb(18, 18, 22) } // Dark housing
        val (cy, col) = when (litZone) {
            TrafficLightState.RED -> 12 to rgb(250, 30, 25)
            TrafficLightState.YELLOW -> 30 to rgb(252, 200, 20)
            TrafficLightState.GREEN -> 48 to rgb(20, 245, 130)
            TrafficLightState.NONE -> -1 to rgb(20, 20, 20)
        }
        if (cy > 0) {
            for (y in (cy - 5)..(cy + 5)) {
                for (x in 10..20) {
                    pixels[y * w + x] = col
                }
            }
        }
        return pixels
    }

    @Test
    fun trafficLightClassifier_accuratelyDistinguishesRedYellowGreenAndDark() {
        val (rState, rConf) = TrafficLightColorClassifier.classifyArgb(makeTrafficLightBox(TrafficLightState.RED), 30, 60, 0f, 0f, 1f, 1f)
        assertEquals(TrafficLightState.RED, rState)
        assertTrue(rConf > 0.6f)

        val (yState, yConf) = TrafficLightColorClassifier.classifyArgb(makeTrafficLightBox(TrafficLightState.YELLOW), 30, 60, 0f, 0f, 1f, 1f)
        assertEquals(TrafficLightState.YELLOW, yState)
        assertTrue(yConf > 0.6f)

        val (gState, gConf) = TrafficLightColorClassifier.classifyArgb(makeTrafficLightBox(TrafficLightState.GREEN), 30, 60, 0f, 0f, 1f, 1f)
        assertEquals(TrafficLightState.GREEN, gState)
        assertTrue(gConf > 0.6f)

        val (nState, _) = TrafficLightColorClassifier.classifyArgb(makeTrafficLightBox(TrafficLightState.NONE), 30, 60, 0f, 0f, 1f, 1f)
        assertEquals(TrafficLightState.NONE, nState)
    }

    @Test
    fun trafficLightTemporalFilter_firesGreenLightGoOnceWhenStoppedRedTurnsGreen() {
        val filter = TrafficLightTemporalFilter()
        // 2 frames of RED while stopped
        filter.update(TrafficLightState.RED, 0.85f, vEgoMps = 0.0, nowMs = 1_000L)
        val r2 = filter.update(TrafficLightState.RED, 0.85f, vEgoMps = 0.0, nowMs = 1_200L)
        assertEquals(TrafficLightState.RED, r2.state)
        assertFalse(r2.greenLightGoEvent)

        // Transitions to GREEN -> debounced 2 frames -> fires greenLightGoEvent ONCE
        val g1 = filter.update(TrafficLightState.GREEN, 0.88f, vEgoMps = 0.0, nowMs = 1_400L)
        assertFalse("1st green frame debounced", g1.greenLightGoEvent)
        val g2 = filter.update(TrafficLightState.GREEN, 0.88f, vEgoMps = 0.0, nowMs = 1_600L)
        assertEquals(TrafficLightState.GREEN, g2.state)
        assertTrue("2nd green frame after stopped RED must fire greenLightGoEvent", g2.greenLightGoEvent)

        // Next green frame does NOT re-fire
        val g3 = filter.update(TrafficLightState.GREEN, 0.88f, vEgoMps = 0.0, nowMs = 1_800L)
        assertFalse("greenLightGoEvent must be one-shot", g3.greenLightGoEvent)
    }

    @Test
    fun emergencyStrobeDetector_catchesAlternatingRedBlueStrobesAndRejectsSteadyTailLights() {
        val detector = EmergencyStrobeDetector()
        val w = 160
        val h = 120

        fun frameWithLightbar(color: Int): IntArray {
            val px = IntArray(w * h) { rgb(30, 35, 42) }
            // Paint a bright strobe cluster inside horizon band (y=42..56, x=72..88)
            for (y in 42..56) {
                for (x in 72..88) {
                    px[y * w + x] = color
                }
            }
            return px
        }

        // Steady red tail lights across 5 frames -> MUST NOT trigger emergency vehicle
        for (i in 0 until 5) {
            val res = detector.analyzeArgb(frameWithLightbar(rgb(235, 25, 25)), w, h, nowMs = 1_000L + i * 200L)
            assertFalse("Steady red tail lights must never trigger emergency strobe", res.emergencyVehicle)
        }

        // Alternating RED <-> BLUE lightbar across frames -> MUST trigger emergencyVehicle!
        var triggered = false
        for (i in 0 until 5) {
            val col = if (i % 2 == 0) rgb(25, 80, 255) else rgb(250, 20, 25)
            val res = detector.analyzeArgb(frameWithLightbar(col), w, h, nowMs = 3_000L + i * 200L)
            if (res.emergencyVehicle) {
                triggered = true
                assertNotNull(res.emergencyBox)
                assertTrue(res.emergencyConf >= 0.55f)
                break
            }
        }
        assertTrue("Alternating red/blue strobe must trigger emergencyVehicle", triggered)
    }

    @Test
    fun speedLimitSignOcrParser_parsesStandardAndWorkZoneSigns_rejectsRouteAndMinimumSigns() {
        val std = SpeedLimitSignOcrParser.parse(listOf("SPEED LIMIT 55"))
        assertNotNull(std)
        assertEquals(55, std!!.speedMph)
        assertFalse(std.isWorkZone)

        val wz = SpeedLimitSignOcrParser.parse(listOf("WORK ZONE", "SPEED LIMIT", "45"))
        assertNotNull(wz)
        assertEquals(45, wz!!.speedMph)
        assertTrue(wz.isWorkZone)

        assertNull("Minimum speed sign must be ignored", SpeedLimitSignOcrParser.parse(listOf("MINIMUM SPEED 40")))
        assertNull("Truck speed sign must be ignored", SpeedLimitSignOcrParser.parse(listOf("TRUCKS SPEED LIMIT 55")))
        assertNull("Interstate shield must be ignored", SpeedLimitSignOcrParser.parse(listOf("INTERSTATE 55")))
        assertNull("Exit sign must be ignored", SpeedLimitSignOcrParser.parse(listOf("EXIT 45")))

        val filter = SpeedSignTemporalFilter()
        val confirmed = filter.update(std, nowMs = 1_000L)
        assertNotNull(confirmed)
        assertEquals(55, confirmed!!.speedMph)
    }

    @Test
    fun tacticalSynthesizer_capsSpeedOnPoliceTrafficAndWorkZone_neverBelowSafetyFloor() {
        val origin = GeoPoint(30.50, -90.50)
        val jamPt = origin.offsetBy(400.0, 0.0)
        val endPt = origin.offsetBy(1_500.0, 0.0)
        val pose = KinematicPose(
            position = origin,
            speedMps = 33.5,
            bearingDeg = 0.0,
            accuracyM = 2.0,
            frameNanos = 1_000_000L,
            source = GpsSourceKind.RACEBOX_BLE,
            health = GpsHealthState.RACEBOX_LOCK,
            updateRateHz = 25.0,
        )

        val police = MapThreat(
            id = "cs_p1",
            kind = ThreatKind.POLICE,
            severity = ThreatSeverity.HIGH,
            position = origin.offsetBy(800.0, 0.0),
            title = "Police Ahead",
            distanceMeters = 800.0,
            inPathOfTravel = true,
        )
        val state = EngineState(
            pose = pose,
            activeThreats = listOf(police),
            postedSpeedLimitMps = 70.0 * TboxTacticalSynthesizer.MPH_TO_MPS,
        )
        val nav = ActiveNavigationState(
            route = NavRoute(
                id = "test_route",
                destination = endPt,
                destinationName = "Dest",
                geometry = listOf(origin, jamPt, endPt),
                steps = emptyList(),
                totalDistanceMeters = 1_500.0,
                totalDurationSeconds = 120.0,
                trafficIntervals = listOf(RouteTrafficInterval(1, 2, RouteTrafficSpeed.TRAFFIC_JAM)),
            ),
        )

        val adv = TboxTacticalSynthesizer.synthesize(
            engineState = state,
            navigationState = nav,
            vision = TboxVisionSnapshot(workZone = true, signSpeedLimitMph = 55, signWorkZone = true, signConf = 0.90f),
            settings = CommaArSettings(),
            heavyRainDetected = true,
        )
        assertTrue(adv.enforcementThreat)
        assertTrue(adv.trafficJamAhead)
        assertTrue(adv.heavyRain)
        // Traffic jam cap (45 mph) is lowest and safely above the 15 mph floor!
        assertEquals(45.0 * TboxTacticalSynthesizer.MPH_TO_MPS, adv.recommendedSpeedCapMps, 0.05)
        assertTrue(adv.recommendedSpeedCapMps >= TboxTacticalSynthesizer.MIN_SAFE_CAP_MPS)
        assertEquals(0.30, adv.recommendedHeadwayAddSec, 0.01)
    }

    @Test
    fun efficientDetRawDecoder_generatesExact19206AnchorsAndAppliesClassAwareNms() {
        val anchors = EfficientDetRawDecoder.buildLite0Anchors()
        assertEquals(EfficientDetRawDecoder.LITE0_NUM_ANCHORS * 4, anchors.size)
        // Verify first anchor (stride 8, cell 0,0, ar 1.0)
        assertEquals(0.0125f, anchors[0], 1e-5f)
        assertEquals(0.0125f, anchors[1], 1e-5f)
        assertEquals(0.075f, anchors[2], 1e-5f)
        assertEquals(0.075f, anchors[3], 1e-5f)
        // Verify last anchor (stride 128, cell 2,2, oct 2, ar 0.5)
        val lastBase = (EfficientDetRawDecoder.LITE0_NUM_ANCHORS - 1) * 4
        assertEquals(0.833333f, anchors[lastBase], 1e-4f)
        assertEquals(0.833333f, anchors[lastBase + 1], 1e-4f)
        assertEquals(1.122462f, anchors[lastBase + 2], 1e-4f)
        assertEquals(2.244924f, anchors[lastBase + 3], 1e-4f)

        // Simulate two overlapping traffic-light anchors + one distinct stop-sign anchor
        val numAnchors = 4
        val numClasses = 15
        val miniAnchors = floatArrayOf(
            0.50f, 0.25f, 0.10f, 0.20f, // a0
            0.51f, 0.25f, 0.10f, 0.20f, // a1 (overlaps a0 heavily -> should be suppressed by NMS)
            0.80f, 0.40f, 0.12f, 0.12f, // a2 (stop sign)
            0.20f, 0.50f, 0.10f, 0.10f, // a3 (low score -> ignored)
        )
        val scores = FloatArray(numAnchors * numClasses)
        scores[0 * numClasses + 9] = 0.88f  // a0 traffic light
        scores[1 * numClasses + 9] = 0.72f  // a1 duplicate traffic light
        scores[2 * numClasses + 12] = 0.79f // a2 stop sign
        scores[3 * numClasses + 0] = 0.15f  // a3 below threshold
        val boxes = FloatArray(numAnchors * 4) // zero deltas -> exact anchor boxes

        val dets = EfficientDetRawDecoder.decodeAndNms(
            scores = scores,
            boxes = boxes,
            anchors = miniAnchors,
            numAnchors = numAnchors,
            numClasses = numClasses,
            targetClasses = intArrayOf(0, 9, 12),
            scoreThreshold = 0.34f,
            iouThreshold = 0.45f,
        )
        assertEquals(2, dets.size)
        assertEquals(9, dets[0].classId)
        assertEquals(0.88f, dets[0].score, 1e-4f)
        assertEquals(0.45f, dets[0].x1, 1e-4f)
        assertEquals(0.15f, dets[0].y1, 1e-4f)
        assertEquals(12, dets[1].classId)
        assertEquals(0.79f, dets[1].score, 1e-4f)
    }
}

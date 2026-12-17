package com.openradar.core.engine

import com.openradar.core.engine.ar.ArCameraModel
import com.openradar.core.engine.ar.CommaArLane
import com.openradar.core.engine.ar.CommaArLead
import com.openradar.core.engine.ar.CommaArRadarTrack
import com.openradar.core.engine.ar.CommaArSettings
import com.openradar.core.engine.ar.CommaArTelemetry
import com.openradar.core.engine.ar.EfficientDetRawDecoder
import com.openradar.core.engine.ar.MultiEntityTracker
import com.openradar.core.engine.ar.PathIntersectKind
import com.openradar.core.engine.ar.RawEntityObservation
import com.openradar.core.engine.ar.TrackThreatLevel
import com.openradar.core.engine.ar.TrackedEntityKind
import com.openradar.core.engine.ar.VisionRoi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiEntityTrackerTest {

    private val camWidth = 1344
    private val camHeight = 760
    private val camHeightM = 1.22
    private val camera = ArCameraModel(
        camWidth = camWidth,
        camHeight = camHeight,
        focalPx = 567.0,
        rpyCalib = listOf(0.0, 0.02, -0.01),
    )

    private fun synthObs(
        kind: TrackedEntityKind,
        xFwdM: Double,
        yRightM: Double,
        conf: Float = 0.82f,
    ): RawEntityObservation {
        val leftPx = camera.projectToCameraPixel(xFwdM, yRightM - kind.halfWidthM, camHeightM)!!
        val rightPx = camera.projectToCameraPixel(xFwdM, yRightM + kind.halfWidthM, camHeightM)!!
        val topPx = camera.projectToCameraPixel(xFwdM, yRightM, camHeightM - 1.5)!!
        val x1 = (minOf(leftPx.u, rightPx.u) / camWidth).toFloat().coerceIn(0f, 1f)
        val x2 = (maxOf(leftPx.u, rightPx.u) / camWidth).toFloat().coerceIn(0f, 1f)
        val y2 = (((leftPx.v + rightPx.v) * 0.5) / camHeight).toFloat().coerceIn(0f, 1f)
        val y1 = (topPx.v / camHeight).toFloat().coerceIn(0f, (y2 - 0.02f).coerceAtLeast(0f))
        return RawEntityObservation(kind, conf, x1, y1, x2, y2)
    }

    @Test
    fun unprojectToRoadPlaneRoundTripsCalibratedCameraProjection() {
        val px = camera.projectToCameraPixel(24.0, -3.5, camHeightM)!!
        val unproj = camera.unprojectToRoadPlane(px.u, px.v, camHeightM)!!
        assertEquals(24.0, unproj.xFwd, 0.02)
        assertEquals(-3.5, unproj.yRight, 0.02)
    }

    @Test
    fun parallelAdjacentTrafficProducesCalmPathAndZeroFalseAlerts() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()
        val telemetry = CommaArTelemetry(camWidth = camWidth, camHeight = camHeight, focalPx = 567.0, camHeightM = camHeightM)

        var lastSnap = tracker.update(emptyList(), camera, telemetry, 25.0, settings, nowMs = 1_000L)
        for (frame in 1..6) {
            val tMs = 1_000L + frame * 200L
            // Car pacing smoothly in adjacent right lane (+3.6 m right, 22 m ahead)
            val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = 22.0, yRightM = 3.6))
            lastSnap = tracker.update(obs, camera, telemetry, vEgoMps = 25.0, settings = settings, nowMs = tMs)
        }

        assertEquals(1, lastSnap.confirmedCount)
        val ent = lastSnap.entities.single()
        assertEquals(TrackThreatLevel.CALM, ent.threatLevel)
        assertEquals(PathIntersectKind.NONE, ent.intersectKind)
        assertTrue(ent.predictedPathCarFrame.size >= 5)
        assertNull(lastSnap.activeAlert)
    }

    @Test
    fun adjacentLaneCutInTriggersCutInIntersectAlert() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings(leadAssistMinSpeedMph = 15)
        val telemetry = CommaArTelemetry(camWidth = camWidth, camHeight = camHeight, focalPx = 567.0, camHeightM = camHeightM)

        // Vehicle in left lane (y = -3.8 m) aggressively cutting right into ego lane at +2.0 m/s
        var alerted = false
        var lastKind = PathIntersectKind.NONE
        for (frame in 0..8) {
            val tSec = frame * 0.20
            val yNow = -3.8 + 2.0 * tSec
            val xNow = 18.0 - 1.5 * tSec
            val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = xNow, yRightM = yNow))
            val snap = tracker.update(obs, camera, telemetry, vEgoMps = 22.0, settings = settings, nowMs = 1_000L + (frame * 200L))
            snap.activeAlert?.let { a ->
                alerted = true
                lastKind = a.kind
                assertEquals("LEFT", a.lateralSide)
            }
        }
        assertTrue("Expected cut-in path intersect alert", alerted)
        assertEquals(PathIntersectKind.ADJACENT_CUT_IN, lastKind)
    }

    @Test
    fun crossTrafficAtIntersectionTriggersCrossTrafficAlert() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()
        val telemetry = CommaArTelemetry(camWidth = camWidth, camHeight = camHeight, focalPx = 567.0, camHeightM = camHeightM)

        var sawCross = false
        for (frame in 0..7) {
            val tSec = frame * 0.20
            val xNow = 28.0 - 10.0 * tSec
            val yNow = 9.0 - 5.5 * tSec // Crossing right-to-left across intersection
            val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = xNow, yRightM = yNow))
            val snap = tracker.update(obs, camera, telemetry, vEgoMps = 10.0, settings = settings, nowMs = 2_000L + frame * 200L)
            if (snap.activeAlert?.kind == PathIntersectKind.CROSS_TRAFFIC) {
                sawCross = true
                assertEquals("RIGHT", snap.activeAlert!!.lateralSide)
            }
        }
        assertTrue("Expected cross-traffic alert", sawCross)
    }

    @Test
    fun radarLeadAnchoringFusesExactDepthAndVelocity() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()
        val lead = CommaArLead(dRel = 26.5, yRel = 0.2, vRel = -3.4, prob = 0.96, radar = true)
        val telemetry = CommaArTelemetry(
            camWidth = camWidth,
            camHeight = camHeight,
            focalPx = 567.0,
            camHeightM = camHeightM,
            leads = listOf(lead),
        )

        var lastSnap = tracker.update(emptyList(), camera, telemetry, 20.0, settings, nowMs = 1_000L)
        for (frame in 1..4) {
            // Vision box slightly biased in depth (~29 m), radar says 26.5 m @ -3.4 m/s
            val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = 29.0, yRightM = -0.2))
            lastSnap = tracker.update(obs, camera, telemetry, 20.0, settings, nowMs = 1_000L + frame * 200L)
        }
        val ent = lastSnap.entities.singleOrNull()
        assertNotNull(ent)
        assertTrue(ent!!.radarAnchored)
        assertEquals(26.5, ent.xFwdM, 0.9)
        assertTrue("Expected negative closing vxRel anchored toward -3.4", ent.vxRelMps < -2.0)
    }

    @Test
    fun lowFpsThermalThrottleDoesNotStarveTracks() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()
        val telemetry = CommaArTelemetry(camWidth = camWidth, camHeight = camHeight, focalPx = 567.0, camHeightM = camHeightM)

        // Simulate 1.0 FPS CRITICAL thermal cadence (1,050 ms between frames) with a missed frame
        val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = 34.0, yRightM = 3.5, conf = 0.72f))
        val s1 = tracker.update(obs, camera, telemetry, vEgoMps = 30.0, settings = settings, nowMs = 10_000L)
        assertEquals(1, s1.entities.size)

        val s2 = tracker.update(obs, camera, telemetry, vEgoMps = 30.0, settings = settings, nowMs = 11_050L)
        assertEquals("High-confidence car should confirm by frame 2 at 1 FPS", 1, s2.confirmedCount)

        // Single missed frame at 1,050 ms should coast cleanly instead of getting pruned by 900 ms ceiling
        val s3 = tracker.update(emptyList(), camera, telemetry, vEgoMps = 30.0, settings = settings, nowMs = 12_100L)
        assertEquals("Track must survive 1 missed frame at 1 FPS cadence", 1, s3.confirmedCount)

        val s4 = tracker.update(obs, camera, telemetry, vEgoMps = 30.0, settings = settings, nowMs = 13_150L)
        assertEquals(1, s4.confirmedCount)
        assertEquals(s2.entities.single().trackId, s4.entities.single().trackId)
    }

    @Test
    fun decodeAndNmsWithStatsReportsPeakScoresAndNonFiniteOutputs() {
        val anchors = EfficientDetRawDecoder.buildLite0Anchors()
        val numAnchors = EfficientDetRawDecoder.LITE0_NUM_ANCHORS
        val numClasses = EfficientDetRawDecoder.LITE0_NUM_CLASSES
        val scores = FloatArray(numAnchors * numClasses)
        val boxes = FloatArray(numAnchors * 4)
        val targets = intArrayOf(2, 7)

        // All-zero outputs (broken NNAPI driver signature)
        val zeroStats = EfficientDetRawDecoder.decodeAndNmsWithStats(scores, boxes, anchors, numAnchors, numClasses, targets)
        assertTrue(zeroStats.detections.isEmpty())
        assertEquals(0f, zeroStats.maxTargetScore, 1e-6f)
        assertEquals(0f, zeroStats.maxAnyClassScore, 1e-6f)
        assertEquals(0, zeroStats.nonFiniteCount)

        // Non-target class signal (empty road background) + finite check
        scores[0 * numClasses + 50] = 0.14f
        val bgStats = EfficientDetRawDecoder.decodeAndNmsWithStats(scores, boxes, anchors, numAnchors, numClasses, targets)
        assertTrue(bgStats.detections.isEmpty())
        assertEquals(0.14f, bgStats.maxAnyClassScore, 1e-4f)

        // NaN output check
        scores[8 * numClasses + 2] = Float.NaN
        val nanStats = EfficientDetRawDecoder.decodeAndNmsWithStats(scores, boxes, anchors, numAnchors, numClasses, targets)
        assertTrue(nanStats.nonFiniteCount >= 1)
    }

    @Test
    fun wideVehicleMisclassifiedAsPedestrianIsRejectedWhileRealPedestrianTracks() {
        // 1. 2D visual aspect ratio & cross-class vehicle overlap filter
        val aspect16x10 = 800f / 480f
        // Dark SUV/minivan silhouette: 62x44 px on 800x480 screen (visualAspect = 1.41 > 0.92) -> REJECTED
        assertFalse(
            "Wide SUV silhouette must be rejected as pedestrian",
            EfficientDetRawDecoder.isPlausibleVulnerableUser(
                isPerson = true,
                x1 = 0.65f,
                y1 = 0.47f,
                x2 = 0.728f,
                y2 = 0.562f,
                sourceAspectRatio = aspect16x10,
                vehicleBoxes = emptyList(),
            ),
        )
        // Tall standing pedestrian: 26x76 px on 800x480 screen (visualAspect = 0.34) -> ACCEPTED
        assertTrue(
            "Tall standing pedestrian must pass aspect filter",
            EfficientDetRawDecoder.isPlausibleVulnerableUser(
                isPerson = true,
                x1 = 0.40f,
                y1 = 0.45f,
                x2 = 0.432f,
                y2 = 0.608f,
                sourceAspectRatio = aspect16x10,
                vehicleBoxes = emptyList(),
            ),
        )
        // Person box overlapping a detected car (e.g. driver inside vehicle) -> REJECTED
        val carBox = EfficientDetRawDecoder.DecodedDetection(classId = 2, score = 0.72f, x1 = 0.38f, y1 = 0.44f, x2 = 0.52f, y2 = 0.62f)
        assertFalse(
            "Person box inside/overlapping a car must be suppressed",
            EfficientDetRawDecoder.isPlausibleVulnerableUser(
                isPerson = true,
                x1 = 0.40f,
                y1 = 0.45f,
                x2 = 0.432f,
                y2 = 0.608f,
                sourceAspectRatio = aspect16x10,
                vehicleBoxes = listOf(carBox),
            ),
        )

        // 2. 3D calibrated physical-width filter inside MultiEntityTracker
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()
        val telemetry = CommaArTelemetry(camWidth = camWidth, camHeight = camHeight, focalPx = 567.0, camHeightM = camHeightM)

        // Synthesize a 2.0 m wide car box at 18 m, mislabelled as PEDESTRIAN -> rejected (> 1.45 m physical width)
        val carShapedObs = synthObs(TrackedEntityKind.CAR, xFwdM = 18.0, yRightM = 2.0, conf = 0.65f)
            .copy(kind = TrackedEntityKind.PEDESTRIAN)
        val snapRejected = tracker.update(listOf(carShapedObs), camera, telemetry, vEgoMps = 0.0, settings = settings, nowMs = 1_000L)
        assertEquals("Car-width box labelled PEDESTRIAN must be rejected by 3D width filter", 0, snapRejected.entities.size)

        // Real 0.55 m wide pedestrian at 18 m -> accepted and tracked cleanly
        val realPedObs = synthObs(TrackedEntityKind.PEDESTRIAN, xFwdM = 18.0, yRightM = 2.0, conf = 0.65f)
        val snapAccepted = tracker.update(listOf(realPedObs), camera, telemetry, vEgoMps = 0.0, settings = settings, nowMs = 1_200L)
        assertEquals("Real human-width pedestrian must be tracked", 1, snapAccepted.entities.size)
        assertEquals(TrackedEntityKind.PEDESTRIAN, snapAccepted.entities.single().kind)
    }

    @Test
    fun alternatingHorizonZoomConfirmsDistantVehicleAndPreservesOffCenterTrack() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()
        val telemetry = CommaArTelemetry(camWidth = camWidth, camHeight = camHeight, focalPx = 567.0, camHeightM = camHeightM)

        // Distant highway vehicle at 72 m ahead (low score 0.29, only detected on alternating HORIZON_ZOOM passes)
        val farCarObs = synthObs(TrackedEntityKind.CAR, xFwdM = 72.0, yRightM = 0.4, conf = 0.29f)
        // Close left-lane vehicle (cx ~0.18, genuinely outside HORIZON_ZOOM crop 0.22..0.78, only seen on FULL passes)
        val closeLeftObs = synthObs(TrackedEntityKind.CAR, xFwdM = 6.0, yRightM = -4.5, conf = 0.68f)

        // Frame 1 (FULL): sees close left car only
        tracker.update(listOf(closeLeftObs), camera, telemetry, vEgoMps = 32.0, settings = settings, activeRoi = VisionRoi.FULL, nowMs = 1_000L)
        // Frame 2 (ZOOM): sees distant 72 m car; close left car is outside zoom ROI so must not be penalized
        tracker.update(listOf(farCarObs), camera, telemetry, vEgoMps = 32.0, settings = settings, activeRoi = VisionRoi.HORIZON_ZOOM, nowMs = 1_250L)
        // Frame 3 (FULL): sees close left car (now confirmed!), misses distant car (coasts 1 frame)
        val s3 = tracker.update(listOf(closeLeftObs), camera, telemetry, vEgoMps = 32.0, settings = settings, activeRoi = VisionRoi.FULL, nowMs = 1_500L)
        assertEquals("Both close and distant tracks should stay alive across alternating passes", 2, s3.entities.size)
        // Frame 4 (ZOOM): sees distant car (age=2)
        tracker.update(listOf(farCarObs), camera, telemetry, vEgoMps = 32.0, settings = settings, activeRoi = VisionRoi.HORIZON_ZOOM, nowMs = 1_750L)
        // Frame 5 (FULL): sees close left car
        tracker.update(listOf(closeLeftObs), camera, telemetry, vEgoMps = 32.0, settings = settings, activeRoi = VisionRoi.FULL, nowMs = 2_000L)
        // Frame 6 (ZOOM): sees distant car (age=3 -> CONFIRMED!)
        val s6 = tracker.update(listOf(farCarObs), camera, telemetry, vEgoMps = 32.0, settings = settings, activeRoi = VisionRoi.HORIZON_ZOOM, nowMs = 2_250L)

        assertEquals("Both close and 72m distant highway vehicles should be confirmed", 2, s6.confirmedCount)
        assertTrue("Expected confirmed track near 72 m", s6.entities.any { it.confirmed && it.xFwdM in 60.0..85.0 })
    }

    @Test
    fun elevatedAndOffRoadHighwaySignsAreRejectedAndDuplicateVehicleBoxesDeduplicate() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()
        val leftEdge = CommaArLane(
            prob = 0.90,
            pts = listOf(listOf(5.0, -3.8), listOf(30.0, -3.8), listOf(80.0, -3.8)),
        )
        val rightEdge = CommaArLane(
            prob = 0.90,
            pts = listOf(listOf(5.0, 5.2), listOf(30.0, 5.2), listOf(80.0, 5.2)),
        )
        val telemetry = CommaArTelemetry(
            camWidth = camWidth,
            camHeight = camHeight,
            focalPx = 567.0,
            camHeightM = camHeightM,
            edges = listOf(leftEdge, rightEdge),
        )

        // 1. Highway road sign mounted 2.6 m up on a pole at 24 m ahead, 8.5 m right (outside right road edge + elevated)
        val signBottom = camera.projectToCameraPixel(24.0, 8.5, camHeightM - 2.2)!!
        val signTop = camera.projectToCameraPixel(24.0, 8.5, camHeightM - 3.6)!!
        val signLeft = camera.projectToCameraPixel(24.0, 7.8, camHeightM - 2.2)!!
        val signRight = camera.projectToCameraPixel(24.0, 9.2, camHeightM - 2.2)!!
        val elevatedSignObs = RawEntityObservation(
            kind = TrackedEntityKind.CAR,
            conf = 0.42f,
            x1 = (minOf(signLeft.u, signRight.u) / camWidth).toFloat().coerceIn(0f, 1f),
            y1 = (signTop.v / camHeight).toFloat().coerceIn(0f, 1f),
            x2 = (maxOf(signLeft.u, signRight.u) / camWidth).toFloat().coerceIn(0f, 1f),
            y2 = (signBottom.v / camHeight).toFloat().coerceIn(0f, 1f),
        )

        // 2. Ground-level sign/reflector at 30 m ahead, 8.2 m right (3.0 m outside rightEdge=5.2 -> outside shoulder!)
        val offRoadSignObs = synthObs(TrackedEntityKind.CAR, xFwdM = 30.0, yRightM = 8.2, conf = 0.42f)

        val rejectedSnap = tracker.update(
            observations = listOf(elevatedSignObs, offRoadSignObs),
            camera = camera,
            telemetry = telemetry,
            vEgoMps = 34.0,
            settings = settings,
            nowMs = 1_000L,
        )
        assertEquals("Elevated and off-road shoulder highway signs must be rejected", 0, rejectedSnap.entities.size)

        // 3. Real highway car inside right lane (yRight = 3.5 m <= rightEdge 5.2 m) with two slightly shifted boxes
        val realCarA = synthObs(TrackedEntityKind.CAR, xFwdM = 38.0, yRightM = 3.5, conf = 0.55f)
        val realCarB = realCarA.copy(
            conf = 0.38f,
            y1 = (realCarA.y1 + 0.01f).coerceAtMost(0.95f),
            y2 = (realCarA.y2 + 0.01f).coerceAtMost(0.98f),
        )
        val snapCar = tracker.update(
            observations = listOf(realCarA, realCarB),
            camera = camera,
            telemetry = telemetry,
            vEgoMps = 34.0,
            settings = settings,
            nowMs = 1_250L,
        )
        assertEquals("Overlapping boxes on the same real highway car must deduplicate to 1 track", 1, snapCar.entities.size)
    }

    @Test
    fun semiTruckRemainsSingleFullHeightTruckAcrossObliquePassingLowerCarFlickerAndSplitTrailer() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()
        val telemetry = CommaArTelemetry(camWidth = camWidth, camHeight = camHeight, focalPx = 567.0, camHeightM = camHeightM)

        // 1. Oblique passing 70-ft semi in right lane (x=18 m, y=+3.6 m, apparent horizontal span ~6.5 m -> ratio > 2.45!)
        val rearLeftPx = camera.projectToCameraPixel(18.0, 3.6 - 1.28, camHeightM)!!
        val frontRightPx = camera.projectToCameraPixel(18.0, 3.6 + 5.2, camHeightM)!! // Oblique side+rear projection
        val roofTopPx = camera.projectToCameraPixel(18.0, 3.6, camHeightM - 4.0)!!
        val truckObs = RawEntityObservation(
            kind = TrackedEntityKind.TRUCK,
            conf = 0.50f,
            x1 = (minOf(rearLeftPx.u, frontRightPx.u) / camWidth).toFloat().coerceIn(0f, 1f),
            y1 = (roofTopPx.v / camHeight).toFloat().coerceIn(0.02f, 0.90f),
            x2 = (maxOf(rearLeftPx.u, frontRightPx.u) / camWidth).toFloat().coerceIn(0f, 1f),
            y2 = (((rearLeftPx.v + frontRightPx.v) * 0.5) / camHeight).toFloat().coerceIn(0f, 0.98f),
        )
        val s1 = tracker.update(listOf(truckObs), camera, telemetry, vEgoMps = 32.0, settings = settings, nowMs = 1_000L)
        assertEquals("Oblique passing 70-ft semi-truck must NOT be dropped by narrow car width ratio", 1, s1.entities.size)
        assertEquals(TrackedEntityKind.TRUCK, s1.entities.single().kind)
        val initialTopY = s1.entities.single().y1

        // 2. Next frame (HORIZON_ZOOM / taillight pass) sends a short lower-bumper CAR grab on the same truck:
        //    Track must STAY TRUCK and preserve its tall trailer roofline instead of collapsing to the bumper!
        val lowerBumperCar = RawEntityObservation(
            kind = TrackedEntityKind.CAR,
            conf = 0.42f,
            x1 = truckObs.x1 + 0.01f,
            y1 = (truckObs.y2 - 0.09f).coerceAtLeast(truckObs.y1 + 0.08f),
            x2 = (truckObs.x1 + (truckObs.x2 - truckObs.x1) * 0.55f),
            y2 = truckObs.y2,
        )
        val s2 = tracker.update(
            observations = listOf(lowerBumperCar),
            camera = camera,
            telemetry = telemetry,
            vEgoMps = 32.0,
            settings = settings,
            activeRoi = VisionRoi.HORIZON_ZOOM,
            nowMs = 1_250L,
        )
        assertEquals("Lower-bumper CAR flicker must stay fused into 1 track", 1, s2.entities.size)
        assertEquals("TRUCK track must not downgrade to CAR on lower-bumper/zoom frame", TrackedEntityKind.TRUCK, s2.entities.single().kind)
        assertTrue("TRUCK roofline y1=${s2.entities.single().y1} must remain tall (near $initialTopY)", s2.entities.single().y1 <= initialTopY + 0.04f)

        // 3. Split tractor + trailer arriving simultaneously (full TRUCK + overlapping lower CAR) -> 1 unified TRUCK!
        val s3 = tracker.update(
            observations = listOf(truckObs, lowerBumperCar),
            camera = camera,
            telemetry = telemetry,
            vEgoMps = 32.0,
            settings = settings,
            activeRoi = VisionRoi.FULL,
            nowMs = 1_500L,
        )
        assertEquals("Split truck + lower CAR must deduplicate to 1 unified TRUCK", 1, s3.entities.size)
        assertEquals(TrackedEntityKind.TRUCK, s3.entities.single().kind)
    }

    @Test
    fun sideLaneVehiclesOnCurvesAndDepthSettlingNeverFalseTriggerCutIn() {
        val settings = CommaArSettings(leadAssistMinSpeedMph = 15)

        // 1. Newly spotted side-lane car whose monocular depth settles rapidly (34 -> 28 -> 24 -> 22 -> 21 m)
        //    at constant camera bearing angle (beta = +0.128 -> never actually moving inward!) -> ZERO cut-in alerts!
        val trackerDepth = MultiEntityTracker()
        val straightTelem = CommaArTelemetry(camWidth = camWidth, camHeight = camHeight, focalPx = 567.0, camHeightM = camHeightM)
        val depths = doubleArrayOf(34.0, 28.0, 24.0, 22.0, 21.0, 20.5, 20.0)
        for (i in depths.indices) {
            val x = depths[i]
            val y = x * 0.128 // Exact same pixel bearing on camera, only estimated depth shrinks!
            val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = x, yRightM = y))
            val snap = trackerDepth.update(obs, camera, straightTelem, vEgoMps = 32.0, settings = settings, nowMs = 1_000L + i * 200L)
            assertNull("Depth-settling on newly spotted side-lane car must NEVER fire cut-in (frame $i)", snap.activeAlert)
        }

        // 2. Parallel car in adjacent right lane (+3.5 m right of lane center) on a sweeping right highway curve (R = 600 m)
        val trackerCurve = MultiEntityTracker()
        val curvedPath = (0..18).map { idx ->
            val x = idx * 5.0
            listOf(x, (x * x) / 1200.0, camHeightM)
        }
        val curveTelem = CommaArTelemetry(
            camWidth = camWidth,
            camHeight = camHeight,
            focalPx = 567.0,
            camHeightM = camHeightM,
            path = curvedPath,
        )
        for (frame in 0..10) {
            val x = 30.0 - frame * 1.4 // Ego gradually passing car in right lane around the curve
            val yPathAtX = (x * x) / 1200.0
            val yCar = yPathAtX + 3.5 // Strictly centered in adjacent right lane!
            val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = x, yRightM = yCar))
            val snap = trackerCurve.update(obs, camera, curveTelem, vEgoMps = 34.0, settings = settings, nowMs = 2_000L + frame * 200L)
            assertNull("Parallel side-lane car around a highway curve must NEVER fire cut-in (frame $frame)", snap.activeAlert)
        }

        // 3. Ego changing lanes (leftBlinker = true) suppresses adjacent cut-in alerts
        val trackerBlink = MultiEntityTracker()
        val blinkTelem = straightTelem.copy(leftBlinker = true)
        for (frame in 0..8) {
            val tSec = frame * 0.20
            val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = 18.0 - 1.5 * tSec, yRightM = -3.8 + 2.0 * tSec))
            val snap = trackerBlink.update(obs, camera, blinkTelem, vEgoMps = 22.0, settings = settings, nowMs = 5_000L + frame * 200L)
            assertNull("Own signaled lane change must suppress cut-in alert", snap.activeAlert)
        }
    }

    @Test
    fun native32TrackRadarAnchorsAdjacentCarsSpawnsLongRangeMovingAndRejectsGuardrailClutter() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()

        // Adjacent right-lane car (camera + Mando radar trackId=105, yRel=-3.5 -> yRight=+3.5m)
        val adjTrack = CommaArRadarTrack(
            trackId = 105,
            dRel = 26.0,
            yRel = -3.5,
            vRel = -2.5,
            vLead = 25.5,
            leadIndex = -1,
        )
        // Far left-lane moving car beyond night camera detection (trackId=109, yRel=+3.6 -> yRight=-3.6m, dRel=78m)
        val farMovingTrack = CommaArRadarTrack(
            trackId = 109,
            dRel = 78.0,
            yRel = 3.6,
            vRel = -4.0,
            vLead = 24.0,
            leadIndex = -1,
        )
        // Stationary metal guardrail clutter (trackId=202, vLead=0.0, leadIndex=-1) -> MUST BE IGNORED!
        val guardrailTrack = CommaArRadarTrack(
            trackId = 202,
            dRel = 30.0,
            yRel = -5.2,
            vRel = -28.0,
            vLead = 0.0,
            leadIndex = -1,
        )

        val telem = CommaArTelemetry(
            camWidth = camWidth,
            camHeight = camHeight,
            focalPx = 567.0,
            camHeightM = camHeightM,
            vEgoMps = 28.0,
            radarAvailable = true,
            radarTracks = listOf(adjTrack, farMovingTrack, guardrailTrack),
        )

        var lastSnap = tracker.update(emptyList(), camera, telem, vEgoMps = 28.0, settings = settings, nowMs = 1_000L)
        for (frame in 1..4) {
            val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = 27.5, yRightM = 3.6))
            lastSnap = tracker.update(obs, camera, telem, vEgoMps = 28.0, settings = settings, nowMs = 1_000L + frame * 200L)
        }

        // Guardrail (202) rejected; exactly 2 real vehicles tracked (105 camera+radar, 109 radar-only)!
        assertEquals("Expected 2 real vehicles (camera+radar 105 & radar-only 109; guardrail 202 rejected)", 2, lastSnap.entities.size)
        val fusedAdj = lastSnap.entities.firstOrNull { it.radarTrackId == 105 }
        assertNotNull("Adjacent right-lane camera car must anchor to Mando trackId=105", fusedAdj)
        assertTrue(fusedAdj!!.radarAnchored)
        assertFalse("Camera-matched radar car must have radarOnly=false", fusedAdj.radarOnly)
        assertEquals(26.0, fusedAdj.xFwdM, 0.8)
        assertEquals(3.5, fusedAdj.yRightM, 0.5)
        assertEquals(-2.5, fusedAdj.vxRelMps, 0.8)

        val farRadarOnly = lastSnap.entities.firstOrNull { it.radarTrackId == 109 }
        assertNotNull("Long-range moving Mando trackId=109 must materialize as radar-only track", farRadarOnly)
        assertTrue(farRadarOnly!!.radarAnchored)
        assertTrue(farRadarOnly.radarOnly)
        assertTrue(farRadarOnly.confirmed)
        assertEquals(78.0, farRadarOnly.xFwdM, 0.8)
        assertEquals(-3.6, farRadarOnly.yRightM, 0.5)
        assertNull("Stationary guardrail trackId=202 must never spawn a vehicle", lastSnap.entities.firstOrNull { it.radarTrackId == 202 })

        // Now camera spots the far left-lane car too -> seamless handoff from radarOnly=true to camera+radar (no duplicate!)
        val handoffSnap = tracker.update(
            observations = listOf(
                synthObs(TrackedEntityKind.CAR, xFwdM = 26.0, yRightM = 3.5),
                synthObs(TrackedEntityKind.CAR, xFwdM = 76.0, yRightM = -3.6),
            ),
            camera = camera,
            telemetry = telem,
            vEgoMps = 28.0,
            settings = settings,
            nowMs = 2_000L,
        )
        assertEquals("Camera acquiring radar-only track must fuse into 2 tracks with zero duplicates", 2, handoffSnap.entities.size)
        val upgraded109 = handoffSnap.entities.firstOrNull { it.radarTrackId == 109 }
        assertNotNull(upgraded109)
        assertFalse("Upgraded trackId=109 must flip radarOnly=false once camera locks on", upgraded109!!.radarOnly)
        assertTrue("Upgraded trackId=109 must carry crisp camera 2D box", upgraded109.x2 > upgraded109.x1 + 0.01f)

        // Mando RCS + STATE_2 hardware classification & clutter rejection:
        // - Semi-truck radar-only (rcs=24 dBsm, state2=3) -> inferred as TRUCK!
        // - Low-RCS curb clutter (rcs=1 dBsm, state2=0, even with noisy vLead=4.5 m/s) -> REJECTED!
        val trackerExt = MultiEntityTracker()
        val semiTrack = CommaArRadarTrack(
            trackId = 301, dRel = 62.0, yRel = -3.6, vRel = -2.0, vLead = 26.0,
            aRel = -1.8, leadIndex = -1, rcs = 24, state = 3, state2 = 3,
        )
        val curbClutter = CommaArRadarTrack(
            trackId = 302, dRel = 24.0, yRel = 3.5, vRel = -23.5, vLead = 4.5,
            aRel = 0.0, leadIndex = -1, rcs = 1, state = 3, state2 = 0,
        )
        val extTelem = telem.copy(radarTracks = listOf(semiTrack, curbClutter))
        var extSnap = trackerExt.update(emptyList(), camera, extTelem, vEgoMps = 28.0, settings = settings, nowMs = 1_000L)
        extSnap = trackerExt.update(emptyList(), camera, extTelem, vEgoMps = 28.0, settings = settings, nowMs = 1_200L)
        assertEquals("Only the moving semi-truck (301) must survive; low-RCS curb clutter (302) rejected", 1, extSnap.entities.size)
        val truckEnt = extSnap.entities.single()
        assertEquals(301, truckEnt.radarTrackId)
        assertEquals("High-RCS (>=20 dBsm) radar-only track must classify as TRUCK", TrackedEntityKind.TRUCK, truckEnt.kind)
        assertEquals(24, truckEnt.radarRcsDbsm)
        assertTrue("Braking radar aRel must propagate onto entity", truckEnt.radarARelMps2 <= -1.5)
    }

    @Test
    fun oemMfcVisionObjectsPromoteTruckWidthAndSpawnUnmatchedTargets() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()
        val mfcState = com.openradar.core.engine.ar.CommaArMfcState(
            available = true,
            objects = listOf(
                // Matches camera car at x=28m, y=+3.5m (yRel=-3.5m), but MFC optical width=2.48m reveals it's a semi-truck!
                com.openradar.core.engine.ar.CommaArMfcObject(
                    slot = 0, trackId = 17, dRel = 28.0, yRel = -3.5, widthM = 2.48, vRel = -1.5, objClass = 1, state = 3,
                ),
                // Unmatched MFC vehicle at x=54m in left lane (yRel=+3.6m -> yRight=-3.6m)
                com.openradar.core.engine.ar.CommaArMfcObject(
                    slot = 1, trackId = 18, dRel = 54.0, yRel = 3.6, widthM = 1.85, vRel = -2.0, objClass = 1, state = 3,
                ),
            ),
        )
        val telem = CommaArTelemetry(
            camWidth = camWidth,
            camHeight = camHeight,
            focalPx = 567.0,
            camHeightM = camHeightM,
            vEgoMps = 28.0,
            mfc = mfcState,
        )
        var snap = tracker.update(
            observations = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = 28.0, yRightM = 3.5)),
            camera = camera,
            telemetry = telem,
            vEgoMps = 28.0,
            settings = settings,
            nowMs = 1_000L,
        )
        snap = tracker.update(
            observations = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = 28.0, yRightM = 3.5)),
            camera = camera,
            telemetry = telem,
            vEgoMps = 28.0,
            settings = settings,
            nowMs = 1_200L,
        )
        assertEquals("Expected camera+MFC fused truck plus MFC-only left-lane car", 2, snap.entities.size)
        val rightVehicle = snap.entities.minBy { it.xFwdM }
        assertEquals("MFC optical width >=2.25m must promote matched CAR to TRUCK", TrackedEntityKind.TRUCK, rightVehicle.kind)
        val leftVehicle = snap.entities.maxBy { it.xFwdM }
        assertEquals(54.0, leftVehicle.xFwdM, 1.0)
        assertEquals(-3.6, leftVehicle.yRightM, 0.8)
    }

    @Test
    fun rejectsOncomingLeftRadarTruckClutterPreservesCameraCarClassAndResetsBoxesOnLensSwitch() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()

        // 1. Oncoming left-lane vehicle / median multipath with high RCS=24 and negative vLead=-22 m/s -> REJECTED!
        val oncomingLeftHighRcs = CommaArRadarTrack(
            trackId = 401,
            dRel = 34.0,
            yRel = 4.2, // left side (yRight = -4.2 m)
            vRel = -50.0,
            vLead = -22.0,
            leadIndex = -1,
            rcs = 24,
            state = 3,
            state2 = 3,
        )
        // 2. Same-direction adjacent SUV with high RCS=22 (starts radar-only as TRUCK, then camera locks CAR!)
        val sameDirRightSuv = CommaArRadarTrack(
            trackId = 402,
            dRel = 28.0,
            yRel = -3.6, // right lane (yRight = +3.6 m)
            vRel = -1.5,
            vLead = 26.5,
            leadIndex = -1,
            rcs = 22,
            state = 3,
            state2 = 3,
        )
        val telem = CommaArTelemetry(
            camWidth = camWidth,
            camHeight = camHeight,
            focalPx = 567.0,
            camHeightM = camHeightM,
            vEgoMps = 28.0,
            radarAvailable = true,
            radarTracks = listOf(oncomingLeftHighRcs, sameDirRightSuv),
        )
        assertFalse("Oncoming negative-vLead radar track must not pass isLikelyVehicle", oncomingLeftHighRcs.isLikelyVehicle(28.0))
        assertTrue("Same-direction radar track must pass isLikelyVehicle", sameDirRightSuv.isLikelyVehicle(28.0))

        // Frame 1-2: radar-only pass -> ONLY track 402 survives (401 rejected!)
        tracker.update(emptyList(), camera, telem, vEgoMps = 28.0, settings = settings, nowMs = 1_000L)
        val s2 = tracker.update(emptyList(), camera, telem, vEgoMps = 28.0, settings = settings, nowMs = 1_200L)
        assertEquals("Oncoming left high-RCS radar track must NEVER materialize", 1, s2.entities.size)
        assertEquals(402, s2.entities.single().radarTrackId)

        // Frame 3: camera detects the right-lane vehicle cleanly as CAR -> must adopt CAR instead of staying locked TRUCK!
        val carObs = synthObs(TrackedEntityKind.CAR, xFwdM = 28.0, yRightM = 3.6, conf = 0.68f)
        val s3 = tracker.update(listOf(carObs), camera, telem, vEgoMps = 28.0, settings = settings, nowMs = 1_400L)
        assertEquals(1, s3.entities.size)
        assertEquals("Camera CAR locking onto high-RCS radar-only track must classify as CAR", TrackedEntityKind.CAR, s3.entities.single().kind)
        assertTrue("Camera lock must carry valid 2D box", s3.entities.single().x2 > s3.entities.single().x1 + 0.01f)

        // Frame 4: camera lens switches from wide (567 px) -> narrow (1141.5 px) with empty obs:
        // stale 2D screen box from wide lens must be cleared immediately so radar projects cleanly on narrow!
        val narrowCam = ArCameraModel(camWidth = camWidth, camHeight = camHeight, focalPx = 1141.5)
        val s4 = tracker.update(emptyList(), narrowCam, telem, vEgoMps = 28.0, settings = settings, nowMs = 1_600L)
        assertEquals(1, s4.entities.size)
        assertEquals("Stale wide-lens 2D box must clear on narrow lens switch", 0f, s4.entities.single().x2, 1e-4f)
        assertTrue("Radar-anchored track must fall back to 3D radar projection after lens switch", s4.entities.single().radarOnly)
    }

    @Test
    fun syntheticTaillightPhantomsAreRejectedWhenMandoRadarIsHealthyUnlessRadarCorroborated() {
        val tracker = MultiEntityTracker()
        val settings = CommaArSettings()
        val realTrack = CommaArRadarTrack(
            trackId = 501,
            dRel = 34.0,
            yRel = -3.6, // right lane (yRight = +3.6 m)
            vRel = -1.0,
            vLead = 24.0,
            leadIndex = -1,
            rcs = 14,
            state = 3,
            state2 = 3,
        )
        val telem = CommaArTelemetry(
            camWidth = camWidth,
            camHeight = camHeight,
            focalPx = 567.0,
            camHeightM = camHeightM,
            vEgoMps = 25.0,
            radarAvailable = true,
            radarTracks = listOf(realTrack),
        )

        // Phantom synthetic taillight TRUCK over empty left/center road (NO radar track at yRight=-3.5m, x=28m!)
        val phantomTruck = synthObs(TrackedEntityKind.TRUCK, xFwdM = 28.0, yRightM = -3.5, conf = 0.45f)
            .copy(isSyntheticTaillight = true)
        // Phantom synthetic taillight CAR over roadside signs (NO radar track at yRight=+6.5m, x=24m!)
        val phantomCar = synthObs(TrackedEntityKind.CAR, xFwdM = 24.0, yRightM = 6.5, conf = 0.42f)
            .copy(isSyntheticTaillight = true)
        // Genuine radar-corroborated taillight CAR at right lane (yRight=+3.6m, x=34m -> matches track 501!)
        val realTaillightCar = synthObs(TrackedEntityKind.CAR, xFwdM = 34.0, yRightM = 3.6, conf = 0.40f)
            .copy(isSyntheticTaillight = true)

        var snap = tracker.update(
            observations = listOf(phantomTruck, phantomCar, realTaillightCar),
            camera = camera,
            telemetry = telem,
            vEgoMps = 25.0,
            settings = settings,
            nowMs = 1_000L,
        )
        snap = tracker.update(
            observations = listOf(phantomTruck, phantomCar, realTaillightCar),
            camera = camera,
            telemetry = telem,
            vEgoMps = 25.0,
            settings = settings,
            nowMs = 1_200L,
        )

        assertEquals("Only the radar-corroborated vehicle (track 501) must survive; phantom cones/sky rejected", 1, snap.entities.size)
        val kept = snap.entities.single()
        assertEquals(501, kept.radarTrackId)
        assertEquals(TrackedEntityKind.CAR, kept.kind)
        assertTrue(kept.radarAnchored)
    }

    @Test
    fun parkedVehicleStraddlingHorizonZoomAndJitterNeverBouncesLateralPlotArrows() {
        val settings = CommaArSettings()
        val tracker = MultiEntityTracker()

        // 1. Stationary SUV straddling HORIZON_ZOOM right edge (x = 0.70..0.82) at vEgo = 0 with wobbling parking-lot path
        val fullSuv = RawEntityObservation(
            kind = TrackedEntityKind.CAR,
            conf = 0.72f,
            x1 = 0.70f,
            y1 = 0.46f,
            x2 = 0.82f,
            y2 = 0.57f,
        )
        // Clipped HORIZON_ZOOM half-box truncated flush at x = 0.78 (exact live failure pattern from parking lot!)
        val clippedZoomSuv = RawEntityObservation(
            kind = TrackedEntityKind.CAR,
            conf = 0.66f,
            x1 = 0.70f,
            y1 = 0.46f,
            x2 = 0.779f,
            y2 = 0.57f,
        )
        assertTrue("Clipped zoom box must be flagged by VisionRoi", VisionRoi.HORIZON_ZOOM.isBoxClippedByCropEdge(clippedZoomSuv.x1, clippedZoomSuv.y1, clippedZoomSuv.x2, clippedZoomSuv.y2))
        assertFalse("Straddling SUV must not be counted as missed on HORIZON_ZOOM pass", VisionRoi.HORIZON_ZOOM.coversBox(fullSuv.x1, fullSuv.y1, fullSuv.x2, fullSuv.y2))

        for (frame in 0..11) {
            val isZoom = (frame % 2) == 1
            val roi = if (isZoom) VisionRoi.HORIZON_ZOOM else VisionRoi.FULL
            // Inject small +/- 1.5% box jitter on FULL frames AND oscillating parking-lot modelV2 path
            val jitter = if ((frame / 2) % 2 == 0) 0.005f else -0.005f
            val obs = if (isZoom) {
                listOf(clippedZoomSuv)
            } else {
                listOf(fullSuv.copy(x1 = fullSuv.x1 + jitter, x2 = fullSuv.x2 + jitter, y2 = fullSuv.y2 + jitter * 0.5f))
            }
            val wobbleSign = if (frame % 2 == 0) 1.0 else -1.0
            val wobblingLotPath = (0..10).map { idx ->
                val px = idx * 4.0
                listOf(px, wobbleSign * 0.004 * px * px, camHeightM)
            }
            val telem = CommaArTelemetry(
                camWidth = camWidth,
                camHeight = camHeight,
                focalPx = 567.0,
                camHeightM = camHeightM,
                vEgoMps = 0.0,
                path = wobblingLotPath,
            )
            val snap = tracker.update(
                observations = obs,
                camera = camera,
                telemetry = telem,
                vEgoMps = 0.0,
                settings = settings,
                activeRoi = roi,
                nowMs = 1_000L + frame * 220L,
            )
            assertEquals("Parked SUV must remain a single stable track across FULL/ZOOM passes (frame $frame)", 1, snap.entities.size)
            val ent = snap.entities.single()
            if (ent.confirmed) {
                assertEquals(
                    "Stationary parked SUV must collapse to a single ground anchor (no bouncing lateral arrow) on frame $frame",
                    1,
                    ent.predictedPathCarFrame.size,
                )
            }
        }

        // 2. Real perpendicular cross-traffic driving across parking lot at vEgo = 0 MUST still plot a crisp lateral arrow!
        val crossTracker = MultiEntityTracker()
        val staticTelem = CommaArTelemetry(camWidth = camWidth, camHeight = camHeight, focalPx = 567.0, camHeightM = camHeightM)
        var lastCrossSnap = crossTracker.update(emptyList(), camera, staticTelem, 0.0, settings, nowMs = 10_000L)
        for (frame in 0..6) {
            val tSec = frame * 0.22
            val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = 20.0, yRightM = 6.5 - 4.2 * tSec))
            lastCrossSnap = crossTracker.update(obs, camera, staticTelem, vEgoMps = 0.0, settings = settings, nowMs = 10_000L + frame * 220L)
        }
        val mover = lastCrossSnap.entities.single()
        assertTrue("Genuinely moving cross-traffic car at vEgo=0 must plot a multi-point trajectory", mover.predictedPathCarFrame.size >= 5)
        assertTrue(
            "Cross-traffic arrow must point steadily to the left (endY < startY - 2.0m)",
            mover.predictedPathCarFrame.last().yRight < mover.predictedPathCarFrame.first().yRight - 2.0,
        )

        // 3. Highway adjacent-lane car pacing straight with small lateral box jitter must draw a dead-straight arrow!
        val hwyTracker = MultiEntityTracker()
        var hwySnap = hwyTracker.update(emptyList(), camera, staticTelem, 28.0, settings, nowMs = 20_000L)
        for (frame in 0..7) {
            val latJitter = if (frame % 2 == 0) 0.22 else -0.22
            val obs = listOf(synthObs(TrackedEntityKind.CAR, xFwdM = 24.0, yRightM = 3.6 + latJitter))
            hwySnap = hwyTracker.update(obs, camera, staticTelem, vEgoMps = 28.0, settings = settings, nowMs = 20_000L + frame * 220L)
        }
        val pacer = hwySnap.entities.single()
        assertTrue("Pacing highway vehicle must plot a full forward trajectory", pacer.predictedPathCarFrame.size >= 5)
        val lateralDrift = kotlin.math.abs(pacer.predictedPathCarFrame.last().yRight - pacer.predictedPathCarFrame.first().yRight)
        assertTrue("Pacing highway vehicle must have zero lateral arrow wag (drift=$lateralDrift m)", lateralDrift < 0.05)
    }
}

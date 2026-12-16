package com.openradar.core.engine

import com.openradar.core.engine.ar.CommaArLane
import com.openradar.core.engine.ar.CommaArTelemetry
import com.openradar.core.engine.ar.TboxVisionSnapshot
import com.openradar.core.engine.ar.TrafficLightState
import com.openradar.core.engine.ar.VisionDetectionBox
import com.openradar.core.engine.ar.VisualNavAnchorKind
import com.openradar.core.engine.ar.VisualNavMapContext
import com.openradar.core.engine.ar.VisualOpticalFlowEstimator
import com.openradar.core.engine.ar.VisualRoadNavigationEngine
import com.openradar.core.engine.ar.VisualRoadWay
import com.openradar.core.engine.ar.VisualSpeedZoneBoundary
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.normalizeBearingDeg
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.navigation.NavStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class VisualRoadNavigationEngineTests {

    private fun buildCurvedRoad(start: GeoPoint, straightBeforeM: Double, curveRadiusM: Double, curveDeg: Double, straightAfterM: Double): List<GeoPoint> {
        val pts = mutableListOf(start)
        var cur = start
        var heading = 0.0 // Due North
        val stepM = 5.0

        var d = 0.0
        while (d < straightBeforeM) {
            cur = cur.offsetBy(stepM, heading)
            pts.add(cur)
            d += stepM
        }
        val arcLen = Math.toRadians(abs(curveDeg)) * curveRadiusM
        val sign = if (curveDeg >= 0.0) 1.0 else -1.0
        var a = 0.0
        while (a < arcLen) {
            val dHeading = sign * Math.toDegrees(stepM / curveRadiusM)
            cur = cur.offsetBy(stepM, normalizeBearingDeg(heading + 0.5 * dHeading))
            heading = normalizeBearingDeg(heading + dHeading)
            pts.add(cur)
            a += stepM
        }
        var s2 = 0.0
        while (s2 < straightAfterM) {
            cur = cur.offsetBy(stepM, heading)
            pts.add(cur)
            s2 += stepM
        }
        return pts
    }

    private fun buildVisionPath(curvatureRightRadPerM: Double): List<List<Double>> =
        (4..32 step 2).map { x ->
            val xd = x.toDouble()
            listOf(xd, 0.5 * curvatureRightRadPerM * xd * xd, 1.22)
        }

    @Test
    fun phase1_visionPathCurvatureAndMapMatchingTracksCurvedRoadWithZeroGps() {
        val engine = VisualRoadNavigationEngine()
        val origin = GeoPoint(39.9612, -82.9988)
        val radiusM = 120.0
        val roadPts = buildCurvedRoad(origin, straightBeforeM = 80.0, curveRadiusM = radiusM, curveDeg = 90.0, straightAfterM = 80.0)
        engine.updateMapContext(VisualNavMapContext(routeGeometry = roadPts))

        var tMs = 1_000_000L
        var tNs = 1_000_000_000L
        engine.onRealGnssAnchor(origin, bearingDeg = 0.0, speedMps = 20.0, accuracyM = 5.0, nowMs = tMs, nowNanos = tNs)

        // Drive 80 m straight + 188.5 m 90-deg right turn + 60 m East with ZERO GPS!
        val speedMps = 20.0
        val dtMs = 50L
        val dtNs = dtMs * 1_000_000L
        val stepM = speedMps * (dtMs / 1000.0)
        var driven = 0.0
        val arcLen = Math.toRadians(90.0) * radiusM
        var lastEst = engine.onCommaTelemetry(CommaArTelemetry(vEgoMps = speedMps), gnssHealthy = false, nowMs = tMs + dtMs, nowNanos = tNs + dtNs)

        while (driven < 80.0 + arcLen + 60.0) {
            tMs += dtMs
            tNs += dtNs
            driven += stepM
            val inCurve = driven in 80.0..(80.0 + arcLen)
            val curv = if (inCurve) 1.0 / radiusM else 0.0
            val steerDeg = if (inCurve) -(curv / VisualRoadNavigationEngine.DEFAULT_STEER_CURVATURE_GAIN) else 0.0
            val telem = CommaArTelemetry(
                vEgoMps = speedMps,
                steerDeg = steerDeg,
                path = buildVisionPath(curv),
            )
            lastEst = engine.onCommaTelemetry(telem, gnssHealthy = false, nowMs = tMs, nowNanos = tNs)
        }

        assertNotNull(lastEst)
        assertTrue(lastEst!!.status.active)
        assertTrue(lastEst.status.mapMatched)
        // After 90-degree right turn from North, vehicle must be heading due East (~90 deg)
        val headingErr = abs(com.openradar.core.engine.model.normalizeSignedDeltaDeg(lastEst.bearingDeg, 90.0))
        assertTrue("Expected heading near 90 deg East, got ${lastEst.bearingDeg}", headingErr < 6.0)
        // Position must remain tightly locked to the road centerline!
        val minDistToRoad = roadPts.minOf { it.distanceMetersTo(lastEst.position) }
        assertTrue("Expected position on road (< 6 m cross-track), got $minDistToRoad m", minDistToRoad < 6.0)
    }

    @Test
    fun phase1_curvatureSignatureSnapsInjectedLongitudinalDriftThroughBend() {
        val engine = VisualRoadNavigationEngine()
        val origin = GeoPoint(39.9612, -82.9988)
        val radiusM = 90.0
        val roadPts = buildCurvedRoad(origin, straightBeforeM = 120.0, curveRadiusM = radiusM, curveDeg = 60.0, straightAfterM = 120.0)
        engine.updateMapContext(VisualNavMapContext(routeGeometry = roadPts))

        // Deliberately seed 30 m BEHIND true start (simulating accumulated straight-road drift before the bend!)
        val driftedStart = origin.offsetBy(-30.0, 0.0)
        var tMs = 2_000_000L
        var tNs = 2_000_000_000L
        engine.onRealGnssAnchor(driftedStart, bearingDeg = 0.0, speedMps = 20.0, accuracyM = 28.0, nowMs = tMs, nowNanos = tNs)

        // Drive true trajectory starting at `origin`: enter the R=90m curve at true d=120m (while DR thinks it's at d=90m!)
        val speedMps = 20.0
        val dtMs = 50L
        val dtNs = dtMs * 1_000_000L
        val arcLen = Math.toRadians(60.0) * radiusM
        var trueDriven = 0.0
        var curveAnchored = false

        while (trueDriven < 120.0 + arcLen + 20.0) {
            tMs += dtMs
            tNs += dtNs
            trueDriven += speedMps * 0.05
            val inCurve = trueDriven in 120.0..(120.0 + arcLen)
            val curv = if (inCurve) 1.0 / radiusM else 0.0
            val telem = CommaArTelemetry(
                vEgoMps = speedMps,
                steerDeg = if (inCurve) -(curv / VisualRoadNavigationEngine.DEFAULT_STEER_CURVATURE_GAIN) else 0.0,
                path = buildVisionPath(curv),
            )
            val est = engine.onCommaTelemetry(telem, gnssHealthy = false, nowMs = tMs, nowNanos = tNs)
            if (est != null && est.status.lastAnchorKind == VisualNavAnchorKind.CURVE_SIGNATURE) {
                curveAnchored = true
            }
        }
        assertTrue("Curvature signature correlation must detect and snap longitudinal bend offset", curveAnchored)
        assertTrue(engine.statusSnapshot(tMs).totalVisualAnchors >= 1)
    }

    @Test
    fun phase2_trafficSignalStopSignSpeedZoneAndExitGoreAnchorLongitudinalDrift() {
        val engine = VisualRoadNavigationEngine()
        val origin = GeoPoint(39.9612, -82.9988)
        val straightRoad = (0..100).map { i -> origin.offsetBy(i * 10.0, 0.0) } // 1,000 m straight due North

        val signalPt = origin.offsetBy(160.0, 0.0)
        val stopPt = origin.offsetBy(340.0, 0.0)
        val speedZonePt = origin.offsetBy(520.0, 0.0)
        val rampPt = origin.offsetBy(720.0, 0.0)

        engine.updateMapContext(
            VisualNavMapContext(
                routeGeometry = straightRoad,
                routeSteps = listOf(
                    NavStep(
                        index = 1,
                        maneuver = NavManeuverType.RAMP_RIGHT,
                        instruction = "Take Exit 42",
                        roadName = "I-71 Exit 42",
                        distanceMeters = 720.0,
                        durationSeconds = 30.0,
                        maneuverLocation = rampPt,
                        routePointIndex = 72,
                    ),
                ),
                trafficSignals = listOf(signalPt),
                stopSigns = listOf(stopPt),
                speedZoneBoundaries = listOf(VisualSpeedZoneBoundary(speedZonePt, speedLimitMps = 24.5872, roadName = "Main St")), // 55 mph
            ),
        )

        var tMs = 5_000_000L
        var tNs = 5_000_000_000L

        // 1. Traffic-light pass-through snap (car at 120 m, signal at 160 m -> stop bar at 150 m = +30 m drift corrected!)
        val posBeforeSignal = origin.offsetBy(120.0, 0.0)
        engine.onRealGnssAnchor(posBeforeSignal, bearingDeg = 0.0, speedMps = 15.0, accuracyM = 25.0, nowMs = tMs, nowNanos = tNs)
        tMs += 500L; tNs += 500_000_000L
        engine.onCommaTelemetry(CommaArTelemetry(vEgoMps = 15.0), gnssHealthy = false, nowMs = tMs, nowNanos = tNs)
        // Signal visible high in frame for 2 frames, then passes overhead (NONE)
        val sigBox = VisionDetectionBox(cls = "traffic_light", conf = 0.85f, x1 = 0.45f, y1 = 0.14f, x2 = 0.52f, y2 = 0.25f)
        engine.onVisionSnapshot(TboxVisionSnapshot(trafficLight = TrafficLightState.GREEN, trafficLightConf = 0.85f, boxes = listOf(sigBox)), tMs + 100L)
        engine.onVisionSnapshot(TboxVisionSnapshot(trafficLight = TrafficLightState.GREEN, trafficLightConf = 0.88f, boxes = listOf(sigBox)), tMs + 300L)
        val snappedSignal = engine.onVisionSnapshot(TboxVisionSnapshot(trafficLight = TrafficLightState.NONE, trafficLightConf = 0f), tMs + 500L)
        assertTrue("Overhead traffic signal pass-through must anchor longitudinal position", snappedSignal)
        assertEquals(VisualNavAnchorKind.TRAFFIC_SIGNAL, engine.statusSnapshot(tMs + 500L).lastAnchorKind)

        // 2. Stop-sign pass-through snap near 340 m
        tMs += 2_000L; tNs += 2_000_000_000L
        engine.onRealGnssAnchor(origin.offsetBy(305.0, 0.0), bearingDeg = 0.0, speedMps = 5.0, accuracyM = 20.0, nowMs = tMs, nowNanos = tNs)
        tMs += 100L; tNs += 100_000_000L
        engine.onCommaTelemetry(CommaArTelemetry(vEgoMps = 5.0), gnssHealthy = false, nowMs = tMs, nowNanos = tNs)
        engine.onVisionSnapshot(TboxVisionSnapshot(stopSign = true, stopSignConf = 0.80f), tMs + 200L)
        engine.onVisionSnapshot(TboxVisionSnapshot(stopSign = true, stopSignConf = 0.82f), tMs + 400L)
        val snappedStop = engine.onVisionSnapshot(TboxVisionSnapshot(stopSign = false, stopSignConf = 0f), tMs + 700L)
        assertTrue("Stop sign pass-through must anchor longitudinal position", snappedStop)
        assertEquals(VisualNavAnchorKind.STOP_SIGN, engine.statusSnapshot(tMs + 700L).lastAnchorKind)

        // 3. 4K Atlas OCR speed-limit transition (65 -> 55 mph) near 520 m speed-zone boundary
        tMs += 2_000L; tNs += 2_000_000_000L
        engine.onRealGnssAnchor(origin.offsetBy(480.0, 0.0), bearingDeg = 0.0, speedMps = 25.0, accuracyM = 22.0, nowMs = tMs, nowNanos = tNs)
        tMs += 100L; tNs += 100_000_000L
        engine.onCommaTelemetry(CommaArTelemetry(vEgoMps = 25.0), gnssHealthy = false, nowMs = tMs, nowNanos = tNs)
        val snappedSign = engine.onSpeedSignConfirmed(newSpeedLimitMps = 24.5872, previousSpeedLimitMps = 29.0576, nowMs = tMs + 200L)
        assertTrue("Speed-limit change near mapped speed-zone boundary must anchor position", snappedSign)
        assertEquals(VisualNavAnchorKind.SPEED_SIGN_ZONE, engine.statusSnapshot(tMs + 200L).lastAnchorKind)

        // 4. Visual exit-gore right road-edge widening near 720 m RAMP_RIGHT maneuver
        tMs += 2_000L; tNs += 2_000_000_000L
        engine.onRealGnssAnchor(origin.offsetBy(655.0, 0.0), bearingDeg = 0.0, speedMps = 25.0, accuracyM = 20.0, nowMs = tMs, nowNanos = tNs)
        val normalEdges = listOf(
            CommaArLane(prob = 0.9, pts = listOf(listOf(20.0, -4.0, 1.2), listOf(28.0, -4.0, 1.2))),
            CommaArLane(prob = 0.9, pts = listOf(listOf(20.0, 4.0, 1.2), listOf(28.0, 4.0, 1.2))),
        )
        // Establish baseline while GNSS healthy
        engine.onCommaTelemetry(CommaArTelemetry(vEgoMps = 25.0, edges = normalEdges), gnssHealthy = true, nowMs = tMs + 50L, nowNanos = tNs + 50_000_000L)
        // Now lose GPS and open up right exit gore (+4.0 m widening) for 5 consecutive frames
        val goreEdges = listOf(
            CommaArLane(prob = 0.9, pts = listOf(listOf(20.0, -4.0, 1.2), listOf(28.0, -4.0, 1.2))),
            CommaArLane(prob = 0.9, pts = listOf(listOf(20.0, 8.2, 1.2), listOf(28.0, 8.5, 1.2))),
        )
        var goreAnchored = false
        for (k in 1..6) {
            tMs += 50L; tNs += 50_000_000L
            val est = engine.onCommaTelemetry(CommaArTelemetry(vEgoMps = 25.0, edges = goreEdges), gnssHealthy = false, nowMs = tMs, nowNanos = tNs)
            if (est?.status?.lastAnchorKind == VisualNavAnchorKind.EXIT_GORE_VISION) {
                goreAnchored = true
            }
        }
        assertTrue("Right exit-gore widening near mapped RAMP_RIGHT must anchor position", goreAnchored)
    }

    @Test
    fun phase2_opticalFlowEstimatorDetectsForwardMotionAndRightYaw() {
        val estimator = VisualOpticalFlowEstimator()
        val w = 160
        val h = 90

        fun synthFrame(horizonShiftX: Int, roadShiftY: Int): IntArray {
            val out = IntArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val v = if (y < 54) {
                        // Textured horizon pattern shifting horizontally with camera yaw
                        val sx = x - horizonShiftX
                        ((sin(sx * 0.28) * 60.0 + sin(sx * 0.71) * 40.0 + 128.0).toInt()).coerceIn(0, 255)
                    } else {
                        // Textured asphalt horizontal stripes shifting downward as car moves forward
                        val sy = y - roadShiftY
                        ((sin(sy * 0.95) * 70.0 + 128.0).toInt()).coerceIn(0, 255)
                    }
                    out[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
            }
            return out
        }

        // Frame 0 baseline, Frame 1 shifted LEFT by 4 px (camera yawed RIGHT!) and road shifted DOWN by 3 px (moving forward!)
        estimator.onArgbFrame(synthFrame(0, 0), w, h, nowMs = 1_000L)
        val motion = estimator.onArgbFrame(synthFrame(horizonShiftX = -4, roadShiftY = 3), w, h, nowMs = 1_100L)
        assertNotNull(motion)
        assertTrue("Optical flow must detect forward movement", motion!!.isMoving)
        assertTrue("Expected positive estimated speed, got ${motion.estimatedSpeedMps}", motion.estimatedSpeedMps > 5.0)
        assertTrue("Scene shifting LEFT must produce positive clockwise (RIGHT) yaw rate, got ${motion.estimatedYawRateRadPerSec}", motion.estimatedYawRateRadPerSec > 0.1)

        // Identical static frames -> stopped
        estimator.reset()
        val staticFrame = synthFrame(0, 0)
        estimator.onArgbFrame(staticFrame, w, h, nowMs = 2_000L)
        val stopped = estimator.onArgbFrame(staticFrame, w, h, nowMs = 2_100L)
        assertNotNull(stopped)
        assertFalse("Identical frames must report stopped", stopped!!.isMoving)
        assertEquals(0.0, stopped.estimatedSpeedMps, 1e-6)
    }

    @Test
    fun phase1_onlineCalibrationAdaptsWheelSpeedScaleOnRealGnss() {
        val engine = VisualRoadNavigationEngine()
        val origin = GeoPoint(39.9612, -82.9988)
        var tMs = 10_000L
        var tNs = 10_000_000_000L
        engine.onRealGnssAnchor(origin, bearingDeg = 0.0, speedMps = 20.8, accuracyM = 4.0, nowMs = tMs, nowNanos = tNs)

        // Simulate 4 GNSS calibration windows where true GPS distance is 4% faster than raw CAN vEgo (oversized tires)
        var pos = origin
        for (window in 1..4) {
            for (tick in 1..40) {
                tMs += 50L
                tNs += 50_000_000L
                engine.onCommaTelemetry(CommaArTelemetry(vEgoMps = 20.0), gnssHealthy = true, nowMs = tMs, nowNanos = tNs)
            }
            // True displacement over 2.0 s at 20.8 m/s = 41.6 m (vs 40.0 m raw CAN = 1.04x)
            pos = pos.offsetBy(41.6, 0.0)
            engine.onRealGnssAnchor(pos, bearingDeg = 0.0, speedMps = 20.8, accuracyM = 4.0, nowMs = tMs, nowNanos = tNs)
        }
        val status = engine.statusSnapshot(tMs)
        assertTrue("Odo scale should adapt upward toward 1.04, got ${status.odoScaleFactor}", status.odoScaleFactor > 1.005)
    }
}

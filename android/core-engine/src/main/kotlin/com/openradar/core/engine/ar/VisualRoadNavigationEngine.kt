package com.openradar.core.engine.ar

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.normalizeBearingDeg
import com.openradar.core.engine.model.normalizeSignedDeltaDeg
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.navigation.NavStep
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Road polyline candidate supplied to [VisualRoadNavigationEngine] from either the active
 * navigation route, preloaded offline region packs, or live OSM/Overpass road queries.
 */
data class VisualRoadWay(
    val id: String,
    val name: String? = null,
    val points: List<GeoPoint>,
    val speedLimitMps: Double? = null,
    val isRampOrLink: Boolean = false,
    val isActiveRoute: Boolean = false,
)

/**
 * Mapped posted speed-limit transition boundary (where adjacent road segments change `maxspeed`)
 * used to snap longitudinal drift when 4K Atlas OCR or MFC TSR reads a new speed-limit sign.
 */
data class VisualSpeedZoneBoundary(
    val position: GeoPoint,
    val speedLimitMps: Double,
    val roadName: String? = null,
)

/**
 * Snapshot of nearby road geometry and visual landmarks for GPS-denied map-matching and anchoring.
 */
data class VisualNavMapContext(
    val routeGeometry: List<GeoPoint> = emptyList(),
    val routeSteps: List<NavStep> = emptyList(),
    val roadWays: List<VisualRoadWay> = emptyList(),
    val trafficSignals: List<GeoPoint> = emptyList(),
    val stopSigns: List<GeoPoint> = emptyList(),
    val speedZoneBoundaries: List<VisualSpeedZoneBoundary> = emptyList(),
)

enum class VisualNavAnchorKind(val shortLabel: String) {
    NONE("DR"),
    GNSS_ANCHOR("GNSS"),
    MAP_MATCH("ROAD"),
    CURVE_SIGNATURE("CURVE"),
    TRAFFIC_SIGNAL("SIGNAL"),
    STOP_SIGN("STOP"),
    SPEED_SIGN_ZONE("SIGN"),
    EXIT_GORE_VISION("GORE"),
    OPTICAL_FLOW("FLOW"),
}

data class VisualNavStatus(
    val active: Boolean = false,
    val seeded: Boolean = false,
    val estimatedAccuracyM: Double = 999.0,
    val distanceWithoutGnssM: Double = 0.0,
    val durationWithoutGnssSec: Double = 0.0,
    val mapMatched: Boolean = false,
    val matchedRoadName: String? = null,
    val lastAnchorKind: VisualNavAnchorKind = VisualNavAnchorKind.NONE,
    val lastAnchorCorrectionM: Double = 0.0,
    val lastAnchorAtMs: Long = 0L,
    val totalVisualAnchors: Int = 0,
    val odoScaleFactor: Double = 1.0,
    val steerCurvatureGain: Double = VisualRoadNavigationEngine.DEFAULT_STEER_CURVATURE_GAIN,
    val usingOpticalFlowFallback: Boolean = false,
)

data class VisualNavEstimate(
    val position: GeoPoint,
    val bearingDeg: Double,
    val speedMps: Double,
    val accuracyM: Double,
    val altitudeM: Double,
    val timestampNanos: Long,
    val status: VisualNavStatus,
)

/**
 * Pure-Kotlin Visual-Inertial & Roadway Map-Matching Navigation Engine for GPS-denied operation
 * (e.g., USB 3.0 RF interference on L1 1.575 GHz, tunnels, or urban canyons).
 *
 * Combines two tightly coupled phases:
 * - **Phase 1 (CAN Odometry + Vision Path Curvature + Road-Graph Map-Matching):**
 *   Online-calibrates wheel-speed scale (`vEgoMps`) and steering-to-curvature gain whenever real
 *   GNSS is healthy; during GNSS loss, integrates `vEgoMps` + Comma vision `path` curvature +
 *   steering curvature, locks onto the active route or OSM road graph, and snaps longitudinal
 *   drift using 1D curvature-signature correlation through bends and turns.
 * - **Phase 2 (Visual Landmark & Roadway Geometry Anchoring):**
 *   Eliminates long straight-highway drift by anchoring longitudinal position against:
 *   1. Traffic-light overhead pass-through (`TboxVisionSnapshot.trafficLight` vs OSM signals),
 *   2. Stop-sign pass-through (`TboxVisionSnapshot.stopSign` vs offline stop signs),
 *   3. 4K Atlas / MFC speed-limit sign changes vs mapped speed-zone boundaries,
 *   4. Exit-gore / road-edge widening (`telemetry.edges`) vs route ramp/fork steps & OSM links,
 *   5. Camera optical-flow motion fallback when CAN odometry is unavailable.
 */
class VisualRoadNavigationEngine {

    private data class CurvatureSample(
        val cumDistM: Double,
        val curvatureRadPerM: Double,
    )

    private data class PolylineProjection(
        val point: GeoPoint,
        val segmentIndex: Int,
        val distAlongSegM: Double,
        val cumDistM: Double,
        val crossTrackM: Double,
        val tangentBearingDeg: Double,
        val reverseAligned: Boolean,
        val cumDistances: DoubleArray,
    )

    private data class MatchedWayState(
        val way: VisualRoadWay,
        val projection: PolylineProjection,
        val headingDiffDeg: Double,
        val score: Double,
    )

    private var seeded: Boolean = false
    private var active: Boolean = false
    private var currentPos: GeoPoint = GeoPoint(0.0, 0.0)
    private var currentBearingDeg: Double = 0.0
    private var currentSpeedMps: Double = 0.0
    private var currentAltitudeM: Double = 0.0
    private var estimatedAccuracyM: Double = 999.0

    private var lastStepNanos: Long = 0L
    private var lastCommaTelemetryMs: Long = 0L
    private var blackoutStartMs: Long = 0L
    private var distanceWithoutGnssM: Double = 0.0
    private var totalDrivenM: Double = 0.0

    // Online-calibrated CAN odometry scale & signed steering-to-clockwise-curvature gain (rad/m per deg)
    // Openpilot convention: +steerDeg = CCW (left turn) -> negative clockwise bearing delta.
    private var odoScaleFactor: Double = 1.0
    private var signedSteerCurvatureGain: Double = -DEFAULT_STEER_CURVATURE_GAIN
    private var calGnssPos: GeoPoint? = null
    private var calGnssBearingDeg: Double = 0.0
    private var calGnssAtMs: Long = 0L
    private var calOdoDistAccumM: Double = 0.0
    private var calSteerDistAccumDegM: Double = 0.0

    // Map-matching & driven curvature correlation history
    private var mapContext: VisualNavMapContext = VisualNavMapContext()
    private var lastMatchedWayId: String? = null
    private var lastMatchedRoadName: String? = null
    private var isMapMatched: Boolean = false
    private val curvatureHistory = ArrayDeque<CurvatureSample>(CURVATURE_RING_CAPACITY)
    private var lastCurvatureSampleDistM: Double = -100.0
    private var lastCurveSnapMs: Long = 0L

    // Phase 2 visual landmark state machines
    private var signalVisibleStreak: Int = 0
    private var signalOverheadPending: Boolean = false
    private var signalOverheadPendingAtMs: Long = 0L
    private var lastSignalSnapMs: Long = 0L

    private var stopSignSeenStreak: Int = 0
    private var stopSignPending: Boolean = false
    private var stopSignPendingAtMs: Long = 0L
    private var lastStopSnapMs: Long = 0L

    private var lastSpeedZoneSnapMs: Long = 0L

    private var baselineRightEdgeM: Double = 0.0
    private var baselineLeftEdgeM: Double = 0.0
    private var rightGoreWideningStreak: Int = 0
    private var leftGoreWideningStreak: Int = 0
    private var lastGoreSnapMs: Long = 0L

    private var lastAnchorKind: VisualNavAnchorKind = VisualNavAnchorKind.NONE
    private var lastAnchorCorrectionM: Double = 0.0
    private var lastAnchorAtMs: Long = 0L
    private var totalVisualAnchors: Int = 0
    private var usingOpticalFlowFallback: Boolean = false

    @Synchronized
    fun reset() {
        seeded = false
        active = false
        currentPos = GeoPoint(0.0, 0.0)
        currentBearingDeg = 0.0
        currentSpeedMps = 0.0
        currentAltitudeM = 0.0
        estimatedAccuracyM = 999.0
        lastStepNanos = 0L
        lastCommaTelemetryMs = 0L
        blackoutStartMs = 0L
        distanceWithoutGnssM = 0.0
        totalDrivenM = 0.0
        calGnssPos = null
        calOdoDistAccumM = 0.0
        calSteerDistAccumDegM = 0.0
        lastMatchedWayId = null
        lastMatchedRoadName = null
        isMapMatched = false
        curvatureHistory.clear()
        lastCurvatureSampleDistM = -100.0
        lastCurveSnapMs = 0L
        signalVisibleStreak = 0
        signalOverheadPending = false
        lastSignalSnapMs = 0L
        stopSignSeenStreak = 0
        stopSignPending = false
        lastStopSnapMs = 0L
        lastSpeedZoneSnapMs = 0L
        baselineRightEdgeM = 0.0
        baselineLeftEdgeM = 0.0
        rightGoreWideningStreak = 0
        leftGoreWideningStreak = 0
        lastGoreSnapMs = 0L
        lastAnchorKind = VisualNavAnchorKind.NONE
        lastAnchorCorrectionM = 0.0
        lastAnchorAtMs = 0L
        totalVisualAnchors = 0
        usingOpticalFlowFallback = false
    }

    @Synchronized
    fun updateMapContext(context: VisualNavMapContext) {
        this.mapContext = context
    }

    /**
     * Cold-start seed (e.g., from persisted last parked position or coarse Android Network fix)
     * ONLY used when no real GNSS anchor has been established yet.
     */
    @Synchronized
    fun seedFromLastKnown(
        position: GeoPoint,
        bearingDeg: Double,
        altitudeM: Double = 0.0,
        accuracyM: Double = 45.0,
        nowNanos: Long = 0L,
    ) {
        if (!position.isValid() || seeded) return
        seeded = true
        currentPos = position
        currentBearingDeg = normalizeBearingDeg(bearingDeg)
        currentAltitudeM = altitudeM
        estimatedAccuracyM = accuracyM.coerceIn(10.0, 120.0)
        if (nowNanos > 0L) lastStepNanos = nowNanos
    }

    /**
     * Feeds a verified real GNSS fix (RaceBox, crisp System GPS <= 35 m, or Comma GNSS).
     * Re-anchors position/heading, exits visual DR mode cleanly, and online-calibrates
     * CAN odometry scale & steering curvature gain in the background.
     */
    @Synchronized
    fun onRealGnssAnchor(
        position: GeoPoint,
        bearingDeg: Double,
        speedMps: Double,
        accuracyM: Double,
        altitudeM: Double = 0.0,
        nowMs: Long,
        nowNanos: Long,
    ) {
        if (!position.isValid()) return
        val normBearing = if (bearingDeg.isFinite()) normalizeBearingDeg(bearingDeg) else currentBearingDeg

        // Online wheel-speed scale & steering gain calibration while driving on clean GNSS
        val prevCal = calGnssPos
        if (prevCal != null &&
            accuracyM <= 15.0 &&
            speedMps >= 5.0 &&
            (nowMs - calGnssAtMs) in 1_000L..12_000L
        ) {
            val gnssDist = prevCal.distanceMetersTo(position)
            if (gnssDist in 25.0..400.0 && calOdoDistAccumM in 20.0..450.0) {
                val ratio = gnssDist / calOdoDistAccumM
                if (ratio in 0.90..1.10) {
                    odoScaleFactor = (odoScaleFactor * 0.92 + ratio * 0.08).coerceIn(0.94, 1.06)
                }
                val dHeadingDeg = normalizeSignedDeltaDeg(calGnssBearingDeg, normBearing)
                val avgSteerDeg = calSteerDistAccumDegM / calOdoDistAccumM
                if (abs(dHeadingDeg) in 3.0..50.0 && abs(avgSteerDeg) in 6.0..180.0) {
                    val measuredCurvature = Math.toRadians(dHeadingDeg) / gnssDist
                    val sampleGain = measuredCurvature / avgSteerDeg
                    if (sampleGain.isFinite() && abs(sampleGain) in 0.00015..0.0025) {
                        signedSteerCurvatureGain = signedSteerCurvatureGain * 0.88 + sampleGain * 0.12
                    }
                }
                calGnssPos = position
                calGnssBearingDeg = normBearing
                calGnssAtMs = nowMs
                calOdoDistAccumM = 0.0
                calSteerDistAccumDegM = 0.0
            }
        } else if (accuracyM <= 15.0 && speedMps >= 4.0) {
            calGnssPos = position
            calGnssBearingDeg = normBearing
            calGnssAtMs = nowMs
            calOdoDistAccumM = 0.0
            calSteerDistAccumDegM = 0.0
        }

        seeded = true
        active = false
        usingOpticalFlowFallback = false
        currentPos = position
        if (speedMps >= 1.2 || !seeded) {
            currentBearingDeg = normBearing
        }
        currentSpeedMps = speedMps.coerceAtLeast(0.0)
        currentAltitudeM = altitudeM
        estimatedAccuracyM = accuracyM.coerceIn(3.0, 30.0)
        lastStepNanos = nowNanos
        blackoutStartMs = 0L
        distanceWithoutGnssM = 0.0
        lastAnchorKind = VisualNavAnchorKind.GNSS_ANCHOR
        lastAnchorCorrectionM = 0.0
        lastAnchorAtMs = nowMs
    }

    /**
     * Advances visual-inertial navigation on each Comma Four telemetry tick (~20 Hz).
     *
     * - While [gnssHealthy] is `true`, only accumulates calibration stats and returns `null`.
     * - While [gnssHealthy] is `false` (GPS jammed/lost), integrates CAN speed + Comma vision road
     *   path curvature + steering angle, runs road/route map-matching + curvature-signature
     *   correlation + visual exit-gore anchoring, and returns a [VisualNavEstimate].
     */
    @Synchronized
    fun onCommaTelemetry(
        telemetry: CommaArTelemetry,
        gnssHealthy: Boolean,
        nowMs: Long,
        nowNanos: Long,
    ): VisualNavEstimate? {
        val vEgo = telemetry.vEgoMps.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val steerDeg = telemetry.steerDeg.takeIf { it.isFinite() } ?: 0.0
        val prevStepNs = lastStepNanos
        val dtSec = if (prevStepNs > 0L && nowNanos > prevStepNs) {
            ((nowNanos - prevStepNs) / 1e9).coerceIn(0.0, 0.5)
        } else {
            0.05
        }
        lastCommaTelemetryMs = nowMs

        if (gnssHealthy) {
            // Accumulate CAN odometry & steering integrals for online auto-calibration
            if (vEgo >= 1.0 && dtSec > 0.0) {
                val rawDs = vEgo * dtSec
                calOdoDistAccumM += rawDs
                calSteerDistAccumDegM += steerDeg * rawDs
            }
            updateRoadEdgeBaseline(telemetry.edges, vEgo)
            active = false
            usingOpticalFlowFallback = false
            lastStepNanos = nowNanos
            return null
        }

        if (!seeded || !currentPos.isValid()) {
            lastStepNanos = nowNanos
            return null
        }

        if (!active) {
            active = true
            blackoutStartMs = nowMs
            distanceWithoutGnssM = 0.0
            curvatureHistory.clear()
            lastCurvatureSampleDistM = totalDrivenM
        }
        usingOpticalFlowFallback = false
        lastStepNanos = nowNanos

        // 1. Dead-reckoning step using calibrated wheel speed + vision road-path curvature + steering
        val ds = vEgo * odoScaleFactor * dtSec
        val pathCurvature = estimateVisionPathCurvature(telemetry.path)
        val steerCurvature = (steerDeg * signedSteerCurvatureGain).coerceIn(-MAX_CURVATURE_RAD_M, MAX_CURVATURE_RAD_M)
        val fusedCurvature = when {
            vEgo < 0.4 -> 0.0
            pathCurvature != null -> (0.72 * pathCurvature + 0.28 * steerCurvature).coerceIn(-MAX_CURVATURE_RAD_M, MAX_CURVATURE_RAD_M)
            else -> steerCurvature
        }

        val dBearingDeg = if (ds > 0.001) Math.toDegrees(fusedCurvature * ds) else 0.0
        val midBearingDeg = normalizeBearingDeg(currentBearingDeg + 0.5 * dBearingDeg)
        val predPos = if (ds > 0.001) currentPos.offsetBy(ds, midBearingDeg) else currentPos
        val predBearing = normalizeBearingDeg(currentBearingDeg + dBearingDeg)

        currentPos = predPos
        currentBearingDeg = predBearing
        currentSpeedMps = vEgo
        distanceWithoutGnssM += ds
        totalDrivenM += ds

        // Record rolling driven curvature every 5 m for curve-signature longitudinal correlation
        if (vEgo >= 2.0 && (totalDrivenM - lastCurvatureSampleDistM) >= CURVATURE_SAMPLE_STEP_M) {
            lastCurvatureSampleDistM = totalDrivenM
            if (curvatureHistory.size >= CURVATURE_RING_CAPACITY) {
                curvatureHistory.removeFirst()
            }
            curvatureHistory.addLast(CurvatureSample(totalDrivenM, fusedCurvature))
        }

        // 2. Phase 1: Road-Graph / Active-Route Map-Matching + Curvature-Signature Snap
        val matched = matchToBestRoadWay(currentPos, currentBearingDeg)
        if (matched != null) {
            isMapMatched = true
            lastMatchedWayId = matched.way.id
            lastMatchedRoadName = matched.way.name ?: lastMatchedRoadName
            estimatedAccuracyM = (estimatedAccuracyM + ds * MAP_MATCHED_DRIFT_RATE).coerceIn(6.0, MAX_DR_ACCURACY_M)

            // Smooth lateral pull onto road centerline (never teleports across lanes/blocks)
            val pullAlpha = if (matched.projection.crossTrackM <= 18.0) 0.42 else 0.25
            val latDelta = (matched.projection.point.lat - currentPos.lat) * pullAlpha
            val lonDelta = (matched.projection.point.lon - currentPos.lon) * pullAlpha
            val pulledPos = GeoPoint(currentPos.lat + latDelta, currentPos.lon + lonDelta)
            if (currentPos.distanceMetersTo(pulledPos) <= 6.0) {
                currentPos = pulledPos
            }

            // Gentle heading alignment with matched road tangent while moving
            if (vEgo >= 2.0 && matched.headingDiffDeg <= 32.0) {
                val hdErr = normalizeSignedDeltaDeg(currentBearingDeg, matched.projection.tangentBearingDeg)
                currentBearingDeg = normalizeBearingDeg(currentBearingDeg + hdErr * 0.20)
            }
            if (lastAnchorKind == VisualNavAnchorKind.NONE || lastAnchorKind == VisualNavAnchorKind.GNSS_ANCHOR) {
                lastAnchorKind = VisualNavAnchorKind.MAP_MATCH
            }

            // Longitudinal curvature-signature matching through bends & turns
            if (vEgo >= 4.0 && (nowMs - lastCurveSnapMs) >= CURVE_SNAP_COOLDOWN_MS) {
                maybeSnapByCurvatureSignature(matched, nowMs)
            }
        } else {
            isMapMatched = false
            estimatedAccuracyM = (estimatedAccuracyM + ds * FREE_DR_DRIFT_RATE).coerceIn(8.0, MAX_DR_ACCURACY_M)
        }

        // 3. Phase 2A: Visual Exit-Gore / Road-Edge Widening Anchoring
        maybeAnchorByRoadEdgeGore(telemetry.edges, vEgo, matched, nowMs)

        return buildEstimate(nowMs, nowNanos)
    }

    /**
     * Phase 2E: Video-only optical-flow dead-reckoning fallback when Comma CAN `vEgoMps` telemetry
     * is unavailable (e.g. disconnected CAN or camera-only mode). Suppressed automatically whenever
     * live Comma telemetry was received within the last 1.5 s.
     */
    @Synchronized
    fun onOpticalFlowSample(
        estimatedForwardMps: Double,
        estimatedYawRateRadPerSec: Double,
        gnssHealthy: Boolean,
        nowMs: Long,
        nowNanos: Long,
    ): VisualNavEstimate? {
        if (gnssHealthy || !seeded || !currentPos.isValid()) return null
        if (lastCommaTelemetryMs > 0L && (nowMs - lastCommaTelemetryMs) <= 1_500L) return null

        val prevStepNs = lastStepNanos
        val dtSec = if (prevStepNs > 0L && nowNanos > prevStepNs) {
            ((nowNanos - prevStepNs) / 1e9).coerceIn(0.0, 0.5)
        } else {
            0.1
        }
        lastStepNanos = nowNanos
        if (!active) {
            active = true
            blackoutStartMs = nowMs
            distanceWithoutGnssM = 0.0
        }
        usingOpticalFlowFallback = true

        val safeSpeed = estimatedForwardMps.takeIf { it.isFinite() }?.coerceIn(0.0, 45.0) ?: 0.0
        val safeYaw = estimatedYawRateRadPerSec.takeIf { it.isFinite() }?.coerceIn(-1.2, 1.2) ?: 0.0
        val ds = safeSpeed * dtSec
        val dBearingDeg = Math.toDegrees(safeYaw * dtSec)
        val midBearing = normalizeBearingDeg(currentBearingDeg + 0.5 * dBearingDeg)

        if (ds > 0.02) {
            currentPos = currentPos.offsetBy(ds, midBearing)
            currentBearingDeg = normalizeBearingDeg(currentBearingDeg + dBearingDeg)
            distanceWithoutGnssM += ds
            totalDrivenM += ds
        }
        currentSpeedMps = safeSpeed

        val matched = matchToBestRoadWay(currentPos, currentBearingDeg)
        if (matched != null) {
            isMapMatched = true
            lastMatchedWayId = matched.way.id
            lastMatchedRoadName = matched.way.name ?: lastMatchedRoadName
            val pulled = GeoPoint(
                currentPos.lat + (matched.projection.point.lat - currentPos.lat) * 0.35,
                currentPos.lon + (matched.projection.point.lon - currentPos.lon) * 0.35,
            )
            if (currentPos.distanceMetersTo(pulled) <= 6.0) currentPos = pulled
            estimatedAccuracyM = (estimatedAccuracyM + ds * 0.08).coerceIn(12.0, MAX_DR_ACCURACY_M)
        } else {
            isMapMatched = false
            estimatedAccuracyM = (estimatedAccuracyM + ds * 0.14).coerceIn(15.0, MAX_DR_ACCURACY_M)
        }
        if (lastAnchorKind == VisualNavAnchorKind.NONE || lastAnchorKind == VisualNavAnchorKind.GNSS_ANCHOR) {
            lastAnchorKind = VisualNavAnchorKind.OPTICAL_FLOW
        }
        return buildEstimate(nowMs, nowNanos)
    }

    /**
     * Phase 2B & 2C: Visual Traffic-Light and Stop-Sign Pass-Through Anchoring.
     * Detects when a tracked traffic signal or stop sign climbs to the top edge of the camera
     * frame and passes overhead while driving forward, then snaps longitudinal drift onto an
     * unambiguous mapped intersection node along the current road/route.
     */
    @Synchronized
    fun onVisionSnapshot(
        snapshot: TboxVisionSnapshot,
        nowMs: Long,
    ): Boolean {
        if (!active || !seeded) {
            signalVisibleStreak = 0
            signalOverheadPending = false
            stopSignSeenStreak = 0
            stopSignPending = false
            return false
        }

        var anchored = false

        // 1. Traffic-light pass-through detection
        val hasSignal = snapshot.trafficLight != TrafficLightState.NONE && snapshot.trafficLightConf >= 0.45f
        val topSignalBoxY1 = snapshot.boxes
            .filter { it.cls.equals("traffic_light", ignoreCase = true) && it.conf >= 0.40f }
            .minOfOrNull { it.y1 }
        if (hasSignal) {
            signalVisibleStreak++
            if (signalVisibleStreak >= 2 && (topSignalBoxY1 == null || topSignalBoxY1 <= 0.34f)) {
                signalOverheadPending = true
                signalOverheadPendingAtMs = nowMs
            }
        } else {
            if (signalOverheadPending &&
                (nowMs - signalOverheadPendingAtMs) <= 2_500L &&
                currentSpeedMps >= 2.2 &&
                (nowMs - lastSignalSnapMs) >= LANDMARK_SNAP_COOLDOWN_MS
            ) {
                signalOverheadPending = false
                if (snapToUniquePointLandmark(
                        landmarks = mapContext.trafficSignals,
                        minAheadM = -55.0,
                        maxAheadM = 85.0,
                        maxLateralM = 28.0,
                        stopBarOffsetM = 10.0,
                        anchorKind = VisualNavAnchorKind.TRAFFIC_SIGNAL,
                        targetAccuracyM = 8.0,
                        nowMs = nowMs,
                    )
                ) {
                    lastSignalSnapMs = nowMs
                    anchored = true
                }
            }
            if ((nowMs - signalOverheadPendingAtMs) > 2_500L) {
                signalOverheadPending = false
            }
            signalVisibleStreak = 0
        }

        // 2. Stop-sign pass-through detection
        val hasStop = snapshot.stopSign && snapshot.stopSignConf >= 0.48f
        if (hasStop) {
            stopSignSeenStreak++
            if (stopSignSeenStreak >= 2) {
                stopSignPending = true
                stopSignPendingAtMs = nowMs
            }
        } else {
            if (stopSignPending &&
                (nowMs - stopSignPendingAtMs) <= 4_000L &&
                currentSpeedMps >= 1.5 &&
                (nowMs - lastStopSnapMs) >= LANDMARK_SNAP_COOLDOWN_MS
            ) {
                stopSignPending = false
                if (snapToUniquePointLandmark(
                        landmarks = mapContext.stopSigns,
                        minAheadM = -45.0,
                        maxAheadM = 75.0,
                        maxLateralM = 24.0,
                        stopBarOffsetM = 6.0,
                        anchorKind = VisualNavAnchorKind.STOP_SIGN,
                        targetAccuracyM = 8.0,
                        nowMs = nowMs,
                    )
                ) {
                    lastStopSnapMs = nowMs
                    anchored = true
                }
            }
            if ((nowMs - stopSignPendingAtMs) > 4_000L) {
                stopSignPending = false
            }
            stopSignSeenStreak = 0
        }

        return anchored
    }

    /**
     * Phase 2D: Speed-Limit Sign Transition Anchoring (powered by 4K WDR Atlas OCR or OEM MFC TSR).
     * When a new posted speed limit is visually confirmed that differs from the prior posted limit,
     * snaps longitudinal position onto a unique matching mapped speed-zone boundary along our corridor.
     */
    @Synchronized
    fun onSpeedSignConfirmed(
        newSpeedLimitMps: Double,
        previousSpeedLimitMps: Double?,
        nowMs: Long,
    ): Boolean {
        if (!active || !seeded) return false
        if (!newSpeedLimitMps.isFinite() || newSpeedLimitMps < 4.0) return false
        if (previousSpeedLimitMps != null && abs(newSpeedLimitMps - previousSpeedLimitMps) < 2.0) return false
        if ((nowMs - lastSpeedZoneSnapMs) < SPEED_SIGN_SNAP_COOLDOWN_MS) return false

        val matchingZones = mapContext.speedZoneBoundaries
            .filter { abs(it.speedLimitMps - newSpeedLimitMps) <= 1.6 }
            .map { it.position }
        if (matchingZones.isEmpty()) return false

        val snapped = snapToUniquePointLandmark(
            landmarks = matchingZones,
            minAheadM = -110.0,
            maxAheadM = 110.0,
            maxLateralM = 35.0,
            stopBarOffsetM = 0.0,
            anchorKind = VisualNavAnchorKind.SPEED_SIGN_ZONE,
            targetAccuracyM = 10.0,
            nowMs = nowMs,
        )
        if (snapped) {
            lastSpeedZoneSnapMs = nowMs
        }
        return snapped
    }

    @Synchronized
    fun statusSnapshot(nowMs: Long = System.currentTimeMillis()): VisualNavStatus = VisualNavStatus(
        active = active,
        seeded = seeded,
        estimatedAccuracyM = estimatedAccuracyM,
        distanceWithoutGnssM = distanceWithoutGnssM,
        durationWithoutGnssSec = if (active && blackoutStartMs > 0L) {
            ((nowMs - blackoutStartMs).coerceAtLeast(0L)) / 1_000.0
        } else {
            0.0
        },
        mapMatched = isMapMatched,
        matchedRoadName = lastMatchedRoadName,
        lastAnchorKind = lastAnchorKind,
        lastAnchorCorrectionM = lastAnchorCorrectionM,
        lastAnchorAtMs = lastAnchorAtMs,
        totalVisualAnchors = totalVisualAnchors,
        odoScaleFactor = odoScaleFactor,
        steerCurvatureGain = abs(signedSteerCurvatureGain),
        usingOpticalFlowFallback = usingOpticalFlowFallback,
    )

    private fun buildEstimate(nowMs: Long, nowNanos: Long): VisualNavEstimate = VisualNavEstimate(
        position = currentPos,
        bearingDeg = currentBearingDeg,
        speedMps = currentSpeedMps,
        accuracyM = estimatedAccuracyM,
        altitudeM = currentAltitudeM,
        timestampNanos = nowNanos,
        status = statusSnapshot(nowMs),
    )

    private fun updateRoadEdgeBaseline(edges: List<CommaArLane>, vEgo: Double) {
        if (vEgo < 8.0 || edges.size < 2) return
        val leftY = sampleEdgeYAtRange(edges[0].pts, 18.0, 32.0)
        val rightY = sampleEdgeYAtRange(edges[1].pts, 18.0, 32.0)
        if (leftY != null && leftY in -14.0..-1.5) {
            baselineLeftEdgeM = if (baselineLeftEdgeM == 0.0) leftY else (baselineLeftEdgeM * 0.96 + leftY * 0.04)
        }
        if (rightY != null && rightY in 1.5..14.0) {
            baselineRightEdgeM = if (baselineRightEdgeM == 0.0) rightY else (baselineRightEdgeM * 0.96 + rightY * 0.04)
        }
    }

    private fun maybeAnchorByRoadEdgeGore(
        edges: List<CommaArLane>,
        vEgo: Double,
        matched: MatchedWayState?,
        nowMs: Long,
    ) {
        if (vEgo < 10.0 || edges.size < 2) {
            rightGoreWideningStreak = 0
            leftGoreWideningStreak = 0
            return
        }
        val leftY = sampleEdgeYAtRange(edges[0].pts, 18.0, 32.0)
        val rightY = sampleEdgeYAtRange(edges[1].pts, 18.0, 32.0)

        var detectedSide = 0 // +1 = right exit/fork, -1 = left exit/fork
        if (rightY != null && rightY in 1.5..22.0) {
            if (baselineRightEdgeM == 0.0) {
                baselineRightEdgeM = rightY
            } else if ((rightY - baselineRightEdgeM) >= GORE_WIDENING_THRESHOLD_M) {
                rightGoreWideningStreak++
                if (rightGoreWideningStreak >= 4) detectedSide = +1
            } else {
                rightGoreWideningStreak = 0
                baselineRightEdgeM = baselineRightEdgeM * 0.96 + rightY * 0.04
            }
        }
        if (leftY != null && leftY in -22.0..-1.5) {
            if (baselineLeftEdgeM == 0.0) {
                baselineLeftEdgeM = leftY
            } else if ((baselineLeftEdgeM - leftY) >= GORE_WIDENING_THRESHOLD_M) {
                leftGoreWideningStreak++
                if (leftGoreWideningStreak >= 4 && detectedSide == 0) detectedSide = -1
            } else {
                leftGoreWideningStreak = 0
                baselineLeftEdgeM = baselineLeftEdgeM * 0.96 + leftY * 0.04
            }
        }

        if (detectedSide == 0 || (nowMs - lastGoreSnapMs) < GORE_SNAP_COOLDOWN_MS) return

        // Gather candidate ramp/fork anchors from active route steps + OSM *_link road endpoints
        val rampCandidates = ArrayList<GeoPoint>()
        for (step in mapContext.routeSteps) {
            val matchesSide = when (step.maneuver) {
                NavManeuverType.RAMP_RIGHT, NavManeuverType.FORK_RIGHT, NavManeuverType.MERGE_RIGHT, NavManeuverType.SLIGHT_RIGHT ->
                    detectedSide > 0
                NavManeuverType.RAMP_LEFT, NavManeuverType.FORK_LEFT, NavManeuverType.MERGE_LEFT, NavManeuverType.SLIGHT_LEFT ->
                    detectedSide < 0
                else -> false
            }
            if (matchesSide && step.maneuverLocation.isValid()) {
                rampCandidates.add(step.maneuverLocation)
            }
        }
        for (way in mapContext.roadWays) {
            if (!way.isRampOrLink || way.points.size < 2) continue
            rampCandidates.add(way.points.first())
            rampCandidates.add(way.points.last())
        }
        if (rampCandidates.isEmpty()) return

        // The gore visually opens ~25 m ahead of the vehicle!
        val snapped = snapToUniquePointLandmark(
            landmarks = rampCandidates,
            minAheadM = -40.0,
            maxAheadM = 135.0,
            maxLateralM = 35.0,
            stopBarOffsetM = 25.0,
            anchorKind = VisualNavAnchorKind.EXIT_GORE_VISION,
            targetAccuracyM = 11.0,
            nowMs = nowMs,
            preferredWay = matched,
        )
        if (snapped) {
            lastGoreSnapMs = nowMs
            rightGoreWideningStreak = 0
            leftGoreWideningStreak = 0
        }
    }

    private fun snapToUniquePointLandmark(
        landmarks: List<GeoPoint>,
        minAheadM: Double,
        maxAheadM: Double,
        maxLateralM: Double,
        stopBarOffsetM: Double,
        anchorKind: VisualNavAnchorKind,
        targetAccuracyM: Double,
        nowMs: Long,
        preferredWay: MatchedWayState? = null,
    ): Boolean {
        if (landmarks.isEmpty()) return false
        val headingRad = Math.toRadians(currentBearingDeg)
        val cosH = cos(headingRad)
        val sinH = sin(headingRad)
        val cosLat = cos(Math.toRadians(currentPos.lat)).coerceAtLeast(0.15)

        data class Hit(val point: GeoPoint, val forwardM: Double, val lateralM: Double)
        val hits = ArrayList<Hit>(4)
        for (lm in landmarks) {
            if (!lm.isValid()) continue
            val dNorth = (lm.lat - currentPos.lat) * 111_320.0
            val dEast = (lm.lon - currentPos.lon) * 111_320.0 * cosLat
            val fwd = dNorth * cosH + dEast * sinH
            val lat = -dNorth * sinH + dEast * cosH
            if (fwd in minAheadM..maxAheadM && abs(lat) <= maxLateralM) {
                // Deduplicate clustered nodes (e.g. dual traffic-signal poles at the same intersection)
                val merged = hits.any { it.point.distanceMetersTo(lm) <= 35.0 }
                if (!merged) {
                    hits.add(Hit(lm, fwd, lat))
                }
            }
        }
        // Require a single unambiguous landmark in the corridor so closely spaced downtown intersections never cross-snap
        if (hits.size != 1) return false

        val target = hits[0]
        val deltaLongitudinalM = (target.forwardM - stopBarOffsetM).coerceIn(-MAX_LANDMARK_SNAP_M, MAX_LANDMARK_SNAP_M)
        if (abs(deltaLongitudinalM) < 2.5) {
            // Already dead-on — still tighten uncertainty and credit visual confirmation!
            estimatedAccuracyM = min(estimatedAccuracyM, targetAccuracyM)
            recordAnchor(anchorKind, 0.0, nowMs)
            return true
        }

        val dampedShiftM = deltaLongitudinalM * LANDMARK_SNAP_DAMPING
        val way = preferredWay ?: matchToBestRoadWay(currentPos, currentBearingDeg)
        if (way != null) {
            val dirSign = if (way.projection.reverseAligned) -1.0 else 1.0
            val targetCum = way.projection.cumDistM + dirSign * dampedShiftM
            val shifted = samplePointAlongPolyline(way.way.points, way.projection.cumDistances, targetCum)
            if (shifted != null) {
                currentPos = shifted.first
                currentBearingDeg = if (way.projection.reverseAligned) {
                    normalizeBearingDeg(shifted.second + 180.0)
                } else {
                    shifted.second
                }
            } else {
                currentPos = currentPos.offsetBy(dampedShiftM, currentBearingDeg)
            }
        } else {
            currentPos = currentPos.offsetBy(dampedShiftM, currentBearingDeg)
        }

        estimatedAccuracyM = min(estimatedAccuracyM, targetAccuracyM + abs(deltaLongitudinalM) * 0.15)
        recordAnchor(anchorKind, dampedShiftM, nowMs)
        return true
    }

    private fun maybeSnapByCurvatureSignature(matched: MatchedWayState, nowMs: Long) {
        if (curvatureHistory.size < 8) return
        val samples = curvatureHistory.toList()
        val latestDist = samples.last().cumDistM
        val windowSpanM = latestDist - samples.first().cumDistM
        if (windowSpanM < 35.0) return

        // Require a clear geometric bend (radius < ~310 m) so straight roads never hallucinate shifts
        var peakCurv = 0.0
        for (s in samples) {
            val a = abs(s.curvatureRadPerM)
            if (a > peakCurv) peakCurv = a
        }
        if (peakCurv < MIN_SIGNATURE_CURVATURE_RAD_M) return

        val pts = matched.way.points
        val cum = matched.projection.cumDistances
        if (pts.size < 4 || cum.isEmpty()) return
        val dirSign = if (matched.projection.reverseAligned) -1.0 else 1.0
        val totalWayLen = cum.last()
        val baseS = matched.projection.cumDistM
        val maxShiftM = (estimatedAccuracyM * 1.5).coerceIn(30.0, 120.0)

        fun evaluateShift(shiftM: Double): Pair<Double, Double>? {
            // Returns (l1Error, cosineSimilarity) across the trailing curvature window
            var dot = 0.0
            var normDrivenSq = 0.0
            var normMapSq = 0.0
            var l1Sum = 0.0
            var validCount = 0

            for (sample in samples) {
                val backDist = latestDist - sample.cumDistM
                val queryS = baseS + dirSign * (shiftM - backDist)
                if (queryS < 8.0 || queryS > totalWayLen - 8.0) continue
                val mapCurv = samplePolylineCurvature(pts, cum, queryS, dirSign) ?: continue
                val dCurv = sample.curvatureRadPerM
                dot += dCurv * mapCurv
                normDrivenSq += dCurv * dCurv
                normMapSq += mapCurv * mapCurv
                l1Sum += abs(dCurv - mapCurv)
                validCount++
            }
            if (validCount < 6 || normDrivenSq < 1e-7 || normMapSq < 1e-7) return null
            val cosSim = dot / sqrt(normDrivenSq * normMapSq)
            val meanL1 = l1Sum / validCount
            return meanL1 to cosSim
        }

        val zeroScore = evaluateShift(0.0) ?: return
        var bestShiftM = 0.0
        var bestL1 = zeroScore.first
        var bestCos = zeroScore.second
        var secondBestL1 = Double.POSITIVE_INFINITY

        var s = -maxShiftM
        while (s <= maxShiftM + 0.1) {
            val res = evaluateShift(s)
            if (res != null) {
                val (l1, cosSim) = res
                if (cosSim >= 0.72 && l1 < bestL1) {
                    if (abs(s - bestShiftM) >= 15.0) {
                        secondBestL1 = min(secondBestL1, bestL1)
                    }
                    bestL1 = l1
                    bestCos = cosSim
                    bestShiftM = s
                } else if (abs(s - bestShiftM) >= 15.0 && l1 < secondBestL1) {
                    secondBestL1 = l1
                }
            }
            s += 5.0
        }

        // Apply only if the shifted bend is unmistakably better than zero shift and unambiguous!
        val clearImprovement = bestL1 <= zeroScore.first * 0.68
        val unambiguousPeak = secondBestL1 > bestL1 * 1.12 || abs(bestShiftM) <= 25.0
        if (abs(bestShiftM) >= 6.0 && bestCos >= 0.75 && clearImprovement && unambiguousPeak) {
            val dampedShift = (bestShiftM * 0.65).coerceIn(-MAX_LANDMARK_SNAP_M, MAX_LANDMARK_SNAP_M)
            val targetCum = baseS + dirSign * dampedShift
            val snapped = samplePointAlongPolyline(pts, cum, targetCum)
            if (snapped != null) {
                currentPos = snapped.first
                currentBearingDeg = if (matched.projection.reverseAligned) {
                    normalizeBearingDeg(snapped.second + 180.0)
                } else {
                    snapped.second
                }
                estimatedAccuracyM = min(estimatedAccuracyM, 9.0 + abs(bestShiftM) * 0.12)
                lastCurveSnapMs = nowMs
                recordAnchor(VisualNavAnchorKind.CURVE_SIGNATURE, dampedShift, nowMs)
            }
        }
    }

    private fun recordAnchor(kind: VisualNavAnchorKind, correctionM: Double, nowMs: Long) {
        lastAnchorKind = kind
        lastAnchorCorrectionM = correctionM
        lastAnchorAtMs = nowMs
        totalVisualAnchors++
    }

    private fun matchToBestRoadWay(pos: GeoPoint, headingDeg: Double): MatchedWayState? {
        val searchRadiusM = (estimatedAccuracyM * 1.6 + 24.0).coerceIn(32.0, 120.0)
        val candidates = ArrayList<VisualRoadWay>(mapContext.roadWays.size + 1)
        if (mapContext.routeGeometry.size >= 2) {
            candidates.add(
                VisualRoadWay(
                    id = ACTIVE_ROUTE_WAY_ID,
                    name = mapContext.routeSteps.firstOrNull { it.roadName.isNotBlank() }?.roadName,
                    points = mapContext.routeGeometry,
                    isActiveRoute = true,
                ),
            )
        }
        candidates.addAll(mapContext.roadWays)

        var best: MatchedWayState? = null
        for (way in candidates) {
            if (way.points.size < 2) continue
            val proj = projectOntoWay(
                pos = pos,
                headingDeg = headingDeg,
                points = way.points,
                allowReverse = !way.isActiveRoute,
            ) ?: continue
            if (proj.crossTrackM > searchRadiusM) continue
            val headingDiff = abs(normalizeSignedDeltaDeg(headingDeg, proj.tangentBearingDeg))
            if (headingDiff > MAX_MATCH_HEADING_DIFF_DEG) continue

            val routeBonus = if (way.isActiveRoute) 9.0 else 0.0
            val continuityBonus = if (way.id == lastMatchedWayId) 4.5 else 0.0
            val score = proj.crossTrackM + headingDiff * 0.55 - routeBonus - continuityBonus
            if (best == null || score < best.score) {
                best = MatchedWayState(way = way, projection = proj, headingDiffDeg = headingDiff, score = score)
            }
        }
        return best
    }

    private fun projectOntoWay(
        pos: GeoPoint,
        headingDeg: Double,
        points: List<GeoPoint>,
        allowReverse: Boolean,
    ): PolylineProjection? {
        if (points.size < 2) return null
        val cum = DoubleArray(points.size)
        var acc = 0.0
        for (i in 1 until points.size) {
            acc += points[i - 1].distanceMetersTo(points[i])
            cum[i] = acc
        }
        if (acc < 1.0) return null

        val cosLat = cos(Math.toRadians(pos.lat)).coerceAtLeast(0.15)
        var bestDistSq = Double.POSITIVE_INFINITY
        var bestSeg = 0
        var bestT = 0.0
        var bestPt = points[0]
        var bestSegLen = 1.0
        var bestTangent = 0.0
        var bestReverse = false

        for (i in 0 until points.lastIndex) {
            val a = points[i]
            val b = points[i + 1]
            val ax = (a.lon - pos.lon) * 111_320.0 * cosLat
            val ay = (a.lat - pos.lat) * 111_320.0
            val bx = (b.lon - pos.lon) * 111_320.0 * cosLat
            val by = (b.lat - pos.lat) * 111_320.0
            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            if (lenSq < 1e-4) continue

            val t = (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
            val px = ax + t * dx
            val py = ay + t * dy
            val dSq = px * px + py * py

            val fwdBearing = normalizeBearingDeg(Math.toDegrees(atan2(dx, dy)))
            val fwdDiff = abs(normalizeSignedDeltaDeg(headingDeg, fwdBearing))
            val revBearing = normalizeBearingDeg(fwdBearing + 180.0)
            val revDiff = abs(normalizeSignedDeltaDeg(headingDeg, revBearing))
            val useReverse = allowReverse && revDiff < fwdDiff
            val effDiff = if (useReverse) revDiff else fwdDiff

            // Small heading penalty inside segment selection prevents grabbing the wrong leg of an intersection
            val weightedSq = dSq + (effDiff * 0.35) * (effDiff * 0.35)
            if (weightedSq < bestDistSq) {
                bestDistSq = weightedSq
                bestSeg = i
                bestT = t
                bestSegLen = sqrt(lenSq)
                bestPt = GeoPoint(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
                bestTangent = if (useReverse) revBearing else fwdBearing
                bestReverse = useReverse
            }
        }
        val trueCrossTrackM = pos.distanceMetersTo(bestPt)
        val distAlong = bestT * bestSegLen
        return PolylineProjection(
            point = bestPt,
            segmentIndex = bestSeg,
            distAlongSegM = distAlong,
            cumDistM = (cum[bestSeg] + distAlong).coerceIn(0.0, acc),
            crossTrackM = trueCrossTrackM,
            tangentBearingDeg = bestTangent,
            reverseAligned = bestReverse,
            cumDistances = cum,
        )
    }

    companion object {
        const val DEFAULT_STEER_CURVATURE_GAIN = 0.00058 // ~15:1 steering rack & 2.9 m wheelbase
        private const val MAX_CURVATURE_RAD_M = 0.14 // >= 7 m min turning radius
        private const val MAP_MATCHED_DRIFT_RATE = 0.022 // ~2.2% longitudinal drift along locked road
        private const val FREE_DR_DRIFT_RATE = 0.060
        private const val MAX_DR_ACCURACY_M = 180.0
        private const val MAX_MATCH_HEADING_DIFF_DEG = 45.0
        private const val CURVATURE_SAMPLE_STEP_M = 5.0
        private const val CURVATURE_RING_CAPACITY = 30 // 150 m rolling curvature window
        private const val MIN_SIGNATURE_CURVATURE_RAD_M = 0.0032 // radius < ~312 m
        private const val CURVE_SNAP_COOLDOWN_MS = 4_000L
        private const val LANDMARK_SNAP_COOLDOWN_MS = 5_000L
        private const val SPEED_SIGN_SNAP_COOLDOWN_MS = 8_000L
        private const val GORE_SNAP_COOLDOWN_MS = 8_000L
        private const val GORE_WIDENING_THRESHOLD_M = 2.8
        private const val MAX_LANDMARK_SNAP_M = 75.0
        private const val LANDMARK_SNAP_DAMPING = 0.72
        private const val ACTIVE_ROUTE_WAY_ID = "__active_route__"

        /**
         * Fits signed clockwise road curvature `κ` (rad/m, positive = curving RIGHT) from Comma's
         * vision model path polyline `[[xFwd, yRight, zDown], ...]` over `xFwd in [6..30] m` using
         * least-squares quadratic fit `yRight(x) ≈ 0.5 * κ * x²`.
         */
        fun estimateVisionPathCurvature(pathPts: List<List<Double>>): Double? {
            if (pathPts.size < 4) return null
            var num = 0.0
            var den = 0.0
            var count = 0
            for (pt in pathPts) {
                if (pt.size < 2) continue
                val x = pt[0]
                val yRight = pt[1]
                if (!x.isFinite() || !yRight.isFinite()) continue
                if (x < 6.0 || x > 32.0) continue
                val x2 = x * x
                num += 2.0 * x2 * yRight
                den += x2 * x2
                count++
            }
            if (count < 3 || den < 1e-3) return null
            return (num / den).coerceIn(-MAX_CURVATURE_RAD_M, MAX_CURVATURE_RAD_M)
        }

        private fun sampleEdgeYAtRange(pts: List<List<Double>>, minX: Double, maxX: Double): Double? {
            var sum = 0.0
            var n = 0
            for (pt in pts) {
                if (pt.size < 2) continue
                val x = pt[0]
                val y = pt[1]
                if (!x.isFinite() || !y.isFinite()) continue
                if (x in minX..maxX) {
                    sum += y
                    n++
                }
            }
            return if (n > 0) sum / n else null
        }

        /**
         * Interpolates a point and forward tangent bearing at cumulative distance [targetCumM] along [points].
         */
        fun samplePointAlongPolyline(
            points: List<GeoPoint>,
            cum: DoubleArray,
            targetCumM: Double,
        ): Pair<GeoPoint, Double>? {
            if (points.size < 2 || cum.size != points.size) return null
            val total = cum.last()
            if (total < 1.0) return null
            val clamped = targetCumM.coerceIn(0.0, total)
            var lo = 0
            var hi = cum.lastIndex - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (cum[mid] <= clamped) lo = mid else hi = mid - 1
            }
            val segLen = (cum[lo + 1] - cum[lo]).coerceAtLeast(1e-3)
            val t = ((clamped - cum[lo]) / segLen).coerceIn(0.0, 1.0)
            val a = points[lo]
            val b = points[lo + 1]
            val p = GeoPoint(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
            val bearing = a.bearingDegreesTo(b)
            return p to bearing
        }

        /**
         * Computes signed clockwise geometric curvature (rad/m) of a map polyline at distance [sM]
         * along direction [dirSign] (`+1.0` forward, `-1.0` reverse) over a `16 m` chord.
         */
        fun samplePolylineCurvature(
            points: List<GeoPoint>,
            cum: DoubleArray,
            sM: Double,
            dirSign: Double,
        ): Double? {
            val halfSpan = 8.0
            val pPrev = samplePointAlongPolyline(points, cum, sM - dirSign * halfSpan) ?: return null
            val pNext = samplePointAlongPolyline(points, cum, sM + dirSign * halfSpan) ?: return null
            val bPrev = if (dirSign < 0.0) normalizeBearingDeg(pPrev.second + 180.0) else pPrev.second
            val bNext = if (dirSign < 0.0) normalizeBearingDeg(pNext.second + 180.0) else pNext.second
            val dBearingRad = Math.toRadians(normalizeSignedDeltaDeg(bPrev, bNext))
            return (dBearingRad / (2.0 * halfSpan)).coerceIn(-MAX_CURVATURE_RAD_M, MAX_CURVATURE_RAD_M)
        }
    }
}

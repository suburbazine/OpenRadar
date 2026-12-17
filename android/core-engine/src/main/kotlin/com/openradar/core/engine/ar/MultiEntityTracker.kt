package com.openradar.core.engine.ar

import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class TrackedEntityKind(
    val label: String,
    val nominalWidthM: Double,
    val halfWidthM: Double,
    val isVulnerable: Boolean,
    val isMotorVehicle: Boolean,
) {
    CAR("CAR", 1.85, 0.92, false, true),
    TRUCK("TRUCK", 2.55, 1.28, false, true),
    BUS("BUS", 2.55, 1.28, false, true),
    MOTORCYCLE("MOTO", 0.78, 0.45, true, true),
    BICYCLE("BIKE", 0.65, 0.45, true, false),
    PEDESTRIAN("PED", 0.55, 0.42, true, false),
    ANIMAL("ANIMAL", 0.85, 0.50, true, false),
    ;

    val isHeavyVehicle: Boolean get() = this == TRUCK || this == BUS

    fun isCompatibleWith(other: TrackedEntityKind): Boolean = when {
        this == other -> true
        isMotorVehicle && other.isMotorVehicle && this != MOTORCYCLE && other != MOTORCYCLE -> true
        (this == BICYCLE && other == MOTORCYCLE) || (this == MOTORCYCLE && other == BICYCLE) -> true
        else -> false
    }
}

enum class PathIntersectKind(val shortLabel: String) {
    NONE("CLEAR"),
    ADJACENT_CUT_IN("CUT-IN"),
    CROSS_TRAFFIC("CROSS TRAFFIC"),
    DRIFTING_VEHICLE("LANE DRIFT"),
    PEDESTRIAN_INTERSECT("PATH HAZARD"),
}

enum class TrackThreatLevel {
    CALM,
    CAUTION,
    CRITICAL,
}

data class RawEntityObservation(
    val kind: TrackedEntityKind,
    val conf: Float,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val radarTrackId: Int? = null,
    val radarLeadIndex: Int = -1,
    val radarOnly: Boolean = false,
    val radarRcsDbsm: Int? = null,
    val radarARelMps2: Double = 0.0,
    val isSyntheticTaillight: Boolean = false,
)

data class TrackedEntityState(
    val trackId: Int,
    val kind: TrackedEntityKind,
    val conf: Float,
    val xFwdM: Double,
    val yRightM: Double,
    val vxRelMps: Double,
    val vyRelMps: Double,
    val radarAnchored: Boolean,
    val ageFrames: Int,
    val confirmed: Boolean,
    val predictedPathCarFrame: List<CarFramePoint>,
    val intersectKind: PathIntersectKind,
    val threatLevel: TrackThreatLevel,
    val timeToIntersectSec: Double?,
    val minPathClearanceM: Double,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val radarTrackId: Int? = null,
    val radarLeadIndex: Int = -1,
    val radarOnly: Boolean = false,
    val radarRcsDbsm: Int? = null,
    val radarARelMps2: Double = 0.0,
)

data class PathIntersectAlert(
    val trackId: Int,
    val kind: PathIntersectKind,
    val severity: LeadAssistSeverity,
    val entityKind: TrackedEntityKind,
    val distanceMeters: Double,
    val timeToIntersectSec: Double,
    val lateralSide: String,
    val headline: String,
    val spokenText: String,
)

data class MultiEntityTrackingSnapshot(
    val entities: List<TrackedEntityState> = emptyList(),
    val confirmedCount: Int = 0,
    val activeAlert: PathIntersectAlert? = null,
    val slopeScaleFactor: Double = 1.0,
    val updatedAtMs: Long = 0L,
)

/**
 * Accuracy-first Multi-Object 3D Kalman Tracker + Per-Entity Trajectory Plotter +
 * Ego-Path Intersection Driver Intelligence Engine.
 *
 * Pipeline per vision frame:
 * 1. **Fused 3D Depth Extraction:** Combines exact calibrated `M^-1` ground-plane homography
 *    with class-width monocular priors (immune to road crests/hills) and Comma millimeter-wave
 *    radar lead anchoring (with adaptive road-slope scale estimation).
 * 2. **2D Constant-Velocity Kalman Filter (`[xFwd, yRight, vxRel, vyRel]`):** Full 4x4 covariance
 *    update with Mahalanobis + 2D IoU association so vehicle identities stay locked across frames.
 * 3. **2.5-Second World-Space Path Plotting:** Projects each confirmed entity's predicted future
 *    asphalt ribbon `(x0 + (vEgo + vxRel)*t, y0 + vyRel*t)` into the live AR camera frame.
 * 4. **Path-Intersect Driver Intelligence (CPA / TTI):** Tests every confirmed entity's vector
 *    against Comma's curved ego `path` spline with strict multi-frame hysteresis to catch
 *    adjacent-lane cut-ins, drifting vehicles, cross-traffic, and vulnerable road users with
 *    minimal false positives.
 */
class MultiEntityTracker {

    private data class ProjectedObservation(
        val raw: RawEntityObservation,
        val xFwdM: Double,
        val yRightM: Double,
        val radarAnchored: Boolean,
        val radarVxRelMps: Double?,
        val radarVyRightMps: Double?,
        val radarARelMps2: Double?,
        val radarRcsDbsm: Int?,
        val radarTrackId: Int?,
        val radarLeadIndex: Int,
        val measVarX: Double,
        val measVarY: Double,
    )

    private class TrackState(
        val id: Int,
        var kind: TrackedEntityKind,
        var conf: Float,
        var x: Double,
        var y: Double,
        var vx: Double,
        var vy: Double,
        var x1: Float,
        var y1: Float,
        var x2: Float,
        var y2: Float,
        var lastSeenMs: Long,
        var radarAnchored: Boolean = false,
        var radarTrackId: Int? = null,
        var radarLeadIndex: Int = -1,
        var radarOnly: Boolean = false,
        var radarRcsDbsm: Int? = null,
        var radarARelMps2: Double = 0.0,
        var ageFrames: Int = 1,
        var missedFrames: Int = 0,
        var convergingStreak: Int = 0,
        var carDowngradeStreak: Int = 0,
        var lastAlertKind: PathIntersectKind = PathIntersectKind.NONE,
        var outerRoadLatM: Double = 0.0,
        var prevRoadLatM: Double = 0.0,
        var roadLatVelMps: Double = 0.0,
        var prevBearingRad: Double = 0.0,
        var bearingRateRadPerSec: Double = 0.0,
        var roadLatUpdates: Int = 0,
        var latSignStreak: Int = 0,
        var latMoveOriginM: Double = 0.0,
        var prevWorldX: Double = 0.0,
        var longSignStreak: Int = 0,
        var longMoveOriginWorldX: Double = 0.0,
    ) {
        // 4x4 symmetric covariance P stored row-major: [x, y, vx, vy]
        val p = doubleArrayOf(
            4.0, 0.0, 0.0, 0.0,
            0.0, 1.5, 0.0, 0.0,
            0.0, 0.0, 12.0, 0.0,
            0.0, 0.0, 0.0, 4.0,
        )

        fun predict(dtSec: Double) {
            if (dtSec <= 0.0) return
            x += vx * dtSec
            y += vy * dtSec
            // Velocity damping when coasting without measurement prevents runaway arrows & drifting boxes
            if (missedFrames > 0) {
                if (radarAnchored) {
                    vx *= 0.90
                    vy *= 0.85
                } else {
                    vx *= 0.65
                    vy *= 0.55
                    roadLatVelMps *= 0.55
                }
            }

            // P = F P F^T + Q  (block-diagonal for x/vx and y/vy)
            val dt2 = dtSec * dtSec
            val qPosX = 0.35 * dt2 + 0.04
            val qVelX = 2.4 * dtSec
            val qPosY = 0.14 * dt2 + 0.02
            val qVelY = 1.4 * dtSec

            val p00 = p[0]; val p02 = p[2]; val p22 = p[10]
            p[0] = p00 + 2.0 * dtSec * p02 + dt2 * p22 + qPosX
            p[2] = p02 + dtSec * p22
            p[8] = p[2]
            p[10] = p22 + qVelX

            val p11 = p[5]; val p13 = p[7]; val p33 = p[15]
            p[5] = p11 + 2.0 * dtSec * p13 + dt2 * p33 + qPosY
            p[7] = p13 + dtSec * p33
            p[13] = p[7]
            p[15] = p33 + qVelY
        }

        fun updatePosition(measX: Double, measY: Double, varX: Double, varY: Double) {
            // 1D decoupled Kalman gain for (x, vx)
            val sX = p[0] + varX
            if (sX > 1e-6) {
                val kX = p[0] / sX
                val kVx = p[2] / sX
                val innovX = (measX - x).coerceIn(-14.0, 14.0)
                x += kX * innovX
                vx = (vx + kVx * innovX).coerceIn(-38.0, 38.0)
                val newP00 = (1.0 - kX) * p[0]
                val newP02 = (1.0 - kX) * p[2]
                val newP22 = (p[10] - kVx * p[2]).coerceAtLeast(0.15)
                p[0] = newP00.coerceAtLeast(0.08)
                p[2] = newP02
                p[8] = newP02
                p[10] = newP22
            }

            // 1D decoupled Kalman gain for (y, vy)
            val sY = p[5] + varY
            if (sY > 1e-6) {
                val kY = p[5] / sY
                val kVy = p[7] / sY
                val innovY = (measY - y).coerceIn(-6.0, 6.0)
                y += kY * innovY
                vy = (vy + kVy * innovY).coerceIn(-16.0, 16.0)
                val newP11 = (1.0 - kY) * p[5]
                val newP13 = (1.0 - kY) * p[7]
                val newP33 = (p[15] - kVy * p[7]).coerceAtLeast(0.08)
                p[5] = newP11.coerceAtLeast(0.04)
                p[7] = newP13
                p[13] = newP13
                p[15] = newP33
            }
        }

        fun fuseRadarVelocity(radarVxRel: Double) {
            val varVx = 0.25
            val s = p[10] + varVx
            if (s > 1e-6) {
                val k = p[10] / s
                vx = (vx + k * (radarVxRel - vx)).coerceIn(-40.0, 40.0)
                p[10] = ((1.0 - k) * p[10]).coerceAtLeast(0.08)
            }
        }

        fun fuseRadarLateralVelocity(radarVyRight: Double) {
            val varVy = 0.35
            val s = p[15] + varVy
            if (s > 1e-6) {
                val k = p[15] / s
                vy = (vy + k * (radarVyRight - vy)).coerceIn(-16.0, 16.0)
                p[15] = ((1.0 - k) * p[15]).coerceAtLeast(0.06)
            }
        }
    }

    private val tracks = ArrayList<TrackState>()
    private var nextTrackId = 1
    private var lastUpdateMs = 0L
    private var lastCameraFovScale = 0.0
    private var slopeScaleFactor = 1.0
    private var egoOdomM = 0.0
    private var lastAlertTrackId = -1
    private var lastAlertKind = PathIntersectKind.NONE
    private var lastAlertAtMs = 0L

    @Synchronized
    fun reset() {
        tracks.clear()
        nextTrackId = 1
        lastUpdateMs = 0L
        lastCameraFovScale = 0.0
        slopeScaleFactor = 1.0
        egoOdomM = 0.0
        lastAlertTrackId = -1
        lastAlertKind = PathIntersectKind.NONE
        lastAlertAtMs = 0L
    }

    @Synchronized
    fun update(
        observations: List<RawEntityObservation>,
        camera: ArCameraModel,
        telemetry: CommaArTelemetry?,
        vEgoMps: Double,
        settings: CommaArSettings,
        maxEntities: Int = 12,
        viewportForCroppedInput: ArViewport? = null,
        activeRoi: VisionRoi = VisionRoi.FULL,
        nowMs: Long = System.currentTimeMillis(),
    ): MultiEntityTrackingSnapshot {
        val dtMs = if (lastUpdateMs > 0L) {
            (nowMs - lastUpdateMs).coerceIn(40L, 2_500L)
        } else {
            200L
        }
        val dtSec = dtMs / 1000.0
        if (lastUpdateMs > 0L && (nowMs - lastUpdateMs) > 4_500L) {
            tracks.clear()
        }
        // Detect camera lens / FOV transitions (e.g. wide focal/w=0.316 <-> narrow focal/w=0.849):
        // immediately drop stale 2D screen boxes from the old lens so boxes never misalign across a zoom jump!
        val curFovScale = camera.focalPx / camera.camWidth.coerceAtLeast(1).toDouble()
        if (lastCameraFovScale > 0.0 && curFovScale.isFinite() && curFovScale > 0.0) {
            val fovRatio = max(curFovScale, lastCameraFovScale) / min(curFovScale, lastCameraFovScale)
            if (fovRatio > 1.15) {
                val itLens = tracks.iterator()
                while (itLens.hasNext()) {
                    val tr = itLens.next()
                    if (tr.radarAnchored) {
                        tr.x1 = 0f; tr.y1 = 0f; tr.x2 = 0f; tr.y2 = 0f
                        tr.radarOnly = true
                    } else {
                        itLens.remove()
                    }
                }
                slopeScaleFactor = 1.0
            }
        }
        if (curFovScale.isFinite() && curFovScale > 0.0) {
            lastCameraFovScale = curFovScale
        }
        lastUpdateMs = nowMs

        val camHeightM = telemetry?.camHeightM?.takeIf { it.isFinite() && it > 0.4 }
            ?: ArSceneBuilder.DEFAULT_CAM_HEIGHT_M
        val leads = telemetry?.leads.orEmpty().filter { it.prob >= 0.45 && it.dRel in 2.0..115.0 }
        val activeRadarTracks = telemetry?.activeRadarTracks().orEmpty()
        val radarHealthy = telemetry?.radarAvailable == true && telemetry.radarErrors.isEmpty()
        val claimedRadarTrackIds = HashSet<Int>()
        val (leftRoadEdgePts, rightRoadEdgePts) = extractRoadEdgeBounds(telemetry)
        val egoPathPts = extractEgoPathPoints(telemetry)
        val egoChangingLane = telemetry != null && (
            telemetry.leftBlinker ||
                telemetry.rightBlinker ||
                abs(telemetry.steerDeg) >= EGO_LANE_CHANGE_STEER_DEG
            )
        val safeVEgo = vEgoMps.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        egoOdomM += safeVEgo * dtSec
        // Ignore modelV2 lane-path curvature while ego is stopped (prevents parking-lot path wobble
        // from injecting phantom Frenet lateral velocity onto parked vehicles).
        val effectiveEgoPathPts = if (safeVEgo >= 1.5) egoPathPts else emptyList()

        // 1. Predict all existing tracks forward by dtSec
        for (tr in tracks) {
            tr.predict(dtSec)
        }

        // 2. Lift raw 2D detections into calibrated 3D car-frame measurements (anchored to native 32-track radar + leads)
        //    Skip boxes sliced by a non-full ROI crop boundary (e.g. HORIZON_ZOOM left/right/bottom edges) so
        //    straddling vehicles update solely from unclipped FULL frames instead of bouncing full-box <-> half-box!
        val projected = ArrayList<ProjectedObservation>(observations.size)
        for (obs in observations) {
            if (!activeRoi.isFullFrame && activeRoi.isBoxClippedByCropEdge(obs.x1, obs.y1, obs.x2, obs.y2)) {
                continue
            }
            projectObservation3d(
                obs = obs,
                camera = camera,
                camHeightM = camHeightM,
                vEgoMps = safeVEgo,
                leads = leads,
                radarTracks = activeRadarTracks,
                radarHealthy = radarHealthy,
                claimedRadarTrackIds = claimedRadarTrackIds,
                leftRoadEdgePts = leftRoadEdgePts,
                rightRoadEdgePts = rightRoadEdgePts,
                viewportForCroppedInput = viewportForCroppedInput,
            )?.let { projected.add(it) }
        }

        // 3. Greedy global-best association combining 3D Mahalanobis-like distance + 2D IoU + persistent radarTrackId
        val matchedTrackIds = HashSet<Int>()
        val matchedObsIdx = HashSet<Int>()
        data class PairScore(val trackIdx: Int, val obsIdx: Int, val cost: Double)
        val candidates = ArrayList<PairScore>()
        for (ti in tracks.indices) {
            val tr = tracks[ti]
            val trHasBox = tr.x2 > tr.x1 + 0.005f && tr.y2 > tr.y1 + 0.005f
            for (oi in projected.indices) {
                val po = projected[oi]
                if (!tr.kind.isCompatibleWith(po.raw.kind)) continue
                val sameRadarId = tr.radarTrackId != null && po.radarTrackId != null && tr.radarTrackId == po.radarTrackId
                val dx = po.xFwdM - tr.x
                val dy = po.yRightM - tr.y
                val isTruckPair = tr.kind.isHeavyVehicle || po.raw.kind.isHeavyVehicle
                val maxDx = if (isTruckPair) max(9.5, tr.x * 0.36) else max(5.5, tr.x * 0.28)
                val maxDy = if (isTruckPair) max(2.5, tr.x * 0.12) else max(2.2, tr.x * 0.11)
                if (!sameRadarId && (abs(dx) > maxDx || abs(dy) > maxDy)) continue
                val normDist = hypot(dx / maxDx, dy / maxDy)
                val overlapBonus = if (trHasBox) {
                    val iou = boxIoU(tr.x1, tr.y1, tr.x2, tr.y2, po.raw.x1, po.raw.y1, po.raw.x2, po.raw.y2)
                    val ioMin = boxIoMin(tr.x1, tr.y1, tr.x2, tr.y2, po.raw.x1, po.raw.y1, po.raw.x2, po.raw.y2)
                    max(iou * 0.55, if (isTruckPair) ioMin * 0.42 else 0.0)
                } else {
                    0.0
                }
                val radarIdBonus = if (sameRadarId) 0.65 else 0.0
                val cost = normDist - overlapBonus - radarIdBonus
                if (sameRadarId || cost <= 1.18) {
                    candidates.add(PairScore(ti, oi, cost))
                }
            }
        }
        candidates.sortBy { it.cost }
        for (c in candidates) {
            val tr = tracks[c.trackIdx]
            if (tr.id in matchedTrackIds || c.obsIdx in matchedObsIdx) continue
            matchedTrackIds.add(tr.id)
            matchedObsIdx.add(c.obsIdx)
            val po = projected[c.obsIdx]
            val prevHadBox = tr.x2 > tr.x1 + 0.005f && tr.y2 > tr.y1 + 0.005f
            val wasRadarOnly = tr.radarOnly
            tr.updatePosition(po.xFwdM, po.yRightM, po.measVarX, po.measVarY)
            if (po.radarAnchored && po.radarVxRelMps != null && po.radarVxRelMps.isFinite()) {
                tr.fuseRadarVelocity(po.radarVxRelMps)
            }
            if (po.radarAnchored && po.radarVyRightMps != null && po.radarVyRightMps.isFinite()) {
                tr.fuseRadarLateralVelocity(po.radarVyRightMps)
            }
            tr.radarAnchored = po.radarAnchored
            tr.radarTrackId = po.radarTrackId ?: tr.radarTrackId.takeIf { po.radarAnchored }
            tr.radarLeadIndex = po.radarLeadIndex
            tr.radarRcsDbsm = po.radarRcsDbsm ?: tr.radarRcsDbsm.takeIf { po.radarAnchored }
            tr.radarARelMps2 = if (po.radarAnchored && po.radarARelMps2 != null && po.radarARelMps2.isFinite()) {
                tr.radarARelMps2 * 0.4 + po.radarARelMps2 * 0.6
            } else {
                0.0
            }
            tr.radarOnly = false
            tr.conf = (tr.conf * 0.45f + po.raw.conf * 0.55f).coerceIn(0f, 1f)

            // Truck-sticky class promotion & hysteresis:
            // - When upgrading a former radar-only track onto its first camera visual lock, trust the
            //   camera class directly so a high-RCS SUV/pickup/barrier reflection isn't locked as TRUCK!
            // - Promote CAR -> TRUCK/BUS promptly when full-trailer evidence arrives.
            // - NEVER downgrade camera-verified TRUCK/BUS -> CAR from a low-conf taillight pair or
            //   top-clipped HORIZON_ZOOM pass; require 4 consecutive high-conf full-frame CAR reads.
            if (wasRadarOnly) {
                tr.kind = po.raw.kind
                tr.carDowngradeStreak = 0
            } else if (po.raw.kind.isHeavyVehicle) {
                tr.kind = po.raw.kind
                tr.carDowngradeStreak = 0
            } else if (tr.kind.isHeavyVehicle && po.raw.kind == TrackedEntityKind.CAR) {
                if (activeRoi.isFullFrame && po.raw.conf >= 0.56f) {
                    tr.carDowngradeStreak++
                    if (tr.carDowngradeStreak >= 4) {
                        tr.kind = TrackedEntityKind.CAR
                        tr.carDowngradeStreak = 0
                    }
                }
            } else if (po.raw.conf >= tr.conf - 0.06f) {
                tr.kind = po.raw.kind
                tr.carDowngradeStreak = 0
            }

            // Smooth visual box gently; snap cleanly when upgrading a former radar-only track to camera+radar.
            if (!prevHadBox) {
                tr.x1 = po.raw.x1
                tr.y1 = po.raw.y1
                tr.x2 = po.raw.x2
                tr.y2 = po.raw.y2
            } else {
                // When a confirmed TRUCK/BUS matches a lower-bumper CAR sub-box (e.g. during alternating
                // zoom or taillight-only frames), preserve the tall trailer roof top!
                val clippedOrLowerSubBox = tr.kind.isHeavyVehicle &&
                    !po.raw.kind.isHeavyVehicle &&
                    po.raw.y1 > tr.y1 + 0.035f &&
                    abs(po.raw.y2 - tr.y2) <= 0.065f
                val targetY1 = if (clippedOrLowerSubBox) {
                    val estTruckH = ((po.raw.x2 - po.raw.x1).coerceAtLeast(0.03f) * 2.15f).coerceIn(0.06f, 0.58f)
                    min(tr.y1, (po.raw.y2 - estTruckH).coerceAtLeast(0.04f))
                } else {
                    po.raw.y1
                }
                tr.x1 = tr.x1 * 0.35f + po.raw.x1 * 0.65f
                tr.y1 = tr.y1 * 0.35f + targetY1 * 0.65f
                tr.x2 = tr.x2 * 0.35f + po.raw.x2 * 0.65f
                tr.y2 = tr.y2 * 0.35f + po.raw.y2 * 0.65f
            }

            updateTrackFrenetKinematics(tr, tr.x, tr.y, effectiveEgoPathPts, nowMs)
            tr.ageFrames++
            tr.missedFrames = 0
            tr.lastSeenMs = nowMs
        }

        // 4. Spawn new tracks for unmatched camera observations
        for (oi in projected.indices) {
            if (oi in matchedObsIdx) continue
            val po = projected[oi]
            val initVx = po.radarVxRelMps?.takeIf { it.isFinite() } ?: 0.0
            val initVy = po.radarVyRightMps?.takeIf { it.isFinite() } ?: 0.0
            val initRoadLat = po.yRightM - sampleEgoPathY(effectiveEgoPathPts, po.xFwdM)
            val initBearing = initRoadLat / po.xFwdM.coerceAtLeast(2.0)
            val initWorldX = egoOdomM + po.xFwdM
            val newId = nextTrackId++
            matchedTrackIds.add(newId)
            tracks.add(
                TrackState(
                    id = newId,
                    kind = po.raw.kind,
                    conf = po.raw.conf,
                    x = po.xFwdM,
                    y = po.yRightM,
                    vx = initVx,
                    vy = initVy,
                    x1 = po.raw.x1,
                    y1 = po.raw.y1,
                    x2 = po.raw.x2,
                    y2 = po.raw.y2,
                    lastSeenMs = nowMs,
                    radarAnchored = po.radarAnchored,
                    radarTrackId = po.radarTrackId,
                    radarLeadIndex = po.radarLeadIndex,
                    radarOnly = false,
                    radarRcsDbsm = po.radarRcsDbsm,
                    radarARelMps2 = po.radarARelMps2?.takeIf { it.isFinite() } ?: 0.0,
                    outerRoadLatM = initRoadLat,
                    prevRoadLatM = initRoadLat,
                    prevBearingRad = initBearing,
                    latMoveOriginM = initRoadLat,
                    prevWorldX = initWorldX,
                    longMoveOriginWorldX = initWorldX,
                ),
            )
        }

        // 4b. Fuse unclaimed native 32-track Mando radar targets (moving traffic & confirmed leads):
        //     - Strictly rejects stationary guardrails/bridges/signposts (|vLead| < 3.5 m/s unless leadIndex in 0..1)
        //     - Updates existing radar-only or temporarily dark/occluded camera tracks by persistent trackId or 3D gate
        //     - Spawns clean radar-only vehicle tracks beyond night camera range (up to 120 m) & in adjacent lanes!
        if (activeRadarTracks.isNotEmpty()) {
            for (trk in activeRadarTracks) {
                val rId = trk.trackId.takeIf { it >= 0 }
                if (rId != null && rId in claimedRadarTrackIds) continue
                if (trk.dRel < RADAR_ONLY_MIN_DIST_M || trk.dRel > RADAR_ONLY_MAX_DIST_M) continue

                val yRight = trk.yRightM
                val latFromPath = abs(yRight - sampleEgoPathY(egoPathPts, trk.dRel))
                val isConfirmedLead = trk.isConfirmedLead
                if (!trk.isLikelyVehicle(safeVEgo)) continue
                if (!isConfirmedLead && latFromPath > RADAR_ONLY_MAX_LAT_M) {
                    continue
                }
                if (!isConfirmedLead && safeVEgo >= ROAD_EDGE_FILTER_MIN_SPEED_MPS) {
                    if (leftRoadEdgePts.size >= 2 && trk.dRel <= leftRoadEdgePts.last().first + 15.0) {
                        val yLeftEdge = sampleEgoPathY(leftRoadEdgePts, trk.dRel)
                        if (yRight < yLeftEdge - ROAD_EDGE_SHOULDER_MARGIN_M) continue
                    }
                    if (rightRoadEdgePts.size >= 2 && trk.dRel <= rightRoadEdgePts.last().first + 15.0) {
                        val yRightEdge = sampleEgoPathY(rightRoadEdgePts, trk.dRel)
                        if (yRight > yRightEdge + ROAD_EDGE_SHOULDER_MARGIN_M) continue
                    }
                }

                // Match against any existing unmatched track (persistent radarTrackId first, then tight 3D gate)
                var matchedTrack: TrackState? = null
                if (rId != null) {
                    matchedTrack = tracks.firstOrNull { it.id !in matchedTrackIds && it.radarTrackId == rId }
                }
                if (matchedTrack == null) {
                    var bestScore = Double.MAX_VALUE
                    for (tr in tracks) {
                        if (tr.id in matchedTrackIds || !tr.kind.isMotorVehicle) continue
                        val dx = abs(tr.x - trk.dRel)
                        val dy = abs(tr.y - yRight)
                        val dxGate = max(4.5, trk.dRel * 0.18)
                        if (dx <= dxGate && dy <= 1.55) {
                            val sc = dy * 2.5 + dx * 0.35
                            if (sc < bestScore) {
                                bestScore = sc
                                matchedTrack = tr
                            }
                        }
                    }
                }

                val radarVy = trk.vyRightMps.takeIf { abs(it) >= 0.05 }
                if (matchedTrack != null) {
                    val tr = matchedTrack
                    matchedTrackIds.add(tr.id)
                    if (rId != null) claimedRadarTrackIds.add(rId)
                    tr.updatePosition(trk.dRel, yRight, 0.25, 0.20)
                    tr.fuseRadarVelocity(trk.vRel)
                    if (radarVy != null) tr.fuseRadarLateralVelocity(radarVy)
                    tr.radarAnchored = true
                    tr.radarTrackId = rId ?: tr.radarTrackId
                    tr.radarLeadIndex = trk.leadIndex
                    tr.radarRcsDbsm = trk.rcs ?: tr.radarRcsDbsm
                    tr.radarARelMps2 = if (trk.aRel.isFinite()) tr.radarARelMps2 * 0.4 + trk.aRel * 0.6 else 0.0
                    // If this was previously camera-boxed, let HUD project live 3D radar bracket instead of stale 2D box
                    if (tr.radarOnly || (nowMs - tr.lastSeenMs) > 450L) {
                        tr.x1 = 0f; tr.y1 = 0f; tr.x2 = 0f; tr.y2 = 0f
                        tr.radarOnly = true
                        if (trk.rcs != null && trk.rcs >= 20) tr.kind = TrackedEntityKind.TRUCK
                    }
                    val rdrConf = when {
                        isConfirmedLead -> 0.92f
                        trk.state2 == 3 && (trk.rcs ?: 8) >= 6 -> 0.84f
                        else -> 0.78f
                    }
                    tr.conf = max(tr.conf, rdrConf)
                    updateTrackFrenetKinematics(tr, tr.x, tr.y, effectiveEgoPathPts, nowMs)
                    tr.ageFrames++
                    tr.missedFrames = 0
                    tr.lastSeenMs = nowMs
                } else {
                    if (rId != null) claimedRadarTrackIds.add(rId)
                    val initRoadLat = yRight - sampleEgoPathY(effectiveEgoPathPts, trk.dRel)
                    val initBearing = initRoadLat / trk.dRel.coerceAtLeast(2.0)
                    val initWorldX = egoOdomM + trk.dRel
                    val newId = nextTrackId++
                    matchedTrackIds.add(newId)
                    val rdrConf = when {
                        isConfirmedLead -> 0.92f
                        trk.state2 == 3 && (trk.rcs ?: 8) >= 6 -> 0.84f
                        else -> 0.78f
                    }
                    tracks.add(
                        TrackState(
                            id = newId,
                            kind = trk.inferredRadarVehicleKind(),
                            conf = rdrConf,
                            x = trk.dRel,
                            y = yRight,
                            vx = trk.vRel,
                            vy = radarVy ?: 0.0,
                            x1 = 0f,
                            y1 = 0f,
                            x2 = 0f,
                            y2 = 0f,
                            lastSeenMs = nowMs,
                            radarAnchored = true,
                            radarTrackId = rId,
                            radarLeadIndex = trk.leadIndex,
                            radarOnly = true,
                            radarRcsDbsm = trk.rcs,
                            radarARelMps2 = trk.aRel.takeIf { it.isFinite() } ?: 0.0,
                            outerRoadLatM = initRoadLat,
                            prevRoadLatM = initRoadLat,
                            prevBearingRad = initBearing,
                            latMoveOriginM = initRoadLat,
                            prevWorldX = initWorldX,
                            longMoveOriginWorldX = initWorldX,
                        ),
                    )
                }
            }
        }

        // 4c. Fuse OEM Mobileye Q3 MFC vision objects (Phase 2 Bus 1 0x238-0x24F when emitted by C4):
        //     - Enriches matched camera/radar tracks with optical vehicle width (CAR -> TRUCK / MOTO)
        //     - Spawns/updates clean MFC-backed tracks for vehicles outside Tbox camera range or radar blind spots
        val mfcObjects = telemetry?.mfc?.activeObjects().orEmpty()
        if (mfcObjects.isNotEmpty()) {
            for (obj in mfcObjects) {
                if (obj.dRel < RADAR_ONLY_MIN_DIST_M || obj.dRel > RADAR_ONLY_MAX_DIST_M) continue
                val yRight = obj.yRightM
                val latFromPath = abs(yRight - sampleEgoPathY(egoPathPts, obj.dRel))
                if (latFromPath > RADAR_ONLY_MAX_LAT_M) continue
                val inferredKind = obj.inferredVehicleKind()

                // First see if this MFC object corroborates an already-active track
                var matchedTrack: TrackState? = null
                var bestScore = Double.MAX_VALUE
                for (tr in tracks) {
                    val dx = abs(tr.x - obj.dRel)
                    val dy = abs(tr.y - yRight)
                    val dxGate = max(4.5, obj.dRel * 0.20)
                    if (dx <= dxGate && dy <= 1.45) {
                        val sc = dy * 2.5 + dx * 0.35
                        if (sc < bestScore) {
                            bestScore = sc
                            matchedTrack = tr
                        }
                    }
                }

                if (matchedTrack != null) {
                    val tr = matchedTrack
                    // Optical width cross-check upgrades CAR -> TRUCK reliably (e.g. semi trailer)
                    if (inferredKind.isHeavyVehicle && tr.kind == TrackedEntityKind.CAR) {
                        tr.kind = inferredKind
                        tr.carDowngradeStreak = 0
                    } else if (tr.radarOnly && inferredKind == TrackedEntityKind.MOTORCYCLE && tr.kind == TrackedEntityKind.CAR) {
                        tr.kind = TrackedEntityKind.MOTORCYCLE
                    }
                    tr.conf = max(tr.conf, 0.80f)
                    if (tr.id !in matchedTrackIds) {
                        matchedTrackIds.add(tr.id)
                        tr.updatePosition(obj.dRel, yRight, 0.55, 0.30)
                        if (obj.vRel.isFinite() && abs(obj.vRel) > 0.05) {
                            tr.fuseRadarVelocity(obj.vRel)
                        }
                        updateTrackFrenetKinematics(tr, tr.x, tr.y, effectiveEgoPathPts, nowMs)
                        tr.ageFrames++
                        tr.missedFrames = 0
                        tr.lastSeenMs = nowMs
                    }
                } else {
                    val initRoadLat = yRight - sampleEgoPathY(effectiveEgoPathPts, obj.dRel)
                    val initBearing = initRoadLat / obj.dRel.coerceAtLeast(2.0)
                    val initWorldX = egoOdomM + obj.dRel
                    val newId = nextTrackId++
                    matchedTrackIds.add(newId)
                    tracks.add(
                        TrackState(
                            id = newId,
                            kind = inferredKind,
                            conf = 0.78f,
                            x = obj.dRel,
                            y = yRight,
                            vx = obj.vRel.takeIf { it.isFinite() } ?: 0.0,
                            vy = 0.0,
                            x1 = 0f,
                            y1 = 0f,
                            x2 = 0f,
                            y2 = 0f,
                            lastSeenMs = nowMs,
                            radarAnchored = false,
                            radarOnly = true,
                            outerRoadLatM = initRoadLat,
                            prevRoadLatM = initRoadLat,
                            prevBearingRad = initBearing,
                            latMoveOriginM = initRoadLat,
                            prevWorldX = initWorldX,
                            longMoveOriginWorldX = initWorldX,
                        ),
                    )
                }
            }
        }

        // 5. Increment miss counter & prune stale/behind tracks
        // Scale coast timeout to the active vision cadence so alternating Full/Horizon-Zoom passes
        // and low-FPS thermal tiers (1-2 FPS) never starve distant or off-center tracks.
        val effectiveMaxCoastMs = max(MAX_COAST_MS, (dtMs * 3.0).toLong()).coerceAtMost(3_600L)
        val it = tracks.iterator()
        while (it.hasNext()) {
            val tr = it.next()
            if (tr.id !in matchedTrackIds) {
                if (tr.radarOnly) {
                    // Mando radar covers the full forward FOV every update (independent of camera zoom ROI)
                    tr.missedFrames++
                } else {
                    if (activeRoi.coversBox(tr.x1, tr.y1, tr.x2, tr.y2)) {
                        tr.missedFrames++
                    }
                }
            }
            val staleMs = nowMs - tr.lastSeenMs
            val maxMisses = if (tr.ageFrames >= 2) MAX_MISSED_FRAMES_CONFIRMED else 1
            if (tr.missedFrames > maxMisses || staleMs > effectiveMaxCoastMs || tr.x < 1.5 || tr.x > 125.0) {
                it.remove()
            }
        }

        // 5b. Deduplicate & consolidate overlapping compatible motor-vehicle tracks:
        // - Prevents double-boxing a single car across alternating full-frame & taillight passes.
        // - Merges split tractor + 53-ft trailer fragments and lower-bumper CAR sub-tracks into ONE
        //   unified TRUCK/BUS track spanning the entire vehicle+trailer envelope!
        if (tracks.size >= 2) {
            val dropIds = HashSet<Int>()
            for (i in 0 until tracks.size) {
                val a = tracks[i]
                if (a.id in dropIds || !a.kind.isMotorVehicle) continue
                val aHasBox = a.x2 > a.x1 + 0.005f && a.y2 > a.y1 + 0.005f
                for (j in (i + 1) until tracks.size) {
                    val b = tracks[j]
                    if (b.id in dropIds || !b.kind.isMotorVehicle || !a.kind.isCompatibleWith(b.kind)) continue
                    val bHasBox = b.x2 > b.x1 + 0.005f && b.y2 > b.y1 + 0.005f
                    val bothHaveBoxes = aHasBox && bHasBox
                    val sameRadarId = a.radarTrackId != null && b.radarTrackId != null && a.radarTrackId == b.radarTrackId
                    val iou = if (bothHaveBoxes) boxIoU(a.x1, a.y1, a.x2, a.y2, b.x1, b.y1, b.x2, b.y2) else 0.0
                    val ioMin = if (bothHaveBoxes) boxIoMin(a.x1, a.y1, a.x2, a.y2, b.x1, b.y1, b.x2, b.y2) else 0.0
                    val acx = (a.x1 + a.x2) * 0.5f; val acy = (a.y1 + a.y2) * 0.5f
                    val bcx = (b.x1 + b.x2) * 0.5f; val bcy = (b.y1 + b.y2) * 0.5f
                    val nested = bothHaveBoxes && (
                        (acx in b.x1..b.x2 && acy in b.y1..b.y2) ||
                            (bcx in a.x1..a.x2 && bcy in a.y1..a.y2)
                        )
                    val minX = min(a.x, b.x)
                    val close3d = abs(a.x - b.x) <= max(4.5, minX * 0.20) && abs(a.y - b.y) <= 1.65

                    val hasHeavy = a.kind.isHeavyVehicle || b.kind.isHeavyVehicle
                    val truckTrack = if (a.kind.isHeavyVehicle) a else if (b.kind.isHeavyVehicle) b else null
                    val otherTrack = if (truckTrack === a) b else a
                    val horizOverlap = (min(a.x2, b.x2) - max(a.x1, b.x1)).coerceAtLeast(0f)
                    val vertOverlap = (min(a.y2, b.y2) - max(a.y1, b.y1)).coerceAtLeast(0f)
                    val minW = min(a.x2 - a.x1, b.x2 - b.x1).coerceAtLeast(1e-4f)
                    val minH = min(a.y2 - a.y1, b.y2 - b.y1).coerceAtLeast(1e-4f)

                    // Split tractor-trailer / lower-bumper sub-box consolidation when at least one track is TRUCK/BUS
                    val truckSubBoxMatch = if (bothHaveBoxes && hasHeavy && truckTrack != null) {
                        val sameOrHigherBottom = otherTrack.kind.isHeavyVehicle || otherTrack.y2 <= truckTrack.y2 + 0.040f
                        val sameLaneRigSpan = abs(a.y - b.y) <= 1.90 && abs(a.x - b.x) <= max(18.0, minX * 0.40)
                        val overlapping2d = iou >= 0.14 ||
                            (ioMin >= 0.38 && sameOrHigherBottom) ||
                            ((horizOverlap / minW) >= 0.50f && (vertOverlap / minH) >= 0.40f && sameOrHigherBottom)
                        (ioMin >= 0.42 && sameOrHigherBottom) || (sameLaneRigSpan && overlapping2d)
                    } else {
                        false
                    }

                    if (sameRadarId || iou >= 0.25 || nested || close3d || truckSubBoxMatch) {
                        val keepA = when {
                            aHasBox != bHasBox -> aHasBox // Prefer camera-boxed track and transfer radar lock onto it
                            a.radarAnchored != b.radarAnchored -> a.radarAnchored
                            a.ageFrames != b.ageFrames -> a.ageFrames > b.ageFrames
                            a.kind.isHeavyVehicle != b.kind.isHeavyVehicle -> a.kind.isHeavyVehicle
                            else -> a.conf >= b.conf
                        }
                        val winner = if (keepA) a else b
                        val loser = if (keepA) b else a
                        // Preserve radar lock & trackId if loser carried millimeter-wave anchoring
                        if (loser.radarAnchored && !winner.radarAnchored) {
                            winner.radarAnchored = true
                            winner.radarTrackId = loser.radarTrackId ?: winner.radarTrackId
                            if (loser.radarLeadIndex >= 0) winner.radarLeadIndex = loser.radarLeadIndex
                        }
                        // Preserve camera-verified TRUCK/BUS identity & full vehicle+trailer bounding envelope,
                        // but NEVER let an unboxed radar-only RCS heuristic override a camera-boxed CAR!
                        if (!loser.radarOnly && loser.kind.isHeavyVehicle && !winner.kind.isHeavyVehicle) {
                            winner.kind = loser.kind
                            winner.carDowngradeStreak = 0
                        }
                        if (bothHaveBoxes && winner.kind.isHeavyVehicle) {
                            winner.x1 = min(winner.x1, loser.x1)
                            winner.y1 = min(winner.y1, loser.y1)
                            winner.x2 = max(winner.x2, loser.x2)
                            winner.y2 = max(winner.y2, loser.y2)
                            winner.conf = max(winner.conf, loser.conf)
                        }
                        dropIds.add(loser.id)
                        if (!keepA) break
                    }
                }
            }
            if (dropIds.isNotEmpty()) {
                tracks.removeAll { it.id in dropIds }
            }
        }

        // 6. Evaluate 2.5s road-following predicted trajectory & ego-path intersection for every track
        val minAssistSpeedMps = settings.leadAssistMinSpeedMph.coerceIn(5, 60) * TboxTacticalSynthesizer.MPH_TO_MPS
        val results = ArrayList<TrackedEntityState>(tracks.size)
        var bestAlert: PathIntersectAlert? = null

        for (tr in tracks) {
            // Suppress highway-speed stationary off-lane road-sign clutter (never suppresses radar leads or in-lane stopped cars)
            val yPathAtTrack = sampleEgoPathY(egoPathPts, tr.x)
            val latFromEgoLane = abs(tr.y - yPathAtTrack)
            val worldSpeedX = abs(safeVEgo + tr.vx)
            val stationaryOffLaneClutter = safeVEgo >= 15.0 &&
                !tr.radarAnchored &&
                tr.kind.isMotorVehicle &&
                tr.ageFrames >= 3 &&
                tr.conf < 0.58f &&
                latFromEgoLane >= 4.2 &&
                worldSpeedX <= 3.5

            val edgeClippedUnanchoredHeavy = !tr.radarAnchored &&
                tr.kind.isHeavyVehicle &&
                (tr.x1 <= 0.04f || tr.x2 >= 0.96f)
            val confirmed = !stationaryOffLaneClutter && (
                tr.ageFrames >= MIN_CONFIRMED_FRAMES ||
                    (tr.radarAnchored && tr.ageFrames >= 2) ||
                    (!edgeClippedUnanchoredHeavy && tr.conf >= 0.46f && tr.ageFrames >= 2)
                )
            val predictedPath = if (confirmed || tr.radarAnchored) {
                buildPredictedWorldPath(
                    tr = tr,
                    egoPathPts = effectiveEgoPathPts,
                    vEgoMps = safeVEgo,
                    camHeightM = camHeightM,
                )
            } else {
                emptyList()
            }

            val eval = evaluatePathIntersection(
                tr = tr,
                confirmed = confirmed,
                egoPathPts = egoPathPts,
                egoChangingLane = egoChangingLane,
                vEgoMps = safeVEgo,
                minAssistSpeedMps = minAssistSpeedMps,
                sensitivity = settings.leadAssistSensitivity,
            )

            if (eval.isConvergingNow) {
                tr.convergingStreak = (tr.convergingStreak + 1).coerceAtMost(20)
            } else {
                tr.convergingStreak = 0
            }

            val finalKind: PathIntersectKind
            val finalThreat: TrackThreatLevel
            val finalTti: Double?
            val requiredStreak = when (eval.rawKind) {
                PathIntersectKind.PEDESTRIAN_INTERSECT -> 2
                PathIntersectKind.CROSS_TRAFFIC -> 2
                PathIntersectKind.ADJACENT_CUT_IN -> 2
                PathIntersectKind.DRIFTING_VEHICLE -> 3
                PathIntersectKind.NONE -> 0
            }

            if (eval.rawKind != PathIntersectKind.NONE &&
                confirmed &&
                tr.missedFrames == 0 &&
                tr.convergingStreak >= requiredStreak
            ) {
                finalKind = eval.rawKind
                finalThreat = eval.threatLevel
                finalTti = eval.ttiSec
                tr.lastAlertKind = finalKind

                if (settings.visionPathIntersectAlertsEnabled && finalTti != null) {
                    val candidateAlert = buildAlert(tr, finalKind, finalThreat, finalTti)
                    if (bestAlert == null ||
                        candidateAlert.severity.ordinal > bestAlert.severity.ordinal ||
                        (candidateAlert.severity == bestAlert.severity && candidateAlert.timeToIntersectSec < bestAlert.timeToIntersectSec)
                    ) {
                        bestAlert = candidateAlert
                    }
                }
            } else {
                finalKind = PathIntersectKind.NONE
                finalThreat = if (eval.isConvergingNow && confirmed) TrackThreatLevel.CAUTION else TrackThreatLevel.CALM
                finalTti = null
            }

            results.add(
                TrackedEntityState(
                    trackId = tr.id,
                    kind = tr.kind,
                    conf = tr.conf,
                    xFwdM = tr.x,
                    yRightM = tr.y,
                    vxRelMps = tr.vx,
                    vyRelMps = tr.vy,
                    radarAnchored = tr.radarAnchored,
                    ageFrames = tr.ageFrames,
                    confirmed = confirmed,
                    predictedPathCarFrame = predictedPath,
                    intersectKind = finalKind,
                    threatLevel = finalThreat,
                    timeToIntersectSec = finalTti,
                    minPathClearanceM = eval.minClearanceM,
                    x1 = tr.x1,
                    y1 = tr.y1,
                    x2 = tr.x2,
                    y2 = tr.y2,
                    radarTrackId = tr.radarTrackId,
                    radarLeadIndex = tr.radarLeadIndex,
                    radarOnly = tr.radarOnly,
                    radarRcsDbsm = tr.radarRcsDbsm,
                    radarARelMps2 = tr.radarARelMps2,
                ),
            )
        }

        // Prioritize highest-threat & closest confirmed entities within thermal cap
        val sorted = results
            .sortedWith(
                compareByDescending<TrackedEntityState> { it.threatLevel.ordinal }
                    .thenByDescending { it.confirmed }
                    .thenBy { it.xFwdM },
            )
            .take(maxEntities.coerceIn(2, 16))

        if (bestAlert != null) {
            lastAlertTrackId = bestAlert.trackId
            lastAlertKind = bestAlert.kind
            lastAlertAtMs = nowMs
        }

        return MultiEntityTrackingSnapshot(
            entities = sorted,
            confirmedCount = sorted.count { it.confirmed },
            activeAlert = bestAlert,
            slopeScaleFactor = slopeScaleFactor,
            updatedAtMs = nowMs,
        )
    }

    private fun updateTrackFrenetKinematics(
        tr: TrackState,
        filteredXFwdM: Double,
        filteredYRightM: Double,
        egoPathPts: List<Pair<Double, Double>>,
        nowMs: Long,
    ) {
        // Update Frenet road-following lateral offset/velocity & depth-independent angular bearing rate
        // from Kalman-filtered (tr.x, tr.y) so single-frame monocular depth jitter cannot whip lateral arrows!
        val curRoadLat = filteredYRightM - sampleEgoPathY(egoPathPts, filteredXFwdM)
        val curBearing = curRoadLat / filteredXFwdM.coerceAtLeast(2.0)
        val curWorldX = egoOdomM + filteredXFwdM
        val obsDtSec = ((nowMs - tr.lastSeenMs).coerceIn(80L, 1_500L)) / 1000.0
        val instRoadVy = ((curRoadLat - tr.prevRoadLatM) / obsDtSec).coerceIn(-12.0, 12.0)
        val instBetaRate = ((curBearing - tr.prevBearingRad) / obsDtSec).coerceIn(-2.0, 2.0)
        val instWorldVx = ((curWorldX - tr.prevWorldX) / obsDtSec).coerceIn(-38.0, 38.0)

        val alpha = if (tr.radarAnchored) 0.45 else 0.35
        if (tr.roadLatUpdates == 0) {
            tr.roadLatVelMps = instRoadVy
            tr.bearingRateRadPerSec = instBetaRate
        } else {
            tr.roadLatVelMps = tr.roadLatVelMps * (1.0 - alpha) + instRoadVy * alpha
            tr.bearingRateRadPerSec = tr.bearingRateRadPerSec * (1.0 - alpha) + instBetaRate * alpha
        }

        // Track sustained lateral directional run & origin (immediately breaks sign-flipping jitter on parked targets)
        val latNoiseFloor = if (tr.radarAnchored) {
            0.45
        } else {
            (0.65 + 0.022 * filteredXFwdM).coerceIn(0.65, 2.2)
        }
        val latStepSign = when {
            instRoadVy >= latNoiseFloor * 0.65 -> 1
            instRoadVy <= -latNoiseFloor * 0.65 -> -1
            else -> 0
        }
        when {
            latStepSign == 0 -> {
                if (abs(tr.roadLatVelMps) < latNoiseFloor) {
                    tr.latSignStreak = 0
                    tr.latMoveOriginM = curRoadLat
                }
            }
            latStepSign > 0 -> {
                if (tr.latSignStreak >= 0) {
                    if (tr.latSignStreak == 0) tr.latMoveOriginM = tr.prevRoadLatM
                    tr.latSignStreak = (tr.latSignStreak + 1).coerceAtMost(20)
                } else {
                    tr.latSignStreak = 1
                    tr.latMoveOriginM = tr.prevRoadLatM
                }
            }
            else -> {
                if (tr.latSignStreak <= 0) {
                    if (tr.latSignStreak == 0) tr.latMoveOriginM = tr.prevRoadLatM
                    tr.latSignStreak = (tr.latSignStreak - 1).coerceAtLeast(-20)
                } else {
                    tr.latSignStreak = -1
                    tr.latMoveOriginM = tr.prevRoadLatM
                }
            }
        }

        // Track sustained world-frame longitudinal run & origin (suppresses depth jitter when ego is stopped)
        val longNoiseFloor = if (tr.radarAnchored) {
            0.85
        } else {
            (1.25 + 0.042 * filteredXFwdM).coerceIn(1.25, 3.4)
        }
        val longStepSign = when {
            instWorldVx >= longNoiseFloor * 0.65 -> 1
            instWorldVx <= -longNoiseFloor * 0.65 -> -1
            else -> 0
        }
        when {
            longStepSign == 0 -> {
                tr.longSignStreak = 0
                tr.longMoveOriginWorldX = curWorldX
            }
            longStepSign > 0 -> {
                if (tr.longSignStreak >= 0) {
                    if (tr.longSignStreak == 0) tr.longMoveOriginWorldX = tr.prevWorldX
                    tr.longSignStreak = (tr.longSignStreak + 1).coerceAtMost(20)
                } else {
                    tr.longSignStreak = 1
                    tr.longMoveOriginWorldX = tr.prevWorldX
                }
            }
            else -> {
                if (tr.longSignStreak <= 0) {
                    if (tr.longSignStreak == 0) tr.longMoveOriginWorldX = tr.prevWorldX
                    tr.longSignStreak = (tr.longSignStreak - 1).coerceAtLeast(-20)
                } else {
                    tr.longSignStreak = -1
                    tr.longMoveOriginWorldX = tr.prevWorldX
                }
            }
        }

        // Track outer lateral watermark on the same side of ego path to verify genuine net inward travel
        val sameSide = (curRoadLat >= 0.0 && tr.outerRoadLatM >= 0.0) || (curRoadLat <= 0.0 && tr.outerRoadLatM <= 0.0)
        if (!sameSide || abs(curRoadLat) > abs(tr.outerRoadLatM)) {
            tr.outerRoadLatM = curRoadLat
        }
        tr.prevRoadLatM = curRoadLat
        tr.prevBearingRad = curBearing
        tr.prevWorldX = curWorldX
        tr.roadLatUpdates++
    }

    private fun projectObservation3d(
        obs: RawEntityObservation,
        camera: ArCameraModel,
        camHeightM: Double,
        vEgoMps: Double,
        leads: List<CommaArLead>,
        radarTracks: List<CommaArRadarTrack>,
        radarHealthy: Boolean,
        claimedRadarTrackIds: MutableSet<Int>,
        leftRoadEdgePts: List<Pair<Double, Double>>,
        rightRoadEdgePts: List<Pair<Double, Double>>,
        viewportForCroppedInput: ArViewport?,
    ): ProjectedObservation? {
        val uCenterNorm = ((obs.x1 + obs.x2) * 0.5).coerceIn(0.01, 0.99)
        val vBottomNorm = obs.y2.toDouble().coerceIn(0.10, 0.99)
        val (uCenter, vBottom) = camera.normalizedToCameraPixel(uCenterNorm, vBottomNorm, viewportForCroppedInput)
        val (uLeft, _) = camera.normalizedToCameraPixel(obs.x1.toDouble(), vBottomNorm, viewportForCroppedInput)
        val (uRight, _) = camera.normalizedToCameraPixel(obs.x2.toDouble(), vBottomNorm, viewportForCroppedInput)
        val boxWidthCamPx = abs(uRight - uLeft).coerceAtLeast(4.0)

        val ray = camera.unprojectRay(uCenter, vBottom) ?: return null
        val groundPt = camera.unprojectToRoadPlane(uCenter, vBottom, camHeightM)

        // Calibrated 3D physical-width sanity check: reject wide vehicles (cars/SUVs ~1.8-4.5 m)
        // misclassified by the 2D detector as a pedestrian (~0.55 m human width).
        if (obs.kind == TrackedEntityKind.PEDESTRIAN && groundPt != null) {
            val physicalWidthM = (boxWidthCamPx * groundPt.xFwd) / camera.focalPx
            if (physicalWidthM > MAX_PEDESTRIAN_PHYSICAL_WIDTH_M) {
                return null
            }
        }

        // Width-based monocular depth prior stabilizes distance across road hills & crests
        val xWidthRaw = (camera.focalPx * obs.kind.nominalWidthM) / boxWidthCamPx
        val xWidth = xWidthRaw.takeIf { it.isFinite() && it in 2.0..120.0 }

        // Ground-plane elevation & perspective consistency check for motor vehicles:
        // Pole-mounted road signs sit 2-3.5m above the asphalt (groundPt == null or g >> xWidth),
        // and cross-lane phantom taillight pairs span huge width near the horizon (g >> xWidth).
        // Oblique 70-ft tractor-trailers span both rear width AND side length (apparent width up to ~10m),
        // so TRUCK/BUS allow a wider ratio (<= 4.8) and trust groundPt directly when viewed obliquely.
        val maxRatio = if (obs.kind.isHeavyVehicle) MAX_GROUND_TO_WIDTH_RATIO_HEAVY else MAX_GROUND_TO_WIDTH_RATIO
        if (obs.kind.isMotorVehicle) {
            if (groundPt == null) return null
            if (xWidth != null) {
                val ratio = groundPt.xFwd / xWidth
                if (ratio > maxRatio || ratio < MIN_GROUND_TO_WIDTH_RATIO) {
                    return null
                }
            }
        }

        val rawX: Double = when {
            groundPt != null && xWidth != null -> {
                val g = groundPt.xFwd
                // Trust ground plane more up close (<=18m), blend width prior more at distance (>35m);
                // for oblique TRUCK/BUS where side-length widens the box (ratio > 1.65), trust ground plane!
                val wGround = (0.78 - ((g - 15.0) / 55.0).coerceIn(0.0, 0.36))
                val ratio = g / xWidth
                val maxBlendRatio = if (obs.kind.isHeavyVehicle) 1.65 else 2.20
                if (ratio in 0.45..maxBlendRatio) {
                    wGround * g + (1.0 - wGround) * xWidth
                } else {
                    g
                }
            }
            groundPt != null -> groundPt.xFwd
            xWidth != null -> xWidth
            else -> return null
        }

        val scaledX = (rawX * slopeScaleFactor).coerceIn(2.0, 120.0)
        val scaledY = (scaledX * (ray.yRight / ray.xFwd)).coerceIn(-35.0, 35.0)

        // Reject pedestrian observations that coincide with a fast-moving millimeter-wave radar vehicle
        if (obs.kind == TrackedEntityKind.PEDESTRIAN) {
            for (trk in radarTracks) {
                val worldSpeed = abs(trk.resolvedWorldSpeedMps(vEgoMps))
                if (worldSpeed < 4.5 && trk.leadIndex !in 0..1) continue
                val trkYRight = trk.yRightM
                if (abs(scaledY - trkYRight) <= 1.85 && abs(scaledX - trk.dRel) <= max(6.5, trk.dRel * 0.34)) {
                    return null
                }
            }
            for (lead in leads) {
                if (!lead.radar) continue
                val leadWorldSpeed = abs(vEgoMps + lead.vRel)
                if (leadWorldSpeed < 4.5) continue
                val leadYRight = -lead.yRel
                if (abs(scaledY - leadYRight) <= 1.85 && abs(scaledX - lead.dRel) <= max(6.5, lead.dRel * 0.34)) {
                    return null
                }
            }
        }

        // First try gold-standard anchoring against ALL 32 active native Mando front radar tracks
        // (anchored vehicles across ALL lanes get exact 77 GHz range, lateral offset, and Doppler velocity!)
        var matchedRadarTrack: CommaArRadarTrack? = null
        var bestRadarScore = Double.MAX_VALUE
        if (obs.kind.isMotorVehicle && radarTracks.isNotEmpty()) {
            for (trk in radarTracks) {
                val rId = trk.trackId.takeIf { it >= 0 }
                if (rId != null && rId in claimedRadarTrackIds) continue
                if (trk.isLikelyClutter) continue
                val isConfirmedLead = trk.isConfirmedLead
                val signedWorldSpeed = trk.resolvedWorldSpeedMps(vEgoMps)
                // Never anchor forward traffic to oncoming opposite-lane radar returns
                if (!isConfirmedLead && signedWorldSpeed < -1.5) continue
                // At cruising speed, ignore stationary guardrail clutter behind a moving camera vehicle
                if (!isConfirmedLead && vEgoMps >= 6.0 && !trk.isLikelyVehicle(vEgoMps) && signedWorldSpeed < 2.5) continue
                val trkYRight = trk.yRightM
                val dy = abs(scaledY - trkYRight)
                val dx = abs(scaledX - trk.dRel)
                val dxGate = max(6.5, trk.dRel * 0.34)
                if (dy <= 1.85 && dx <= dxGate) {
                    val leadBonus = if (isConfirmedLead) -0.4 else 0.0
                    val movingBonus = if (trk.state2 == 3) -0.2 else 0.0
                    val sc = dy * 2.5 + dx * 0.25 + leadBonus + movingBonus
                    if (sc < bestRadarScore) {
                        bestRadarScore = sc
                        matchedRadarTrack = trk
                    }
                }
            }
        }

        // Fallback to openpilot `leads` when native 32-track radar isn't available or didn't match
        var matchedLead: CommaArLead? = null
        var bestLeadScore = Double.MAX_VALUE
        if (matchedRadarTrack == null && obs.kind.isMotorVehicle) {
            for (lead in leads) {
                // Comma yRel is positive-LEFT -> negate for car-frame yRight (positive-RIGHT)
                val leadYRight = -lead.yRel
                val dy = abs(scaledY - leadYRight)
                val dx = abs(scaledX - lead.dRel)
                val dxGate = max(6.5, lead.dRel * 0.34)
                if (dy <= 1.85 && dx <= dxGate) {
                    val sc = dy * 2.5 + dx * 0.25
                    if (sc < bestLeadScore) {
                        bestLeadScore = sc
                        matchedLead = lead
                    }
                }
            }
        }

        // Anti-phantom radar gate for heuristic NightTaillightDetector boxes:
        // When native 77 GHz Mando radar is healthy, real highway vehicles & 40-ton semi-trucks
        // reflect millimeter-wave radar, whereas orange traffic cones, urban red signage, and
        // empty sky/horizon light clusters have ZERO moving radar target!
        if (obs.isSyntheticTaillight && radarHealthy && matchedRadarTrack == null && matchedLead == null) {
            if (obs.kind.isHeavyVehicle || vEgoMps >= 4.0) {
                return null
            }
        }

        // Comma 3D Road-Edge Corridor Filter (active while cruising >= 18 mph):
        // Highway road signs sit 2.5-6m outside the paved road edges; real traffic & shoulder cars sit inside +1.85m.
        if (matchedRadarTrack == null && matchedLead == null && obs.kind.isMotorVehicle && vEgoMps >= ROAD_EDGE_FILTER_MIN_SPEED_MPS) {
            if (leftRoadEdgePts.size >= 2 && scaledX <= leftRoadEdgePts.last().first + 15.0) {
                val yLeftEdge = sampleEgoPathY(leftRoadEdgePts, scaledX)
                if (scaledY < yLeftEdge - ROAD_EDGE_SHOULDER_MARGIN_M) {
                    return null
                }
            }
            if (rightRoadEdgePts.size >= 2 && scaledX <= rightRoadEdgePts.last().first + 15.0) {
                val yRightEdge = sampleEgoPathY(rightRoadEdgePts, scaledX)
                if (scaledY > yRightEdge + ROAD_EDGE_SHOULDER_MARGIN_M) {
                    return null
                }
            }
        }

        return when {
            matchedRadarTrack != null -> {
                val rId = matchedRadarTrack.trackId.takeIf { it >= 0 }
                if (rId != null) claimedRadarTrackIds.add(rId)
                val trkYRight = matchedRadarTrack.yRightM
                if (rawX in 6.0..65.0 && matchedRadarTrack.dRel in 6.0..65.0) {
                    val obsScale = (matchedRadarTrack.dRel / rawX).coerceIn(0.82, 1.22)
                    slopeScaleFactor = (slopeScaleFactor * 0.92 + obsScale * 0.08).coerceIn(0.82, 1.22)
                }
                ProjectedObservation(
                    raw = obs,
                    xFwdM = matchedRadarTrack.dRel,
                    yRightM = trkYRight,
                    radarAnchored = true,
                    radarVxRelMps = matchedRadarTrack.vRel,
                    radarVyRightMps = matchedRadarTrack.vyRightMps.takeIf { abs(it) >= 0.05 },
                    radarARelMps2 = matchedRadarTrack.aRel.takeIf { it.isFinite() },
                    radarRcsDbsm = matchedRadarTrack.rcs,
                    radarTrackId = rId,
                    radarLeadIndex = matchedRadarTrack.leadIndex,
                    measVarX = 0.25,
                    measVarY = 0.20,
                )
            }
            matchedLead != null -> {
                val leadYRight = -matchedLead.yRel
                // Gently learn road slope calibration factor when radar confirms exact distance
                if (rawX in 6.0..65.0 && matchedLead.dRel in 6.0..65.0 && matchedLead.radar) {
                    val obsScale = (matchedLead.dRel / rawX).coerceIn(0.82, 1.22)
                    slopeScaleFactor = (slopeScaleFactor * 0.92 + obsScale * 0.08).coerceIn(0.82, 1.22)
                }
                ProjectedObservation(
                    raw = obs,
                    xFwdM = matchedLead.dRel,
                    yRightM = leadYRight,
                    radarAnchored = true,
                    radarVxRelMps = matchedLead.vRel,
                    radarVyRightMps = null,
                    radarARelMps2 = null,
                    radarRcsDbsm = null,
                    radarTrackId = null,
                    radarLeadIndex = 0,
                    measVarX = if (matchedLead.radar) 0.35 else 1.2,
                    measVarY = if (matchedLead.radar) 0.25 else 0.55,
                )
            }
            else -> {
                val distSigma = (0.085 * scaledX).coerceAtLeast(0.8)
                val latSigma = (0.045 * scaledX).coerceAtLeast(0.35)
                ProjectedObservation(
                    raw = obs,
                    xFwdM = scaledX,
                    yRightM = scaledY,
                    radarAnchored = false,
                    radarVxRelMps = null,
                    radarVyRightMps = null,
                    radarARelMps2 = null,
                    radarRcsDbsm = null,
                    radarTrackId = null,
                    radarLeadIndex = -1,
                    measVarX = distSigma * distSigma,
                    measVarY = latSigma * latSigma,
                )
            }
        }
    }

    private fun buildPredictedWorldPath(
        tr: TrackState,
        egoPathPts: List<Pair<Double, Double>>,
        vEgoMps: Double,
        camHeightM: Double,
    ): List<CarFramePoint> {
        val x0 = tr.x
        val y0 = tr.y
        val dLat0 = y0 - sampleEgoPathY(egoPathPts, x0)

        // 1. Gate lateral velocity for path plotting against monocular bounding-box & depth jitter:
        //    Requires sustained same-direction lateral motion + real physical travel + consistent
        //    angular bearing rate (eliminates stationary targets bouncing left/right arrows!).
        val latFloor = if (tr.radarAnchored) {
            0.50
        } else {
            (0.75 + 0.025 * x0).coerceIn(0.75, 2.4)
        }
        val minLatStreak = if (tr.radarAnchored) 2 else 3
        val minLatDispM = if (tr.radarAnchored) {
            0.35
        } else {
            max(0.55, 0.028 * x0).coerceAtMost(1.8)
        }
        val runLatDispM = abs(dLat0 - tr.latMoveOriginM)
        val vyRaw = tr.roadLatVelMps
        val bearingVyMps = x0 * tr.bearingRateRadPerSec
        val bearingConsistent = tr.radarAnchored ||
            abs(tr.vx) >= 3.0 ||
            (vyRaw * bearingVyMps > 0.0 && abs(bearingVyMps) >= latFloor * 0.50)
        val allowLateralPlot = (tr.missedFrames == 0 || tr.radarAnchored) &&
            abs(vyRaw) >= latFloor &&
            abs(tr.latSignStreak) >= minLatStreak &&
            runLatDispM >= minLatDispM &&
            bearingConsistent
        val plotVy = if (allowLateralPlot) vyRaw.coerceIn(-10.0, 10.0) else 0.0

        // 2. Gate longitudinal world velocity against monocular depth jitter when ego is stopped/crawling
        val rawVWorldX = vEgoMps + tr.vx
        val plotVWorldX = when {
            tr.radarAnchored -> if (abs(rawVWorldX) >= 1.2) rawVWorldX else 0.0
            vEgoMps >= 3.0 -> if (abs(rawVWorldX) >= 1.2) rawVWorldX else 0.0
            else -> {
                val longFloor = (1.35 + 0.045 * x0).coerceIn(1.35, 3.6)
                val runLongDispM = abs((egoOdomM + x0) - tr.longMoveOriginWorldX)
                val minLongDispM = max(1.2, 0.05 * x0).coerceAtMost(3.5)
                if (tr.missedFrames == 0 &&
                    abs(rawVWorldX) >= longFloor &&
                    abs(tr.longSignStreak) >= 3 &&
                    runLongDispM >= minLongDispM
                ) {
                    rawVWorldX
                } else {
                    0.0
                }
            }
        }

        val worldSpeed = hypot(plotVWorldX, plotVy)
        // Stationary objects (parked cars/stopped traffic) return a single ground anchor point so
        // radar-only boxes stay anchored while ZERO misleading arrows or lateral jitter tails render.
        if (worldSpeed < 1.2) {
            return listOf(
                CarFramePoint(xFwd = x0.coerceAtLeast(2.0), yRight = y0, zDown = camHeightM),
            )
        }
        val aRel = if (tr.radarAnchored) tr.radarARelMps2 else 0.0
        val effAccel = if (aRel.isFinite() && abs(aRel) >= 0.4) aRel.coerceIn(-6.5, 2.5) else 0.0
        val pts = ArrayList<CarFramePoint>(PATH_STEPS + 1)
        for (step in 0..PATH_STEPS) {
            val t = step * PATH_STEP_SEC
            val dispX = if (plotVWorldX > 0.0 && effAccel < 0.0) {
                val tStop = (-plotVWorldX / effAccel).coerceAtLeast(0.0)
                val tEff = min(t, tStop)
                plotVWorldX * tEff + 0.5 * effAccel * tEff * tEff
            } else {
                plotVWorldX * t + 0.5 * effAccel * t * t
            }
            val px = x0 + dispX
            val py = sampleEgoPathY(egoPathPts, px) + dLat0 + plotVy * t
            if (px < 1.8) break
            if (px > 130.0) break
            pts.add(CarFramePoint(xFwd = px, yRight = py, zDown = camHeightM))
        }
        return pts
    }

    private data class IntersectEval(
        val rawKind: PathIntersectKind,
        val threatLevel: TrackThreatLevel,
        val ttiSec: Double?,
        val minClearanceM: Double,
        val isConvergingNow: Boolean,
    )

    private fun evaluatePathIntersection(
        tr: TrackState,
        confirmed: Boolean,
        egoPathPts: List<Pair<Double, Double>>,
        egoChangingLane: Boolean,
        vEgoMps: Double,
        minAssistSpeedMps: Double,
        sensitivity: LeadAssistSensitivity,
    ): IntersectEval {
        val sensTtiAdd = when (sensitivity) {
            LeadAssistSensitivity.EARLY -> 0.45
            LeadAssistSensitivity.NORMAL -> 0.0
            LeadAssistSensitivity.LATE -> -0.35
        }
        val corridorHalfWidth = EGO_HALF_WIDTH_M + tr.kind.halfWidthM + 0.12
        val yPathNow = sampleEgoPathY(egoPathPts, tr.x)
        val latOffsetNow = tr.y - yPathNow
        val absLatNow = abs(latOffsetNow)

        // Road-following Frenet lateral speed & depth-independent angular bearing convergence:
        // - Eliminates curved-highway phantom cut-ins (vyRoad stays ~0 for parallel curved traffic).
        // - Eliminates depth-settling phantom cut-ins when side-lane cars are first spotted
        //   (inwardBearingRate stays <= 0 when only estimated depth scaledX changes!).
        val vyRoad = tr.roadLatVelMps
        val inwardSpeedRoad = if (latOffsetNow >= 0.0) -vyRoad else vyRoad
        val inwardBearingRate = if (latOffsetNow >= 0.0) -tr.bearingRateRadPerSec else tr.bearingRateRadPerSec
        val netInwardLatM = (abs(tr.outerRoadLatM) - absLatNow).coerceAtLeast(0.0)

        val movingTowardEgoLane = (absLatNow > 0.35 && inwardSpeedRoad >= 0.40 && inwardBearingRate >= 0.008) ||
            (absLatNow <= corridorHalfWidth && tr.vx < -1.5)

        var minClearance = absLatNow
        var firstHitTti: Double? = null
        var closingCollisionWindow = false

        val maxHorizonSec = (2.5 + sensTtiAdd).coerceIn(1.8, 3.2)
        val steps = (maxHorizonSec / 0.125).roundToInt().coerceAtLeast(8)
        val effBrakeAccel = if (tr.radarAnchored && tr.radarARelMps2.isFinite() && tr.radarARelMps2 <= -0.5) {
            tr.radarARelMps2.coerceIn(-6.5, 0.0)
        } else {
            0.0
        }
        for (i in 1..steps) {
            val t = i * 0.125
            val xEgoT = vEgoMps * t
            val xEntWorldT = tr.x + (vEgoMps + tr.vx) * t + 0.5 * effBrakeAccel * t * t
            // Frenet road-relative lateral separation: parallel adjacent-lane traffic curves WITH the highway!
            val latSep = abs(latOffsetNow + vyRoad * t)
            val longSep = xEntWorldT - xEgoT // == tr.x + tr.vx * t + 0.5 * aRel * t^2

            // Only evaluate corridor overlap while entity is ahead of ego bumper (or colliding)
            if (longSep in -2.5..18.0) {
                if (latSep < minClearance) minClearance = latSep
                if (latSep <= corridorHalfWidth && firstHitTti == null) {
                    firstHitTti = t
                    if (longSep in -2.0..12.0) {
                        closingCollisionWindow = true
                    }
                }
            }
            // Also detect perpendicular cross-traffic intersecting ego's swept forward track
            if (xEntWorldT >= 2.5 && xEntWorldT <= (xEgoT + 14.0)) {
                if (latSep <= corridorHalfWidth && abs(vyRoad) >= 2.0 && firstHitTti == null) {
                    firstHitTti = t
                    closingCollisionWindow = true
                }
            }
        }

        if (!confirmed || firstHitTti == null) {
            return IntersectEval(
                rawKind = PathIntersectKind.NONE,
                threatLevel = TrackThreatLevel.CALM,
                ttiSec = null,
                minClearanceM = minClearance,
                isConvergingNow = !egoChangingLane &&
                    movingTowardEgoLane &&
                    netInwardLatM >= 0.30 &&
                    minClearance <= corridorHalfWidth + 0.4,
            )
        }

        // 1. Vulnerable road user (pedestrian / cyclist / animal) intersecting ego corridor
        val pedSpeedPlausible = tr.kind != TrackedEntityKind.PEDESTRIAN ||
            hypot(vEgoMps + tr.vx, tr.vy) <= MAX_PEDESTRIAN_WORLD_SPEED_MPS
        if (tr.kind.isVulnerable &&
            pedSpeedPlausible &&
            vEgoMps >= 2.5 &&
            tr.x <= 40.0 &&
            (closingCollisionWindow || absLatNow <= corridorHalfWidth + 0.5)
        ) {
            val sev = if (firstHitTti <= 1.7 + sensTtiAdd || tr.x <= 16.0) {
                TrackThreatLevel.CRITICAL
            } else {
                TrackThreatLevel.CAUTION
            }
            return IntersectEval(
                rawKind = PathIntersectKind.PEDESTRIAN_INTERSECT,
                threatLevel = sev,
                ttiSec = firstHitTti,
                minClearanceM = minClearance,
                isConvergingNow = true,
            )
        }

        // 2. Cross-traffic at intersections / driveways (strong lateral velocity cutting across ego path)
        if (tr.kind.isMotorVehicle &&
            vEgoMps >= 3.0 &&
            abs(vyRoad) >= 2.2 &&
            absLatNow >= 2.1 &&
            movingTowardEgoLane &&
            tr.x in 4.0..58.0
        ) {
            val sev = if (firstHitTti <= 1.8 + sensTtiAdd || tr.x <= 20.0) {
                TrackThreatLevel.CRITICAL
            } else {
                TrackThreatLevel.CAUTION
            }
            return IntersectEval(
                rawKind = PathIntersectKind.CROSS_TRAFFIC,
                threatLevel = sev,
                ttiSec = firstHitTti,
                minClearanceM = minClearance,
                isConvergingNow = true,
            )
        }

        // 3. Adjacent-lane vehicle actively cutting into ego's lane (strictly gated against newly-spotted
        //    side-lane vehicles, depth-settling jitter, highway curves, fast passers, and ego lane changes!)
        if (!egoChangingLane &&
            tr.kind.isMotorVehicle &&
            tr.ageFrames >= MIN_CUT_IN_TRACK_AGE &&
            tr.roadLatUpdates >= 3 &&
            vEgoMps >= minAssistSpeedMps &&
            absLatNow in 1.25..3.85 &&
            inwardSpeedRoad >= 0.95 &&
            netInwardLatM >= 0.55 &&
            inwardBearingRate >= 0.015 &&
            tr.vx <= 2.5 &&
            tr.x in 3.5..38.0 &&
            firstHitTti <= (2.2 + sensTtiAdd) &&
            (closingCollisionWindow || tr.x <= 24.0)
        ) {
            val sev = if (firstHitTti <= 1.55 + sensTtiAdd || tr.x <= 15.0) {
                TrackThreatLevel.CRITICAL
            } else {
                TrackThreatLevel.CAUTION
            }
            return IntersectEval(
                rawKind = PathIntersectKind.ADJACENT_CUT_IN,
                threatLevel = sev,
                ttiSec = firstHitTti,
                minClearanceM = minClearance,
                isConvergingNow = true,
            )
        }

        // 4. Slow lateral lane-drifter already crowding/crossing the lane stripe at close range
        if (!egoChangingLane &&
            tr.kind.isMotorVehicle &&
            tr.ageFrames >= (MIN_CUT_IN_TRACK_AGE + 1) &&
            tr.roadLatUpdates >= 4 &&
            vEgoMps >= minAssistSpeedMps &&
            absLatNow in 1.25..2.75 &&
            inwardSpeedRoad in 0.55..0.95 &&
            netInwardLatM >= 0.45 &&
            inwardBearingRate >= 0.010 &&
            tr.vx <= 1.5 &&
            tr.x in 4.0..26.0
        ) {
            return IntersectEval(
                rawKind = PathIntersectKind.DRIFTING_VEHICLE,
                threatLevel = TrackThreatLevel.CAUTION,
                ttiSec = firstHitTti,
                minClearanceM = minClearance,
                isConvergingNow = true,
            )
        }

        return IntersectEval(
            rawKind = PathIntersectKind.NONE,
            threatLevel = TrackThreatLevel.CALM,
            ttiSec = null,
            minClearanceM = minClearance,
            isConvergingNow = !egoChangingLane &&
                movingTowardEgoLane &&
                netInwardLatM >= 0.35 &&
                absLatNow <= 3.6,
        )
    }

    private fun buildAlert(
        tr: TrackState,
        kind: PathIntersectKind,
        threat: TrackThreatLevel,
        ttiSec: Double,
    ): PathIntersectAlert {
        val side = when {
            tr.y < -0.6 -> "LEFT"
            tr.y > 0.6 -> "RIGHT"
            else -> "AHEAD"
        }
        val sev = if (threat == TrackThreatLevel.CRITICAL) {
            LeadAssistSeverity.CRITICAL
        } else {
            LeadAssistSeverity.CAUTION
        }
        val ttiFmt = String.format(Locale.US, "%.1fs", ttiSec.coerceAtLeast(0.1))
        val headline = when (kind) {
            PathIntersectKind.ADJACENT_CUT_IN -> "$side CUT-IN · $ttiFmt"
            PathIntersectKind.CROSS_TRAFFIC -> "CROSS TRAFFIC $side · $ttiFmt"
            PathIntersectKind.DRIFTING_VEHICLE -> "$side LANE DRIFT · $ttiFmt"
            PathIntersectKind.PEDESTRIAN_INTERSECT -> "${tr.kind.label} PATH · $ttiFmt"
            PathIntersectKind.NONE -> ""
        }
        val spoken = when (kind) {
            PathIntersectKind.ADJACENT_CUT_IN -> "Cut in from ${side.lowercase(Locale.US)}"
            PathIntersectKind.CROSS_TRAFFIC -> "Cross traffic ${side.lowercase(Locale.US)}"
            PathIntersectKind.DRIFTING_VEHICLE -> "Vehicle drifting from ${side.lowercase(Locale.US)}"
            PathIntersectKind.PEDESTRIAN_INTERSECT -> when (tr.kind) {
                TrackedEntityKind.PEDESTRIAN -> "Pedestrian in path"
                TrackedEntityKind.BICYCLE -> "Cyclist in path"
                TrackedEntityKind.MOTORCYCLE -> "Motorcycle in path"
                TrackedEntityKind.ANIMAL -> "Animal in path"
                else -> "Path hazard ahead"
            }
            PathIntersectKind.NONE -> ""
        }
        return PathIntersectAlert(
            trackId = tr.id,
            kind = kind,
            severity = sev,
            entityKind = tr.kind,
            distanceMeters = tr.x,
            timeToIntersectSec = ttiSec,
            lateralSide = side,
            headline = headline,
            spokenText = spoken,
        )
    }

    private fun extractRoadEdgeBounds(telemetry: CommaArTelemetry?): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>> {
        val edges = telemetry?.edges.orEmpty()
        if (edges.isEmpty()) return emptyList<Pair<Double, Double>>() to emptyList()
        var leftPts: List<Pair<Double, Double>> = emptyList()
        var rightPts: List<Pair<Double, Double>> = emptyList()
        for (edge in edges) {
            if (!edge.prob.isFinite() || edge.prob < ROAD_EDGE_MIN_PROB || edge.pts.size < 2) continue
            val parsed = ArrayList<Pair<Double, Double>>(edge.pts.size)
            var ySum = 0.0
            for (p in edge.pts) {
                if (p.size >= 2 && p[0].isFinite() && p[1].isFinite() && p[0] >= 0.5) {
                    parsed.add(p[0] to p[1])
                    ySum += p[1]
                }
            }
            if (parsed.size < 2) continue
            val meanY = ySum / parsed.size
            if (meanY < -0.5 && leftPts.isEmpty()) {
                leftPts = parsed
            } else if (meanY > 0.5 && rightPts.isEmpty()) {
                rightPts = parsed
            }
        }
        return leftPts to rightPts
    }

    private fun extractEgoPathPoints(telemetry: CommaArTelemetry?): List<Pair<Double, Double>> {
        val raw = telemetry?.path.orEmpty()
        if (raw.size < 2) return emptyList()
        val out = ArrayList<Pair<Double, Double>>(raw.size)
        for (p in raw) {
            if (p.size >= 2) {
                val x = p[0]
                val y = p[1]
                if (x.isFinite() && y.isFinite()) {
                    out.add(x to y)
                }
            }
        }
        return out
    }

    private fun sampleEgoPathY(pts: List<Pair<Double, Double>>, xFwd: Double): Double {
        if (pts.isEmpty()) return 0.0
        if (xFwd <= pts.first().first) return pts.first().second
        if (xFwd >= pts.last().first) return pts.last().second
        for (i in 0 until pts.lastIndex) {
            val (x0, y0) = pts[i]
            val (x1, y1) = pts[i + 1]
            if (xFwd in x0..x1 && x1 > x0 + 1e-4) {
                val t = (xFwd - x0) / (x1 - x0)
                return y0 + (y1 - y0) * t
            }
        }
        return 0.0
    }

    private fun boxIoU(
        ax1: Float, ay1: Float, ax2: Float, ay2: Float,
        bx1: Float, by1: Float, bx2: Float, by2: Float,
    ): Double {
        val ix1 = max(ax1, bx1)
        val iy1 = max(ay1, by1)
        val ix2 = min(ax2, bx2)
        val iy2 = min(ay2, by2)
        val iw = (ix2 - ix1).coerceAtLeast(0f)
        val ih = (iy2 - iy1).coerceAtLeast(0f)
        val inter = (iw * ih).toDouble()
        if (inter <= 0.0) return 0.0
        val areaA = ((ax2 - ax1).coerceAtLeast(0f) * (ay2 - ay1).coerceAtLeast(0f)).toDouble()
        val areaB = ((bx2 - bx1).coerceAtLeast(0f) * (by2 - by1).coerceAtLeast(0f)).toDouble()
        val union = areaA + areaB - inter
        return if (union > 1e-6) inter / union else 0.0
    }

    private fun boxIoMin(
        ax1: Float, ay1: Float, ax2: Float, ay2: Float,
        bx1: Float, by1: Float, bx2: Float, by2: Float,
    ): Double {
        val ix1 = max(ax1, bx1)
        val iy1 = max(ay1, by1)
        val ix2 = min(ax2, bx2)
        val iy2 = min(ay2, by2)
        val iw = (ix2 - ix1).coerceAtLeast(0f)
        val ih = (iy2 - iy1).coerceAtLeast(0f)
        val inter = (iw * ih).toDouble()
        if (inter <= 0.0) return 0.0
        val areaA = ((ax2 - ax1).coerceAtLeast(0f) * (ay2 - ay1).coerceAtLeast(0f)).toDouble()
        val areaB = ((bx2 - bx1).coerceAtLeast(0f) * (by2 - by1).coerceAtLeast(0f)).toDouble()
        val minArea = min(areaA, areaB)
        return if (minArea > 1e-6) inter / minArea else 0.0
    }

    companion object {
        private const val MIN_CONFIRMED_FRAMES = 3
        private const val MIN_CUT_IN_TRACK_AGE = 4
        private const val MAX_MISSED_FRAMES_CONFIRMED = 3
        private const val MAX_COAST_MS = 1_250L
        private const val EGO_HALF_WIDTH_M = 0.95
        private const val EGO_LANE_CHANGE_STEER_DEG = 18.0
        private const val MAX_PEDESTRIAN_PHYSICAL_WIDTH_M = 1.45
        private const val MAX_PEDESTRIAN_WORLD_SPEED_MPS = 6.5 // ~14.5 mph
        private const val MAX_GROUND_TO_WIDTH_RATIO = 2.45
        private const val MAX_GROUND_TO_WIDTH_RATIO_HEAVY = 4.80
        private const val MIN_GROUND_TO_WIDTH_RATIO = 0.34
        private const val ROAD_EDGE_FILTER_MIN_SPEED_MPS = 8.0 // ~18 mph (preserves parking lots & driveways)
        private const val ROAD_EDGE_MIN_PROB = 0.35
        private const val ROAD_EDGE_SHOULDER_MARGIN_M = 1.85
        private const val RADAR_ONLY_MIN_DIST_M = 2.5
        private const val RADAR_ONLY_MAX_DIST_M = 120.0
        private const val RADAR_ONLY_MIN_WORLD_SPEED_MPS = 3.5 // ~8 mph (rejects stationary guardrails/bridges/signposts!)
        private const val RADAR_ONLY_MAX_LAT_M = 8.5 // ~2 adjacent lanes left/right of ego path
        private const val PATH_STEP_SEC = 0.25
        private const val PATH_STEPS = 10 // 2.5 seconds horizon
    }
}

package com.openradar.core.engine.ar

import com.openradar.core.engine.model.EARTH_RADIUS_M
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.normalizeSignedDeltaDeg
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.settings.AlertFilterSettings
import com.openradar.core.engine.threat.AircraftTrack
import com.openradar.core.engine.threat.ThreatFusionEngine
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class ArScreenPoint(
    val x: Float,
    val y: Float,
    val depthMeters: Float,
)

data class ArViewport(
    val widthPx: Float,
    val heightPx: Float,
) {
    val isValid: Boolean
        get() = widthPx.isFinite() && heightPx.isFinite() && widthPx > 1f && heightPx > 1f
}

/**
 * 3D point in openpilot's calibrated vehicle/device frame:
 * - [xFwd]: meters forward along vehicle heading
 * - [yRight]: meters to the right of vehicle centerline
 * - [zDown]: meters downward from camera optical center (`+camHeightM` = road asphalt; negative = above camera / sky)
 */
data class CarFramePoint(
    val xFwd: Double,
    val yRight: Double,
    val zDown: Double,
)

data class ArCameraPixel(
    val u: Double,
    val v: Double,
    val depthMeters: Double,
)

data class CenterCropParams(
    val scale: Double,
    val offsetX: Double,
    val offsetY: Double,
)

/**
 * Pure-Kotlin 3D pinhole camera projection model matching openpilot's `calibTransform`
 * (`K @ view_from_device @ rot_from_euler(rpyCalib)`) and Android `SurfaceView`/`TextureView`
 * `CENTER_CROP` (aspect-fill) viewport mapping.
 */
class ArCameraModel(
    val camWidth: Int,
    val camHeight: Int,
    val focalPx: Double,
    calibTransform: List<Double> = emptyList(),
    rpyCalib: List<Double> = emptyList(),
    wideFromDeviceEuler: List<Double> = emptyList(),
) {
    private val safeWidth: Double = camWidth.coerceAtLeast(1).toDouble()
    private val safeHeight: Double = camHeight.coerceAtLeast(1).toDouble()
    private val safeFocalPx: Double = if (focalPx.isFinite() && focalPx > 1.0) focalPx else DEFAULT_WIDE_FOCAL_PX

    private val matrix: DoubleArray = if (calibTransform.size == 9 && calibTransform.all { it.isFinite() }) {
        DoubleArray(9) { idx -> calibTransform[idx] }
    } else {
        buildCalibTransform(
            camWidth = safeWidth,
            camHeight = safeHeight,
            focalPx = safeFocalPx,
            rpyCalib = rpyCalib,
            wideFromDeviceEuler = wideFromDeviceEuler,
        )
    }

    fun calibTransformList(): List<Double> = matrix.toList()

    /**
     * Computes `CENTER_CROP` (aspect-fill) scale and centered crop offsets from camera pixels
     * `[0..camWidth] x [0..camHeight]` into [viewport].
     */
    fun centerCropParams(viewport: ArViewport): CenterCropParams {
        val scaleX = viewport.widthPx.toDouble() / safeWidth
        val scaleY = viewport.heightPx.toDouble() / safeHeight
        val scale = max(scaleX, scaleY)
        val offsetX = (viewport.widthPx.toDouble() - safeWidth * scale) * 0.5
        val offsetY = (viewport.heightPx.toDouble() - safeHeight * scale) * 0.5
        return CenterCropParams(scale = scale, offsetX = offsetX, offsetY = offsetY)
    }

    /** Effective focal length in viewport pixels after `CENTER_CROP` scaling. */
    fun effectiveFocalPx(viewport: ArViewport): Double = safeFocalPx * centerCropParams(viewport).scale

    /**
     * Projects a calibrated car-frame point `(xFwd, yRight, zDown)` into raw camera pixel coordinates `(u, v)`.
     * Returns `null` when behind or too close to the camera (`camZ <= 0.5 m`).
     */
    fun projectToCameraPixel(xFwd: Double, yRight: Double, zDown: Double): ArCameraPixel? {
        if (!xFwd.isFinite() || !yRight.isFinite() || !zDown.isFinite()) return null
        val px = matrix[0] * xFwd + matrix[1] * yRight + matrix[2] * zDown
        val py = matrix[3] * xFwd + matrix[4] * yRight + matrix[5] * zDown
        val pz = matrix[6] * xFwd + matrix[7] * yRight + matrix[8] * zDown
        if (!pz.isFinite() || pz <= MIN_CAMERA_DEPTH_M) return null
        val u = px / pz
        val v = py / pz
        if (!u.isFinite() || !v.isFinite()) return null
        return ArCameraPixel(u = u, v = v, depthMeters = pz)
    }

    /**
     * Projects a calibrated car-frame point `(xFwd, yRight, zDown)` into viewport screen pixels
     * using `CENTER_CROP` aspect-fill scaling. Returns `null` when behind camera (`camZ <= 0.5 m`).
     */
    fun project(xFwd: Double, yRight: Double, zDown: Double, viewport: ArViewport): ArScreenPoint? {
        if (!viewport.isValid) return null
        val camPt = projectToCameraPixel(xFwd, yRight, zDown) ?: return null
        val crop = centerCropParams(viewport)
        val xPx = camPt.u * crop.scale + crop.offsetX
        val yPx = camPt.v * crop.scale + crop.offsetY
        if (!xPx.isFinite() || !yPx.isFinite()) return null
        return ArScreenPoint(
            x = xPx.toFloat(),
            y = yPx.toFloat(),
            depthMeters = camPt.depthMeters.toFloat(),
        )
    }

    fun project(point: CarFramePoint, viewport: ArViewport): ArScreenPoint? =
        project(point.xFwd, point.yRight, point.zDown, viewport)

    /** Projects the road-parallel optical vanishing point `(100, 0, 0)` into [viewport]. */
    fun vanishingPoint(viewport: ArViewport): ArScreenPoint? = project(100.0, 0.0, 0.0, viewport)

    companion object {
        const val MIN_CAMERA_DEPTH_M = 0.5
        const val DEFAULT_CAM_WIDTH = 1928
        const val DEFAULT_CAM_HEIGHT = 1208
        const val DEFAULT_WIDE_FOCAL_PX = 567.0
        const val DEFAULT_NARROW_FOCAL_PX = 2648.0
        const val DEFAULT_QCAM_FOCAL_PX = 910.0

        // Matches openpilot/common/transformations/camera.py: view_frame_from_device_frame
        // device (x->fwd, y->right, z->down) -> view (x->right, y->down, z->fwd)
        private val VIEW_FROM_DEVICE = doubleArrayOf(
            0.0, 1.0, 0.0,
            0.0, 0.0, 1.0,
            1.0, 0.0, 0.0,
        )

        fun fromTelemetry(telemetry: CommaArTelemetry): ArCameraModel {
            val w = if (telemetry.camWidth > 0) telemetry.camWidth else DEFAULT_CAM_WIDTH
            val h = if (telemetry.camHeight > 0) telemetry.camHeight else DEFAULT_CAM_HEIGHT
            val f = if (telemetry.focalPx.isFinite() && telemetry.focalPx > 1.0) {
                telemetry.focalPx
            } else {
                when (telemetry.cam.trim().lowercase(Locale.US)) {
                    "narrow", "road", "fcam" -> DEFAULT_NARROW_FOCAL_PX
                    "qcam" -> DEFAULT_QCAM_FOCAL_PX
                    else -> DEFAULT_WIDE_FOCAL_PX
                }
            }
            val wideEuler = if (telemetry.cam.trim().lowercase(Locale.US) in setOf("wide", "wide_road", "ecam")) {
                telemetry.wideFromDeviceEuler
            } else {
                emptyList()
            }
            return ArCameraModel(
                camWidth = w,
                camHeight = h,
                focalPx = f,
                calibTransform = telemetry.calibTransform,
                rpyCalib = telemetry.rpyCalib,
                wideFromDeviceEuler = wideEuler,
            )
        }

        /**
         * Builds the 3x3 row-major pinhole projection matrix `K @ view_from_device @ rot_from_euler(...)`,
         * matching `openpilot/selfdrive/ui/onroad/augmented_road_view.py`.
         */
        fun buildCalibTransform(
            camWidth: Double,
            camHeight: Double,
            focalPx: Double,
            rpyCalib: List<Double> = emptyList(),
            wideFromDeviceEuler: List<Double> = emptyList(),
        ): DoubleArray {
            val k = doubleArrayOf(
                focalPx, 0.0, camWidth * 0.5,
                0.0, focalPx, camHeight * 0.5,
                0.0, 0.0, 1.0,
            )
            val deviceFromCalib = if (rpyCalib.size == 3 && rpyCalib.all { it.isFinite() }) {
                rotFromEuler(rpyCalib[0], rpyCalib[1], rpyCalib[2])
            } else {
                identity3x3()
            }
            val camFromCalib = if (wideFromDeviceEuler.size == 3 && wideFromDeviceEuler.all { it.isFinite() }) {
                matMul3x3(rotFromEuler(wideFromDeviceEuler[0], wideFromDeviceEuler[1], wideFromDeviceEuler[2]), deviceFromCalib)
            } else {
                deviceFromCalib
            }
            val viewFromCalib = matMul3x3(VIEW_FROM_DEVICE, camFromCalib)
            return matMul3x3(k, viewFromCalib)
        }

        /**
         * Euler angles `[roll, pitch, yaw]` (rad) -> 3x3 rotation matrix `Rz(yaw) @ Ry(pitch) @ Rx(roll)`,
         * matching `openpilot/common/transformations/transformations.py:euler2rot_single`.
         */
        fun rotFromEuler(roll: Double, pitch: Double, yaw: Double): DoubleArray {
            val cx = cos(roll)
            val sx = sin(roll)
            val cy = cos(pitch)
            val sy = sin(pitch)
            val cz = cos(yaw)
            val sz = sin(yaw)
            return doubleArrayOf(
                cz * cy, cz * sy * sx - sz * cx, cz * sy * cx + sz * sx,
                sz * cy, sz * sy * sx + cz * cx, sz * sy * cx - cz * sx,
                -sy, cy * sx, cy * cx,
            )
        }

        fun identity3x3(): DoubleArray = doubleArrayOf(
            1.0, 0.0, 0.0,
            0.0, 1.0, 0.0,
            0.0, 0.0, 1.0,
        )

        fun matMul3x3(a: DoubleArray, b: DoubleArray): DoubleArray {
            val out = DoubleArray(9)
            for (row in 0..2) {
                val r = row * 3
                val a0 = a[r]
                val a1 = a[r + 1]
                val a2 = a[r + 2]
                out[r] = a0 * b[0] + a1 * b[3] + a2 * b[6]
                out[r + 1] = a0 * b[1] + a1 * b[4] + a2 * b[7]
                out[r + 2] = a0 * b[2] + a1 * b[5] + a2 * b[8]
            }
            return out
        }
    }
}

/**
 * Converts a WGS-84 target `(targetLat, targetLon, targetAltM)` into local East-North-Up `(east, north, up)`
 * around `(egoLat, egoLon, egoAltM)` and rotates by `egoBearingDeg` into the calibrated vehicle road frame
 * `(xFwd, yRight, zDown)`:
 * - `xFwd = north * cos(h) + east * sin(h)`
 * - `yRight = -north * sin(h) + east * cos(h)`
 * - `zDown = camHeightM - (targetAltM - egoAltM)`
 *
 * Ground targets (`targetAltM == egoAltM`) land at `zDown = +camHeightM` on the asphalt, while elevated
 * ADS-B aircraft (`targetAltM > egoAltM`) land at negative `zDown` high in the sky.
 */
fun geoToCarFrame(
    egoLat: Double,
    egoLon: Double,
    egoBearingDeg: Double,
    egoAltM: Double,
    targetLat: Double,
    targetLon: Double,
    targetAltM: Double,
    camHeightM: Double = ArSceneBuilder.DEFAULT_CAM_HEIGHT_M,
): CarFramePoint {
    val egoLatRad = Math.toRadians(egoLat)
    val dLatRad = Math.toRadians(targetLat - egoLat)
    var dLonDeg = targetLon - egoLon
    if (dLonDeg > 180.0) dLonDeg -= 360.0
    if (dLonDeg < -180.0) dLonDeg += 360.0
    val dLonRad = Math.toRadians(dLonDeg)

    val north = dLatRad * EARTH_RADIUS_M
    val east = dLonRad * EARTH_RADIUS_M * cos(egoLatRad)
    val up = targetAltM - egoAltM

    val h = Math.toRadians(egoBearingDeg)
    val cosH = cos(h)
    val sinH = sin(h)

    val xFwd = north * cosH + east * sinH
    val yRight = -north * sinH + east * cosH
    val zDown = camHeightM - up
    return CarFramePoint(xFwd = xFwd, yRight = yRight, zDown = zDown)
}

data class ArPolyline(
    val points: List<ArScreenPoint>,
    val confidence: Float = 1f,
)

data class ArLeadMarker(
    val screenPoint: ArScreenPoint,
    val widthPx: Float,
    val dRel: Double,
    val vRel: Double,
    val radar: Boolean,
    val yRel: Double = 0.0,
    val prob: Double = 1.0,
) {
    val x: Float get() = screenPoint.x
    val y: Float get() = screenPoint.y
}

data class ArNavTurnMarker(
    val maneuver: NavManeuverType,
    val distanceMeters: Double,
    val roadName: String,
    val instruction: String,
    val screenPoint: ArScreenPoint?,
    val offScreenDir: Int, // -1 = left of FOV, 0 = inside FOV, +1 = right of FOV
)

data class ArThreatMarker(
    val threat: MapThreat,
    val screenPoint: ArScreenPoint,
    val distanceMeters: Double,
    val scale: Float,
    val inPathOfTravel: Boolean,
)

data class ArAircraftMarker(
    val track: AircraftTrack,
    val callsign: String,
    val distanceMeters: Double,
    val altitudeFt: Int?,
    val isOrbiting: Boolean,
    val isPatrol: Boolean,
    val inView: Boolean,
    val screenPoint: ArScreenPoint?,
    val edgeBearingDeg: Double,
)

data class ArRenderScene(
    val viewport: ArViewport,
    val horizonY: Float,
    val horizonX: Float = viewport.widthPx * 0.5f,
    val pathLeftEdge: List<ArScreenPoint> = emptyList(),
    val pathRightEdge: List<ArScreenPoint> = emptyList(),
    val laneLines: List<ArPolyline> = emptyList(),
    val roadEdges: List<ArPolyline> = emptyList(),
    val leads: List<ArLeadMarker> = emptyList(),
    val navCarpetLeft: List<ArScreenPoint> = emptyList(),
    val navCarpetRight: List<ArScreenPoint> = emptyList(),
    val navTurnArrow: ArNavTurnMarker? = null,
    val roadThreats: List<ArThreatMarker> = emptyList(),
    val skyAircraft: List<ArAircraftMarker> = emptyList(),
)

/**
 * Pure-Kotlin 3D AR Scene Fusion Builder.
 * Fuses Comma/Sunnypilot Chronos driving path, lane lines, road edges, and lead tracks with
 * OpenRadar's turn-by-turn navigation carpet, floating turn arrow, road threats, and 3D sky ADS-B aircraft.
 */
object ArSceneBuilder {
    const val DEFAULT_CAM_HEIGHT_M = 1.22
    const val CHRONOS_PATH_HALF_WIDTH_M = 0.9
    const val NAV_CARPET_HALF_WIDTH_M = 1.2
    const val NAV_CARPET_MAX_DISTANCE_M = 350.0
    const val NAV_CARPET_RESAMPLE_STEP_M = 5.0
    const val NAV_TURN_MAX_DISTANCE_M = 2_000.0
    const val ROAD_THREAT_MAX_DISTANCE_M = 1_500.0
    const val AIRCRAFT_MAX_DISTANCE_M = 15_000.0
    const val LEAD_VEHICLE_WIDTH_M = 1.9
    const val FEET_TO_METERS = 0.3048
    private const val DEFAULT_AIRCRAFT_AGL_M = 450.0
    private const val DECLUTTER_MIN_SEP_X_PX = 64f
    private const val DECLUTTER_MIN_SEP_Y_PX = 44f
    private const val DECLUTTER_STEP_Y_PX = 48f

    private val ROAD_THREAT_KINDS = setOf(
        ThreatKind.POLICE,
        ThreatKind.CAMERA,
        ThreatKind.ALPR,
        ThreatKind.ACCIDENT,
        ThreatKind.STOPPED_VEHICLE,
        ThreatKind.OBJECT_ON_ROAD,
        ThreatKind.ANIMAL,
        ThreatKind.POTHOLE,
        ThreatKind.HAZARD,
    )

    fun build(
        camera: ArCameraModel,
        viewport: ArViewport,
        telemetry: CommaArTelemetry? = null,
        egoPos: GeoPoint? = null,
        egoBearingDeg: Double? = null,
        egoAltM: Double? = null,
        navState: ActiveNavigationState? = null,
        threats: List<MapThreat> = emptyList(),
        aircraft: List<AircraftTrack> = emptyList(),
        settings: CommaArSettings = CommaArSettings(),
        alertFilters: AlertFilterSettings? = null,
    ): ArRenderScene {
        if (!viewport.isValid) {
            return ArRenderScene(viewport = viewport, horizonY = 0f, horizonX = 0f)
        }

        val camHeightM = telemetry?.camHeightM
            ?.takeIf { it.isFinite() && it in 0.3..4.0 }
            ?: DEFAULT_CAM_HEIGHT_M

        val vp = camera.vanishingPoint(viewport)
        val horizonY = vp?.y ?: (viewport.heightPx * 0.5f)
        val horizonX = vp?.x ?: (viewport.widthPx * 0.5f)

        val resolvedEgoPos = egoPos?.takeIf { it.isValid() }
            ?: telemetry?.takeIf { it.gpsValid }?.let { GeoPoint(it.gpsLat, it.gpsLon).takeIf { g -> g.isValid() } }
        val resolvedBearingDeg = egoBearingDeg?.takeIf { it.isFinite() }
            ?: telemetry?.takeIf { it.gpsValid }?.gpsBearingDeg?.takeIf { it.isFinite() }
        val resolvedEgoAltM = egoAltM?.takeIf { it.isFinite() }
            ?: telemetry?.takeIf { it.gpsValid }?.gpsAltM?.takeIf { it.isFinite() }
            ?: 0.0

        // 1. Chronos driving path ribbon (±0.9 m half-width; protocol.py already delivers road-surface z ≈ +camHeightM)
        val (pathLeft, pathRight) = if (settings.showChronosPath && telemetry != null && telemetry.path.size >= 2) {
            projectChronosPathRibbon(telemetry.path, camHeightM, camera, viewport)
        } else {
            emptyList<ArScreenPoint>() to emptyList()
        }

        // 2. Lane lines & road edges
        val laneLines = if (settings.showLaneLines && telemetry != null) {
            projectLanePolylines(telemetry.lanes, camHeightM, camera, viewport)
        } else {
            emptyList()
        }
        val roadEdges = if (settings.showLaneLines && telemetry != null) {
            projectLanePolylines(telemetry.edges, camHeightM, camera, viewport)
        } else {
            emptyList()
        }

        // 3. Lead vehicle brackets
        val leads = if (settings.showLeadBrackets && telemetry != null) {
            projectLeads(telemetry.leads, telemetry.path, camHeightM, camera, viewport)
        } else {
            emptyList()
        }

        // 4. OpenRadar Navigation Route Carpet (±1.2 m up to 350 m ahead)
        val trimmedNavRoute = if (navState != null && navState.isActive && navState.route != null && resolvedEgoPos != null) {
            trimAndResampleRouteAhead(
                egoPos = resolvedEgoPos,
                geometry = navState.route.geometry,
                maxDistanceMeters = NAV_CARPET_MAX_DISTANCE_M,
                maxStepMeters = NAV_CARPET_RESAMPLE_STEP_M,
            )
        } else {
            emptyList()
        }

        val (navCarpetLeft, navCarpetRight) = if (
            settings.showNavRouteCarpet &&
            trimmedNavRoute.size >= 2 &&
            resolvedEgoPos != null &&
            resolvedBearingDeg != null
        ) {
            projectNavCarpetRibbon(
                routePoints = trimmedNavRoute,
                egoPos = resolvedEgoPos,
                egoBearingDeg = resolvedBearingDeg,
                egoAltM = resolvedEgoAltM,
                camHeightM = camHeightM,
                camera = camera,
                viewport = viewport,
            )
        } else {
            emptyList<ArScreenPoint>() to emptyList()
        }

        // 5. OpenRadar Navigation Turn Arrow
        val navTurnArrow = if (
            settings.showNavTurnArrows &&
            navState != null &&
            navState.isActive &&
            resolvedEgoPos != null &&
            resolvedBearingDeg != null
        ) {
            projectNavTurnArrow(
                navState = navState,
                trimmedRoute = trimmedNavRoute,
                egoPos = resolvedEgoPos,
                egoBearingDeg = resolvedBearingDeg,
                egoAltM = resolvedEgoAltM,
                camHeightM = camHeightM,
                camera = camera,
                viewport = viewport,
            )
        } else {
            null
        }

        // 6. Road Threats (police, cameras, ALPR, accidents, hazards within 1,500 m ahead, sorted far-to-near)
        val roadThreats = if (
            settings.showRoadThreats &&
            threats.isNotEmpty() &&
            resolvedEgoPos != null &&
            resolvedBearingDeg != null
        ) {
            projectRoadThreats(
                threats = threats,
                egoPos = resolvedEgoPos,
                egoBearingDeg = resolvedBearingDeg,
                egoAltM = resolvedEgoAltM,
                camHeightM = camHeightM,
                camera = camera,
                viewport = viewport,
            )
        } else {
            emptyList()
        }

        // 7. 3D Sky ADS-B Aircraft (using true altitude above ego + off-screen directional compass bearing)
        val skyAircraft = if (
            settings.showSkyAircraft &&
            aircraft.isNotEmpty() &&
            resolvedEgoPos != null &&
            resolvedBearingDeg != null
        ) {
            projectSkyAircraft(
                aircraft = aircraft,
                egoPos = resolvedEgoPos,
                egoBearingDeg = resolvedBearingDeg,
                egoAltM = resolvedEgoAltM,
                camHeightM = camHeightM,
                camera = camera,
                viewport = viewport,
                alertFilters = alertFilters,
            )
        } else {
            emptyList()
        }

        return ArRenderScene(
            viewport = viewport,
            horizonY = horizonY,
            horizonX = horizonX,
            pathLeftEdge = pathLeft,
            pathRightEdge = pathRight,
            laneLines = laneLines,
            roadEdges = roadEdges,
            leads = leads,
            navCarpetLeft = navCarpetLeft,
            navCarpetRight = navCarpetRight,
            navTurnArrow = navTurnArrow,
            roadThreats = roadThreats,
            skyAircraft = skyAircraft,
        )
    }

    private fun projectChronosPathRibbon(
        rawPath: List<List<Double>>,
        camHeightM: Double,
        camera: ArCameraModel,
        viewport: ArViewport,
    ): Pair<List<ArScreenPoint>, List<ArScreenPoint>> {
        val leftOut = ArrayList<ArScreenPoint>(rawPath.size)
        val rightOut = ArrayList<ArScreenPoint>(rawPath.size)
        val clipMarginX = viewport.widthPx * 1.5f
        val clipMarginY = viewport.heightPx * 1.5f
        var minYSeen = Float.POSITIVE_INFINITY

        for (pt in rawPath) {
            if (pt.size < 2) continue
            val x = pt[0]
            val y = pt[1]
            // Comma AR Link v1 delivers path, lanes, and edges in unified road-surface camera frame (z ≈ +camHeightM).
            val zRoad = if (pt.size >= 3) pt[2] else camHeightM
            if (!x.isFinite() || !y.isFinite() || !zRoad.isFinite() || x < 0.6) continue

            val lScreen = camera.project(x, y - CHRONOS_PATH_HALF_WIDTH_M, zRoad, viewport) ?: continue
            val rScreen = camera.project(x, y + CHRONOS_PATH_HALF_WIDTH_M, zRoad, viewport) ?: continue

            if (!isWithinClip(lScreen, viewport, clipMarginX, clipMarginY) ||
                !isWithinClip(rScreen, viewport, clipMarginX, clipMarginY)
            ) {
                continue
            }

            // Prevent ribbon self-inversion over steep hill crests (matching openpilot ModelRenderer)
            val avgY = (lScreen.y + rScreen.y) * 0.5f
            if (avgY > minYSeen + 1.0f) continue
            if (avgY < minYSeen) minYSeen = avgY

            leftOut.add(lScreen)
            rightOut.add(rScreen)
        }
        return leftOut to rightOut
    }

    private fun projectLanePolylines(
        lanes: List<CommaArLane>,
        camHeightM: Double,
        camera: ArCameraModel,
        viewport: ArViewport,
    ): List<ArPolyline> {
        val clipMarginX = viewport.widthPx * 1.5f
        val clipMarginY = viewport.heightPx * 1.5f
        val result = ArrayList<ArPolyline>(lanes.size)

        for (lane in lanes) {
            if (!lane.prob.isFinite() || lane.prob < 0.05 || lane.pts.size < 2) continue
            val projected = ArrayList<ArScreenPoint>(lane.pts.size)
            for (pt in lane.pts) {
                if (pt.size < 2) continue
                val x = pt[0]
                val y = pt[1]
                val z = if (pt.size >= 3) pt[2] else camHeightM
                if (!x.isFinite() || !y.isFinite() || !z.isFinite() || x < 0.6) continue
                val screen = camera.project(x, y, z, viewport) ?: continue
                if (isWithinClip(screen, viewport, clipMarginX, clipMarginY)) {
                    projected.add(screen)
                }
            }
            if (projected.size >= 2) {
                result.add(
                    ArPolyline(
                        points = projected,
                        confidence = lane.prob.toFloat().coerceIn(0f, 1f),
                    ),
                )
            }
        }
        return result
    }

    private fun projectLeads(
        leads: List<CommaArLead>,
        rawPath: List<List<Double>>,
        camHeightM: Double,
        camera: ArCameraModel,
        viewport: ArViewport,
    ): List<ArLeadMarker> {
        val effFocal = camera.effectiveFocalPx(viewport)
        val out = ArrayList<ArLeadMarker>(leads.size)

        for (lead in leads) {
            if (!lead.dRel.isFinite() || !lead.yRel.isFinite() || lead.dRel <= ArCameraModel.MIN_CAMERA_DEPTH_M) {
                continue
            }
            val roadZ = samplePathZ(rawPath, lead.dRel, defaultZ = camHeightM)
            // Openpilot radarState yRel is positive-left -> negate to yRight in calibrated device frame
            val yRight = -lead.yRel
            val screen = camera.project(lead.dRel, yRight, roadZ, viewport) ?: continue
            val widthPx = ((LEAD_VEHICLE_WIDTH_M * effFocal) / lead.dRel)
                .toFloat()
                .coerceIn(4f, viewport.widthPx.coerceAtLeast(4f))

            out.add(
                ArLeadMarker(
                    screenPoint = screen,
                    widthPx = widthPx,
                    dRel = lead.dRel,
                    vRel = lead.vRel,
                    radar = lead.radar,
                    yRel = lead.yRel,
                    prob = lead.prob,
                ),
            )
        }
        return out.sortedByDescending { it.dRel }
    }

    private fun samplePathZ(rawPath: List<List<Double>>, xTarget: Double, defaultZ: Double): Double {
        if (rawPath.isEmpty()) return defaultZ
        var prevX = Double.NaN
        var prevZ = defaultZ
        for (pt in rawPath) {
            if (pt.size < 3) continue
            val x = pt[0]
            val z = pt[2]
            if (!x.isFinite() || !z.isFinite()) continue
            if (x >= xTarget) {
                return if (prevX.isFinite() && x > prevX + 1e-6) {
                    val t = ((xTarget - prevX) / (x - prevX)).coerceIn(0.0, 1.0)
                    prevZ + (z - prevZ) * t
                } else {
                    z
                }
            }
            prevX = x
            prevZ = z
        }
        return prevZ
    }

    private fun projectNavCarpetRibbon(
        routePoints: List<GeoPoint>,
        egoPos: GeoPoint,
        egoBearingDeg: Double,
        egoAltM: Double,
        camHeightM: Double,
        camera: ArCameraModel,
        viewport: ArViewport,
    ): Pair<List<ArScreenPoint>, List<ArScreenPoint>> {
        val carPts = routePoints.map { pt ->
            geoToCarFrame(
                egoLat = egoPos.lat,
                egoLon = egoPos.lon,
                egoBearingDeg = egoBearingDeg,
                egoAltM = egoAltM,
                targetLat = pt.lat,
                targetLon = pt.lon,
                targetAltM = egoAltM,
                camHeightM = camHeightM,
            )
        }

        val leftOut = ArrayList<ArScreenPoint>(carPts.size)
        val rightOut = ArrayList<ArScreenPoint>(carPts.size)
        val clipMarginX = viewport.widthPx * 1.5f
        val clipMarginY = viewport.heightPx * 1.5f
        var started = false

        for (i in carPts.indices) {
            val cur = carPts[i]
            val prev = carPts[(i - 1).coerceAtLeast(0)]
            val next = carPts[(i + 1).coerceAtMost(carPts.lastIndex)]

            var tx = next.xFwd - prev.xFwd
            var ty = next.yRight - prev.yRight
            val tLen = hypot(tx, ty)
            if (tLen > 1e-4) {
                tx /= tLen
                ty /= tLen
            } else {
                tx = 1.0
                ty = 0.0
            }

            // Right-hand perpendicular normal in (xFwd, yRight) is (-ty, +tx)
            val rightNx = -ty
            val rightNy = tx

            val lx = cur.xFwd - rightNx * NAV_CARPET_HALF_WIDTH_M
            val ly = cur.yRight - rightNy * NAV_CARPET_HALF_WIDTH_M
            val rx = cur.xFwd + rightNx * NAV_CARPET_HALF_WIDTH_M
            val ry = cur.yRight + rightNy * NAV_CARPET_HALF_WIDTH_M

            val lScreen = camera.project(lx, ly, cur.zDown, viewport)
            val rScreen = camera.project(rx, ry, cur.zDown, viewport)
            if (lScreen == null || rScreen == null) {
                if (started) break
                continue
            }

            if (isWithinClip(lScreen, viewport, clipMarginX, clipMarginY) &&
                isWithinClip(rScreen, viewport, clipMarginX, clipMarginY)
            ) {
                leftOut.add(lScreen)
                rightOut.add(rScreen)
                started = true
            }
        }

        return leftOut to rightOut
    }

    private fun projectNavTurnArrow(
        navState: ActiveNavigationState,
        trimmedRoute: List<GeoPoint>,
        egoPos: GeoPoint,
        egoBearingDeg: Double,
        egoAltM: Double,
        camHeightM: Double,
        camera: ArCameraModel,
        viewport: ArViewport,
    ): ArNavTurnMarker? {
        val step = navState.currentStep ?: return null
        if (step.maneuver == NavManeuverType.DEPART) return null

        val targetGeo = when {
            step.maneuverLocation.isValid() -> step.maneuverLocation
            trimmedRoute.size >= 2 -> pointAlongPolyline(trimmedRoute, navState.distanceToManeuverMeters)
            else -> egoPos.offsetBy(navState.distanceToManeuverMeters.coerceAtLeast(1.0), egoBearingDeg)
        }
        val distM = if (navState.distanceToManeuverMeters > 0.0) {
            navState.distanceToManeuverMeters
        } else {
            egoPos.distanceMetersTo(targetGeo)
        }
        if (distM > NAV_TURN_MAX_DISTANCE_M) return null

        val carPt = geoToCarFrame(
            egoLat = egoPos.lat,
            egoLon = egoPos.lon,
            egoBearingDeg = egoBearingDeg,
            egoAltM = egoAltM,
            targetLat = targetGeo.lat,
            targetLon = targetGeo.lon,
            targetAltM = egoAltM,
            camHeightM = camHeightM,
        )
        val relBearing = normalizeSignedDeltaDeg(egoBearingDeg, egoPos.bearingDegreesTo(targetGeo))
        val projected = camera.project(carPt.xFwd, carPt.yRight, carPt.zDown, viewport)
        val offScreenDir = when {
            projected == null -> if (relBearing < 0.0) -1 else 1
            projected.x < 0f -> -1
            projected.x > viewport.widthPx -> 1
            else -> 0
        }

        return ArNavTurnMarker(
            maneuver = step.maneuver,
            distanceMeters = distM,
            roadName = step.roadName,
            instruction = step.instruction,
            screenPoint = projected,
            offScreenDir = offScreenDir,
        )
    }

    private fun projectRoadThreats(
        threats: List<MapThreat>,
        egoPos: GeoPoint,
        egoBearingDeg: Double,
        egoAltM: Double,
        camHeightM: Double,
        camera: ArCameraModel,
        viewport: ArViewport,
    ): List<ArThreatMarker> {
        val candidates = ArrayList<ArThreatMarker>()

        for (threat in threats) {
            if (!threat.active || threat.kind !in ROAD_THREAT_KINDS || !threat.position.isValid()) continue
            val distM = egoPos.distanceMetersTo(threat.position)
            if (distM < 2.0 || distM > ROAD_THREAT_MAX_DISTANCE_M) continue

            val carPt = geoToCarFrame(
                egoLat = egoPos.lat,
                egoLon = egoPos.lon,
                egoBearingDeg = egoBearingDeg,
                egoAltM = egoAltM,
                targetLat = threat.position.lat,
                targetLon = threat.position.lon,
                targetAltM = egoAltM,
                camHeightM = camHeightM,
            )
            if (carPt.xFwd <= 1.0) continue

            val projected = camera.project(carPt.xFwd, carPt.yRight, carPt.zDown, viewport) ?: continue
            if (projected.x < 0f || projected.x > viewport.widthPx || projected.y < 0f || projected.y > viewport.heightPx) {
                continue
            }

            val scale = sqrt(120.0 / distM.coerceAtLeast(30.0)).toFloat().coerceIn(0.45f, 1.35f)
            candidates.add(
                ArThreatMarker(
                    threat = threat,
                    screenPoint = projected,
                    distanceMeters = distM,
                    scale = scale,
                    inPathOfTravel = threat.inPathOfTravel,
                ),
            )
        }

        if (candidates.size <= 1) return candidates

        // Place highest-priority (in-path, highest severity, closest) first so urgent threats keep exact road anchors
        val priorityOrdered = candidates.sortedWith(
            compareBy<ArThreatMarker> { !it.inPathOfTravel }
                .thenBy { it.threat.severity.ordinal }
                .thenBy { it.distanceMeters },
        )

        val placed = ArrayList<ArThreatMarker>(priorityOrdered.size)
        for (marker in priorityOrdered) {
            var y = marker.screenPoint.y
            val x = marker.screenPoint.x
            var attempts = 0
            while (attempts < 4 && placed.any { other ->
                    abs(x - other.screenPoint.x) < DECLUTTER_MIN_SEP_X_PX &&
                        abs(y - other.screenPoint.y) < DECLUTTER_MIN_SEP_Y_PX
                }
            ) {
                y = (y - DECLUTTER_STEP_Y_PX).coerceAtLeast(20f)
                attempts++
            }
            placed.add(
                if (y != marker.screenPoint.y) {
                    marker.copy(screenPoint = marker.screenPoint.copy(y = y))
                } else {
                    marker
                },
            )
        }

        // Return far-to-near so painter's algorithm renders closer pins on top
        return placed.sortedByDescending { it.distanceMeters }
    }

    private fun projectSkyAircraft(
        aircraft: List<AircraftTrack>,
        egoPos: GeoPoint,
        egoBearingDeg: Double,
        egoAltM: Double,
        camHeightM: Double,
        camera: ArCameraModel,
        viewport: ArViewport,
        alertFilters: AlertFilterSettings?,
    ): List<ArAircraftMarker> {
        val maxRangeM = alertFilters?.let { it.aircraftRangeMiles * MILE_TO_METERS } ?: AIRCRAFT_MAX_DISTANCE_M
        val maxAltFt = alertFilters?.maxAircraftAltitudeFt ?: 5_500
        val watchlist = alertFilters?.aircraftWatchlist ?: emptyList()
        val blocklist = alertFilters?.aircraftBlocklist ?: emptyList()

        val out = ArrayList<ArAircraftMarker>(aircraft.size)
        for (ac in aircraft) {
            if (!ac.position.isValid()) continue
            val distM = egoPos.distanceMetersTo(ac.position)
            if (distM > maxRangeM) continue

            val isPatrol = ThreatFusionEngine.isLikelyPatrolAircraft(
                ac = ac,
                maxAltitudeFt = maxAltFt,
                watchlist = watchlist,
                blocklist = blocklist,
            )
            val targetAltM = ac.altitudeFeet?.let { it * FEET_TO_METERS } ?: (egoAltM + DEFAULT_AIRCRAFT_AGL_M)
            val carPt = geoToCarFrame(
                egoLat = egoPos.lat,
                egoLon = egoPos.lon,
                egoBearingDeg = egoBearingDeg,
                egoAltM = egoAltM,
                targetLat = ac.position.lat,
                targetLon = ac.position.lon,
                targetAltM = targetAltM,
                camHeightM = camHeightM,
            )
            val projected = camera.project(carPt.xFwd, carPt.yRight, carPt.zDown, viewport)
            val inView = projected != null &&
                projected.x in 0f..viewport.widthPx &&
                projected.y in 0f..viewport.heightPx

            val bearingTo = egoPos.bearingDegreesTo(ac.position)
            val edgeBearingDeg = normalizeSignedDeltaDeg(egoBearingDeg, bearingTo)
            val tag = ac.callsign?.takeIf { it.isNotBlank() }
                ?: ac.registration?.takeIf { it.isNotBlank() }
                ?: ac.hex.uppercase(Locale.US)

            out.add(
                ArAircraftMarker(
                    track = ac,
                    callsign = tag,
                    distanceMeters = distM,
                    altitudeFt = ac.altitudeFeet,
                    isOrbiting = ac.isOrbiting,
                    isPatrol = isPatrol,
                    inView = inView,
                    screenPoint = projected,
                    edgeBearingDeg = edgeBearingDeg,
                ),
            )
        }

        return out.sortedByDescending { it.distanceMeters }
    }

    private fun trimAndResampleRouteAhead(
        egoPos: GeoPoint,
        geometry: List<GeoPoint>,
        maxDistanceMeters: Double,
        maxStepMeters: Double,
    ): List<GeoPoint> {
        if (geometry.size < 2) return emptyList()

        val cosLat = cos(egoPos.lat * PI / 180.0).coerceAtLeast(0.1)
        val mLat = 111_320.0
        val mLon = 111_320.0 * cosLat

        var bestSegIdx = 0
        var bestT = 0.0
        var bestDist = Double.MAX_VALUE
        for (i in 0 until geometry.lastIndex) {
            val a = geometry[i]
            val b = geometry[i + 1]
            val ax = (a.lon - egoPos.lon) * mLon
            val ay = (a.lat - egoPos.lat) * mLat
            val bx = (b.lon - egoPos.lon) * mLon
            val by = (b.lat - egoPos.lat) * mLat
            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq > 1e-6) (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0) else 0.0
            val px = ax + t * dx
            val py = ay + t * dy
            val d = sqrt(px * px + py * py)
            if (d < bestDist) {
                bestDist = d
                bestSegIdx = i
                bestT = t
            }
        }

        val startA = geometry[bestSegIdx]
        val startB = geometry[bestSegIdx + 1]
        val startPt = GeoPoint(
            lat = startA.lat + (startB.lat - startA.lat) * bestT,
            lon = startA.lon + (startB.lon - startA.lon) * bestT,
        )

        val trimmed = ArrayList<GeoPoint>()
        trimmed.add(startPt)
        var accDist = 0.0
        var prev = startPt
        for (i in (bestSegIdx + 1) until geometry.size) {
            val next = geometry[i]
            val segLen = prev.distanceMetersTo(next)
            if (segLen < 0.25) continue
            if (accDist + segLen >= maxDistanceMeters) {
                val frac = ((maxDistanceMeters - accDist) / segLen).coerceIn(0.0, 1.0)
                trimmed.add(
                    GeoPoint(
                        lat = prev.lat + (next.lat - prev.lat) * frac,
                        lon = prev.lon + (next.lon - prev.lon) * frac,
                    ),
                )
                break
            }
            trimmed.add(next)
            accDist += segLen
            prev = next
        }

        if (trimmed.size < 2) return trimmed

        // Densify long straight segments while preserving every exact route vertex
        val resampled = ArrayList<GeoPoint>(trimmed.size * 2)
        resampled.add(trimmed.first())
        for (i in 0 until trimmed.lastIndex) {
            val a = trimmed[i]
            val b = trimmed[i + 1]
            val len = a.distanceMetersTo(b)
            val steps = max(1, ceil(len / maxStepMeters).toInt())
            for (k in 1..steps) {
                val frac = k.toDouble() / steps.toDouble()
                resampled.add(
                    GeoPoint(
                        lat = a.lat + (b.lat - a.lat) * frac,
                        lon = a.lon + (b.lon - a.lon) * frac,
                    ),
                )
            }
        }
        return resampled
    }

    private fun pointAlongPolyline(points: List<GeoPoint>, targetMeters: Double): GeoPoint {
        if (points.size == 1 || targetMeters <= 0.0) return points.first()
        var acc = 0.0
        for (i in 0 until points.lastIndex) {
            val a = points[i]
            val b = points[i + 1]
            val segLen = a.distanceMetersTo(b)
            if (segLen < 1e-3) continue
            if (acc + segLen >= targetMeters) {
                val frac = ((targetMeters - acc) / segLen).coerceIn(0.0, 1.0)
                return GeoPoint(
                    lat = a.lat + (b.lat - a.lat) * frac,
                    lon = a.lon + (b.lon - a.lon) * frac,
                )
            }
            acc += segLen
        }
        return points.last()
    }

    private fun isWithinClip(
        pt: ArScreenPoint,
        viewport: ArViewport,
        marginX: Float,
        marginY: Float,
    ): Boolean = pt.x >= -marginX &&
        pt.x <= viewport.widthPx + marginX &&
        pt.y >= -marginY &&
        pt.y <= viewport.heightPx + marginY
}

/**
 * Pure deterministic state machine arbitrating:
 * 1. Effective AR display mode (`OFF` / `SPLIT` / `FULLSCREEN`) including `AUTO_TURN` expansion
 *    within `autoArTriggerDistanceMeters` and post-turn hold for `autoArHoldAfterTurnSeconds`.
 * 2. Automatic camera lens selection (`WIDE` vs `NARROW`) with speed & turn hysteresis.
 */
class ArModeArbiter {
    private var autoTurnEngaged: Boolean = false
    private var lastTriggeredStepIndex: Int = -1
    private var lastRouteId: String? = null
    private var holdUntilMs: Long = 0L

    @Synchronized
    fun reset() {
        autoTurnEngaged = false
        lastTriggeredStepIndex = -1
        lastRouteId = null
        holdUntilMs = 0L
    }

    /**
     * Resolves the effective AR display mode (`OFF`, `SPLIT`, or `FULLSCREEN`).
     * Never returns `AUTO_TURN` directly: `AUTO_TURN` expands to `SPLIT` when approaching a turn
     * within `settings.autoArTriggerDistanceMeters` and holds `settings.autoArHoldAfterTurnSeconds`
     * after step completion to prevent HUD flapping.
     */
    @Synchronized
    fun effectiveDisplayMode(
        settings: CommaArSettings,
        manualOverride: ArDisplayMode?,
        navState: ActiveNavigationState?,
        nowMs: Long,
    ): ArDisplayMode {
        if (!settings.enabled) {
            reset()
            return ArDisplayMode.OFF
        }

        val requested = manualOverride ?: settings.displayMode
        when (requested) {
            ArDisplayMode.OFF -> {
                reset()
                return ArDisplayMode.OFF
            }
            ArDisplayMode.SPLIT -> return ArDisplayMode.SPLIT
            ArDisplayMode.FULLSCREEN -> return ArDisplayMode.FULLSCREEN
            ArDisplayMode.AUTO_TURN -> Unit
        }

        val route = navState?.route
        if (navState == null || route == null) {
            reset()
            return ArDisplayMode.OFF
        }

        val triggerDistM = settings.autoArTriggerDistanceMeters.coerceAtLeast(10.0)
        val holdDurationMs = (settings.autoArHoldAfterTurnSeconds.coerceAtLeast(0.0) * 1_000.0).toLong()
        val step = navState.currentStep
        val actionableStep = step == null || step.maneuver != NavManeuverType.DEPART
        val inTriggerZone = navState.isActive &&
            actionableStep &&
            navState.distanceToManeuverMeters <= triggerDistM

        if (inTriggerZone) {
            autoTurnEngaged = true
            lastTriggeredStepIndex = navState.currentStepIndex
            lastRouteId = route.id
            holdUntilMs = 0L
            return ArDisplayMode.SPLIT
        }

        if (autoTurnEngaged) {
            val sameRoute = lastRouteId == route.id
            val stepCompleted = !navState.isActive ||
                navState.arrived ||
                (sameRoute && navState.currentStepIndex != lastTriggeredStepIndex) ||
                navState.distanceToManeuverMeters > triggerDistM + AUTO_TURN_RELEASE_HYSTERESIS_M

            if (!stepCompleted && sameRoute && navState.isActive) {
                return ArDisplayMode.SPLIT
            }

            autoTurnEngaged = false
            return if (holdDurationMs > 0L) {
                holdUntilMs = nowMs + holdDurationMs
                ArDisplayMode.SPLIT
            } else {
                holdUntilMs = 0L
                ArDisplayMode.OFF
            }
        }

        if (holdUntilMs > 0L && nowMs < holdUntilMs) {
            return ArDisplayMode.SPLIT
        }

        holdUntilMs = 0L
        return ArDisplayMode.OFF
    }

    /**
     * Resolves the desired concrete camera lens (`WIDE`, `NARROW`, or `QCAM`).
     * In `AUTO` mode, switches to `WIDE` when `speedMph <= wideLensBelowMph` OR within
     * `autoArTriggerDistanceMeters + 60 m` of a turn, and switches back to `NARROW`
     * only when strictly above `wideLensBelowMph + 6.0` mph and clear of turns.
     */
    fun desiredCameraLens(
        settings: CommaArSettings,
        speedMph: Double,
        navState: ActiveNavigationState?,
        currentLens: ArCameraLens = ArCameraLens.WIDE,
    ): ArCameraLens {
        when (settings.cameraLens) {
            ArCameraLens.WIDE -> return ArCameraLens.WIDE
            ArCameraLens.NARROW -> return ArCameraLens.NARROW
            ArCameraLens.QCAM -> return ArCameraLens.QCAM
            ArCameraLens.AUTO -> Unit
        }

        val wideThresholdMph = settings.wideLensBelowMph.coerceAtLeast(0.0)
        val narrowThresholdMph = wideThresholdMph + LENS_SPEED_HYSTERESIS_MPH
        val turnWideRadiusM = settings.autoArTriggerDistanceMeters.coerceAtLeast(0.0) + TURN_WIDE_LOOKAHEAD_MARGIN_M

        val step = navState?.currentStep
        val actionableStep = step == null || step.maneuver != NavManeuverType.DEPART
        val nearTurn = navState != null &&
            navState.isActive &&
            actionableStep &&
            navState.distanceToManeuverMeters <= turnWideRadiusM

        return when {
            nearTurn || speedMph <= wideThresholdMph -> ArCameraLens.WIDE
            speedMph > narrowThresholdMph -> ArCameraLens.NARROW
            else -> if (currentLens == ArCameraLens.NARROW) ArCameraLens.NARROW else ArCameraLens.WIDE
        }
    }

    /** Convenience wire-name variant (`"wide"`, `"narrow"`, `"qcam"`) for WebSocket camera selection. */
    fun desiredCameraName(
        settings: CommaArSettings,
        speedMph: Double,
        navState: ActiveNavigationState?,
        currentCameraName: String = "wide",
    ): String = desiredCameraLens(
        settings = settings,
        speedMph = speedMph,
        navState = navState,
        currentLens = ArCameraLens.fromWireName(currentCameraName),
    ).wireName

    companion object {
        const val LENS_SPEED_HYSTERESIS_MPH = 6.0
        const val TURN_WIDE_LOOKAHEAD_MARGIN_M = 60.0
        private const val AUTO_TURN_RELEASE_HYSTERESIS_M = 25.0
    }
}

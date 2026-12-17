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
import kotlin.math.atan2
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
    cx: Double? = null,
    cy: Double? = null,
) {
    private val safeWidth: Double = camWidth.coerceAtLeast(1).toDouble()
    private val safeHeight: Double = camHeight.coerceAtLeast(1).toDouble()
    private val safeFocalPx: Double = if (focalPx.isFinite() && focalPx > 1.0) focalPx else DEFAULT_WIDE_FOCAL_PX
    private val safeCx: Double = if (cx != null && cx.isFinite() && cx > 0.0) cx else safeWidth * 0.5
    private val safeCy: Double = if (cy != null && cy.isFinite() && cy > 0.0) cy else safeHeight * 0.5

    private val matrix: DoubleArray = if (calibTransform.size == 9 && calibTransform.all { it.isFinite() }) {
        DoubleArray(9) { idx -> calibTransform[idx] }
    } else {
        buildCalibTransform(
            camWidth = safeWidth,
            camHeight = safeHeight,
            focalPx = safeFocalPx,
            rpyCalib = rpyCalib,
            wideFromDeviceEuler = wideFromDeviceEuler,
            cx = safeCx,
            cy = safeCy,
        )
    }

    private val invMatrix: DoubleArray? = invert3x3(matrix)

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

    /**
     * Converts a normalized `[0..1]` image coordinate from either the full camera frame
     * (`viewportForCroppedInput == null`) or a `CENTER_CROP` viewport snapshot back into raw camera pixels `(u, v)`.
     */
    fun normalizedToCameraPixel(
        xNorm: Double,
        yNorm: Double,
        viewportForCroppedInput: ArViewport? = null,
    ): Pair<Double, Double> {
        return if (viewportForCroppedInput != null && viewportForCroppedInput.isValid) {
            val crop = centerCropParams(viewportForCroppedInput)
            val vx = xNorm * viewportForCroppedInput.widthPx.toDouble()
            val vy = yNorm * viewportForCroppedInput.heightPx.toDouble()
            val u = (vx - crop.offsetX) / crop.scale
            val v = (vy - crop.offsetY) / crop.scale
            u to v
        } else {
            (xNorm * safeWidth) to (yNorm * safeHeight)
        }
    }

    /**
     * Unprojects a raw camera pixel `(u, v)` into a unit direction ray `(xFwd, yRight, zDown)`
     * in openpilot's calibrated car frame using the exact inverse `M^-1`.
     * Returns `null` if the camera matrix is singular or the ray points behind the camera.
     */
    fun unprojectRay(u: Double, v: Double): CarFramePoint? {
        val inv = invMatrix ?: return null
        if (!u.isFinite() || !v.isFinite()) return null
        val rx = inv[0] * u + inv[1] * v + inv[2]
        val ry = inv[3] * u + inv[4] * v + inv[5]
        val rz = inv[6] * u + inv[7] * v + inv[8]
        val norm = sqrt(rx * rx + ry * ry + rz * rz)
        if (!norm.isFinite() || norm < 1e-9) return null
        // Enforce forward-facing sign (xFwd > 0)
        val sign = if (rx >= 0.0) 1.0 else -1.0
        val dx = (rx * sign) / norm
        val dy = (ry * sign) / norm
        val dz = (rz * sign) / norm
        if (dx <= 0.05) return null
        return CarFramePoint(xFwd = dx, yRight = dy, zDown = dz)
    }

    /**
     * Intersects the calibrated optical ray through camera pixel `(u, v)` with the road asphalt plane
     * `zDown = camHeightM`. Returns `null` when the pixel lies above/near the horizon or outside `[1.5..140] m`.
     */
    fun unprojectToRoadPlane(
        u: Double,
        v: Double,
        camHeightM: Double = ArSceneBuilder.DEFAULT_CAM_HEIGHT_M,
    ): CarFramePoint? {
        val ray = unprojectRay(u, v) ?: return null
        if (ray.zDown <= 0.008) return null
        val h = if (camHeightM.isFinite() && camHeightM > 0.4) camHeightM else ArSceneBuilder.DEFAULT_CAM_HEIGHT_M
        val lambda = h / ray.zDown
        val xFwd = ray.xFwd * lambda
        val yRight = ray.yRight * lambda
        if (!xFwd.isFinite() || !yRight.isFinite() || xFwd < 1.5 || xFwd > 140.0) return null
        return CarFramePoint(xFwd = xFwd, yRight = yRight, zDown = h)
    }

    companion object {
        const val MIN_CAMERA_DEPTH_M = 0.5
        const val DEFAULT_CAM_WIDTH = 1928
        const val DEFAULT_CAM_HEIGHT = 1208
        const val DEFAULT_WIDE_FOCAL_PX = 567.0
        const val DEFAULT_NARROW_FOCAL_PX = 2648.0
        const val DEFAULT_QCAM_FOCAL_PX = 910.0
        const val DEFAULT_NARROW_HQ_FOCAL_PX = 2283.0
        const val DEFAULT_WIDE_HQ_FOCAL_PX = 850.5
        const val DEFAULT_ATLAS_WIDTH = 2688
        const val DEFAULT_ATLAS_HEIGHT = 2160
        const val DEFAULT_ATLAS_NARROW_HEIGHT = 1520
        const val DEFAULT_ATLAS_WIDE_HEIGHT = 640
        const val DEFAULT_ATLAS_NARROW_CY = 760.0
        const val DEFAULT_ATLAS_WIDE_CY = 400.0

        // Matches openpilot/common/transformations/camera.py: view_frame_from_device_frame
        // device (x->fwd, y->right, z->down) -> view (x->right, y->down, z->fwd)
        private val VIEW_FROM_DEVICE = doubleArrayOf(
            0.0, 1.0, 0.0,
            0.0, 0.0, 1.0,
            1.0, 0.0, 0.0,
        )

        fun fromTelemetry(telemetry: CommaArTelemetry): ArCameraModel {
            val camNorm = telemetry.cam.trim().lowercase(Locale.US)
            if (camNorm == "atlas_hq" || camNorm == "atlas") {
                return fromAtlasPanel(telemetry, panelName = "narrow", fullAtlasCoords = false)
            }
            val w = if (telemetry.camWidth > 0) telemetry.camWidth else DEFAULT_CAM_WIDTH
            val h = if (telemetry.camHeight > 0) telemetry.camHeight else DEFAULT_CAM_HEIGHT
            val f = if (telemetry.focalPx.isFinite() && telemetry.focalPx > 1.0) {
                telemetry.focalPx
            } else {
                when (camNorm) {
                    "narrow_hq" -> DEFAULT_NARROW_HQ_FOCAL_PX
                    "wide_hq" -> DEFAULT_WIDE_HQ_FOCAL_PX
                    "narrow", "road", "fcam" -> DEFAULT_NARROW_FOCAL_PX
                    "qcam" -> DEFAULT_QCAM_FOCAL_PX
                    else -> DEFAULT_WIDE_FOCAL_PX
                }
            }
            val wideEuler = if (camNorm in setOf("wide", "wide_road", "ecam", "wide_hq")) {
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
         * Resolves the exact [ArCameraModel] for either panel (`"narrow"` top `[0..1520)` or
         * `"wide"` bottom `[1520..2160)`) inside the 4K WDR `atlas_hq` (`2688×2160`) frame.
         *
         * - When [fullAtlasCoords] is `false` (default), uses `panel.calibTransform` to project
         *   into cropped panel-local coordinates `[0..panel.w) × [0..panel.h)` (exact parity with
         *   GPU `TextureView` panel-crop rendering and panel-isolated YUV buffers).
         * - When [fullAtlasCoords] is `true`, uses `panel.atlasCalibTransform` to project directly
         *   into full-Atlas coordinates `[panel.x..panel.x+panel.w) × [panel.y..panel.y+panel.h)`.
         */
        fun fromAtlasPanel(
            telemetry: CommaArTelemetry,
            panelName: String = "narrow",
            fullAtlasCoords: Boolean = false,
        ): ArCameraModel {
            val normPanel = if (panelName.trim().equals("wide", ignoreCase = true)) "wide" else "narrow"
            val isWide = normPanel == "wide"
            val atlas = telemetry.atlas
            val panel = atlas?.panels?.get(normPanel)
            val wideEuler = if (isWide) telemetry.wideFromDeviceEuler else emptyList()

            if (panel != null) {
                val f = if (panel.focalPx.isFinite() && panel.focalPx > 1.0) {
                    panel.focalPx
                } else {
                    if (isWide) DEFAULT_WIDE_HQ_FOCAL_PX else DEFAULT_NARROW_HQ_FOCAL_PX
                }
                val pw = panel.w.takeIf { it > 0 } ?: DEFAULT_ATLAS_WIDTH
                val ph = panel.h.takeIf { it > 0 } ?: if (isWide) DEFAULT_ATLAS_WIDE_HEIGHT else DEFAULT_ATLAS_NARROW_HEIGHT
                val localCx = if (panel.cx.isFinite() && panel.cx > 0.0) panel.cx else pw * 0.5
                val localCy = if (panel.cy.isFinite() && panel.cy > 0.0) {
                    panel.cy
                } else {
                    if (isWide) DEFAULT_ATLAS_WIDE_CY else DEFAULT_ATLAS_NARROW_CY
                }
                return if (fullAtlasCoords) {
                    val fullW = atlas.width.takeIf { it > 0 } ?: DEFAULT_ATLAS_WIDTH
                    val fullH = atlas.height.takeIf { it > 0 } ?: DEFAULT_ATLAS_HEIGHT
                    val mat = if (panel.atlasCalibTransform.size == 9) panel.atlasCalibTransform else emptyList()
                    ArCameraModel(
                        camWidth = fullW,
                        camHeight = fullH,
                        focalPx = f,
                        calibTransform = mat,
                        rpyCalib = telemetry.rpyCalib,
                        wideFromDeviceEuler = wideEuler,
                        cx = localCx + panel.x.toDouble(),
                        cy = localCy + panel.y.toDouble(),
                    )
                } else {
                    val mat = if (panel.calibTransform.size == 9) panel.calibTransform else emptyList()
                    ArCameraModel(
                        camWidth = pw,
                        camHeight = ph,
                        focalPx = f,
                        calibTransform = mat,
                        rpyCalib = telemetry.rpyCalib,
                        wideFromDeviceEuler = wideEuler,
                        cx = localCx,
                        cy = localCy,
                    )
                }
            }

            // Defensive fallback when telemetry.atlas is not yet attached
            val defaultW = if (fullAtlasCoords) DEFAULT_ATLAS_WIDTH else DEFAULT_ATLAS_WIDTH
            val defaultH = when {
                fullAtlasCoords -> DEFAULT_ATLAS_HEIGHT
                isWide -> DEFAULT_ATLAS_WIDE_HEIGHT
                else -> DEFAULT_ATLAS_NARROW_HEIGHT
            }
            val defaultF = if (isWide) DEFAULT_WIDE_HQ_FOCAL_PX else DEFAULT_NARROW_HQ_FOCAL_PX
            val defaultCy = when {
                isWide && fullAtlasCoords -> DEFAULT_ATLAS_NARROW_HEIGHT.toDouble() + DEFAULT_ATLAS_WIDE_CY
                isWide -> DEFAULT_ATLAS_WIDE_CY
                else -> DEFAULT_ATLAS_NARROW_CY
            }
            val topLevelMat = if (!isWide && telemetry.cam.trim().equals("atlas_hq", ignoreCase = true)) {
                telemetry.calibTransform
            } else {
                emptyList()
            }
            return ArCameraModel(
                camWidth = defaultW,
                camHeight = defaultH,
                focalPx = defaultF,
                calibTransform = topLevelMat,
                rpyCalib = telemetry.rpyCalib,
                wideFromDeviceEuler = wideEuler,
                cx = DEFAULT_ATLAS_WIDTH * 0.5,
                cy = defaultCy,
            )
        }

        /**
         * Resolves the exact [ArCameraModel] for a specific subscribed stream (e.g. `"atlas_hq"`,
         * `"narrow_hq"`, or `"wide"`) using `telemetry.atlas` / `telemetry.streamCalibs[streamName]`
         * when available, falling back cleanly to [fromTelemetry] on legacy single-stream bridges.
         */
        fun fromStream(telemetry: CommaArTelemetry, streamName: String?): ArCameraModel {
            val key = streamName?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
                ?: return fromTelemetry(telemetry)
            if (key == "atlas_hq" || key == "atlas") {
                return fromAtlasPanel(telemetry, panelName = "narrow", fullAtlasCoords = false)
            }
            if (key == "atlas_wide") {
                return fromAtlasPanel(telemetry, panelName = "wide", fullAtlasCoords = false)
            }
            val sc = telemetry.streamCalibs[key]
                ?: if (telemetry.cam.trim().equals(key, ignoreCase = true)) {
                    return fromTelemetry(telemetry)
                } else {
                    null
                }
                ?: return fromTelemetry(telemetry)
            val w = if (sc.camWidth > 0) sc.camWidth else if (key.endsWith("_hq")) 2688 else 1344
            val h = if (sc.camHeight > 0) sc.camHeight else if (key.endsWith("_hq")) 1520 else 760
            val f = if (sc.focalPx.isFinite() && sc.focalPx > 1.0) {
                sc.focalPx
            } else {
                when (key) {
                    "narrow_hq" -> DEFAULT_NARROW_HQ_FOCAL_PX
                    "wide_hq" -> DEFAULT_WIDE_HQ_FOCAL_PX
                    "narrow" -> 1141.5
                    "qcam" -> DEFAULT_QCAM_FOCAL_PX
                    else -> 425.25
                }
            }
            val wideEuler = if (key in setOf("wide", "wide_road", "ecam", "wide_hq")) {
                telemetry.wideFromDeviceEuler
            } else {
                emptyList()
            }
            return ArCameraModel(
                camWidth = w,
                camHeight = h,
                focalPx = f,
                calibTransform = sc.calibTransform,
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
            cx: Double = camWidth * 0.5,
            cy: Double = camHeight * 0.5,
        ): DoubleArray {
            val k = doubleArrayOf(
                focalPx, 0.0, cx,
                0.0, focalPx, cy,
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

        fun invert3x3(m: DoubleArray): DoubleArray? {
            if (m.size != 9) return null
            val a = m[0]; val b = m[1]; val c = m[2]
            val d = m[3]; val e = m[4]; val f = m[5]
            val g = m[6]; val h = m[7]; val i = m[8]
            val c00 = e * i - f * h
            val c01 = -(d * i - f * g)
            val c02 = d * h - e * g
            val det = a * c00 + b * c01 + c * c02
            if (!det.isFinite() || abs(det) < 1e-12) return null
            val invDet = 1.0 / det
            return doubleArrayOf(
                c00 * invDet,
                -(b * i - c * h) * invDet,
                (b * f - c * e) * invDet,
                c01 * invDet,
                (a * i - c * g) * invDet,
                -(a * f - c * d) * invDet,
                c02 * invDet,
                -(a * h - b * g) * invDet,
                (a * e - b * d) * invDet,
            )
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
    val lockedToPlanner: Boolean = false,
    val plannerWidthPx: Float = 0f,
)

/**
 * 3D perspective road-surface chevron or directional turn arrow painted on the road plane
 * strictly inside the C4 planner ribbon (or along the diverging navigation branch).
 */
data class ArRoadArrow(
    val polygon: List<ArScreenPoint>,
    val outline: List<ArScreenPoint>,
    val distanceMeters: Double,
    val phaseIndex: Int,
    val isTurnArrow: Boolean,
    val isDiverged: Boolean,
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
    val navCarpetLockedToPlanner: Boolean = false,
    val navCarpetDiverged: Boolean = false,
    val navDivergeIndex: Int = -1,
    val navRoadArrows: List<ArRoadArrow> = emptyList(),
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
    const val NAV_LOCKED_HALF_WIDTH_M = 0.58
    const val NAV_DIVERGED_HALF_WIDTH_M = 0.86
    const val NAV_DIVERGE_LAT_THRESHOLD_M = 3.2
    const val NAV_DIVERGE_HEADING_DEG = 22.0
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
    private const val WIDE_LENS_FOCAL_THRESHOLD_PX = 800.0
    private const val WIDE_LENS_MIN_DRAW_X_M = 2.6
    private const val NARROW_LENS_MIN_DRAW_X_M = 1.0
    private const val MAX_LANE_DRAW_X_M = 140.0
    private const val MAX_LANE_LATERAL_M = 25.0
    private const val MAX_ABOVE_HORIZON_FRAC = 0.08f
    private const val MOVING_LANE_MIN_PROB = 0.15
    private const val MOVING_EDGE_MIN_PROB = 0.28
    private const val PARKED_LANE_MIN_PROB = 0.30
    private const val PARKED_EDGE_MIN_PROB = 0.45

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

        val rawPath = telemetry?.path ?: emptyList()
        val isWideLens = camera.focalPx < WIDE_LENS_FOCAL_THRESHOLD_PX ||
            telemetry?.cam?.trim()?.lowercase(Locale.US) in setOf("wide", "wide_road", "ecam")
        val nearClipX = if (isWideLens) WIDE_LENS_MIN_DRAW_X_M else NARROW_LENS_MIN_DRAW_X_M
        val plannerPts = extractPlannerPoints(rawPath, camHeightM)
        val pathMaxX = plannerPts.lastOrNull()?.xFwd?.coerceIn(3.0, MAX_LANE_DRAW_X_M) ?: MAX_LANE_DRAW_X_M
        val parkedUnengaged = telemetry != null && !telemetry.engaged && telemetry.vEgoMps < 0.8

        // 1. Chronos driving path ribbon (±0.9 m half-width; protocol.py already delivers road-surface z ≈ +camHeightM)
        val (pathLeft, pathRight) = if (settings.showChronosPath && telemetry != null && telemetry.path.size >= 2) {
            projectChronosPathRibbon(
                rawPath = telemetry.path,
                camHeightM = camHeightM,
                minX = nearClipX,
                horizonY = horizonY,
                camera = camera,
                viewport = viewport,
            )
        } else {
            emptyList<ArScreenPoint>() to emptyList()
        }

        // 2. Lane lines & road edges (strictly clipped to planner pathMaxX and hood nearClipX, matching openpilot ModelRenderer)
        val laneMinProb = if (parkedUnengaged) PARKED_LANE_MIN_PROB else MOVING_LANE_MIN_PROB
        val edgeMinProb = if (parkedUnengaged) PARKED_EDGE_MIN_PROB else MOVING_EDGE_MIN_PROB
        val laneLines = if (settings.showLaneLines && telemetry != null) {
            projectLanePolylines(
                lanes = telemetry.lanes,
                camHeightM = camHeightM,
                minX = nearClipX,
                maxX = pathMaxX,
                minProb = laneMinProb,
                horizonY = horizonY,
                camera = camera,
                viewport = viewport,
            )
        } else {
            emptyList()
        }
        val roadEdges = if (settings.showLaneLines && telemetry != null) {
            projectLanePolylines(
                lanes = telemetry.edges,
                camHeightM = camHeightM,
                minX = nearClipX,
                maxX = pathMaxX,
                minProb = edgeMinProb,
                horizonY = horizonY,
                camera = camera,
                viewport = viewport,
            )
        } else {
            emptyList()
        }

        // 3. Lead vehicle brackets
        val leads = if (settings.showLeadBrackets && telemetry != null) {
            projectLeads(telemetry.leads, telemetry.path, camHeightM, camera, viewport)
        } else {
            emptyList()
        }

        // 4. OpenRadar Navigation Route Spine & Carpet (locked inside C4 planner unless route diverges!)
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

        val fusedNavSpine = if (
            trimmedNavRoute.size >= 2 &&
            navState != null &&
            resolvedEgoPos != null &&
            resolvedBearingDeg != null
        ) {
            buildFusedNavSpine(
                routePoints = trimmedNavRoute,
                navState = navState,
                plannerPts = plannerPts,
                rawPath = rawPath,
                egoPos = resolvedEgoPos,
                egoBearingDeg = resolvedBearingDeg,
                egoAltM = resolvedEgoAltM,
                camHeightM = camHeightM,
            )
        } else {
            null
        }

        val projectedCarpet = if (settings.showNavRouteCarpet && fusedNavSpine != null && fusedNavSpine.samples.size >= 2) {
            projectFusedNavCarpet(fusedNavSpine, camera, viewport)
        } else {
            ProjectedNavCarpet()
        }

        // 4b. 3D Road-Surface Perspective Chevrons & Turn Arrows Painted Inside Planner Line
        val navRoadArrows = if (
            settings.showNavTurnArrows &&
            navState != null &&
            navState.isActive &&
            fusedNavSpine != null &&
            fusedNavSpine.samples.size >= 2
        ) {
            projectNavRoadArrows(
                spine = fusedNavSpine,
                navState = navState,
                rawPath = rawPath,
                leads = telemetry?.leads ?: emptyList(),
                horizonY = horizonY,
                camera = camera,
                viewport = viewport,
            )
        } else {
            emptyList()
        }

        // 5. OpenRadar Navigation Turn Guidance Badge (anchored cleanly inside C4 planner corridor!)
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
                spine = fusedNavSpine,
                leads = telemetry?.leads ?: emptyList(),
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
            navCarpetLeft = projectedCarpet.left,
            navCarpetRight = projectedCarpet.right,
            navCarpetLockedToPlanner = fusedNavSpine?.lockedToPlanner == true,
            navCarpetDiverged = fusedNavSpine?.diverged == true,
            navDivergeIndex = projectedCarpet.divergeIndex,
            navRoadArrows = navRoadArrows,
            navTurnArrow = navTurnArrow,
            roadThreats = roadThreats,
            skyAircraft = skyAircraft,
        )
    }

    private fun projectChronosPathRibbon(
        rawPath: List<List<Double>>,
        camHeightM: Double,
        minX: Double,
        horizonY: Float,
        camera: ArCameraModel,
        viewport: ArViewport,
    ): Pair<List<ArScreenPoint>, List<ArScreenPoint>> {
        val clipped = clipPolylineRange(rawPath, camHeightM, minX = minX, maxX = MAX_LANE_DRAW_X_M)
        if (clipped.size < 2) return emptyList<ArScreenPoint>() to emptyList()

        val leftOut = ArrayList<ArScreenPoint>(clipped.size)
        val rightOut = ArrayList<ArScreenPoint>(clipped.size)
        val clipMarginX = viewport.widthPx * 1.5f
        val clipMarginY = viewport.heightPx * 1.5f
        val minAllowedScreenY = horizonY - viewport.heightPx * MAX_ABOVE_HORIZON_FRAC
        var minYSeen = Float.POSITIVE_INFINITY

        for (pt in clipped) {
            val lScreen = camera.project(pt.xFwd, pt.yRight - CHRONOS_PATH_HALF_WIDTH_M, pt.zDown, viewport) ?: continue
            val rScreen = camera.project(pt.xFwd, pt.yRight + CHRONOS_PATH_HALF_WIDTH_M, pt.zDown, viewport) ?: continue

            if (!isWithinClip(lScreen, viewport, clipMarginX, clipMarginY) ||
                !isWithinClip(rScreen, viewport, clipMarginX, clipMarginY)
            ) {
                continue
            }

            // Prevent ribbon self-inversion over steep hill crests or parking-lot wall climbs
            val avgY = (lScreen.y + rScreen.y) * 0.5f
            if (avgY < minAllowedScreenY) break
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
        minX: Double,
        maxX: Double,
        minProb: Double,
        horizonY: Float,
        camera: ArCameraModel,
        viewport: ArViewport,
    ): List<ArPolyline> {
        val clipMarginX = viewport.widthPx * 1.5f
        val clipMarginY = viewport.heightPx * 1.5f
        val minAllowedScreenY = horizonY - viewport.heightPx * MAX_ABOVE_HORIZON_FRAC
        val result = ArrayList<ArPolyline>(lanes.size)

        for (lane in lanes) {
            if (!lane.prob.isFinite() || lane.prob < minProb || lane.pts.size < 2) continue
            val clipped = clipPolylineRange(lane.pts, camHeightM, minX = minX, maxX = maxX)
            if (clipped.size < 2) continue

            val projected = ArrayList<ArScreenPoint>(clipped.size)
            var minYSeen = Float.POSITIVE_INFINITY
            for (pt in clipped) {
                if (abs(pt.yRight) > MAX_LANE_LATERAL_M) break
                val screen = camera.project(pt.xFwd, pt.yRight, pt.zDown, viewport) ?: continue
                if (!isWithinClip(screen, viewport, clipMarginX, clipMarginY)) continue
                if (screen.y < minAllowedScreenY) break
                if (screen.y > minYSeen + 2.0f) continue
                if (screen.y < minYSeen) minYSeen = screen.y
                projected.add(screen)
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

    /**
     * Clips a car-frame 3D polyline strictly to `xFwd in [minX..maxX]` with exact linear interpolation
     * at both endpoints so lane lines & road edges start cleanly past the vehicle hood and terminate
     * in lockstep with Comma's active planner horizon.
     */
    private fun clipPolylineRange(
        rawPts: List<List<Double>>,
        defaultZ: Double,
        minX: Double,
        maxX: Double,
    ): List<CarFramePoint> {
        if (rawPts.size < 2 || maxX <= minX) return emptyList()
        val clean = ArrayList<CarFramePoint>(rawPts.size)
        for (pt in rawPts) {
            if (pt.size < 2) continue
            val x = pt[0]
            val y = pt[1]
            val z = if (pt.size >= 3) pt[2] else defaultZ
            if (!x.isFinite() || !y.isFinite() || !z.isFinite() || x < 0.2) continue
            clean.add(CarFramePoint(xFwd = x, yRight = y, zDown = z))
        }
        if (clean.size < 2) return emptyList()

        val out = ArrayList<CarFramePoint>(clean.size + 2)
        var prev: CarFramePoint? = null
        for (cur in clean) {
            if (cur.xFwd < minX) {
                prev = cur
                continue
            }
            if (out.isEmpty() && prev != null && prev.xFwd < minX && cur.xFwd > prev.xFwd + 1e-4) {
                val t = ((minX - prev.xFwd) / (cur.xFwd - prev.xFwd)).coerceIn(0.0, 1.0)
                val interpX = minX
                val interpY = prev.yRight + (cur.yRight - prev.yRight) * t
                val interpZ = prev.zDown + (cur.zDown - prev.zDown) * t
                if (interpX <= maxX) {
                    out.add(CarFramePoint(interpX, interpY, interpZ))
                }
            }
            if (cur.xFwd > maxX) {
                val anchor = out.lastOrNull() ?: prev
                if (anchor != null && anchor.xFwd < maxX && cur.xFwd > anchor.xFwd + 1e-4) {
                    val t = ((maxX - anchor.xFwd) / (cur.xFwd - anchor.xFwd)).coerceIn(0.0, 1.0)
                    out.add(
                        CarFramePoint(
                            xFwd = maxX,
                            yRight = anchor.yRight + (cur.yRight - anchor.yRight) * t,
                            zDown = anchor.zDown + (cur.zDown - anchor.zDown) * t,
                        ),
                    )
                }
                break
            }
            out.add(cur)
            prev = cur
        }
        return out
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

        // Deduplicate closely overlapping leadOne / leadTwo entries pointing to the same vehicle/rig
        // (prefer closest / radar-confirmed lead so we never draw stacked duplicate boxes on one lead!).
        val dedupedLeads = ArrayList<CommaArLead>(leads.size)
        val sortedInput = leads
            .filter { it.dRel.isFinite() && it.yRel.isFinite() && it.dRel > ArCameraModel.MIN_CAMERA_DEPTH_M }
            .sortedWith(compareBy<CommaArLead> { it.dRel }.thenByDescending { it.radar }.thenByDescending { it.prob })
        for (lead in sortedInput) {
            val dup = dedupedLeads.any { kept ->
                abs(lead.dRel - kept.dRel) <= max(4.5, kept.dRel * 0.14) &&
                    abs(lead.yRel - kept.yRel) <= 1.5
            }
            if (!dup) dedupedLeads.add(lead)
        }

        for (lead in dedupedLeads) {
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

    private data class NavSpineSample(
        val xFwd: Double,
        val yRight: Double,
        val zDown: Double,
        val arcMeters: Double,
        val halfWidthM: Double,
        val diverged: Boolean,
        val tx: Double = 1.0,
        val ty: Double = 0.0,
    )

    private data class FusedNavSpine(
        val samples: List<NavSpineSample>,
        val lockedToPlanner: Boolean,
        val diverged: Boolean,
        val plannerMinX: Double,
        val plannerMaxX: Double,
    )

    private data class ProjectedNavCarpet(
        val left: List<ArScreenPoint> = emptyList(),
        val right: List<ArScreenPoint> = emptyList(),
        val divergeIndex: Int = -1,
    )

    private fun extractPlannerPoints(
        rawPath: List<List<Double>>,
        camHeightM: Double,
    ): List<CarFramePoint> {
        if (rawPath.size < 2) return emptyList()
        val out = ArrayList<CarFramePoint>(rawPath.size)
        var lastX = Double.NEGATIVE_INFINITY
        for (pt in rawPath) {
            if (pt.size < 2) continue
            val x = pt[0]
            val y = pt[1]
            val z = if (pt.size >= 3) pt[2] else camHeightM
            if (!x.isFinite() || !y.isFinite() || !z.isFinite() || x < 0.6) continue
            if (x <= lastX + 0.05) continue
            out.add(CarFramePoint(xFwd = x, yRight = y, zDown = z))
            lastX = x
        }
        return if (out.size >= 2) out else emptyList()
    }

    private fun samplePlannerYZ(planner: List<CarFramePoint>, xTarget: Double): Pair<Double, Double> {
        if (planner.isEmpty()) return 0.0 to DEFAULT_CAM_HEIGHT_M
        if (xTarget <= planner.first().xFwd) return planner.first().yRight to planner.first().zDown
        if (xTarget >= planner.last().xFwd) return planner.last().yRight to planner.last().zDown
        for (i in 0 until planner.lastIndex) {
            val a = planner[i]
            val b = planner[i + 1]
            if (xTarget <= b.xFwd) {
                val dx = b.xFwd - a.xFwd
                val t = if (dx > 1e-6) ((xTarget - a.xFwd) / dx).coerceIn(0.0, 1.0) else 0.0
                return (a.yRight + (b.yRight - a.yRight) * t) to (a.zDown + (b.zDown - a.zDown) * t)
            }
        }
        return planner.last().yRight to planner.last().zDown
    }

    private fun samplePlannerTangent(planner: List<CarFramePoint>, xTarget: Double): Pair<Double, Double> {
        if (planner.size < 2) return 1.0 to 0.0
        var idx = 0
        for (i in 0 until planner.lastIndex) {
            idx = i
            if (xTarget <= planner[i + 1].xFwd) break
        }
        val a = planner[idx]
        val b = planner[(idx + 1).coerceAtMost(planner.lastIndex)]
        val dx = b.xFwd - a.xFwd
        val dy = b.yRight - a.yRight
        val len = hypot(dx, dy)
        return if (len > 1e-5) (dx / len) to (dy / len) else 1.0 to 0.0
    }

    private fun densifyPlannerSegment(
        planner: List<CarFramePoint>,
        minX: Double,
        maxX: Double,
        maxStepM: Double = 3.5,
    ): List<NavSpineSample> {
        if (planner.size < 2 || maxX <= minX + 0.1) return emptyList()
        val raw = ArrayList<CarFramePoint>(planner.size * 2)
        val (yStart, zStart) = samplePlannerYZ(planner, minX)
        raw.add(CarFramePoint(minX, yStart, zStart))
        for (pt in planner) {
            if (pt.xFwd > minX + 0.1 && pt.xFwd < maxX - 0.1) {
                raw.add(pt)
            }
        }
        val (yEnd, zEnd) = samplePlannerYZ(planner, maxX)
        raw.add(CarFramePoint(maxX, yEnd, zEnd))

        val out = ArrayList<NavSpineSample>(raw.size * 2)
        var accArc = raw.first().xFwd
        out.add(
            NavSpineSample(
                xFwd = raw.first().xFwd,
                yRight = raw.first().yRight,
                zDown = raw.first().zDown,
                arcMeters = accArc,
                halfWidthM = NAV_LOCKED_HALF_WIDTH_M,
                diverged = false,
            ),
        )
        for (i in 0 until raw.lastIndex) {
            val a = raw[i]
            val b = raw[i + 1]
            val segLen = hypot(b.xFwd - a.xFwd, b.yRight - a.yRight)
            if (segLen < 0.05) continue
            val steps = max(1, ceil(segLen / maxStepM).toInt())
            for (k in 1..steps) {
                val f = k.toDouble() / steps.toDouble()
                val x = a.xFwd + (b.xFwd - a.xFwd) * f
                val y = a.yRight + (b.yRight - a.yRight) * f
                val z = a.zDown + (b.zDown - a.zDown) * f
                accArc += segLen / steps.toDouble()
                out.add(
                    NavSpineSample(
                        xFwd = x,
                        yRight = y,
                        zDown = z,
                        arcMeters = accArc,
                        halfWidthM = NAV_LOCKED_HALF_WIDTH_M,
                        diverged = false,
                    ),
                )
            }
        }
        return out
    }

    private fun withComputedTangents(samples: List<NavSpineSample>): List<NavSpineSample> {
        if (samples.size < 2) return samples
        return samples.mapIndexed { i, cur ->
            val prev = samples[(i - 1).coerceAtLeast(0)]
            val next = samples[(i + 1).coerceAtMost(samples.lastIndex)]
            val dx = next.xFwd - prev.xFwd
            val dy = next.yRight - prev.yRight
            val len = hypot(dx, dy)
            if (len > 1e-4) cur.copy(tx = dx / len, ty = dy / len) else cur.copy(tx = 1.0, ty = 0.0)
        }
    }

    private fun isActionableManeuver(maneuver: NavManeuverType?): Boolean =
        maneuver != null &&
            maneuver != NavManeuverType.DEPART &&
            maneuver != NavManeuverType.STRAIGHT &&
            maneuver != NavManeuverType.MERGE

    /**
     * Builds the unified 3D navigation spine fused with Comma Four's calibrated planner path:
     * - When C4 planner telemetry is present, locks the navigation path strictly INSIDE the C4
     *   planner ribbon (`±0.58 m` inset inside `±0.90 m`), absorbing steady-state multi-lane / GPS
     *   lateral bias and matching road slope (`zPlan(x)`).
     * - Automatically detects when the route genuinely needs to diverge (exit ramp, fork, or turn
     *   separating laterally or in heading from the C4 planner) and smoothly peels the nav ribbon
     *   out of the C4 planner into the turn/exit leg.
     * - Gracefully falls back to pure GPS projection when no C4 planner path is available.
     */
    private fun buildFusedNavSpine(
        routePoints: List<GeoPoint>,
        navState: ActiveNavigationState,
        plannerPts: List<CarFramePoint>,
        rawPath: List<List<Double>>,
        egoPos: GeoPoint,
        egoBearingDeg: Double,
        egoAltM: Double,
        camHeightM: Double,
    ): FusedNavSpine {
        val gpsCarPts = routePoints.map { pt ->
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

        // GPS-only fallback when C4 planner path is unavailable or too short (e.g. parked / stopped at 0 mph)
        val hasUsablePlanner = plannerPts.size >= 2 &&
            plannerPts.last().xFwd >= 5.0 &&
            (plannerPts.last().xFwd - plannerPts.first().xFwd) >= 2.0
        if (!hasUsablePlanner) {
            val fallback = ArrayList<NavSpineSample>(gpsCarPts.size)
            var arc = 0.0
            for (i in gpsCarPts.indices) {
                val cur = gpsCarPts[i]
                if (i > 0) {
                    arc += hypot(cur.xFwd - gpsCarPts[i - 1].xFwd, cur.yRight - gpsCarPts[i - 1].yRight)
                }
                fallback.add(
                    NavSpineSample(
                        xFwd = cur.xFwd,
                        yRight = cur.yRight,
                        zDown = cur.zDown,
                        arcMeters = arc,
                        halfWidthM = NAV_CARPET_HALF_WIDTH_M,
                        diverged = false,
                    ),
                )
            }
            return FusedNavSpine(
                samples = withComputedTangents(fallback),
                lockedToPlanner = false,
                diverged = false,
                plannerMinX = 0.0,
                plannerMaxX = 0.0,
            )
        }

        val planMinX = plannerPts.first().xFwd
        val planMaxX = plannerPts.last().xFwd

        // 1. Estimate near-car lateral bias (multi-lane highway lane choice + GPS lateral offset)
        var biasSum = 0.0
        var biasCount = 0
        for (pt in gpsCarPts) {
            if (pt.xFwd in -2.0..18.0) {
                val (yPlan, _) = samplePlannerYZ(plannerPts, pt.xFwd.coerceAtLeast(planMinX))
                biasSum += (pt.yRight - yPlan)
                biasCount++
            }
        }
        val nearBiasY = if (biasCount > 0) {
            (biasSum / biasCount.toDouble()).coerceIn(-8.0, 8.0)
        } else {
            val firstAhead = gpsCarPts.firstOrNull { it.xFwd in 0.5..30.0 }
            if (firstAhead != null) {
                val (yPlan, _) = samplePlannerYZ(plannerPts, firstAhead.xFwd.coerceAtLeast(planMinX))
                (firstAhead.yRight - yPlan).coerceIn(-8.0, 8.0)
            } else {
                0.0
            }
        }

        // Precompute cumulative arc distances along gpsCarPts
        val gpsArc = DoubleArray(gpsCarPts.size)
        for (i in 1 until gpsCarPts.size) {
            gpsArc[i] = gpsArc[i - 1] + hypot(
                gpsCarPts[i].xFwd - gpsCarPts[i - 1].xFwd,
                gpsCarPts[i].yRight - gpsCarPts[i - 1].yRight,
            )
        }

        val step = navState.currentStep
        val actionableTurn = isActionableManeuver(step?.maneuver)
        val distToManeuver = navState.distanceToManeuverMeters

        // 2. Detect genuine navigation divergence from the C4 planner path
        var diverges = false
        var divergeX = planMaxX
        var divergeIdx = -1

        for (i in gpsCarPts.indices) {
            val pt = gpsCarPts[i]
            if (pt.xFwd < 6.0 || pt.xFwd > planMaxX) continue
            val prev = gpsCarPts[(i - 1).coerceAtLeast(0)]
            val next = gpsCarPts[(i + 1).coerceAtMost(gpsCarPts.lastIndex)]
            val rdx = next.xFwd - prev.xFwd
            val rdy = next.yRight - prev.yRight
            val rLen = hypot(rdx, rdy)
            val rtx = if (rLen > 1e-4) rdx / rLen else 1.0
            val rty = if (rLen > 1e-4) rdy / rLen else 0.0

            val (yPlan, _) = samplePlannerYZ(plannerPts, pt.xFwd)
            val (ptx, pty) = samplePlannerTangent(plannerPts, pt.xFwd)
            val latDev = (pt.yRight - nearBiasY) - yPlan
            val headingDiffDeg = abs(Math.toDegrees(atan2(ptx * rty - pty * rtx, ptx * rtx + pty * rty)))

            val nearManeuverSplit = actionableTurn &&
                distToManeuver in 1.0..NAV_CARPET_MAX_DISTANCE_M &&
                gpsArc[i] >= (distToManeuver - 10.0) &&
                abs(latDev) >= 1.4

            if (abs(latDev) >= NAV_DIVERGE_LAT_THRESHOLD_M ||
                (headingDiffDeg >= NAV_DIVERGE_HEADING_DEG && abs(latDev) >= 1.8) ||
                nearManeuverSplit
            ) {
                diverges = true
                divergeX = pt.xFwd
                divergeIdx = i
                break
            }
        }

        // If no divergence occurred inside planMaxX, ONLY extend past planMaxX when an actionable
        // upcoming turn/exit within NAV_CARPET_MAX_DISTANCE_M actually turns away from the planner ray.
        if (!diverges && actionableTurn && distToManeuver in 1.0..NAV_CARPET_MAX_DISTANCE_M) {
            val planEnd = plannerPts.last()
            val (endTx, endTy) = samplePlannerTangent(plannerPts, planMaxX)
            for (i in gpsCarPts.indices) {
                val pt = gpsCarPts[i]
                if (gpsArc[i] < (distToManeuver - 8.0)) continue
                val prev = gpsCarPts[(i - 1).coerceAtLeast(0)]
                val next = gpsCarPts[(i + 1).coerceAtMost(gpsCarPts.lastIndex)]
                val rdx = next.xFwd - prev.xFwd
                val rdy = next.yRight - prev.yRight
                val rLen = hypot(rdx, rdy)
                val rtx = if (rLen > 1e-4) rdx / rLen else 1.0
                val rty = if (rLen > 1e-4) rdy / rLen else 0.0
                val headingDiffDeg = abs(Math.toDegrees(atan2(endTx * rty - endTy * rtx, endTx * rtx + endTy * rty)))
                val relX = pt.xFwd - planEnd.xFwd
                val relY = (pt.yRight - nearBiasY) - planEnd.yRight
                val perpOffset = abs(-relX * endTy + relY * endTx)
                if (headingDiffDeg >= 18.0 || perpOffset >= NAV_DIVERGE_LAT_THRESHOLD_M) {
                    diverges = true
                    divergeX = planMaxX
                    divergeIdx = i
                    break
                }
            }
        }

        // 3A. Fully locked inside C4 planner line (no divergence needed!)
        if (!diverges) {
            val locked = densifyPlannerSegment(plannerPts, planMinX, planMaxX, maxStepM = 3.5)
            return FusedNavSpine(
                samples = withComputedTangents(locked),
                lockedToPlanner = true,
                diverged = false,
                plannerMinX = planMinX,
                plannerMaxX = planMaxX,
            )
        }

        // 3B. Locked inside C4 planner up to blendStartX, then smoothly peeling out along the diverging route
        val safePlanMin = min(planMinX, planMaxX)
        val safePlanMax = max(planMinX, planMaxX)
        val blendMin = min(safePlanMin.coerceAtLeast(4.0), safePlanMax)
        val blendStartX = safeCoerceIn(divergeX - 12.0, blendMin, safePlanMax)
        val blendSpanM = 16.0
        val out = ArrayList<NavSpineSample>(gpsCarPts.size + plannerPts.size)
        val lockedPrefix = densifyPlannerSegment(plannerPts, planMinX, blendStartX, maxStepM = 3.5)
        out.addAll(lockedPrefix)

        val lockedEndX = out.lastOrNull()?.xFwd ?: planMinX
        val lockedEndY = out.lastOrNull()?.yRight ?: samplePlannerYZ(plannerPts, lockedEndX).first
        var accArc = out.lastOrNull()?.arcMeters ?: lockedEndX

        // Find the GPS route start index right after lockedEndX so there is zero backward jump
        val gpsStartIdx = gpsCarPts.indexOfFirst { it.xFwd > lockedEndX + 0.5 }
            .let { idx -> if (idx >= 0) idx else (divergeIdx.coerceAtLeast(0)) }

        val anchorGps = gpsCarPts.getOrNull(gpsStartIdx)
        val spliceDeltaY = if (anchorGps != null) {
            ((anchorGps.yRight - nearBiasY) - lockedEndY).coerceIn(-6.0, 6.0)
        } else {
            0.0
        }
        val startArc = gpsArc.getOrElse(gpsStartIdx) { lockedEndX }

        var prevX = lockedEndX
        var prevY = lockedEndY
        for (i in gpsStartIdx until gpsCarPts.size) {
            val pt = gpsCarPts[i]
            val progressM = (gpsArc[i] - startArc).coerceAtLeast(0.0)
            val tRaw = (progressM / blendSpanM).coerceIn(0.0, 1.0)
            val smooth = tRaw * tRaw * (3.0 - 2.0 * tRaw)

            val (fusedY, fusedZ) = if (pt.xFwd <= planMaxX && smooth < 0.999) {
                val (yPlan, zPlan) = samplePlannerYZ(plannerPts, pt.xFwd.coerceAtLeast(planMinX))
                val yTarget = pt.yRight - nearBiasY
                (yPlan + (yTarget - yPlan) * smooth) to zPlan
            } else {
                val yTarget = (pt.yRight - nearBiasY) - spliceDeltaY * (1.0 - smooth)
                val zRoad = samplePathZ(rawPath, safeCoerceIn(pt.xFwd, safePlanMin, safePlanMax), defaultZ = camHeightM)
                yTarget to zRoad
            }

            accArc += hypot(pt.xFwd - prevX, fusedY - prevY)
            prevX = pt.xFwd
            prevY = fusedY

            val halfW = NAV_LOCKED_HALF_WIDTH_M + (NAV_DIVERGED_HALF_WIDTH_M - NAV_LOCKED_HALF_WIDTH_M) * smooth
            out.add(
                NavSpineSample(
                    xFwd = pt.xFwd,
                    yRight = fusedY,
                    zDown = fusedZ,
                    arcMeters = accArc,
                    halfWidthM = halfW,
                    diverged = smooth >= 0.15,
                ),
            )
        }

        return FusedNavSpine(
            samples = withComputedTangents(out),
            lockedToPlanner = true,
            diverged = true,
            plannerMinX = planMinX,
            plannerMaxX = planMaxX,
        )
    }

    private fun projectFusedNavCarpet(
        spine: FusedNavSpine,
        camera: ArCameraModel,
        viewport: ArViewport,
    ): ProjectedNavCarpet {
        val samples = spine.samples
        if (samples.size < 2) return ProjectedNavCarpet()

        val leftOut = ArrayList<ArScreenPoint>(samples.size)
        val rightOut = ArrayList<ArScreenPoint>(samples.size)
        val clipMarginX = viewport.widthPx * 1.5f
        val clipMarginY = viewport.heightPx * 1.5f
        var started = false
        var minLockedYSeen = Float.POSITIVE_INFINITY
        var divergeIdx = -1

        for (cur in samples) {
            val lx: Double
            val ly: Double
            val rx: Double
            val ry: Double
            if (spine.lockedToPlanner && !cur.diverged) {
                // Exact lateral offset matches projectChronosPathRibbon so locked edges nest concentrically
                lx = cur.xFwd
                ly = cur.yRight - cur.halfWidthM
                rx = cur.xFwd
                ry = cur.yRight + cur.halfWidthM
            } else {
                // Right-hand perpendicular normal in (xFwd, yRight) is (-ty, +tx)
                val rightNx = -cur.ty
                val rightNy = cur.tx
                lx = cur.xFwd - rightNx * cur.halfWidthM
                ly = cur.yRight - rightNy * cur.halfWidthM
                rx = cur.xFwd + rightNx * cur.halfWidthM
                ry = cur.yRight + rightNy * cur.halfWidthM
            }

            val lScreen = camera.project(lx, ly, cur.zDown, viewport)
            val rScreen = camera.project(rx, ry, cur.zDown, viewport)
            if (lScreen == null || rScreen == null) {
                if (started) break
                continue
            }

            if (!isWithinClip(lScreen, viewport, clipMarginX, clipMarginY) ||
                !isWithinClip(rScreen, viewport, clipMarginX, clipMarginY)
            ) {
                continue
            }

            // Match Chronos hill-crest monotonicity guard on the planner-locked portion
            if (spine.lockedToPlanner && !cur.diverged) {
                val avgY = (lScreen.y + rScreen.y) * 0.5f
                if (avgY > minLockedYSeen + 1.0f) continue
                if (avgY < minLockedYSeen) minLockedYSeen = avgY
            }

            if (cur.diverged && divergeIdx < 0) {
                divergeIdx = leftOut.size
            }
            leftOut.add(lScreen)
            rightOut.add(rScreen)
            started = true
        }

        return ProjectedNavCarpet(
            left = leftOut,
            right = rightOut,
            divergeIndex = divergeIdx,
        )
    }

    private fun sampleSpineAtArc(spine: FusedNavSpine, targetArc: Double): NavSpineSample? {
        val samples = spine.samples
        if (samples.isEmpty()) return null
        if (targetArc <= samples.first().arcMeters) return samples.first()
        if (targetArc >= samples.last().arcMeters) return samples.last()
        for (i in 0 until samples.lastIndex) {
            val a = samples[i]
            val b = samples[i + 1]
            if (targetArc <= b.arcMeters) {
                val span = b.arcMeters - a.arcMeters
                val f = if (span > 1e-6) ((targetArc - a.arcMeters) / span).coerceIn(0.0, 1.0) else 0.0
                val tx = a.tx + (b.tx - a.tx) * f
                val ty = a.ty + (b.ty - a.ty) * f
                val tLen = hypot(tx, ty).coerceAtLeast(1e-5)
                return NavSpineSample(
                    xFwd = a.xFwd + (b.xFwd - a.xFwd) * f,
                    yRight = a.yRight + (b.yRight - a.yRight) * f,
                    zDown = a.zDown + (b.zDown - a.zDown) * f,
                    arcMeters = targetArc,
                    halfWidthM = a.halfWidthM + (b.halfWidthM - a.halfWidthM) * f,
                    diverged = a.diverged || b.diverged,
                    tx = tx / tLen,
                    ty = ty / tLen,
                )
            }
        }
        return samples.last()
    }

    /**
     * Projects 3D perspective road-painted directional chevrons & turn arrows directly onto the
     * road surface strictly inside the C4 planner line (or along the diverging exit/turn branch).
     */
    private fun projectNavRoadArrows(
        spine: FusedNavSpine,
        navState: ActiveNavigationState,
        rawPath: List<List<Double>>,
        leads: List<CommaArLead>,
        horizonY: Float,
        camera: ArCameraModel,
        viewport: ArViewport,
    ): List<ArRoadArrow> {
        val samples = spine.samples
        if (samples.size < 2) return emptyList()
        val minArc = samples.first().arcMeters
        val maxArc = samples.last().arcMeters
        val step = navState.currentStep
        val maneuver = step?.maneuver ?: NavManeuverType.STRAIGHT
        val distToManeuver = navState.distanceToManeuverMeters
        val turnCueActive = isActionableManeuver(maneuver) && distToManeuver in 1.0..600.0

        // Geometrically spaced depths appear evenly distributed in pinhole perspective
        val baseSlots = if (turnCueActive) {
            listOf(9.5, 16.0, 25.0, 38.0, 54.0)
        } else {
            listOf(10.0, 17.0, 27.0, 42.0)
        }

        val out = ArrayList<ArRoadArrow>(baseSlots.size)
        var phaseIdx = 0
        for (slotArc in baseSlots) {
            if (slotArc < minArc + 1.5 || slotArc > maxArc - 2.0) continue
            val anchor = sampleSpineAtArc(spine, slotArc) ?: continue
            if (anchor.xFwd < 5.0) continue

            // Skip an individual chevron if a tracked lead vehicle sits directly on top of it
            val occludedByLead = leads.any { lead ->
                lead.dRel.isFinite() && lead.yRel.isFinite() &&
                    abs(lead.dRel - anchor.xFwd) < 4.5 &&
                    abs(-lead.yRel - anchor.yRight) < 1.35
            }
            if (occludedByLead) continue

            val lenM = (anchor.xFwd * 0.145).coerceIn(1.9, 5.4)
            // Keep arrow width strictly inside the planner ribbon (±0.50 m inside ±0.90 m!)
            val maxArrowHalfW = (anchor.halfWidthM * 0.86).coerceIn(0.36, 0.56)
            val (localPoly, localOutline) = buildLocalRoadArrowGeometry(
                maneuver = if (turnCueActive) maneuver else NavManeuverType.STRAIGHT,
                lengthM = lenM,
                halfWidthM = maxArrowHalfW,
            )

            val rightNx = -anchor.ty
            val rightNy = anchor.tx
            val projPoly = ArrayList<ArScreenPoint>(localPoly.size)
            var valid = true
            for ((sFwd, uRight) in localPoly) {
                val wx = anchor.xFwd + anchor.tx * sFwd + rightNx * uRight
                val wy = anchor.yRight + anchor.ty * sFwd + rightNy * uRight
                val wz = if (rawPath.size >= 2) {
                    samplePathZ(rawPath, safeCoerceIn(wx, spine.plannerMinX, spine.plannerMaxX), anchor.zDown)
                } else {
                    anchor.zDown
                }
                val sp = camera.project(wx, wy, wz, viewport)
                if (sp == null || sp.y < horizonY - 2f || sp.x < -viewport.widthPx * 0.2f || sp.x > viewport.widthPx * 1.2f || sp.y > viewport.heightPx * 1.15f) {
                    valid = false
                    break
                }
                projPoly.add(sp)
            }
            if (!valid || projPoly.size < 3) continue

            val projOutline = ArrayList<ArScreenPoint>(localOutline.size)
            for ((sFwd, uRight) in localOutline) {
                val wx = anchor.xFwd + anchor.tx * sFwd + rightNx * uRight
                val wy = anchor.yRight + anchor.ty * sFwd + rightNy * uRight
                val wz = if (rawPath.size >= 2) {
                    samplePathZ(rawPath, safeCoerceIn(wx, spine.plannerMinX, spine.plannerMaxX), anchor.zDown)
                } else {
                    anchor.zDown
                }
                val sp = camera.project(wx, wy, wz, viewport) ?: continue
                projOutline.add(sp)
            }

            out.add(
                ArRoadArrow(
                    polygon = projPoly,
                    outline = projOutline,
                    distanceMeters = slotArc,
                    phaseIndex = phaseIdx++,
                    isTurnArrow = turnCueActive,
                    isDiverged = anchor.diverged,
                ),
            )
        }
        return out
    }

    /**
     * Generates clean non-self-intersecting 3D road-plane arrow vertices in local `(sFwd, uRight)` meters.
     * Guaranteed bounded within `|uRight| <= halfWidthM` so arrows stay strictly inside the planner line.
     */
    private fun buildLocalRoadArrowGeometry(
        maneuver: NavManeuverType,
        lengthM: Double,
        halfWidthM: Double,
    ): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>> {
        val w = halfWidthM
        val l = lengthM

        fun bentTurnArrow(dir: Double): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>> {
            // Road-painted L-bent left/right turn arrow (dir = -1 left, +1 right)
            val poly = listOf(
                (-0.55 * l) to (-dir * 0.46 * w), // stem bottom outer
                (-0.55 * l) to (-dir * 0.08 * w), // stem bottom inner
                (+0.02 * l) to (-dir * 0.08 * w), // inner elbow
                (+0.02 * l) to (+dir * 0.24 * w), // head lower neck
                (-0.18 * l) to (+dir * 0.24 * w), // lower barb
                (+0.26 * l) to (+dir * 0.98 * w), // arrowhead tip
                (+0.62 * l) to (+dir * 0.24 * w), // upper barb
                (+0.42 * l) to (+dir * 0.24 * w), // head upper neck
                (+0.42 * l) to (-dir * 0.46 * w), // stem top outer corner
            )
            val outline = listOf(
                (+0.62 * l) to (+dir * 0.24 * w),
                (+0.26 * l) to (+dir * 0.98 * w),
                (-0.18 * l) to (+dir * 0.24 * w),
            )
            return poly to outline
        }

        fun diagonalExitArrow(dir: Double): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>> {
            // Road-painted 35° ramp / fork / slight-turn arrow (dir = -1 left, +1 right)
            val poly = listOf(
                (-0.54 * l) to (-dir * 0.44 * w), // stem bottom outer
                (-0.54 * l) to (-dir * 0.06 * w), // stem bottom inner
                (+0.06 * l) to (+dir * 0.30 * w), // inner neck
                (-0.08 * l) to (+dir * 0.56 * w), // lower barb
                (+0.60 * l) to (+dir * 0.96 * w), // diagonal tip
                (+0.46 * l) to (-dir * 0.12 * w), // upper barb
                (+0.28 * l) to (+dir * 0.06 * w), // outer neck
                (-0.06 * l) to (-dir * 0.44 * w), // stem elbow
            )
            val outline = listOf(
                (+0.46 * l) to (-dir * 0.12 * w),
                (+0.60 * l) to (+dir * 0.96 * w),
                (-0.08 * l) to (+dir * 0.56 * w),
            )
            return poly to outline
        }

        fun uTurnArrow(dir: Double): Pair<List<Pair<Double, Double>>, List<Pair<Double, Double>>> {
            // Compact U-turn hook arrow inside the planner corridor
            val poly = listOf(
                (-0.55 * l) to (-dir * 0.58 * w),
                (-0.55 * l) to (-dir * 0.24 * w),
                (+0.22 * l) to (-dir * 0.24 * w),
                (+0.22 * l) to (+dir * 0.22 * w),
                (-0.08 * l) to (+dir * 0.22 * w),
                (-0.08 * l) to (-dir * 0.06 * w),
                (-0.54 * l) to (+dir * 0.44 * w), // downward U-turn tip
                (-0.08 * l) to (+dir * 0.94 * w),
                (-0.08 * l) to (+dir * 0.58 * w),
                (+0.54 * l) to (+dir * 0.58 * w),
                (+0.54 * l) to (-dir * 0.58 * w),
            )
            val outline = listOf(
                (-0.08 * l) to (-dir * 0.06 * w),
                (-0.54 * l) to (+dir * 0.44 * w),
                (-0.08 * l) to (+dir * 0.94 * w),
            )
            return poly to outline
        }

        return when (maneuver) {
            NavManeuverType.LEFT, NavManeuverType.SHARP_LEFT -> bentTurnArrow(-1.0)
            NavManeuverType.RIGHT, NavManeuverType.SHARP_RIGHT -> bentTurnArrow(+1.0)
            NavManeuverType.SLIGHT_LEFT, NavManeuverType.FORK_LEFT, NavManeuverType.RAMP_LEFT, NavManeuverType.MERGE_LEFT -> diagonalExitArrow(-1.0)
            NavManeuverType.SLIGHT_RIGHT, NavManeuverType.FORK_RIGHT, NavManeuverType.RAMP_RIGHT, NavManeuverType.MERGE_RIGHT -> diagonalExitArrow(+1.0)
            NavManeuverType.U_TURN_LEFT -> uTurnArrow(-1.0)
            NavManeuverType.U_TURN_RIGHT -> uTurnArrow(+1.0)
            else -> {
                // Sleek forward-flowing 3D chevron (^)
                val poly = listOf(
                    (+0.52 * l) to 0.0,
                    (-0.34 * l) to (+0.92 * w),
                    (-0.54 * l) to (+0.72 * w),
                    (+0.10 * l) to 0.0,
                    (-0.54 * l) to (-0.72 * w),
                    (-0.34 * l) to (-0.92 * w),
                )
                val outline = listOf(
                    (-0.34 * l) to (-0.92 * w),
                    (+0.52 * l) to 0.0,
                    (-0.34 * l) to (+0.92 * w),
                )
                poly to outline
            }
        }
    }

    private fun projectNavTurnArrow(
        navState: ActiveNavigationState,
        trimmedRoute: List<GeoPoint>,
        spine: FusedNavSpine?,
        leads: List<CommaArLead>,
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

        val relBearing = normalizeSignedDeltaDeg(egoBearingDeg, egoPos.bearingDegreesTo(targetGeo))

        // When C4 planner is active, anchor the turn guidance badge cleanly INSIDE the planner/nav corridor
        // (unless the imminent corner is already far off to the side mid-turn).
        val midTurnOffScreen = distM < 22.0 && abs(relBearing) > 52.0
        if (spine != null && spine.lockedToPlanner && spine.samples.size >= 2 && !midTurnOffScreen) {
            val spineMin = spine.samples.first().arcMeters
            val spineMax = spine.samples.last().arcMeters
            val maxVisibleAnchor = max(spineMin, spineMax.coerceAtMost(85.0))
            val minNearAnchor = min(spineMin.coerceAtLeast(12.0), maxVisibleAnchor)
            var anchorArc = if (distM <= maxVisibleAnchor) {
                safeCoerceIn(distM, minNearAnchor, maxVisibleAnchor)
            } else {
                // Sit comfortably inside the upper visible section of the C4 planner ribbon
                safeCoerceIn(safeCoerceIn(spine.plannerMaxX * 0.65, 18.0, 48.0), spineMin, maxVisibleAnchor)
            }

            // Avoid overlapping an in-lane lead vehicle bracket — slide cleanly onto open asphalt in front of it
            val inLaneLead = leads
                .filter { it.dRel.isFinite() && it.yRel.isFinite() && abs(it.yRel) < 1.5 && it.dRel in 10.0..(anchorArc + 10.0) }
                .minByOrNull { it.dRel }
            if (inLaneLead != null && inLaneLead.dRel > 14.0) {
                val minLeadAnchor = min(spineMin.coerceAtLeast(9.0), anchorArc)
                anchorArc = safeCoerceIn(inLaneLead.dRel * 0.56, minLeadAnchor, anchorArc)
            }

            val anchorSample = sampleSpineAtArc(spine, anchorArc)
            val projected = anchorSample?.let {
                camera.project(it.xFwd, it.yRight, it.zDown, viewport)
            }
            if (projected != null && anchorSample != null) {
                val lEdge = camera.project(anchorSample.xFwd, anchorSample.yRight - CHRONOS_PATH_HALF_WIDTH_M, anchorSample.zDown, viewport)
                val rEdge = camera.project(anchorSample.xFwd, anchorSample.yRight + CHRONOS_PATH_HALF_WIDTH_M, anchorSample.zDown, viewport)
                val ribbonW = if (lEdge != null && rEdge != null) abs(rEdge.x - lEdge.x) else 0f
                val offDir = when {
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
                    offScreenDir = offDir,
                    lockedToPlanner = offDir == 0,
                    plannerWidthPx = ribbonW,
                )
            }
        }

        // GPS-only fallback (or mid-turn side cue)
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
            lockedToPlanner = false,
            plannerWidthPx = 0f,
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

    private fun safeCoerceIn(value: Double, a: Double, b: Double): Double {
        val lo = min(a, b)
        val hi = max(a, b)
        if (!value.isFinite()) return lo
        return value.coerceIn(lo, hi)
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
     * In `AUTO` mode:
     * - When [preferWideForDualHq] is true (4MP multi-stream active with parallel `narrow_hq`
     *   telephoto Sign OCR / dashcam), stays on `WIDE` so the driver keeps full 120° AR &
     *   adjacent-lane awareness without redundantly decoding both `narrow` and `narrow_hq`.
     * - Otherwise switches to `WIDE` when `speedMph <= wideLensBelowMph` OR within
     *   `autoArTriggerDistanceMeters + 60 m` of a turn, and switches back to `NARROW`
     *   only when strictly above `wideLensBelowMph + 6.0` mph and clear of turns.
     */
    fun desiredCameraLens(
        settings: CommaArSettings,
        speedMph: Double,
        navState: ActiveNavigationState?,
        currentLens: ArCameraLens = ArCameraLens.WIDE,
        hqAvailable: Boolean = true,
        preferWideForDualHq: Boolean = false,
        atlasAvailable: Boolean = false,
    ): ArCameraLens {
        when (settings.cameraLens) {
            ArCameraLens.WIDE -> return ArCameraLens.WIDE
            ArCameraLens.NARROW -> return ArCameraLens.NARROW
            ArCameraLens.QCAM -> return ArCameraLens.QCAM
            ArCameraLens.ATLAS_HQ -> return when {
                atlasAvailable -> ArCameraLens.ATLAS_HQ
                hqAvailable -> ArCameraLens.NARROW_HQ
                else -> ArCameraLens.NARROW
            }
            ArCameraLens.NARROW_HQ -> return if (hqAvailable) ArCameraLens.NARROW_HQ else ArCameraLens.NARROW
            ArCameraLens.WIDE_HQ -> return if (hqAvailable) ArCameraLens.WIDE_HQ else ArCameraLens.WIDE
            ArCameraLens.AUTO -> if (preferWideForDualHq && (hqAvailable || atlasAvailable)) return ArCameraLens.WIDE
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
            else -> if (currentLens == ArCameraLens.NARROW || currentLens == ArCameraLens.NARROW_HQ || currentLens == ArCameraLens.ATLAS_HQ) ArCameraLens.NARROW else ArCameraLens.WIDE
        }
    }

    /** Convenience wire-name variant (`"wide"`, `"narrow"`, `"qcam"`, `"narrow_hq"`, `"wide_hq"`, `"atlas_hq"`). */
    fun desiredCameraName(
        settings: CommaArSettings,
        speedMph: Double,
        navState: ActiveNavigationState?,
        currentCameraName: String = "wide",
        hqAvailable: Boolean = true,
        preferWideForDualHq: Boolean = false,
        atlasAvailable: Boolean = false,
    ): String = desiredCameraLens(
        settings = settings,
        speedMph = speedMph,
        navState = navState,
        currentLens = ArCameraLens.fromWireName(currentCameraName),
        hqAvailable = hqAvailable,
        preferWideForDualHq = preferWideForDualHq,
        atlasAvailable = atlasAvailable,
    ).wireName

    companion object {
        const val LENS_SPEED_HYSTERESIS_MPH = 6.0
        const val TURN_WIDE_LOOKAHEAD_MARGIN_M = 60.0
        private const val AUTO_TURN_RELEASE_HYSTERESIS_M = 25.0
    }
}

/**
 * Resolved Comma AR Link v1 multi-stream subscription plan (`set_streams` / query params).
 */
data class CommaArStreamPlan(
    val cams: List<String>,
    val primary: String,
    val hqBitrateBps: Int,
    val hqFps: Int,
    val hqActive: Boolean,
    val hqCameraName: String?,
) {
    val atlasActive: Boolean get() = hqCameraName == "atlas_hq" || primary == "atlas_hq"
}

/**
 * Pure-Kotlin planner governing safe 4K WDR Atlas (`atlas_hq`, `2688×2160`) and 4MP HQ (`2688×1520`)
 * multi-stream subscriptions per the Comma AR Link v1 extension contract (capability gate, local LAN
 * guard, thermal bitrate/FPS scaling, and seamless fallback to `narrow_hq` -> `wide`/`narrow`/`qcam`).
 */
object CommaArStreamPlanner {
    const val MIN_HQ_BITRATE_BPS = 4_000_000
    const val DEFAULT_HQ_BITRATE_BPS = 15_000_000
    const val DEFAULT_ATLAS_BITRATE_BPS = 20_000_000
    const val MAX_HQ_BITRATE_BPS = 30_000_000
    const val MIN_HQ_FPS = 5
    const val DEFAULT_ATLAS_FPS = 15
    const val MAX_HQ_FPS = 20

    fun isLocalLanHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return false
        if (h == "localhost" || h == "127.0.0.1" || h == "::1" || h.endsWith(".local")) return true
        val parts = h.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        val c = parts[2].toIntOrNull() ?: return false
        val d = parts[3].toIntOrNull() ?: return false
        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
        return a == 10 ||
            a == 127 ||
            (a == 192 && b == 168) ||
            (a == 172 && b in 16..31) ||
            (a == 169 && b == 254)
    }

    fun plan(
        settings: CommaArSettings,
        primaryCameraName: String,
        capabilities: CommaArCapabilities,
        hqConnected: Boolean,
        host: String?,
        thermalTier: ThermalThrottleTier = ThermalThrottleTier.NOMINAL,
        hevcUnsupported: Boolean = false,
        commaOnroad: Boolean = true,
        manualRecording: Boolean = false,
        atlasUnsupported: Boolean = false,
    ): CommaArStreamPlan {
        val normPrimary = when (primaryCameraName.trim().lowercase(Locale.US)) {
            "narrow", "road", "fcam" -> "narrow"
            "qcam" -> "qcam"
            "narrow_hq" -> "narrow_hq"
            "wide_hq" -> "wide_hq"
            "atlas_hq", "atlas" -> "atlas_hq"
            else -> "wide"
        }

        val networkAllowsHq = settings.allowHqOverNonLan || isLocalLanHost(host)
        val serverReadyForHq = capabilities.hq4mp && hqConnected
        val serverReadyForAtlas = capabilities.atlas4k && hqConnected
        val thermalAllowsHq = thermalTier != ThermalThrottleTier.CRITICAL
        val hqEligible = serverReadyForHq && networkAllowsHq && thermalAllowsHq && !hevcUnsupported && commaOnroad
        val atlasEligible = settings.atlas4kEnabled &&
            serverReadyForAtlas &&
            networkAllowsHq &&
            thermalAllowsHq &&
            !hevcUnsupported &&
            !atlasUnsupported &&
            commaOnroad

        val maxCapBps = capabilities.maxHqBitrateBps.coerceIn(MIN_HQ_BITRATE_BPS, MAX_HQ_BITRATE_BPS)
        val requestedHqBps = (settings.hqBitrateMbps.coerceIn(4, 30) * 1_000_000).coerceIn(MIN_HQ_BITRATE_BPS, maxCapBps)
        val requestedHqFps = settings.hqFps.coerceIn(MIN_HQ_FPS, MAX_HQ_FPS)
        val requestedAtlasBps = (settings.atlasBitrateMbps.coerceIn(4, 30) * 1_000_000).coerceIn(MIN_HQ_BITRATE_BPS, maxCapBps)
        val requestedAtlasFps = settings.atlasFps.coerceIn(MIN_HQ_FPS, MAX_HQ_FPS)

        if (hevcUnsupported) {
            return CommaArStreamPlan(
                cams = listOf("qcam"),
                primary = "qcam",
                hqBitrateBps = MIN_HQ_BITRATE_BPS,
                hqFps = MIN_HQ_FPS,
                hqActive = false,
                hqCameraName = null,
            )
        }

        val resolvedPrimary = when (normPrimary) {
            "atlas_hq" -> when {
                atlasEligible -> "atlas_hq"
                hqEligible -> "narrow_hq"
                else -> "narrow"
            }
            "narrow_hq" -> when {
                hqEligible -> "narrow_hq"
                atlasEligible -> "atlas_hq"
                else -> "narrow"
            }
            "wide_hq" -> if (hqEligible) "wide_hq" else "wide"
            else -> normPrimary
        }

        val wantHqFeatures = (settings.hqDualStreamVisionEnabled && settings.tboxVisionEnabled) ||
            settings.hqDashcamEnabled ||
            manualRecording

        // Never redundantly subscribe BOTH `narrow` (1344x760) AND `narrow_hq`/`atlas_hq` of the
        // exact same 8 mm camera: if primary is `narrow` and 4K Atlas or 4MP HQ is eligible + wanted,
        // upgrade cleanly to a single stream (`atlas_hq` preferred for 12-bit WDR + dual-cam archive).
        val effectivePrimary = when {
            resolvedPrimary == "narrow" && atlasEligible && wantHqFeatures -> "atlas_hq"
            resolvedPrimary == "narrow" && hqEligible && wantHqFeatures -> "narrow_hq"
            else -> resolvedPrimary
        }

        val secondaryHqCam = when {
            effectivePrimary != "wide" || !capabilities.multiStream || !wantHqFeatures -> null
            atlasEligible -> "atlas_hq"
            hqEligible -> "narrow_hq"
            else -> null
        }

        val cams = if (secondaryHqCam != null) {
            listOf(effectivePrimary, secondaryHqCam)
        } else {
            listOf(effectivePrimary)
        }
        val hqCam = cams.firstOrNull { CommaArVideoFrameHeader.isHqCameraName(it) }
        val isAtlas = hqCam == "atlas_hq"
        val (effBps, effFps) = if (isAtlas) {
            when (thermalTier) {
                ThermalThrottleTier.NOMINAL -> requestedAtlasBps to requestedAtlasFps
                ThermalThrottleTier.WARM -> minOf(requestedAtlasBps, 16_000_000) to minOf(requestedAtlasFps, 15)
                ThermalThrottleTier.THROTTLED -> minOf(requestedAtlasBps, 10_000_000) to minOf(requestedAtlasFps, 10)
                ThermalThrottleTier.CRITICAL -> MIN_HQ_BITRATE_BPS to MIN_HQ_FPS
            }
        } else {
            when (thermalTier) {
                ThermalThrottleTier.NOMINAL -> requestedHqBps to requestedHqFps
                ThermalThrottleTier.WARM -> minOf(requestedHqBps, 12_000_000) to minOf(requestedHqFps, 15)
                ThermalThrottleTier.THROTTLED -> minOf(requestedHqBps, 8_000_000) to minOf(requestedHqFps, 10)
                ThermalThrottleTier.CRITICAL -> MIN_HQ_BITRATE_BPS to MIN_HQ_FPS
            }
        }

        return CommaArStreamPlan(
            cams = cams,
            primary = effectivePrimary,
            hqBitrateBps = effBps,
            hqFps = effFps,
            hqActive = hqCam != null,
            hqCameraName = hqCam,
        )
    }
}

/**
 * Pure-Kotlin recovery policy governing `/health` capability re-probing and stalled HQ/Atlas
 * stream recovery on live Comma AR Link v1 sessions.
 *
 * Comma Four's `ar_streamd` opens its HTTP/WebSocket port several seconds before `camerad` brings
 * up `/tmp/camss_hq.sock`, reporting `capabilities.multiStream=true` with `hq4mp=false, atlas4k=false,
 * hq.connected=false` until the HQ encoder daemon connects (and similarly during mid-session `camerad`
 * restarts). This policy ensures OpenRadar keeps re-probing `/health` automatically and recovers
 * stalled 4K Atlas / 4MP HQ feeds without requiring manual reconnects or settings toggles.
 */
object CommaArHealthProbePolicy {
    const val FAST_REPROBE_INTERVAL_MS = 5_000L
    const val SLOW_REPROBE_INTERVAL_MS = 30_000L
    const val FAST_REPROBE_MAX_ATTEMPTS = 6
    const val HQ_STALL_TIMEOUT_MS = 8_000L
    const val HQ_STALL_RECOVERY_COOLDOWN_MS = 8_000L

    /**
     * Returns the desired `/health` re-probe interval in milliseconds, or `null` when no periodic
     * re-probe is needed (e.g., offroad, already HQ-connected with capabilities, or confirmed legacy
     * non-multiStream bridge).
     */
    fun nextHealthReprobeIntervalMs(
        commaOnroad: Boolean,
        initialProbeSucceeded: Boolean,
        capabilities: CommaArCapabilities,
        hqConnected: Boolean,
        consecutiveUnreadyProbes: Int,
    ): Long? {
        if (!commaOnroad) return null

        val hqFullyReady = hqConnected && (capabilities.atlas4k || capabilities.hq4mp)
        if (initialProbeSucceeded && hqFullyReady) return null

        // Retry when initial /health failed, when HQ is still booting, or whenever a v1 multiStream
        // bridge currently reports hq4mp=false/atlas4k=false (ar_streamd up before camerad connects).
        val mayGainHqCapabilities = !initialProbeSucceeded ||
            capabilities.multiStream ||
            capabilities.hq4mp ||
            capabilities.atlas4k
        if (!mayGainHqCapabilities) return null

        return if (consecutiveUnreadyProbes < FAST_REPROBE_MAX_ATTEMPTS) {
            FAST_REPROBE_INTERVAL_MS
        } else {
            SLOW_REPROBE_INTERVAL_MS
        }
    }

    /**
     * Returns `true` when an actively subscribed 4K Atlas / 4MP HQ stream has delivered zero binary
     * packets for at least [HQ_STALL_TIMEOUT_MS] while onroad (e.g. `camerad` restarted underneath an
     * open `ar_streamd` WebSocket), and recovery cooldown has elapsed.
     */
    fun shouldRecoverStalledHqStream(
        commaOnroad: Boolean,
        hqStreamActive: Boolean,
        lastHqPacketElapsedMs: Long,
        hqSubscribedAtElapsedMs: Long,
        lastRecoveryAttemptElapsedMs: Long,
        nowElapsedMs: Long,
    ): Boolean {
        if (!commaOnroad || !hqStreamActive) return false
        val baselineMs = maxOf(lastHqPacketElapsedMs, hqSubscribedAtElapsedMs)
        if (baselineMs <= 0L) return false
        if ((nowElapsedMs - baselineMs) < HQ_STALL_TIMEOUT_MS) return false
        if (lastRecoveryAttemptElapsedMs > 0L &&
            (nowElapsedMs - lastRecoveryAttemptElapsedMs) < HQ_STALL_RECOVERY_COOLDOWN_MS
        ) {
            return false
        }
        return true
    }
}

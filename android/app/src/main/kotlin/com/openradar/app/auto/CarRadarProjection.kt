package com.openradar.app.auto

import kotlin.math.cos
import kotlin.math.sin

data class RadarScreenPoint(
    val x: Float,
    val y: Float,
)

/**
 * Pure-Kotlin heading-up projection math for Android Auto's SurfaceCallback tactical radar view.
 * Guarantees the driver puck & concentric range rings remain strictly centered inside Android Auto's
 * unobstructed `visibleArea` regardless of template card/action-strip layout or widescreen ratio.
 */
object CarRadarProjection {

    fun computeDriverCenter(
        visibleLeft: Int,
        visibleTop: Int,
        visibleRight: Int,
        visibleBottom: Int,
        lookAheadBias: Float = 0.14f,
    ): RadarScreenPoint {
        val w = (visibleRight - visibleLeft).coerceAtLeast(1)
        val h = (visibleBottom - visibleTop).coerceAtLeast(1)
        val cx = visibleLeft + w * 0.5f
        val cy = visibleTop + h * (0.5f + lookAheadBias.coerceIn(0f, 0.28f))
        return RadarScreenPoint(cx, cy)
    }

    /**
     * Projects a threat at polar offset ([distanceMeters], [relativeBearingDeg]) where
     * 0 deg = straight ahead (up), +90 deg = right, -90 deg = left, 180 deg = behind.
     */
    fun projectRelativeThreat(
        driverCenter: RadarScreenPoint,
        pixelsPerMeter: Float,
        distanceMeters: Double,
        relativeBearingDeg: Double,
    ): RadarScreenPoint {
        val rad = Math.toRadians(relativeBearingDeg)
        val pxDist = (distanceMeters * pixelsPerMeter).toFloat()
        val x = driverCenter.x + (sin(rad) * pxDist).toFloat()
        val y = driverCenter.y - (cos(rad) * pxDist).toFloat()
        return RadarScreenPoint(x, y)
    }
}

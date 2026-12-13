package com.openradar.core.engine.viewport

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.MILE_TO_METERS
import kotlin.math.cos
import kotlin.math.min

enum class HudLayoutMode {
    /** Wide landscape & split-screen (e.g., Kia Stinger 800x480, 560x480, 400x480). */
    SIDE_RAIL_LEFT,

    /** Very compact split panes where an opaque rail would starve the map. */
    COMPACT_OVERLAY,

    /** Tall portrait phones & tablets. */
    BOTTOM_CARD,
}

data class HudLayoutSpec(
    val mode: HudLayoutMode,
    val leftInsetDp: Float,
    val topInsetDp: Float,
    val rightInsetDp: Float,
    val bottomInsetDp: Float,
    val railWidthDp: Float = 0f,
    val bottomCardHeightDp: Float = 0f,
    val denseTypography: Boolean = false,
)

data class SafeInsetsPx(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
)

data class ViewportCameraConfig(
    val frontRangeMeters: Double = 2.0 * MILE_TO_METERS,
    val backRangeMeters: Double = 0.5 * MILE_TO_METERS,
    val sideRangeMeters: Double = 1.0 * MILE_TO_METERS,
    val autoZoom: Boolean = true,
    val tiltDeg: Double = 60.0,
    val manualZoomOverride: Double? = null,
    val minZoom: Double = 10.5,
    val maxZoom: Double = 17.8,
)

data class ResolvedCameraTarget(
    val target: GeoPoint,
    val zoom: Double,
    val bearingDeg: Double,
    val tiltDeg: Double,
    /** MapLibre camera padding [left, top, right, bottom] in pixels so target centers strictly in unobstructed rect. */
    val paddingLeftPx: Double,
    val paddingTopPx: Double,
    val paddingRightPx: Double,
    val paddingBottomPx: Double,
    val safeWidthPx: Double,
    val safeHeightPx: Double,
    /** Expected driver puck X pixel on full view (for diagnostics & verification). */
    val expectedPuckScreenXPx: Double,
    /** Expected driver puck Y pixel on full view (for diagnostics & verification). */
    val expectedPuckScreenYPx: Double,
)

/**
 * Pure-Kotlin Adaptive HUD breakpoint & True Visible-Viewport Map Centering solver.
 *
 * Guarantees that across Kia Stinger 800x480 full-screen, 50/50 split-screen (400x480),
 * 70/30 split-screen (560x480), ultra-wide strips (800x240), and portrait phones,
 * the driver puck stays horizontally centered inside the UNOBSTRUCTED map pane and
 * properly positioned along the vertical forward-look-ahead line without clipping.
 */
object ViewportCenteringSolver {

    fun resolveLayout(widthDp: Float, heightDp: Float): HudLayoutSpec {
        val safeW = widthDp.coerceAtLeast(160f)
        val safeH = heightDp.coerceAtLeast(160f)
        val aspect = safeW / safeH

        // Ultra-compact split panes (very narrow or very short): translucent corner overlay, zero opaque rail
        if (safeW < 330f || (safeW < 420f && safeH < 300f) || safeH < 210f) {
            return HudLayoutSpec(
                mode = HudLayoutMode.COMPACT_OVERLAY,
                leftInsetDp = 8f,
                topInsetDp = 42f,
                rightInsetDp = 8f,
                bottomInsetDp = 12f,
                denseTypography = true,
            )
        }

        // Wide landscape & split-screen (includes Kia 800x480, 600x480, 560x480, 480x480, 800x320)
        // Uses symmetric narrow edge control ribbons (left + right) and a slim bottom HUD dock
        // so the full-bleed map / AR camera owns the maximum possible screen area with zero skew.
        if (aspect >= 1.05f || safeH < 430f) {
            val compact = safeH < 360f || safeW < 520f
            val ribbonW = if (compact) 40f else 44f
            val dockH = if (compact) 44f else 48f
            return HudLayoutSpec(
                mode = HudLayoutMode.SIDE_RAIL_LEFT,
                leftInsetDp = ribbonW + 6f,
                topInsetDp = 8f,
                rightInsetDp = ribbonW + 6f,
                bottomInsetDp = 16f, // Keep camera center low so vehicle puck stays in the lower third
                railWidthDp = ribbonW,
                bottomCardHeightDp = dockH,
                denseTypography = compact,
            )
        }

        // Tall portrait phones & tablets
        val cardH = (safeH * 0.17f).coerceIn(112f, 140f)
        return HudLayoutSpec(
            mode = HudLayoutMode.BOTTOM_CARD,
            leftInsetDp = 10f,
            topInsetDp = 56f, // top alert banner area
            rightInsetDp = 56f,
            bottomInsetDp = cardH + 8f,
            bottomCardHeightDp = cardH,
            denseTypography = safeW < 380f,
        )
    }

    fun solveCamera(
        viewportWidthPx: Double,
        viewportHeightPx: Double,
        density: Double,
        safeInsetsPx: SafeInsetsPx,
        pose: KinematicPose,
        config: ViewportCameraConfig = ViewportCameraConfig(),
    ): ResolvedCameraTarget {
        val safeDensity = density.coerceAtLeast(0.75)
        val totalW = viewportWidthPx.coerceAtLeast(120.0)
        val totalH = viewportHeightPx.coerceAtLeast(120.0)

        // Clamp insets so we ALWAYS retain at least 35% of viewport width & height for the map
        val maxHorizInsetSum = totalW * 0.65
        val rawHorizSum = (safeInsetsPx.left.coerceAtLeast(0.0) + safeInsetsPx.right.coerceAtLeast(0.0))
        val horizScale = if (rawHorizSum > maxHorizInsetSum && rawHorizSum > 0.0) maxHorizInsetSum / rawHorizSum else 1.0
        val padLeft = safeInsetsPx.left.coerceAtLeast(0.0) * horizScale
        val padRight = safeInsetsPx.right.coerceAtLeast(0.0) * horizScale

        val maxVertInsetSum = totalH * 0.65
        val rawVertSum = (safeInsetsPx.top.coerceAtLeast(0.0) + safeInsetsPx.bottom.coerceAtLeast(0.0))
        val vertScale = if (rawVertSum > maxVertInsetSum && rawVertSum > 0.0) maxVertInsetSum / rawVertSum else 1.0
        val padTop = safeInsetsPx.top.coerceAtLeast(0.0) * vertScale
        val padBottom = safeInsetsPx.bottom.coerceAtLeast(0.0) * vertScale

        val safeW = (totalW - padLeft - padRight).coerceAtLeast(64.0)
        val safeH = (totalH - padTop - padBottom).coerceAtLeast(64.0)
        val safeWDp = safeW / safeDensity
        val safeHDp = safeH / safeDensity

        // Speed-adaptive range scale when autoZoom is enabled:
        // At city speeds (~20 mph / 9 m/s) -> 0.45x range (closer detail);
        // At highway speeds (~70 mph / 31.3 m/s) -> 1.0x full range.
        val rangeScale = if (config.autoZoom) {
            val t = ((pose.speedMps - 8.94) / (31.29 - 8.94)).coerceIn(0.0, 1.0)
            0.45 + 0.55 * t
        } else {
            1.0
        }

        val frontM = (config.frontRangeMeters * rangeScale).coerceAtLeast(250.0)
        val backM = (config.backRangeMeters * rangeScale).coerceAtLeast(80.0)
        val sideM = (config.sideRangeMeters * rangeScale).coerceAtLeast(150.0)
        val totalLongitudinalM = frontM + backM
        val totalLateralM = sideM * 2.0

        // Reduce tilt gracefully on very short split-screen heights so the horizon doesn't swallow the map
        val effectiveTiltDeg = if (safeHDp < 220.0) {
            (config.tiltDeg * (safeHDp / 220.0)).coerceIn(0.0, config.tiltDeg.coerceIn(0.0, 75.0))
        } else {
            config.tiltDeg.coerceIn(0.0, 75.0)
        }

        // Compute zoom that fits BOTH longitudinal (front+back) into safeH AND lateral (2*side) into safeW.
        // Taking min(zoomVert, zoomHoriz) ensures neither wide nor narrow split ratios over-zoom or clip.
        val zoom = if (config.manualZoomOverride != null) {
            config.manualZoomOverride.coerceIn(config.minZoom, config.maxZoom)
        } else {
            val tiltFactor = cos(Math.toRadians(effectiveTiltDeg * 0.65)).coerceAtLeast(0.55)
            val zoomVert = GeoPoint.zoomForMeters(pose.position.lat, totalLongitudinalM * tiltFactor, safeHDp)
            val zoomHoriz = GeoPoint.zoomForMeters(pose.position.lat, totalLateralM, safeWDp)
            min(zoomVert, zoomHoriz).coerceIn(config.minZoom, config.maxZoom)
        }

        // Compute forward look-ahead shift so the car puck lands firmly in the lower third (~63–68% down)
        // even under deep 3D cockpit tilt (compensating for perspective foreshortening at high tilt angles)
        // while remaining EXACTLY horizontally centered in safeW!
        val desiredLookAheadFrac = ((frontM - backM) / (2.0 * totalLongitudinalM)).coerceIn(0.0, 0.25)
        val mPerDp = GeoPoint.metersPerDpPixel(pose.position.lat, zoom)
        val tiltShiftBoost = if (effectiveTiltDeg > 15.0) {
            (1.0 / cos(Math.toRadians(effectiveTiltDeg * 0.65))).coerceIn(1.0, 1.45)
        } else {
            1.0
        }
        val forwardShiftMeters = desiredLookAheadFrac * safeHDp * mPerDp * tiltShiftBoost

        val cameraTarget = pose.position.offsetBy(forwardShiftMeters, pose.bearingDeg)

        val safeCenterX = padLeft + safeW * 0.5
        val safeCenterY = padTop + safeH * 0.5
        val expectedPuckY = (safeCenterY + desiredLookAheadFrac * safeH).coerceIn(padTop + 16.0, padTop + safeH - 16.0)

        return ResolvedCameraTarget(
            target = cameraTarget,
            zoom = zoom,
            bearingDeg = pose.bearingDeg,
            tiltDeg = effectiveTiltDeg,
            paddingLeftPx = padLeft,
            paddingTopPx = padTop,
            paddingRightPx = padRight,
            paddingBottomPx = padBottom,
            safeWidthPx = safeW,
            safeHeightPx = safeH,
            expectedPuckScreenXPx = safeCenterX,
            expectedPuckScreenYPx = expectedPuckY,
        )
    }
}

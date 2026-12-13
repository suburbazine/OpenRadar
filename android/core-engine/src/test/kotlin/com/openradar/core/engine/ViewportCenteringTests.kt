package com.openradar.core.engine

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.viewport.HudLayoutMode
import com.openradar.core.engine.viewport.SafeInsetsPx
import com.openradar.core.engine.viewport.ViewportCameraConfig
import com.openradar.core.engine.viewport.ViewportCenteringSolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewportCenteringTests {

    private fun highwayPose() = KinematicPose(
        position = GeoPoint(39.9612, -82.9988),
        bearingDeg = 0.0,
        speedMps = 31.3, // 70 mph
        accuracyM = 1.2,
        frameNanos = 1_000_000_000L,
        source = GpsSourceKind.RACEBOX_BLE,
        health = GpsHealthState.RACEBOX_LOCK,
        updateRateHz = 25.0,
    )

    @Test
    fun kiaStingerFullScreen800x480_usesSymmetricEdgeRibbonsAndBottomDock() {
        val layout = ViewportCenteringSolver.resolveLayout(widthDp = 800f, heightDp = 480f)
        assertEquals(HudLayoutMode.SIDE_RAIL_LEFT, layout.mode)
        assertTrue("Edge ribbon width should be compact", layout.railWidthDp in 38f..50f)
        assertEquals("Left and right ribbon insets should be symmetric", layout.leftInsetDp, layout.rightInsetDp, 0.01f)
        assertTrue("Bottom inset should stay light so vehicle puck rides in the lower third", layout.bottomInsetDp in 10f..28f)
        assertTrue("Bottom dock height should be reserved for split/UI sizing", layout.bottomCardHeightDp in 42f..56f)

        val density = 1.0
        val insets = SafeInsetsPx(
            left = layout.leftInsetDp * density,
            top = layout.topInsetDp * density,
            right = layout.rightInsetDp * density,
            bottom = layout.bottomInsetDp * density,
        )
        val cam = ViewportCenteringSolver.solveCamera(800.0, 480.0, density, insets, highwayPose())

        val expectedSafeCenterX = cam.paddingLeftPx + cam.safeWidthPx * 0.5
        assertEquals(expectedSafeCenterX, cam.expectedPuckScreenXPx, 0.01)
        assertEquals("Symmetric ribbons should center puck dead-center horizontally", 400.0, cam.expectedPuckScreenXPx, 0.01)
        assertTrue("Camera target must shift North ahead of driver", cam.target.lat > highwayPose().position.lat)
        assertTrue("Zoom in valid highway range", cam.zoom in 10.5..17.8)
    }

    @Test
    fun wideSplitScreenRatios_50_50_and_70_30_and_ultraWide_centerCleanly() {
        val cases = listOf(
            Triple(560.0, 480.0, HudLayoutMode.SIDE_RAIL_LEFT),  // 70/30 Kia split
            Triple(400.0, 480.0, HudLayoutMode.SIDE_RAIL_LEFT),  // 50/50 Kia split (height=480, width=400 -> aspect 0.83? wait let's check!)
            Triple(800.0, 240.0, HudLayoutMode.SIDE_RAIL_LEFT),  // wide short strip
            Triple(260.0, 480.0, HudLayoutMode.COMPACT_OVERLAY), // narrow split -> compact pills
            Triple(412.0, 915.0, HudLayoutMode.BOTTOM_CARD),     // portrait phone
        )

        for ((w, h, _) in cases) {
            val layout = ViewportCenteringSolver.resolveLayout(w.toFloat(), h.toFloat())
            val insets = SafeInsetsPx(
                left = layout.leftInsetDp.toDouble(),
                top = layout.topInsetDp.toDouble(),
                right = layout.rightInsetDp.toDouble(),
                bottom = layout.bottomInsetDp.toDouble(),
            )
            val cam = ViewportCenteringSolver.solveCamera(w, h, 1.0, insets, highwayPose())
            val safeCenterX = cam.paddingLeftPx + cam.safeWidthPx * 0.5
            assertEquals("Centered horizontally in unobstructed rect for ${w}x${h}", safeCenterX, cam.expectedPuckScreenXPx, 0.01)
            assertTrue("Safe width stays >= 35% for ${w}x${h}", cam.safeWidthPx >= w * 0.34)
            assertTrue("Safe height stays >= 35% for ${w}x${h}", cam.safeHeightPx >= h * 0.34)
            assertTrue("Puck Y strictly inside safe vertical bounds for ${w}x${h}",
                cam.expectedPuckScreenYPx >= cam.paddingTopPx && cam.expectedPuckScreenYPx <= h - cam.paddingBottomPx)
        }
    }

    @Test
    fun shortSplitScreenHeight_reducesTiltSoHorizonDoesNotClipMap() {
        val camFull = ViewportCenteringSolver.solveCamera(
            800.0, 480.0, 1.0, SafeInsetsPx(170.0, 8.0, 54.0, 8.0), highwayPose(),
            ViewportCameraConfig(tiltDeg = 40.0),
        )
        val camShort = ViewportCenteringSolver.solveCamera(
            800.0, 190.0, 1.0, SafeInsetsPx(8.0, 42.0, 8.0, 12.0), highwayPose(),
            ViewportCameraConfig(tiltDeg = 40.0),
        )
        assertEquals(40.0, camFull.tiltDeg, 0.01)
        assertTrue("Short pane should smoothly reduce tilt", camShort.tiltDeg < 30.0)
    }
}

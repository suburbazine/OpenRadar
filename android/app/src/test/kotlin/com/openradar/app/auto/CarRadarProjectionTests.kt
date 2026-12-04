package com.openradar.app.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarRadarProjectionTests {

    @Test
    fun driverCenterStaysInsideAndroidAutoVisibleArea() {
        // Simulated widescreen Android Auto screen with NavigationTemplate card on the left (x=0..320)
        val center = CarRadarProjection.computeDriverCenter(
            visibleLeft = 320,
            visibleTop = 24,
            visibleRight = 1280,
            visibleBottom = 720,
        )
        assertEquals(800f, center.x, 0.5f)
        assertTrue("Driver center Y should remain strictly inside visibleArea", center.y in 350f..620f)
    }

    @Test
    fun relativeThreatsProjectAccuratelyInHeadingUpCoordinates() {
        val center = RadarScreenPoint(500f, 400f)
        val ppm = 0.1f // 100 px per 1000m

        // 0 deg = directly ahead -> strictly above driver
        val ahead = CarRadarProjection.projectRelativeThreat(center, ppm, 1000.0, 0.0)
        assertEquals(500f, ahead.x, 0.1f)
        assertEquals(300f, ahead.y, 0.1f)

        // +90 deg = directly right -> strictly right of driver
        val right = CarRadarProjection.projectRelativeThreat(center, ppm, 1000.0, 90.0)
        assertEquals(600f, right.x, 0.1f)
        assertEquals(400f, right.y, 0.1f)

        // -90 deg = directly left -> strictly left of driver
        val left = CarRadarProjection.projectRelativeThreat(center, ppm, 1000.0, -90.0)
        assertEquals(400f, left.x, 0.1f)
        assertEquals(400f, left.y, 0.1f)
    }
}

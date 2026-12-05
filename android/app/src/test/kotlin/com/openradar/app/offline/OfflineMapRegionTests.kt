package com.openradar.app.offline

import com.openradar.core.engine.model.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineMapRegionTests {

    @Test
    fun resolveOfflineStyleUrl_mapsAssetSchemesToHttpsAndPreservesCustomHttps() {
        assertEquals(
            OfflineMapRegionManager.DEFAULT_OFFLINE_HTTPS_STYLE_URL,
            OfflineMapRegionManager.resolveOfflineStyleUrl("asset://styles/openradar_tactical_night.json"),
        )
        assertEquals(
            OfflineMapRegionManager.DEFAULT_OFFLINE_HTTPS_STYLE_URL,
            OfflineMapRegionManager.resolveOfflineStyleUrl("asset://styles/openradar_tactical_day.json"),
        )
        assertEquals(
            OfflineMapRegionManager.DEFAULT_OFFLINE_HTTPS_STYLE_URL,
            OfflineMapRegionManager.resolveOfflineStyleUrl(""),
        )
        assertEquals(
            "https://custom.example.com/style.json",
            OfflineMapRegionManager.resolveOfflineStyleUrl("https://custom.example.com/style.json"),
        )
    }

    @Test
    fun clampSafeMaxZoom_respectsOpenFreeMapNativeCeilingAndTileCap() {
        val hocking = GeoPoint(39.4614, -82.5356)
        // Small 10 mi radius fits full z14 cleanly (never exceeds z14 even if z15 requested)
        val z10 = OfflineMapRegionManager.clampSafeMaxZoom(hocking, 10.0, 15)
        assertEquals(14, z10)
        assertTrue(OfflineMapRegionManager.estimateTileCount(hocking, 10.0, 8, z10) <= OfflineMapRegionManager.OPENFREEMAP_SAFE_TILE_CAP)

        // Wide 50 mi radius auto-caps zoom so tile count stays safely under OpenFreeMap's limit
        val z50 = OfflineMapRegionManager.clampSafeMaxZoom(hocking, 50.0, 14)
        assertTrue("Expected auto-capped zoom <= 13 for 50 mi radius, got $z50", z50 <= 13)
        assertTrue(OfflineMapRegionManager.estimateTileCount(hocking, 50.0, 8, z50) <= OfflineMapRegionManager.OPENFREEMAP_SAFE_TILE_CAP)
    }
}

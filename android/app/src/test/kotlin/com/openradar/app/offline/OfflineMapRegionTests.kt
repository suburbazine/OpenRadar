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

    @Test
    fun tacticalDayAndNightStyles_defineNaturalTerrainAndCasedMinorRoadways() {
        val styleFiles = listOf(
            java.io.File("src/main/assets/styles/openradar_tactical_day.json"),
            java.io.File("src/main/assets/styles/openradar_tactical_night.json"),
        )
        for (file in styleFiles) {
            assertTrue("Missing style asset: ${file.absolutePath}", file.exists())
            val root = kotlinx.serialization.json.Json.parseToJsonElement(file.readText()).let {
                it as kotlinx.serialization.json.JsonObject
            }
            val layers = root["layers"] as kotlinx.serialization.json.JsonArray
            val layerIds = layers.mapNotNull { elem ->
                (elem as? kotlinx.serialization.json.JsonObject)?.get("id")?.let {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                }
            }
            assertTrue("${file.name} must define landcover-terrain", "landcover-terrain" in layerIds)
            assertTrue("${file.name} must define landuse-terrain", "landuse-terrain" in layerIds)
            assertTrue("${file.name} must define water anchor layer", "water" in layerIds)
            assertTrue("${file.name} must define road-minor-casing", "road-minor-casing" in layerIds)
            assertTrue("${file.name} must define road-minor", "road-minor" in layerIds)
            assertTrue("${file.name} must define road-tertiary-casing", "road-tertiary-casing" in layerIds)
            assertTrue("${file.name} must define road-tertiary", "road-tertiary" in layerIds)
            assertTrue(
                "${file.name} road-minor-casing must sit directly below road-minor",
                layerIds.indexOf("road-minor-casing") < layerIds.indexOf("road-minor"),
            )
            assertTrue(
                "${file.name} landcover-terrain must sit below water and roads",
                layerIds.indexOf("landcover-terrain") < layerIds.indexOf("water") &&
                    layerIds.indexOf("water") < layerIds.indexOf("road-minor-casing"),
            )
        }
    }
}

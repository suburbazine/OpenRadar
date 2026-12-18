package com.openradar.core.engine

import com.openradar.core.engine.manifest.ManifestCodec
import com.openradar.core.engine.manifest.OpenRadarManifest
import com.openradar.core.engine.settings.MesonetNexradLayer
import com.openradar.core.engine.settings.OpenRadarSettings
import com.openradar.core.engine.settings.SettingsCodec
import com.openradar.core.engine.settings.WeatherProviderMode
import com.openradar.core.engine.settings.WeatherSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestTests {

    @Test
    fun defaultManifest_containsZeroProprietaryDomainsAndRoundTrips() {
        val def = OpenRadarManifest.defaultOpen()
        val json = ManifestCodec.encode(def)
        assertFalse("Must never hardcode proprietary hosts", json.contains("cmbe.cc", ignoreCase = true))
        assertFalse("Must never hardcode proprietary hosts", json.contains("highwayradar.com", ignoreCase = true))

        val parsed = ManifestCodec.parse(json).getOrThrow()
        assertEquals(1, parsed.schemaVersion)
        assertEquals(def.name, parsed.name)
        assertEquals(def.aircraft.urlTemplate, parsed.aircraft.urlTemplate)
    }

    @Test
    fun partialCustomWhmManifest_mergesCleanlyWithOpenDefaults() {
        val customJson = """
            {
              "schemaVersion": 1,
              "name": "My WHM Server",
              "roadsPsl": {
                "type": "pmtiles",
                "url": "https://data.example.com/tiles/roads-psl.pmtiles"
              }
            }
        """.trimIndent()
        val parsed = ManifestCodec.parse(customJson).getOrThrow()
        val merged = ManifestCodec.mergeWithDefaults(parsed)
        assertEquals("My WHM Server", merged.name)
        assertEquals("https://data.example.com/tiles/roads-psl.pmtiles", merged.roadsPsl?.url)
        assertNotNull("Inherits open weather fallback", merged.weather)
        assertNotNull("Inherits open aircraft default", merged.aircraft.urlTemplate)
    }

    @Test
    fun unsupportedSchemaVersion_returnsFailure() {
        val bad = """{"schemaVersion": 99, "name": "Future"}"""
        assertTrue(ManifestCodec.parse(bad).isFailure)
    }

    @Test
    fun mesonetNexradDefaultsAndLegacyRainbowSettings_migrateCleanly() {
        val def = OpenRadarManifest.defaultOpen()
        assertTrue(def.weather!!.urlTemplate.contains("mesonet.agron.iastate.edu"))
        assertEquals(12, def.weather!!.maxZoom)

        // Old settings JSON without a "weather" block defaults to IEM Mesonet NEXRAD MRMS L2 HSR
        val bareSettings = SettingsCodec.parse("""{"schemaVersion":1,"activeProfileId":"default"}""").getOrThrow()
        assertEquals(WeatherProviderMode.IEM_NEXRAD, bareSettings.weather.provider)
        assertEquals(MesonetNexradLayer.MRMS_L2_HSR, bareSettings.weather.nexradLayer)

        // Legacy settings JSON from v1.3.1 with removed "RAINBOW_AI" provider auto-migrates to IEM_NEXRAD
        val legacyRainbowJson = """
            {
              "schemaVersion": 1,
              "activeProfileId": "default",
              "weather": {
                "provider": "RAINBOW_AI",
                "rainbowApiKey": "old-key-123",
                "rainbowLayer": "PRECIP",
                "overlayOpacity": 0.72
              }
            }
        """.trimIndent()
        val migrated = SettingsCodec.parse(legacyRainbowJson).getOrThrow()
        assertEquals(WeatherProviderMode.IEM_NEXRAD, migrated.weather.provider)
        assertEquals(MesonetNexradLayer.MRMS_L2_HSR, migrated.weather.nexradLayer)
        assertEquals(0.72f, migrated.weather.overlayOpacity, 0.001f)

        // Mesonet NEXRAD weather settings round-trip cleanly
        val custom = OpenRadarSettings(
            weather = WeatherSettings(
                provider = WeatherProviderMode.IEM_NEXRAD,
                nexradLayer = MesonetNexradLayer.NEXRAD_N0Q,
                nexradSiteCode = "ILN",
                overlayOpacity = 0.75f,
            ),
        )
        val roundTripped = SettingsCodec.parse(SettingsCodec.encode(custom)).getOrThrow()
        assertEquals(WeatherProviderMode.IEM_NEXRAD, roundTripped.weather.provider)
        assertEquals(MesonetNexradLayer.NEXRAD_N0Q, roundTripped.weather.nexradLayer)
        assertEquals("ILN", roundTripped.weather.nexradSiteCode)
        assertEquals(0.75f, roundTripped.weather.overlayOpacity, 0.001f)
    }

    @Test
    fun terrainSource_includesNaturalSatelliteDefaultAndBackfillsLegacyManifests() {
        val def = OpenRadarManifest.defaultOpen()
        assertEquals(
            com.openradar.core.engine.manifest.TerrainSource.DEFAULT_SATELLITE_TERRAIN_URL,
            def.terrainHillshade?.satelliteUrlTemplate,
        )

        val legacyManifestJson = """
            {
              "schemaVersion": 1,
              "name": "Legacy Terrain Only",
              "terrainHillshade": {
                "type": "raster_dem_terrarium",
                "urlTemplate": "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/{z}/{x}/{y}.png"
              }
            }
        """.trimIndent()
        val parsed = ManifestCodec.parse(legacyManifestJson).getOrThrow()
        val merged = ManifestCodec.mergeWithDefaults(parsed)
        assertEquals(
            com.openradar.core.engine.manifest.TerrainSource.DEFAULT_SATELLITE_TERRAIN_URL,
            merged.terrainHillshade?.satelliteUrlTemplate,
        )
    }
}

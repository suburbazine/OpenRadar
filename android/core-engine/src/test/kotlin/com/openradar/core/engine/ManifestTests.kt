package com.openradar.core.engine

import com.openradar.core.engine.manifest.ManifestCodec
import com.openradar.core.engine.manifest.OpenRadarManifest
import com.openradar.core.engine.settings.OpenRadarSettings
import com.openradar.core.engine.settings.RainbowWeatherLayer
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
    fun rainbowAiManifestAndWeatherSettings_roundTripAndRemainBackwardCompatible() {
        val rainbowManifestJson = """
            {
              "schemaVersion": 1,
              "name": "Rainbow Weather Pack",
              "weather": {
                "type": "rainbow_ai",
                "layer": "precip",
                "colorScheme": 4,
                "forecastOffsetSec": 1200,
                "maxZoom": 12
              }
            }
        """.trimIndent()
        val parsed = ManifestCodec.parse(rainbowManifestJson).getOrThrow()
        assertEquals("rainbow_ai", parsed.weather?.type)
        assertEquals("precip", parsed.weather?.layer)
        assertEquals(4, parsed.weather?.colorScheme)
        assertEquals(1200, parsed.weather?.forecastOffsetSec)
        assertEquals(12, parsed.weather?.maxZoom)

        // Old settings JSON without a "weather" block still parses cleanly with defaults
        val legacySettings = SettingsCodec.parse("""{"schemaVersion":1,"activeProfileId":"default"}""").getOrThrow()
        assertEquals(WeatherProviderMode.MANIFEST, legacySettings.weather.provider)
        assertEquals("", legacySettings.weather.rainbowApiKey)

        // Full Rainbow weather settings round-trip cleanly
        val custom = OpenRadarSettings(
            weather = WeatherSettings(
                provider = WeatherProviderMode.RAINBOW_AI,
                rainbowApiKey = "rb-secret-token-123",
                rainbowLayer = RainbowWeatherLayer.RADARS,
                rainbowColorScheme = 1,
                rainbowForecastMinutes = 30,
                overlayOpacity = 0.75f,
            ),
        )
        val roundTripped = SettingsCodec.parse(SettingsCodec.encode(custom)).getOrThrow()
        assertEquals(WeatherProviderMode.RAINBOW_AI, roundTripped.weather.provider)
        assertEquals("rb-secret-token-123", roundTripped.weather.rainbowApiKey)
        assertEquals(RainbowWeatherLayer.RADARS, roundTripped.weather.rainbowLayer)
        assertEquals(1, roundTripped.weather.rainbowColorScheme)
        assertEquals(30, roundTripped.weather.rainbowForecastMinutes)
        assertEquals(0.75f, roundTripped.weather.overlayOpacity, 0.001f)
    }
}

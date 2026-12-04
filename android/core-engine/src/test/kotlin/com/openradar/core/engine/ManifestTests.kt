package com.openradar.core.engine

import com.openradar.core.engine.manifest.ManifestCodec
import com.openradar.core.engine.manifest.OpenRadarManifest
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
}

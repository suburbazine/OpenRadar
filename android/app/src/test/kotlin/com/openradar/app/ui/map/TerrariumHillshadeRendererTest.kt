package com.openradar.app.ui.map

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerrariumHillshadeRendererTest {

    private fun encodeTerrariumRgb(elevMeters: Double): Int {
        val v = (elevMeters + 32_768.0).coerceIn(0.0, 65_535.99)
        val r = (v / 256.0).toInt().coerceIn(0, 255)
        val rem = v - r * 256.0
        val g = rem.toInt().coerceIn(0, 255)
        val b = ((rem - g) * 256.0).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    @Test
    fun flatTerrainProducesFullyTransparentHillshadePixels() {
        val w = 16
        val h = 16
        val flat = IntArray(w * h) { encodeTerrariumRgb(420.0) }

        val dayOut = TerrariumHillshadeRenderer.renderHillshadeArgb(flat, w, h, zoom = 12, tileY = 1610, darkTheme = false)
        val nightOut = TerrariumHillshadeRenderer.renderHillshadeArgb(flat, w, h, zoom = 12, tileY = 1610, darkTheme = true)

        assertTrue("Flat terrain must stay 100% transparent in Day mode", dayOut.all { (it ushr 24) == 0 })
        assertTrue("Flat terrain must stay 100% transparent in Night mode", nightOut.all { (it ushr 24) == 0 })
    }

    @Test
    fun mountainSlopeShadesSunFacingAndShadowedSidesDistinctlyInDayAndNight() {
        val w = 16
        val h = 16
        // Peak at center (8,8), sloping down in every direction like a Smoky Mountain ridge
        val peak = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val dx = (x - 8).toDouble()
            val dy = (y - 8).toDouble()
            val elev = (1200.0 - 35.0 * kotlin.math.sqrt(dx * dx + dy * dy)).coerceAtLeast(300.0)
            encodeTerrariumRgb(elev)
        }

        val dayOut = TerrariumHillshadeRenderer.renderHillshadeArgb(peak, w, h, zoom = 13, tileY = 3220, darkTheme = false)
        val nightOut = TerrariumHillshadeRenderer.renderHillshadeArgb(peak, w, h, zoom = 13, tileY = 3220, darkTheme = true)

        // NW face (x=4, y=4) faces the 315° NW sun -> warm highlight (R > B)
        val dayNw = dayOut[4 * w + 4]
        val dayNwAlpha = (dayNw ushr 24) and 0xFF
        val dayNwR = (dayNw ushr 16) and 0xFF
        assertTrue("Sun-facing NW slope should have visible warm highlight (alpha=$dayNwAlpha)", dayNwAlpha in 15..90)
        assertTrue("Day sun highlight should be warm bright tone (r=$dayNwR)", dayNwR >= 220)

        // SE face (x=12, y=12) faces away from the 315° NW sun -> deep pine shadow (dark G > R)
        val daySe = dayOut[12 * w + 12]
        val daySeAlpha = (daySe ushr 24) and 0xFF
        val daySeR = (daySe ushr 16) and 0xFF
        val daySeG = (daySe ushr 8) and 0xFF
        assertTrue("Shadowed SE slope should have visible dark shadow (alpha=$daySeAlpha)", daySeAlpha in 20..140)
        assertTrue("Day shadow should be deep pine-tinted dark (r=$daySeR, g=$daySeG)", daySeG > daySeR && daySeR < 40)

        // Night mode keeps highlight muted sage-green (never glaring white) and shadow deep forest
        val nightNw = nightOut[4 * w + 4]
        val nightNwAlpha = (nightNw ushr 24) and 0xFF
        val nightNwR = (nightNw ushr 16) and 0xFF
        val nightNwG = (nightNw ushr 8) and 0xFF
        assertTrue("Night NW ridge should have subtle highlight (alpha=$nightNwAlpha)", nightNwAlpha in 10..60)
        assertTrue("Night highlight must be muted sage, not glaring white (r=$nightNwR, g=$nightNwG)", nightNwG > nightNwR && nightNwR < 120)

        val nightSe = nightOut[12 * w + 12]
        val nightSeAlpha = (nightSe ushr 24) and 0xFF
        assertTrue("Night SE slope should cast deep relief shadow (alpha=$nightSeAlpha)", nightSeAlpha in 25..150)
    }

    @Test
    fun googleNaturalTerrainStyles_parseCleanlyAndStyleBiomeLandcoverAndLocalRoads() {
        for ((name, rawJson) in listOf("DAY" to GoogleNaturalTerrainStyles.DAY_STYLE_JSON, "NIGHT" to GoogleNaturalTerrainStyles.NIGHT_STYLE_JSON)) {
            val arr = Json.parseToJsonElement(rawJson) as JsonArray
            val featureTypes = arr.mapNotNull { elem ->
                ((elem as? JsonObject)?.get("featureType") as? JsonPrimitive)?.content
            }.toSet()
            assertTrue("$name style must style landscape.natural", "landscape.natural" in featureTypes)
            assertTrue("$name style must style landscape.natural.landcover", "landscape.natural.landcover" in featureTypes)
            assertTrue("$name style must style landscape.natural.terrain", "landscape.natural.terrain" in featureTypes)
            assertTrue("$name style must style landscape.man_made", "landscape.man_made" in featureTypes)
            assertTrue("$name style must style poi.park", "poi.park" in featureTypes)
            assertTrue("$name style must style road.local for minor road contrast", "road.local" in featureTypes)
            assertTrue("$name style must style water", "water" in featureTypes)
        }
        assertEquals(420.0, TerrariumHillshadeRenderer.decodeTerrariumElevationMeters(encodeTerrariumRgb(420.0)), 0.02)

        // Verify GoogleMapLayerMode defaults to TERRAIN on legacy JSON and round-trips SATELLITE cleanly
        val legacy = com.openradar.core.engine.settings.SettingsCodec
            .parse("""{"schemaVersion":1,"activeProfileId":"default"}""").getOrThrow()
        assertEquals(com.openradar.core.engine.settings.GoogleMapLayerMode.TERRAIN, legacy.display.googleMapLayerMode)

        val satSettings = legacy.copy(
            display = legacy.display.copy(
                mapEngine = com.openradar.core.engine.settings.MapEngineMode.GOOGLE_MAPS,
                googleMapLayerMode = com.openradar.core.engine.settings.GoogleMapLayerMode.SATELLITE,
            ),
        )
        val roundTripped = com.openradar.core.engine.settings.SettingsCodec
            .parse(com.openradar.core.engine.settings.SettingsCodec.encode(satSettings)).getOrThrow()
        assertEquals(com.openradar.core.engine.settings.GoogleMapLayerMode.SATELLITE, roundTripped.display.googleMapLayerMode)
    }
}

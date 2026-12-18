package com.openradar.app.ui.map

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt

/**
 * Pure-Kotlin 3D shaded-relief renderer for AWS Terrarium DEM tiles (`(R*256 + G + B/256) - 32768 m`)
 * and matching natural-terrain JSON styles for Google Maps SDK.
 *
 * Produces alpha-transparent hillshade ARGB pixels where flat ground stays 100% transparent (`alpha = 0`),
 * sun-facing mountain slopes receive warm sunlight / moonlit sage highlights, and shadowed slopes receive
 * deep forest-pine shadows — enabling crisp 3D topography on Google Maps while keeping 3D buildings,
 * live Google Traffic, and cased local roadways razor-sharp.
 */
object TerrariumHillshadeRenderer {

    private const val EARTH_CIRCUMFERENCE_METERS_PER_PX_Z0 = 156_543.03392
    // Classic NW cartographic sun (azimuth 315° CW from North, altitude 45°) in WebMercator (+x=East, +y=South, +z=Up)
    private const val SUN_AZIMUTH_RAD = 315.0 * PI / 180.0
    private const val SUN_ALTITUDE_RAD = 45.0 * PI / 180.0
    private val SUN_X = sin(SUN_AZIMUTH_RAD) * cos(SUN_ALTITUDE_RAD)   // -0.5 (West)
    private val SUN_Y = -cos(SUN_AZIMUTH_RAD) * cos(SUN_ALTITUDE_RAD)  // -0.5 (North)
    private val SUN_Z = sin(SUN_ALTITUDE_RAD)                          // +0.7071 (Up)
    private val FLAT_ILLUM = SUN_Z
    private const val FLAT_DEADZONE = 0.025

    fun decodeTerrariumElevationMeters(argb: Int): Double {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 256.0 + g + b / 256.0) - 32_768.0
    }

    fun metersPerPixelForTile(zoom: Int, tileY: Int): Double {
        val n = (1 shl zoom.coerceIn(0, 20)).toDouble()
        val latRad = atan(sinh(PI * (1.0 - 2.0 * (tileY + 0.5) / n)))
        return (EARTH_CIRCUMFERENCE_METERS_PER_PX_Z0 * cos(latRad) / n).coerceAtLeast(0.5)
    }

    /**
     * Converts a decoded Terrarium DEM ARGB buffer (`width * height`) into an alpha-transparent
     * 3D shaded-relief ARGB buffer ready to composite as a Google Maps `TileOverlay`.
     */
    fun renderHillshadeArgb(
        terrariumArgb: IntArray,
        width: Int,
        height: Int,
        zoom: Int,
        tileY: Int,
        darkTheme: Boolean,
    ): IntArray {
        val total = width * height
        if (width < 3 || height < 3 || terrariumArgb.size < total) {
            return IntArray(total.coerceAtLeast(0))
        }

        val elev = DoubleArray(total)
        for (i in 0 until total) {
            elev[i] = decodeTerrariumElevationMeters(terrariumArgb[i])
        }

        val cellMeters = metersPerPixelForTile(zoom, tileY)
        val inv8Cell = 1.0 / (8.0 * cellMeters)
        val zFactor = if (darkTheme) 1.65 else 1.85

        // Natural forest-earth relief tint colors (avoids cold monochrome black/white glare)
        val shadowR = if (darkTheme) 0x03 else 0x13
        val shadowG = if (darkTheme) 0x09 else 0x24
        val shadowB = if (darkTheme) 0x06 else 0x19
        val maxShadowAlpha = if (darkTheme) 138.0 else 118.0

        val hiR = if (darkTheme) 0x5A else 0xFF
        val hiG = if (darkTheme) 0x82 else 0xF7
        val hiB = if (darkTheme) 0x67 else 0xDF
        val maxHiAlpha = if (darkTheme) 48.0 else 72.0

        val out = IntArray(total)
        val maxX = width - 1
        val maxY = height - 1

        for (y in 0 until height) {
            val y0 = if (y > 0) y - 1 else 0
            val y2 = if (y < maxY) y + 1 else maxY
            val row0 = y0 * width
            val row1 = y * width
            val row2 = y2 * width
            for (x in 0 until width) {
                val x0 = if (x > 0) x - 1 else 0
                val x2 = if (x < maxX) x + 1 else maxX

                val eTL = elev[row0 + x0]
                val eTM = elev[row0 + x]
                val eTR = elev[row0 + x2]
                val eML = elev[row1 + x0]
                val eMR = elev[row1 + x2]
                val eBL = elev[row2 + x0]
                val eBM = elev[row2 + x]
                val eBR = elev[row2 + x2]

                // Horn's 3x3 weighted gradient in WebMercator (+x=East, +y=South, +z=Up)
                val dzdx = ((eTR + 2.0 * eMR + eBR) - (eTL + 2.0 * eML + eBL)) * inv8Cell * zFactor
                val dzdy = ((eBL + 2.0 * eBM + eBR) - (eTL + 2.0 * eTM + eTR)) * inv8Cell * zFactor

                val gradSq = dzdx * dzdx + dzdy * dzdy
                if (gradSq < 1e-8) {
                    out[row1 + x] = 0
                    continue
                }

                // Surface normal is (-dzdx, -dzdy, 1) / sqrt(dzdx^2 + dzdy^2 + 1)
                val invNorm = 1.0 / sqrt(gradSq + 1.0)
                val illum = ((-dzdx * SUN_X - dzdy * SUN_Y + SUN_Z) * invNorm).coerceIn(0.0, 1.0)
                val delta = illum - FLAT_ILLUM
                if (abs(delta) < FLAT_DEADZONE) {
                    out[row1 + x] = 0
                } else if (delta < 0.0) {
                    val t = ((-delta - FLAT_DEADZONE) / (FLAT_ILLUM - FLAT_DEADZONE)).coerceIn(0.0, 1.0)
                    val a = (t.pow(0.82) * maxShadowAlpha).toInt().coerceIn(0, 255)
                    out[row1 + x] = (a shl 24) or (shadowR shl 16) or (shadowG shl 8) or shadowB
                } else {
                    val t = ((delta - FLAT_DEADZONE) / (1.0 - FLAT_ILLUM - FLAT_DEADZONE)).coerceIn(0.0, 1.0)
                    val a = (t.pow(0.92) * maxHiAlpha).toInt().coerceIn(0, 255)
                    out[row1 + x] = (a shl 24) or (hiR shl 16) or (hiG shl 8) or hiB
                }
            }
        }
        return out
    }
}

/**
 * Natural satellite-inspired multi-biome JSON styles for Google Maps SDK (`MapColorScheme.LIGHT` base).
 *
 * Uses relative `saturation` + `lightness` shifts on `landscape.natural`, `landscape.natural.landcover`,
 * `landscape.natural.terrain`, and `poi.park` so Google's satellite-derived forests, valleys, pastures,
 * and ridges keep real multi-tone color variation (never a single flat white or black fill), paired with
 * crisp dark-cased local/arterial roadways for effortless readability in both Bright and Dark modes.
 */
object GoogleNaturalTerrainStyles {
    val DAY_STYLE_JSON: String = """[
      {"featureType":"landscape.natural","elementType":"geometry.fill","stylers":[{"hue":"#587830"},{"saturation":-22},{"lightness":-44}]},
      {"featureType":"landscape.natural.landcover","elementType":"geometry.fill","stylers":[{"hue":"#4a6b28"},{"saturation":-10},{"lightness":-10}]},
      {"featureType":"landscape.natural.terrain","elementType":"geometry.fill","stylers":[{"hue":"#667d3d"},{"saturation":-16},{"lightness":-6}]},
      {"featureType":"landscape.man_made","elementType":"geometry.fill","stylers":[{"color":"#968e7e"}]},
      {"featureType":"landscape.man_made","elementType":"geometry.stroke","stylers":[{"color":"#6e675a"}]},
      {"featureType":"poi","elementType":"geometry.fill","stylers":[{"color":"#8e897b"}]},
      {"featureType":"poi.park","elementType":"geometry.fill","stylers":[{"hue":"#456b2b"},{"saturation":-15},{"lightness":-48}]},
      {"featureType":"transit","elementType":"geometry.fill","stylers":[{"color":"#7f878f"}]},
      {"featureType":"water","elementType":"geometry.fill","stylers":[{"color":"#2f7bb5"}]},
      {"featureType":"road.local","elementType":"geometry.fill","stylers":[{"color":"#ffffff"}]},
      {"featureType":"road.local","elementType":"geometry.stroke","stylers":[{"color":"#1e293b"},{"weight":1.8}]},
      {"featureType":"road.arterial","elementType":"geometry.fill","stylers":[{"color":"#fef3c7"}]},
      {"featureType":"road.arterial","elementType":"geometry.stroke","stylers":[{"color":"#1e293b"},{"weight":2.2}]},
      {"featureType":"road.highway","elementType":"geometry.fill","stylers":[{"color":"#f59e0b"}]},
      {"featureType":"road.highway","elementType":"geometry.stroke","stylers":[{"color":"#451a03"},{"weight":2.4}]},
      {"featureType":"road.highway.controlled_access","elementType":"geometry.fill","stylers":[{"color":"#a855f7"}]},
      {"featureType":"road.highway.controlled_access","elementType":"geometry.stroke","stylers":[{"color":"#3b0764"},{"weight":2.6}]},
      {"featureType":"road","elementType":"labels.text.fill","stylers":[{"color":"#0f172a"}]},
      {"featureType":"road","elementType":"labels.text.stroke","stylers":[{"color":"#ffffff"},{"weight":3.0}]}
    ]""".trimIndent()

    val NIGHT_STYLE_JSON: String = """[
      {"elementType":"labels.text.fill","stylers":[{"color":"#cbd5e1"}]},
      {"elementType":"labels.text.stroke","stylers":[{"color":"#070c10"}]},
      {"featureType":"administrative","elementType":"geometry.stroke","stylers":[{"color":"#475569"}]},
      {"featureType":"landscape.man_made","elementType":"geometry.fill","stylers":[{"color":"#1c201c"}]},
      {"featureType":"landscape.man_made","elementType":"geometry.stroke","stylers":[{"color":"#2d332d"}]},
      {"featureType":"landscape.natural","elementType":"geometry.fill","stylers":[{"hue":"#3a5c32"},{"saturation":-42},{"lightness":-82}]},
      {"featureType":"landscape.natural.landcover","elementType":"geometry.fill","stylers":[{"hue":"#2e4d29"},{"saturation":-25},{"lightness":-4}]},
      {"featureType":"landscape.natural.terrain","elementType":"geometry.fill","stylers":[{"hue":"#3f5735"},{"saturation":-30},{"lightness":-4}]},
      {"featureType":"poi","elementType":"geometry.fill","stylers":[{"color":"#1b201c"}]},
      {"featureType":"poi.park","elementType":"geometry.fill","stylers":[{"hue":"#2d522a"},{"saturation":-38},{"lightness":-83}]},
      {"featureType":"poi","elementType":"labels.text.fill","stylers":[{"color":"#94a3b8"}]},
      {"featureType":"transit","elementType":"geometry.fill","stylers":[{"color":"#1b222c"}]},
      {"featureType":"water","elementType":"geometry.fill","stylers":[{"color":"#0c2944"}]},
      {"featureType":"water","elementType":"labels.text.fill","stylers":[{"color":"#60a5fa"}]},
      {"featureType":"water","elementType":"labels.text.stroke","stylers":[{"color":"#061524"}]},
      {"featureType":"road.local","elementType":"geometry.fill","stylers":[{"color":"#7e94ae"}]},
      {"featureType":"road.local","elementType":"geometry.stroke","stylers":[{"color":"#060b10"}]},
      {"featureType":"road.arterial","elementType":"geometry.fill","stylers":[{"color":"#b4c6da"}]},
      {"featureType":"road.arterial","elementType":"geometry.stroke","stylers":[{"color":"#060b10"}]},
      {"featureType":"road.highway","elementType":"geometry.fill","stylers":[{"color":"#d99b26"}]},
      {"featureType":"road.highway","elementType":"geometry.stroke","stylers":[{"color":"#1c1204"}]},
      {"featureType":"road.highway.controlled_access","elementType":"geometry.fill","stylers":[{"color":"#a855f7"}]},
      {"featureType":"road.highway.controlled_access","elementType":"geometry.stroke","stylers":[{"color":"#1e0a2e"}]},
      {"featureType":"road","elementType":"labels.text.fill","stylers":[{"color":"#f8fafc"}]},
      {"featureType":"road","elementType":"labels.text.stroke","stylers":[{"color":"#060a0e"}]}
    ]""".trimIndent()
}

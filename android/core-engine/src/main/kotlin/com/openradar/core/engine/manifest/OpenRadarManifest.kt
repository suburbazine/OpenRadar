package com.openradar.core.engine.manifest

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * OpenRadar Drop-In Data Source Manifest (v1).
 *
 * Allows users to supply a single URL (e.g., hosted on WHM/cPanel), override individual layers,
 * or point at local offline .pmtiles packs—keeping the app 100% free of hardcoded proprietary backends.
 */
@Serializable
data class OpenRadarManifest(
    val schemaVersion: Int = 1,
    val name: String = "OpenRadar Open Defaults",
    val updatedAt: String? = null,
    val basemap: BasemapSource = BasemapSource(),
    val roadsPsl: TilePackSource? = null,
    val cameras: TilePackSource? = null,
    val aircraft: AircraftSource = AircraftSource(),
    val crowdsourced: CrowdsourcedSource = CrowdsourcedSource(),
    val weather: WeatherSource? = null,
    val terrainHillshade: TerrainSource? = null,
    val heatmap: XyzOverlaySource? = null,
    val riskMap: TilePackSource? = null,
) {
    companion object {
        fun defaultOpen(): OpenRadarManifest = OpenRadarManifest(
            schemaVersion = 1,
            name = "OpenRadar Open Defaults",
            basemap = BasemapSource(
                styleDayUrl = "asset://styles/openradar_tactical_day.json",
                styleNightUrl = "asset://styles/openradar_tactical_night.json",
            ),
            roadsPsl = TilePackSource(
                type = "overpass_fallback",
                url = null,
                fallbackOverpass = true,
            ),
            cameras = null,
            aircraft = AircraftSource(
                type = "adsb_v2_http",
                urlTemplate = "https://api.adsb.lol/v2/lat/{lat}/lon/{lon}/dist/{distNm}",
                wsRelayUrl = null,
                pollIntervalSec = 5,
            ),
            crowdsourced = CrowdsourcedSource(
                type = "plugin_or_json",
                endpointUrl = null,
                allowExternalPlugins = true,
            ),
            weather = WeatherSource(
                type = "xyz_raster",
                urlTemplate = "https://mesonet.agron.iastate.edu/cache/tile.py/1.0.0/q2-hsr-900913/{z}/{x}/{y}.png",
                metadataUrl = null,
                maxZoom = 12,
            ),
            terrainHillshade = TerrainSource(
                type = "raster_dem_terrarium",
                urlTemplate = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/{z}/{x}/{y}.png",
                satelliteUrlTemplate = TerrainSource.DEFAULT_SATELLITE_TERRAIN_URL,
            ),
            heatmap = null,
            riskMap = null,
        )
    }
}

@Serializable
data class BasemapSource(
    val styleDayUrl: String = "asset://styles/openradar_tactical_day.json",
    val styleNightUrl: String = "asset://styles/openradar_tactical_night.json",
)

@Serializable
data class TilePackSource(
    val type: String = "pmtiles",
    val url: String? = null,
    val localPath: String? = null,
    val fallbackOverpass: Boolean = true,
)

@Serializable
data class AircraftSource(
    val type: String = "adsb_v2_http",
    val urlTemplate: String? = "https://api.adsb.lol/v2/lat/{lat}/lon/{lon}/dist/{distNm}",
    val wsRelayUrl: String? = null,
    val pollIntervalSec: Int = 5,
)

@Serializable
data class CrowdsourcedSource(
    val type: String = "plugin_or_json",
    val endpointUrl: String? = null,
    val allowExternalPlugins: Boolean = true,
)

@Serializable
data class WeatherSource(
    val type: String = "xyz_raster", // "xyz_raster"
    val urlTemplate: String = "",
    val metadataUrl: String? = null,
    val maxZoom: Int = 12,
    val layer: String? = null,
    val opacity: Float? = null,
)

@Serializable
data class TerrainSource(
    val type: String = "raster_dem_terrarium",
    val urlTemplate: String,
    val satelliteUrlTemplate: String? = DEFAULT_SATELLITE_TERRAIN_URL,
) {
    companion object {
        /** Open CC-BY-4.0 global 10 m cloudless Sentinel-2 natural-color satellite terrain imagery. */
        const val DEFAULT_SATELLITE_TERRAIN_URL =
            "https://tiles.maps.eox.at/wmts/1.0.0/s2cloudless-2024_3857/default/g/{z}/{y}/{x}.jpg"
    }
}

@Serializable
data class XyzOverlaySource(
    val type: String = "xyz_raster",
    val urlTemplate: String,
    val opacity: Float = 0.55f,
)

object ManifestCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun parse(rawJson: String): Result<OpenRadarManifest> = runCatching {
        val cleaned = rawJson.removePrefix("\uFEFF").trim()
        val parsed = json.decodeFromString<OpenRadarManifest>(cleaned)
        require(parsed.schemaVersion == 1) {
            "Unsupported OpenRadar manifest schemaVersion=${parsed.schemaVersion}"
        }
        parsed
    }

    fun encode(manifest: OpenRadarManifest): String =
        json.encodeToString(manifest)

    /**
     * Merges a partial/custom user manifest over [defaults] so missing optional fields
     * cleanly inherit working open defaults without crashing.
     */
    fun mergeWithDefaults(
        custom: OpenRadarManifest,
        defaults: OpenRadarManifest = OpenRadarManifest.defaultOpen(),
    ): OpenRadarManifest = custom.copy(
        basemap = BasemapSource(
            styleDayUrl = custom.basemap.styleDayUrl.ifBlank { defaults.basemap.styleDayUrl },
            styleNightUrl = custom.basemap.styleNightUrl.ifBlank { defaults.basemap.styleNightUrl },
        ),
        aircraft = custom.aircraft.copy(
            urlTemplate = custom.aircraft.urlTemplate?.ifBlank { null } ?: defaults.aircraft.urlTemplate,
            pollIntervalSec = custom.aircraft.pollIntervalSec.coerceIn(2, 60),
        ),
        weather = custom.weather ?: defaults.weather,
        terrainHillshade = (custom.terrainHillshade ?: defaults.terrainHillshade)?.let { t ->
            if (t.satelliteUrlTemplate.isNullOrBlank()) {
                t.copy(satelliteUrlTemplate = TerrainSource.DEFAULT_SATELLITE_TERRAIN_URL)
            } else {
                t
            }
        },
    )
}

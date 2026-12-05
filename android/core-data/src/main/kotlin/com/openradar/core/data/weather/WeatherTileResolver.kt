package com.openradar.core.data.weather

import com.openradar.core.engine.manifest.WeatherSource
import com.openradar.core.engine.settings.MesonetNexradLayer
import com.openradar.core.engine.settings.RadarSmoothingMode
import com.openradar.core.engine.settings.WeatherProviderMode
import com.openradar.core.engine.settings.WeatherSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ResolvedWeatherTiles(
    val tileUrl: String? = null,
    val maxZoom: Int = 12,
    val providerLabel: String = "IEM Mesonet NEXRAD",
    val snapshotEpochSec: Long? = null,
    val lastCheckedMs: Long = 0L,
    val errorMessage: String? = null,
) {
    val isReady: Boolean get() = !tileUrl.isNullOrBlank() && errorMessage == null
}

/**
 * Resolves live weather radar raster XYZ tile templates for:
 * - **IEM Mesonet NEXRAD Level II / MRMS** (`mesonet.agron.iastate.edu`, native z12, free, zero key):
 *   - `q2-hsr-900913` (NOAA MRMS Level II Seamless Hybrid Scan Reflectivity, 2-min updates)
 *   - `nexrad-n0q-900913` (WSR-88D Super-Res Base Reflectivity CONUS Mosaic, 5-min updates)
 *   - `nexrad-eet-900913` (NEXRAD Enhanced Echo Tops, 5-min updates)
 *   - `q2-n1p-900913` (MRMS Level II 1-Hour QPE Precipitation, 5-min updates)
 *   - `ridge::{SITE}-N0B-0` (Optional single-site 0.25 km WSR-88D Super-Res Base Reflectivity)
 * - **RainViewer** public global radar fallback (`z7`)
 * - Any custom XYZ raster template from `OpenRadarManifest`
 */
class WeatherTileResolver(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build(),
) {
    @Volatile
    private var cachedRvMetaUrl: String? = null
    @Volatile
    private var cachedRvResolvedUrl: String? = null
    @Volatile
    private var cachedRvAtMs: Long = 0L

    fun resolveTileUrl(source: WeatherSource?, nowMs: Long = System.currentTimeMillis()): String? =
        resolve(manifestSource = source, weatherSettings = null, nowMs = nowMs).tileUrl

    fun resolve(
        manifestSource: WeatherSource?,
        weatherSettings: WeatherSettings? = null,
        nowMs: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = false,
        verifyTile: Boolean = false,
    ): ResolvedWeatherTiles {
        val mode = weatherSettings?.provider ?: if (manifestSource != null) {
            WeatherProviderMode.MANIFEST
        } else {
            WeatherProviderMode.IEM_NEXRAD
        }
        val smoothing = weatherSettings?.smoothingMode ?: RadarSmoothingMode.SMOOTH_4X
        val resolved = when (mode) {
            WeatherProviderMode.IEM_NEXRAD -> resolveMesonetNexrad(
                layer = weatherSettings?.nexradLayer ?: MesonetNexradLayer.MRMS_L2_HSR,
                rawSiteCode = weatherSettings?.nexradSiteCode.orEmpty(),
                nowMs = nowMs,
                verifyTile = verifyTile,
            )

            WeatherProviderMode.RAINVIEWER -> resolveStandardSource(
                source = WeatherSource(
                    type = "xyz_raster",
                    urlTemplate = RAINVIEWER_URL_TEMPLATE,
                    metadataUrl = RAINVIEWER_METADATA_URL,
                    maxZoom = 7,
                ),
                nowMs = nowMs,
                forceRefresh = forceRefresh,
            )

            WeatherProviderMode.MANIFEST -> resolveManifestSource(
                source = manifestSource,
                weatherSettings = weatherSettings,
                nowMs = nowMs,
                forceRefresh = forceRefresh,
                verifyTile = verifyTile,
            )
        }
        return applySmoothing(resolved, smoothing)
    }

    private fun applySmoothing(
        resolved: ResolvedWeatherTiles,
        smoothing: RadarSmoothingMode,
    ): ResolvedWeatherTiles {
        val url = resolved.tileUrl
        if (url.isNullOrBlank() || smoothing == RadarSmoothingMode.OFF) {
            return resolved
        }
        val sep = if (url.contains('?')) '&' else '?'
        val smoothedUrl = "$url${sep}${RadarSmoothingInterceptor.QUERY_PARAM_SMOOTH}=${smoothing.queryTag}"
        val smoothedZoom = resolved.maxZoom.coerceAtMost(smoothing.optimalMaxZoom)
        return resolved.copy(
            tileUrl = smoothedUrl,
            maxZoom = smoothedZoom,
            providerLabel = "${resolved.providerLabel} · ${smoothing.displayName}",
        )
    }

    private fun resolveMesonetNexrad(
        layer: MesonetNexradLayer,
        rawSiteCode: String,
        nowMs: Long,
        verifyTile: Boolean,
    ): ResolvedWeatherTiles {
        val site = normalizeNexradSiteCode(rawSiteCode)
        val refreshSec = if (site != null) 120L else layer.refreshSeconds.toLong().coerceAtLeast(60L)
        val bucket = nowMs / (refreshSec * 1_000L)
        val tileUrl = buildMesonetTileUrl(layer = layer, siteCode = site, bucket = bucket)
        val label = if (site != null) {
            "IEM Mesonet · K$site Super-Res N0B"
        } else {
            "IEM Mesonet · ${layer.shortLabel}"
        }

        val probeErr = if (verifyTile) probeMesonetTile(tileUrl) else null
        return ResolvedWeatherTiles(
            tileUrl = if (probeErr == null) tileUrl else null,
            maxZoom = IEM_MAX_ZOOM,
            providerLabel = label,
            snapshotEpochSec = bucket * refreshSec,
            lastCheckedMs = nowMs,
            errorMessage = probeErr,
        )
    }

    private fun probeMesonetTile(tileUrlTemplate: String): String? {
        // Probe a central CONUS tile (z5/8/12) to verify live HTTP 200 image/png response
        val sampleUrl = tileUrlTemplate
            .replace("{z}", "5")
            .replace("{x}", "8")
            .replace("{y}", "12")
        return try {
            val req = Request.Builder()
                .url(sampleUrl)
                .header("User-Agent", "OpenRadar-Android/1.3")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return "IEM Mesonet returned HTTP ${resp.code}"
                }
                val contentType = resp.header("Content-Type").orEmpty()
                if (contentType.isNotBlank() && !contentType.contains("image", ignoreCase = true)) {
                    return "IEM Mesonet returned unexpected content ($contentType)"
                }
                null
            }
        } catch (ex: Exception) {
            "IEM Mesonet unreachable: ${ex.message ?: ex.javaClass.simpleName}"
        }
    }

    private fun resolveManifestSource(
        source: WeatherSource?,
        weatherSettings: WeatherSettings?,
        nowMs: Long,
        forceRefresh: Boolean,
        verifyTile: Boolean,
    ): ResolvedWeatherTiles {
        if (source == null) {
            return resolveMesonetNexrad(
                layer = weatherSettings?.nexradLayer ?: MesonetNexradLayer.MRMS_L2_HSR,
                rawSiteCode = weatherSettings?.nexradSiteCode.orEmpty(),
                nowMs = nowMs,
                verifyTile = verifyTile,
            )
        }

        // Legacy Rainbow.ai manifests transparently fall back to free IEM Mesonet L2 NEXRAD
        val isLegacyRainbow = source.type.equals("rainbow_ai", ignoreCase = true) ||
            source.urlTemplate.contains("api.rainbow.ai", ignoreCase = true) ||
            source.metadataUrl?.contains("api.rainbow.ai", ignoreCase = true) == true
        if (isLegacyRainbow) {
            return resolveMesonetNexrad(
                layer = weatherSettings?.nexradLayer ?: MesonetNexradLayer.MRMS_L2_HSR,
                rawSiteCode = weatherSettings?.nexradSiteCode.orEmpty(),
                nowMs = nowMs,
                verifyTile = verifyTile,
            )
        }

        return resolveStandardSource(source, nowMs, forceRefresh)
    }

    private fun resolveStandardSource(
        source: WeatherSource,
        nowMs: Long,
        forceRefresh: Boolean,
    ): ResolvedWeatherTiles {
        val label = when {
            source.urlTemplate.contains("rainviewer.com", ignoreCase = true) ||
                source.metadataUrl?.contains("rainviewer.com", ignoreCase = true) == true -> "RainViewer (Global)"
            source.urlTemplate.contains("mesonet.agron.iastate.edu", ignoreCase = true) -> "IEM Mesonet NEXRAD"
            else -> "Custom Weather XYZ"
        }
        if (source.urlTemplate.isBlank()) {
            return ResolvedWeatherTiles(providerLabel = label, errorMessage = "Weather URL template is blank")
        }

        val safeMaxZoom = if (source.urlTemplate.contains("rainviewer.com", ignoreCase = true) ||
            source.metadataUrl?.contains("rainviewer.com", ignoreCase = true) == true
        ) {
            source.maxZoom.coerceIn(1, 7)
        } else {
            source.maxZoom.coerceIn(1, 14)
        }

        val metaUrl = source.metadataUrl?.takeIf { it.isNotBlank() }
        if (metaUrl == null || (!source.urlTemplate.contains("{ts}") && !source.urlTemplate.contains("{path}"))) {
            val isMesonet = source.urlTemplate.contains("mesonet.agron.iastate.edu", ignoreCase = true)
            val refreshSec = if (source.urlTemplate.contains("q2-hsr", ignoreCase = true)) 120L else 300L
            val bucket = nowMs / (refreshSec * 1_000L)
            val sep = if (source.urlTemplate.contains("?")) "&" else "?"
            val freshUrl = if (isMesonet) {
                "${source.urlTemplate}${sep}t=$bucket"
            } else {
                source.urlTemplate
            }
            return ResolvedWeatherTiles(
                tileUrl = freshUrl,
                maxZoom = safeMaxZoom,
                providerLabel = label,
                snapshotEpochSec = bucket * refreshSec,
                lastCheckedMs = nowMs,
            )
        }

        if (!forceRefresh && cachedRvMetaUrl == metaUrl && cachedRvResolvedUrl != null && (nowMs - cachedRvAtMs) < CACHE_TTL_MS) {
            return ResolvedWeatherTiles(
                tileUrl = cachedRvResolvedUrl,
                maxZoom = safeMaxZoom,
                providerLabel = label,
                lastCheckedMs = nowMs,
            )
        }

        val resolved = runCatching {
            val req = Request.Builder()
                .url(metaUrl)
                .header("User-Agent", "OpenRadar-Android/1.3")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                parseRainViewerLatestTileUrl(body, source.urlTemplate)
            }
        }.getOrNull()

        if (resolved != null) {
            cachedRvMetaUrl = metaUrl
            cachedRvResolvedUrl = resolved
            cachedRvAtMs = nowMs
            return ResolvedWeatherTiles(
                tileUrl = resolved,
                maxZoom = safeMaxZoom,
                providerLabel = label,
                lastCheckedMs = nowMs,
            )
        }

        return if (!forceRefresh && cachedRvMetaUrl == metaUrl && cachedRvResolvedUrl != null) {
            ResolvedWeatherTiles(
                tileUrl = cachedRvResolvedUrl,
                maxZoom = safeMaxZoom,
                providerLabel = label,
                lastCheckedMs = nowMs,
            )
        } else {
            ResolvedWeatherTiles(
                maxZoom = safeMaxZoom,
                providerLabel = label,
                lastCheckedMs = nowMs,
                errorMessage = "Weather radar metadata unavailable",
            )
        }
    }

    companion object {
        const val IEM_TILE_BASE_URL = "https://mesonet.agron.iastate.edu/cache/tile.py/1.0.0"
        const val IEM_NEXRAD_MRMS_HSR_URL = "$IEM_TILE_BASE_URL/q2-hsr-900913/{z}/{x}/{y}.png"
        const val IEM_NEXRAD_N0Q_URL = "$IEM_TILE_BASE_URL/nexrad-n0q-900913/{z}/{x}/{y}.png"
        const val IEM_MAX_ZOOM = 12

        const val RAINVIEWER_URL_TEMPLATE = "{host}{path}/256/{z}/{x}/{y}/2/1_1.png"
        const val RAINVIEWER_METADATA_URL = "https://api.rainviewer.com/public/weather-maps.json"

        private const val CACHE_TTL_MS = 5 * 60_000L
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * Normalizes a user-supplied US WSR-88D radar site code (e.g. `"KILN"` or `"iln"` -> `"ILN"`).
         * Returns `null` when blank or invalid so the resolver uses the seamless CONUS mosaic.
         */
        fun normalizeNexradSiteCode(raw: String?): String? {
            val clean = raw?.trim()?.uppercase(Locale.US).orEmpty()
            if (clean.isBlank()) return null
            val stripped = if (clean.length == 4 && clean.startsWith("K")) clean.substring(1) else clean
            return stripped.takeIf { it.length == 3 && it.all { ch -> ch in 'A'..'Z' || ch in '0'..'9' } }
        }

        fun buildMesonetTileUrl(
            layer: MesonetNexradLayer,
            siteCode: String? = null,
            bucket: Long? = null,
        ): String {
            val normalizedSite = normalizeNexradSiteCode(siteCode)
            val layerPath = if (normalizedSite != null) {
                "ridge::$normalizedSite-N0B-0"
            } else {
                layer.layerId
            }
            val base = "$IEM_TILE_BASE_URL/$layerPath/{z}/{x}/{y}.png"
            return if (bucket != null) "$base?t=$bucket" else base
        }

        fun parseRainViewerLatestTileUrl(metadataJson: String, urlTemplate: String): String? {
            val root = runCatching { json.parseToJsonElement(metadataJson).jsonObject }.getOrNull() ?: return null
            val host = root["host"]?.jsonPrimitive?.contentOrNull?.trimEnd('/') ?: "https://tilecache.rainviewer.com"
            val radar = root["radar"] as? JsonObject ?: return null
            val past = radar["past"]?.jsonArray ?: return null
            val latest = past.lastOrNull() as? JsonObject ?: return null
            val ts = latest["time"]?.jsonPrimitive?.contentOrNull ?: return null
            val path = latest["path"]?.jsonPrimitive?.contentOrNull

            return when {
                urlTemplate.contains("{path}") && !path.isNullOrBlank() ->
                    urlTemplate.replace("{host}", host).replace("{path}", path)
                urlTemplate.contains("/v2/radar/{ts}") && !path.isNullOrBlank() ->
                    urlTemplate.replace("{host}", host).replace("/v2/radar/{ts}", path)
                urlTemplate.contains("{ts}") ->
                    urlTemplate.replace("{host}", host).replace("{ts}", ts)
                else -> urlTemplate
            }
        }
    }
}

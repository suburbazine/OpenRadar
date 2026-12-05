package com.openradar.core.data.weather

import com.openradar.core.engine.manifest.WeatherSource
import com.openradar.core.engine.settings.RainbowWeatherLayer
import com.openradar.core.engine.settings.WeatherProviderMode
import com.openradar.core.engine.settings.WeatherSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class ResolvedWeatherTiles(
    val tileUrl: String? = null,
    val maxZoom: Int = 7,
    val providerLabel: String = "Weather",
    val snapshotEpochSec: Long? = null,
    val lastCheckedMs: Long = 0L,
    val errorMessage: String? = null,
) {
    val isReady: Boolean get() = !tileUrl.isNullOrBlank() && errorMessage == null
}

/**
 * Resolves live weather radar raster XYZ tile templates for:
 * - Rainbow.ai Weather Tiles API (`/tiles/v1/snapshot` + `precip`, `precip-global`, `radars`, `clouds`)
 * - RainViewer public radar frames (`weather-maps.json` -> `{host}{path}`)
 * - IEM NEXRAD US Doppler (`z12`)
 * - Any custom XYZ raster template from `OpenRadarManifest`
 */
class WeatherTileResolver(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build(),
    private val rainbowBaseUrl: String = DEFAULT_RAINBOW_BASE_URL,
) {
    private data class CachedSnapshot(
        val key: String,
        val snapshotSec: Long,
        val fetchedAtMs: Long,
    )

    @Volatile
    private var cachedRvMetaUrl: String? = null
    @Volatile
    private var cachedRvResolvedUrl: String? = null
    @Volatile
    private var cachedRvAtMs: Long = 0L

    @Volatile
    private var cachedRainbowSnapshot: CachedSnapshot? = null

    fun resolveTileUrl(source: WeatherSource?, nowMs: Long = System.currentTimeMillis()): String? =
        resolve(manifestSource = source, weatherSettings = null, nowMs = nowMs).tileUrl

    fun resolve(
        manifestSource: WeatherSource?,
        weatherSettings: WeatherSettings? = null,
        nowMs: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = false,
        verifyTile: Boolean = false,
    ): ResolvedWeatherTiles {
        val mode = weatherSettings?.provider ?: WeatherProviderMode.MANIFEST
        return when (mode) {
            WeatherProviderMode.RAINBOW_AI -> resolveRainbow(
                apiKey = weatherSettings?.rainbowApiKey.orEmpty(),
                layer = weatherSettings?.rainbowLayer ?: RainbowWeatherLayer.PRECIP,
                colorScheme = weatherSettings?.rainbowColorScheme ?: 2,
                forecastOffsetSec = (weatherSettings?.rainbowForecastMinutes ?: 0) * 60,
                customUrlTemplate = null,
                customMetaUrl = null,
                explicitMaxZoom = weatherSettings?.rainbowMaxZoom,
                nowMs = nowMs,
                forceRefresh = forceRefresh,
                verifyTile = verifyTile,
            )

            WeatherProviderMode.IEM_NEXRAD -> {
                val bucket5m = nowMs / 300_000L
                ResolvedWeatherTiles(
                    tileUrl = "$IEM_NEXRAD_URL?t=$bucket5m",
                    maxZoom = 12,
                    providerLabel = "IEM NEXRAD (US)",
                    snapshotEpochSec = bucket5m * 300L,
                    lastCheckedMs = nowMs,
                )
            }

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
    }

    private fun resolveManifestSource(
        source: WeatherSource?,
        weatherSettings: WeatherSettings?,
        nowMs: Long,
        forceRefresh: Boolean,
        verifyTile: Boolean,
    ): ResolvedWeatherTiles {
        if (source == null) {
            return ResolvedWeatherTiles(
                providerLabel = "Disabled",
                lastCheckedMs = nowMs,
                errorMessage = "No weather layer configured in manifest",
            )
        }

        val isRainbow = source.type.equals(TYPE_RAINBOW_AI, ignoreCase = true) ||
            source.urlTemplate.contains("api.rainbow.ai", ignoreCase = true) ||
            source.metadataUrl?.contains("api.rainbow.ai", ignoreCase = true) == true

        if (isRainbow) {
            val resolvedKey = source.apiKey?.trim()?.takeIf { it.isNotBlank() }
                ?: extractQueryToken(source.urlTemplate)
                ?: extractQueryToken(source.metadataUrl)
                ?: weatherSettings?.rainbowApiKey?.trim().orEmpty()
            val layer = RainbowWeatherLayer.fromApiName(
                source.layer ?: inferRainbowLayer(source.urlTemplate, source.metadataUrl),
            )
            val color = source.colorScheme ?: weatherSettings?.rainbowColorScheme ?: 2
            val forecastSec = source.forecastOffsetSec ?: ((weatherSettings?.rainbowForecastMinutes ?: 0) * 60)
            val maxZ = source.maxZoom.takeIf { it in 1..14 } ?: weatherSettings?.rainbowMaxZoom
            return resolveRainbow(
                apiKey = resolvedKey,
                layer = layer,
                colorScheme = color,
                forecastOffsetSec = forecastSec,
                customUrlTemplate = source.urlTemplate.takeIf { it.isNotBlank() },
                customMetaUrl = source.metadataUrl?.takeIf { it.isNotBlank() },
                explicitMaxZoom = maxZ,
                nowMs = nowMs,
                forceRefresh = forceRefresh,
                verifyTile = verifyTile,
            )
        }

        return resolveStandardSource(source, nowMs, forceRefresh)
    }

    private fun resolveRainbow(
        apiKey: String,
        layer: RainbowWeatherLayer,
        colorScheme: Int,
        forecastOffsetSec: Int,
        customUrlTemplate: String?,
        customMetaUrl: String?,
        explicitMaxZoom: Int?,
        nowMs: Long,
        forceRefresh: Boolean,
        verifyTile: Boolean,
    ): ResolvedWeatherTiles {
        val cleanKey = apiKey.trim()
        val targetMaxZoom = (explicitMaxZoom ?: layer.defaultMaxZoom).coerceIn(1, layer.defaultMaxZoom)
        val label = "Rainbow.ai · ${layer.apiName} (z$targetMaxZoom)"
        val hasInlineToken = customUrlTemplate?.contains("token=", ignoreCase = true) == true &&
            !customUrlTemplate.contains("{token}")

        if (cleanKey.isBlank() && !hasInlineToken) {
            return ResolvedWeatherTiles(
                maxZoom = targetMaxZoom,
                providerLabel = label,
                lastCheckedMs = nowMs,
                errorMessage = "Rainbow.ai API key required",
            )
        }

        val rawSnapshotBase = customMetaUrl ?: "${rainbowBaseUrl.trimEnd('/')}/tiles/v1/snapshot?layer=${layer.apiName}"
        val snapshotBase = if (rawSnapshotBase.contains("{token}")) {
            rawSnapshotBase.replace("{token}", urlEncode(cleanKey))
        } else {
            rawSnapshotBase
        }
        val snapshotRequestUrl = appendTokenIfNeeded(snapshotBase, cleanKey)
        val cacheKey = "${layer.apiName}|$snapshotBase|${cleanKey.hashCode()}"
        val cached = cachedRainbowSnapshot

        if (!forceRefresh && cached != null && cached.key == cacheKey && (nowMs - cached.fetchedAtMs) < RAINBOW_SNAPSHOT_CACHE_TTL_MS) {
            val url = buildRainbowTileUrl(
                snapshotSec = cached.snapshotSec,
                layer = layer,
                apiKey = cleanKey,
                colorScheme = colorScheme,
                forecastOffsetSec = forecastOffsetSec,
                baseUrl = rainbowBaseUrl,
                customTemplate = customUrlTemplate,
            )
            return ResolvedWeatherTiles(
                tileUrl = url,
                maxZoom = targetMaxZoom,
                providerLabel = label,
                snapshotEpochSec = cached.snapshotSec,
                lastCheckedMs = nowMs,
            )
        }

        val fetchOutcome = fetchRainbowSnapshot(snapshotRequestUrl)
        val snapshotSec = fetchOutcome.snapshotSec
        if (snapshotSec != null) {
            cachedRainbowSnapshot = CachedSnapshot(cacheKey, snapshotSec, nowMs)
            val url = buildRainbowTileUrl(
                snapshotSec = snapshotSec,
                layer = layer,
                apiKey = cleanKey,
                colorScheme = colorScheme,
                forecastOffsetSec = forecastOffsetSec,
                baseUrl = rainbowBaseUrl,
                customTemplate = customUrlTemplate,
            )
            // Optional 1-tile health probe on manual Save/Refresh to catch 429 quota exhaustion
            // (Rainbow /snapshot is free and returns 200 OK even after monthly tile quota is spent!)
            val tileErr = if (verifyTile) probeRainbowTile(url) else null
            return ResolvedWeatherTiles(
                tileUrl = if (tileErr == null) url else null,
                maxZoom = targetMaxZoom,
                providerLabel = label,
                snapshotEpochSec = snapshotSec,
                lastCheckedMs = nowMs,
                errorMessage = tileErr,
            )
        }

        // Preserve recent valid snapshot during brief tunnel/cell dropouts (unless user hit manual refresh)
        if (!forceRefresh && cached != null && cached.key == cacheKey && (nowMs - cached.fetchedAtMs) < STALE_FALLBACK_TTL_MS) {
            val url = buildRainbowTileUrl(
                snapshotSec = cached.snapshotSec,
                layer = layer,
                apiKey = cleanKey,
                colorScheme = colorScheme,
                forecastOffsetSec = forecastOffsetSec,
                baseUrl = rainbowBaseUrl,
                customTemplate = customUrlTemplate,
            )
            return ResolvedWeatherTiles(
                tileUrl = url,
                maxZoom = targetMaxZoom,
                providerLabel = label,
                snapshotEpochSec = cached.snapshotSec,
                lastCheckedMs = nowMs,
            )
        }

        return ResolvedWeatherTiles(
            maxZoom = targetMaxZoom,
            providerLabel = label,
            lastCheckedMs = nowMs,
            errorMessage = fetchOutcome.errorMessage ?: "Rainbow.ai snapshot failed",
        )
    }

    private fun probeRainbowTile(tileUrlTemplate: String): String? {
        val sampleUrl = tileUrlTemplate
            .replace("{z}", "0")
            .replace("{x}", "0")
            .replace("{y}", "0")
        return try {
            val req = Request.Builder()
                .url(sampleUrl)
                .header("User-Agent", "OpenRadar-Android/1.2")
                .build()
            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    in 200..299 -> null
                    401, 403 -> "Rainbow.ai rejected tile fetch (HTTP ${resp.code}) — verify Tiles API key"
                    429 -> "Rainbow.ai tile quota exceeded (HTTP 429) — monthly free allowance reached"
                    else -> "Rainbow.ai tile error (HTTP ${resp.code})"
                }
            }
        } catch (ex: Exception) {
            "Rainbow.ai tile probe failed: ${ex.message ?: ex.javaClass.simpleName}"
        }
    }

    private data class SnapshotFetchOutcome(
        val snapshotSec: Long? = null,
        val errorMessage: String? = null,
    )

    private fun fetchRainbowSnapshot(url: String): SnapshotFetchOutcome {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "OpenRadar-Android/1.1")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val msg = when (resp.code) {
                        401, 403 -> "Rainbow.ai rejected API key (HTTP ${resp.code})"
                        429 -> "Rainbow.ai quota/rate limit reached (HTTP 429)"
                        else -> "Rainbow.ai snapshot error (HTTP ${resp.code})"
                    }
                    return SnapshotFetchOutcome(errorMessage = msg)
                }
                val body = resp.body?.string().orEmpty()
                val snap = parseRainbowSnapshot(body)
                if (snap != null) {
                    SnapshotFetchOutcome(snapshotSec = snap)
                } else {
                    SnapshotFetchOutcome(errorMessage = "Invalid Rainbow.ai snapshot response")
                }
            }
        } catch (ex: Exception) {
            SnapshotFetchOutcome(errorMessage = "Rainbow.ai unreachable: ${ex.message ?: ex.javaClass.simpleName}")
        }
    }

    private fun resolveStandardSource(
        source: WeatherSource,
        nowMs: Long,
        forceRefresh: Boolean,
    ): ResolvedWeatherTiles {
        val label = when {
            source.urlTemplate.contains("rainviewer.com", ignoreCase = true) ||
                source.metadataUrl?.contains("rainviewer.com", ignoreCase = true) == true -> "RainViewer (Global)"
            source.urlTemplate.contains("mesonet.agron.iastate.edu", ignoreCase = true) -> "IEM NEXRAD (US)"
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
            val bucket5m = nowMs / 300_000L
            val sep = if (source.urlTemplate.contains("?")) "&" else "?"
            val freshUrl = if (source.urlTemplate.contains("mesonet.agron.iastate.edu", ignoreCase = true)) {
                "${source.urlTemplate}${sep}t=$bucket5m"
            } else {
                source.urlTemplate
            }
            return ResolvedWeatherTiles(
                tileUrl = freshUrl,
                maxZoom = safeMaxZoom,
                providerLabel = label,
                snapshotEpochSec = bucket5m * 300L,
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
                .header("User-Agent", "OpenRadar-Android/1.1")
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
        const val TYPE_RAINBOW_AI = "rainbow_ai"
        const val DEFAULT_RAINBOW_BASE_URL = "https://api.rainbow.ai"
        const val RAINVIEWER_URL_TEMPLATE = "{host}{path}/256/{z}/{x}/{y}/2/1_1.png"
        const val RAINVIEWER_METADATA_URL = "https://api.rainviewer.com/public/weather-maps.json"
        const val IEM_NEXRAD_URL = "https://mesonet.agron.iastate.edu/cache/tile.py/1.0.0/nexrad-n0q-900913/{z}/{x}/{y}.png"

        private const val CACHE_TTL_MS = 5 * 60_000L
        private const val RAINBOW_SNAPSHOT_CACHE_TTL_MS = 90_000L
        private const val STALE_FALLBACK_TTL_MS = 20 * 60_000L

        val RAINBOW_COLOR_PALETTES: List<Pair<Int, String>> = listOf(
            0 to "Rainbow",
            1 to "TWC",
            2 to "Dark Sky",
            3 to "Meteored",
            4 to "NEXRAD",
            5 to "RainViewer",
            6 to "Selex",
            7 to "Titan",
            8 to "Univ. Blue",
            9 to "RV TWC",
        )

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun clampRainbowForecastOffsetSec(rawSec: Int): Int {
            val clamped = rawSec.coerceIn(0, 14_400)
            return (clamped / 600) * 600
        }

        fun parseRainbowSnapshot(metadataJson: String): Long? {
            val root = runCatching { json.parseToJsonElement(metadataJson).jsonObject }.getOrNull() ?: return null
            val prim = root["snapshot"]?.jsonPrimitive ?: return null
            val value = prim.longOrNull ?: prim.contentOrNull?.toLongOrNull() ?: return null
            return value.takeIf { it > 0L }
        }

        fun buildRainbowTileUrl(
            snapshotSec: Long,
            layer: RainbowWeatherLayer,
            apiKey: String,
            colorScheme: Int = 2,
            forecastOffsetSec: Int = 0,
            baseUrl: String = DEFAULT_RAINBOW_BASE_URL,
            customTemplate: String? = null,
        ): String {
            val encodedToken = urlEncode(apiKey.trim())
            val clampedForecast = clampRainbowForecastOffsetSec(forecastOffsetSec)
            val clampedColor = colorScheme.coerceIn(0, 9)

            if (!customTemplate.isNullOrBlank() && customTemplate.contains("{snapshot}")) {
                val substituted = customTemplate
                    .replace("{snapshot}", snapshotSec.toString())
                    .replace("{forecast}", clampedForecast.toString())
                    .replace("{forecast_time}", clampedForecast.toString())
                    .replace("{color}", clampedColor.toString())
                    .replace("{token}", encodedToken)
                return appendTokenIfNeeded(substituted, apiKey.trim())
            }

            val root = baseUrl.trimEnd('/')
            return when (layer) {
                RainbowWeatherLayer.PRECIP ->
                    "$root/tiles/v1/precip/$snapshotSec/$clampedForecast/{z}/{x}/{y}?color=$clampedColor&token=$encodedToken"
                RainbowWeatherLayer.PRECIP_GLOBAL ->
                    "$root/tiles/v1/precip-global/$snapshotSec/$clampedForecast/{z}/{x}/{y}?color=$clampedColor&token=$encodedToken"
                RainbowWeatherLayer.RADARS ->
                    "$root/tiles/v1/radars/$snapshotSec/{z}/{x}/{y}?color=$clampedColor&token=$encodedToken"
                RainbowWeatherLayer.CLOUDS ->
                    "$root/tiles/v1/clouds/$snapshotSec/{z}/{x}/{y}?token=$encodedToken"
            }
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
                    // Auto-upgrade legacy RainViewer {ts} templates to the current hashed {path} format
                    urlTemplate.replace("{host}", host).replace("/v2/radar/{ts}", path)
                urlTemplate.contains("{ts}") ->
                    urlTemplate.replace("{host}", host).replace("{ts}", ts)
                else -> urlTemplate
            }
        }

        private fun appendTokenIfNeeded(url: String, apiKey: String): String {
            if (apiKey.isBlank() || url.contains("token=", ignoreCase = true)) return url
            val sep = if (url.contains('?')) '&' else '?'
            return "$url${sep}token=${urlEncode(apiKey)}"
        }

        private fun extractQueryToken(url: String?): String? {
            if (url.isNullOrBlank()) return null
            val match = Regex("""[?&]token=([^&]+)""", RegexOption.IGNORE_CASE).find(url) ?: return null
            val candidate = match.groupValues[1].trim()
            return candidate.takeIf { it.isNotBlank() && !it.startsWith("{") }
        }

        private fun inferRainbowLayer(urlTemplate: String?, metadataUrl: String?): String? {
            val combined = listOfNotNull(urlTemplate, metadataUrl).joinToString(" ")
            return when {
                combined.contains("precip-global", ignoreCase = true) -> RainbowWeatherLayer.PRECIP_GLOBAL.apiName
                combined.contains("/radars/", ignoreCase = true) || combined.contains("layer=radars", ignoreCase = true) ->
                    RainbowWeatherLayer.RADARS.apiName
                combined.contains("/clouds/", ignoreCase = true) || combined.contains("layer=clouds", ignoreCase = true) ->
                    RainbowWeatherLayer.CLOUDS.apiName
                else -> RainbowWeatherLayer.PRECIP.apiName
            }
        }

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}

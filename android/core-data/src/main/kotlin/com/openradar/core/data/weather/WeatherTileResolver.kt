package com.openradar.core.data.weather

import com.openradar.core.engine.manifest.WeatherSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Resolves live weather radar raster XYZ tile templates (e.g., RainViewer public radar frames
 * or any direct custom XYZ template specified in OpenRadarManifest).
 */
class WeatherTileResolver(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build(),
) {
    @Volatile
    private var cachedMetaUrl: String? = null
    @Volatile
    private var cachedResolvedUrl: String? = null
    @Volatile
    private var cachedAtMs: Long = 0L

    fun resolveTileUrl(source: WeatherSource?, nowMs: Long = System.currentTimeMillis()): String? {
        if (source == null || source.urlTemplate.isBlank()) return null
        val metaUrl = source.metadataUrl?.takeIf { it.isNotBlank() }
        if (metaUrl == null || (!source.urlTemplate.contains("{ts}") && !source.urlTemplate.contains("{path}"))) {
            return source.urlTemplate
        }

        if (cachedMetaUrl == metaUrl && cachedResolvedUrl != null && (nowMs - cachedAtMs) < 5 * 60_000L) {
            return cachedResolvedUrl
        }

        val resolved = runCatching {
            val req = Request.Builder()
                .url(metaUrl)
                .header("User-Agent", "OpenRadar-Android/1.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                parseRainViewerLatestTileUrl(body, source.urlTemplate)
            }
        }.getOrNull()

        if (resolved != null) {
            cachedMetaUrl = metaUrl
            cachedResolvedUrl = resolved
            cachedAtMs = nowMs
        }
        return resolved ?: cachedResolvedUrl
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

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
    }
}

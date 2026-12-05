package com.openradar.core.data

import android.content.Context
import com.openradar.core.engine.manifest.ManifestCodec
import com.openradar.core.engine.manifest.OpenRadarManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

data class ManifestLoadState(
    val manifest: OpenRadarManifest = OpenRadarManifest.defaultOpen(),
    val sourceUrl: String? = null,
    val statusMessage: String = "Using open defaults",
    val isLoading: Boolean = false,
    val lastError: String? = null,
)

/**
 * Loads, validates, caches, and persists OpenRadar Drop-In Data Source Manifests (v1)
 * from remote HTTPS URLs (e.g., WHM/cPanel dedicated server), local file:// paths, or raw JSON.
 */
class ManifestRepository(
    context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build(),
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(loadCachedOrDefault())
    val state: StateFlow<ManifestLoadState> = _state.asStateFlow()

    private fun loadCachedOrDefault(): ManifestLoadState {
        val savedUrl = prefs.getString(KEY_MANIFEST_URL, null)?.takeIf { it.isNotBlank() }
        val savedJson = prefs.getString(KEY_MANIFEST_JSON, null)
        if (!savedJson.isNullOrBlank()) {
            val parsed = ManifestCodec.parse(savedJson).getOrNull()
            if (parsed != null) {
                val merged = ManifestCodec.mergeWithDefaults(parsed)
                return ManifestLoadState(
                    manifest = merged,
                    sourceUrl = savedUrl,
                    statusMessage = "Loaded cached: ${merged.name}",
                )
            }
        }
        return ManifestLoadState(
            manifest = OpenRadarManifest.defaultOpen(),
            sourceUrl = savedUrl,
            statusMessage = "Open defaults active",
        )
    }

    suspend fun loadFromUrl(url: String): Result<OpenRadarManifest> {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            resetToDefaults()
            return Result.success(OpenRadarManifest.defaultOpen())
        }

        _state.value = _state.value.copy(isLoading = true, lastError = null, statusMessage = "Fetching manifest...")

        val fetchResult = withContext(Dispatchers.IO) {
            runCatching {
                val rawJson = if (trimmed.startsWith("file://", ignoreCase = true)) {
                    val path = trimmed.removePrefix("file://")
                    File(path).readText(Charsets.UTF_8)
                } else {
                    val req = Request.Builder()
                        .url(trimmed)
                        .header("Accept", "application/json")
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            error("HTTP ${resp.code} fetching manifest")
                        }
                        resp.body?.string() ?: error("Empty manifest response")
                    }
                }
                val parsed = ManifestCodec.parse(rawJson).getOrThrow()
                val merged = ManifestCodec.mergeWithDefaults(parsed)
                merged to rawJson
            }
        }

        return fetchResult.fold(
            onSuccess = { (merged, rawJson) ->
                prefs.edit()
                    .putString(KEY_MANIFEST_URL, trimmed)
                    .putString(KEY_MANIFEST_JSON, rawJson)
                    .commit()
                _state.value = ManifestLoadState(
                    manifest = merged,
                    sourceUrl = trimmed,
                    statusMessage = "Active: ${merged.name}",
                    isLoading = false,
                    lastError = null,
                )
                Result.success(merged)
            },
            onFailure = { err ->
                _state.value = _state.value.copy(
                    isLoading = false,
                    lastError = err.message ?: "Manifest load failed",
                    statusMessage = "Failed — keeping ${_state.value.manifest.name}",
                )
                Result.failure(err)
            },
        )
    }

    fun applyRawJson(rawJson: String, labelUrl: String? = "custom://inline"): Result<OpenRadarManifest> {
        val res = ManifestCodec.parse(rawJson).map { ManifestCodec.mergeWithDefaults(it) }
        res.onSuccess { merged ->
            prefs.edit()
                .putString(KEY_MANIFEST_URL, labelUrl)
                .putString(KEY_MANIFEST_JSON, rawJson)
                .commit()
            _state.value = ManifestLoadState(
                manifest = merged,
                sourceUrl = labelUrl,
                statusMessage = "Active: ${merged.name}",
                isLoading = false,
                lastError = null,
            )
        }.onFailure { err ->
            _state.value = _state.value.copy(lastError = err.message ?: "Invalid JSON")
        }
        return res
    }

    fun resetToDefaults() {
        prefs.edit()
            .remove(KEY_MANIFEST_URL)
            .remove(KEY_MANIFEST_JSON)
            .commit()
        val def = OpenRadarManifest.defaultOpen()
        _state.value = ManifestLoadState(
            manifest = def,
            sourceUrl = null,
            statusMessage = "Open defaults active",
            isLoading = false,
            lastError = null,
        )
    }

    companion object {
        private const val PREFS_NAME = "openradar_manifest_store"
        private const val KEY_MANIFEST_URL = "manifest_url"
        private const val KEY_MANIFEST_JSON = "manifest_json"
    }
}

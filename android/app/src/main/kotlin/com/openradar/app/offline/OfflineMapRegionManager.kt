package com.openradar.app.offline

import android.content.Context
import com.openradar.core.data.offline.OfflineRegionPackMeta
import com.openradar.core.data.offline.OfflineRegionPackStore
import com.openradar.core.engine.model.GeoPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.offline.OfflineRegion
import org.maplibre.android.offline.OfflineRegionError
import org.maplibre.android.offline.OfflineRegionStatus
import org.maplibre.android.offline.OfflineTilePyramidRegionDefinition
import org.maplibre.android.storage.FileSource
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

data class OfflineDownloadProgress(
    val active: Boolean = false,
    val regionName: String = "",
    val stageLabel: String = "",
    val fraction: Float = 0f,
    val completedTiles: Long = 0L,
    val totalTiles: Long = 0L,
    val downloadedBytes: Long = 0L,
    val errorMessage: String? = null,
    val finishedMessage: String? = null,
)

/**
 * Coordinates native MapLibre 13.8.0 vector tile preloading (`OfflineManager`) alongside
 * OpenRadar's local road/PSL/stop-sign/rally pack store (`OfflineRegionPackStore`) so maps,
 * 3D buildings, Posted Speed Limits, and Rally Co-Pilot work seamlessly with ZERO internet.
 */
class OfflineMapRegionManager(
    context: Context,
    val packStore: OfflineRegionPackStore,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _regions = MutableStateFlow(packStore.listRegions())
    val regions: StateFlow<List<OfflineRegionPackMeta>> = _regions.asStateFlow()

    private val _progress = MutableStateFlow(OfflineDownloadProgress())
    val progress: StateFlow<OfflineDownloadProgress> = _progress.asStateFlow()

    @Volatile
    private var activeOfflineRegion: OfflineRegion? = null

    fun refreshList() {
        _regions.value = packStore.listRegions()
    }

    fun preloadRegion(
        name: String,
        center: GeoPoint,
        radiusMiles: Double,
        maxZoom: Int,
        includeRallyAndPslPack: Boolean,
        styleUri: String,
    ) {
        if (_progress.value.active) return
        if (!center.isValid()) {
            _progress.value = OfflineDownloadProgress(errorMessage = "Valid GPS position or custom coordinates required")
            return
        }

        val cleanName = name.trim().ifBlank { "Offline Region" }
        val clampedRadius = radiusMiles.coerceIn(3.0, 50.0)
        // OpenFreeMap native tiles peak at z14 (MapLibre GPU-overzooms z15+). Auto-cap huge radii to stay within tile limits.
        val effectiveMaxZoom = clampSafeMaxZoom(center, clampedRadius, maxZoom)
        val regionId = UUID.randomUUID().toString().take(8)
        val bounds = OfflineRegionPackStore.computeBoundingBox(center, clampedRadius)
        val primaryStyleUrl = resolveOfflineStyleUrl(styleUri)

        startMapLibreDownload(
            regionId = regionId,
            cleanName = cleanName,
            center = center,
            clampedRadius = clampedRadius,
            bounds = bounds,
            effectiveMaxZoom = effectiveMaxZoom,
            includeRallyAndPslPack = includeRallyAndPslPack,
            resolvedStyleUrl = primaryStyleUrl,
            allowFallbackStyle = primaryStyleUrl == DEFAULT_OFFLINE_HTTPS_STYLE_URL,
        )
    }

    private fun startMapLibreDownload(
        regionId: String,
        cleanName: String,
        center: GeoPoint,
        clampedRadius: Double,
        bounds: OfflineRegionPackStore.Companion.GeoBounds,
        effectiveMaxZoom: Int,
        includeRallyAndPslPack: Boolean,
        resolvedStyleUrl: String,
        allowFallbackStyle: Boolean,
    ) {
        _progress.value = OfflineDownloadProgress(
            active = true,
            regionName = cleanName,
            stageLabel = "Connecting to tile server (z8–z$effectiveMaxZoom)...",
            fraction = 0.02f,
        )

        scope.launch(Dispatchers.Main) {
            runCatching {
                MapLibre.getInstance(appContext)
                FileSource.getInstance(appContext).activate()
                val manager = OfflineManager.getInstance(appContext)
                manager.setOfflineMapboxTileCountLimit(250_000L)

                val latLngBounds = LatLngBounds.Builder()
                    .include(LatLng(bounds.maxLat, bounds.maxLon))
                    .include(LatLng(bounds.minLat, bounds.minLon))
                    .build()

                // Explicitly set includeIdeographs = false to avoid stalling on 200+ CJK glyph files
                val definition = OfflineTilePyramidRegionDefinition(
                    resolvedStyleUrl,
                    latLngBounds,
                    8.0,
                    effectiveMaxZoom.toDouble(),
                    appContext.resources.displayMetrics.density.coerceIn(1f, 2f),
                    false,
                )
                val metadataBytes = "$regionId|$cleanName".toByteArray(Charsets.UTF_8)

                manager.createOfflineRegion(
                    definition,
                    metadataBytes,
                    object : OfflineManager.CreateOfflineRegionCallback {
                        override fun onCreate(offlineRegion: OfflineRegion) {
                            activeOfflineRegion = offlineRegion
                            var fatalErrors = 0
                            var completedHandled = false

                            offlineRegion.setObserver(object : OfflineRegion.OfflineRegionObserver {
                                override fun onStatusChanged(status: OfflineRegionStatus) {
                                    if (completedHandled) return
                                    val req = status.requiredResourceCount.coerceAtLeast(1L)
                                    val rawFrac = if (status.isRequiredResourceCountPrecise) {
                                        (status.completedResourceCount.toFloat() / req.toFloat()).coerceIn(0.02f, 1f)
                                    } else {
                                        0.05f
                                    }
                                    val mappedFrac = if (includeRallyAndPslPack) rawFrac * 0.78f else rawFrac
                                    val totalText = if (status.isRequiredResourceCountPrecise) "/$req" else ""

                                    _progress.value = OfflineDownloadProgress(
                                        active = true,
                                        regionName = cleanName,
                                        stageLabel = "Map tiles: ${status.completedTileCount} · Res ${status.completedResourceCount}$totalText (${formatBytes(status.completedResourceSize)})",
                                        fraction = mappedFrac,
                                        completedTiles = status.completedTileCount,
                                        totalTiles = status.requiredResourceCount,
                                        downloadedBytes = status.completedResourceSize,
                                    )

                                    if (status.isComplete) {
                                        completedHandled = true
                                        offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                        offlineRegion.setObserver(null)
                                        activeOfflineRegion = null
                                        finalizeAfterMapTiles(
                                            regionId = regionId,
                                            name = cleanName,
                                            center = center,
                                            radiusMiles = clampedRadius,
                                            bounds = bounds,
                                            maxZoom = effectiveMaxZoom,
                                            mapRegionId = offlineRegion.id,
                                            mapTiles = status.completedTileCount,
                                            mapBytes = status.completedResourceSize,
                                            includeRallyAndPslPack = includeRallyAndPslPack,
                                        )
                                    }
                                }

                                override fun onError(error: OfflineRegionError) {
                                    if (completedHandled) return
                                    val isTransient = error.reason == OfflineRegionError.REASON_CONNECTION
                                    fatalErrors++
                                    if (!isTransient || fatalErrors >= 4) {
                                        completedHandled = true
                                        offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                        offlineRegion.setObserver(null)
                                        activeOfflineRegion = null
                                        offlineRegion.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                                            override fun onDelete() = Unit
                                            override fun onError(error: String) = Unit
                                        })
                                        if (allowFallbackStyle) {
                                            startMapLibreDownload(
                                                regionId = regionId,
                                                cleanName = cleanName,
                                                center = center,
                                                clampedRadius = clampedRadius,
                                                bounds = bounds,
                                                effectiveMaxZoom = effectiveMaxZoom,
                                                includeRallyAndPslPack = includeRallyAndPslPack,
                                                resolvedStyleUrl = FALLBACK_OFFLINE_HTTPS_STYLE_URL,
                                                allowFallbackStyle = false,
                                            )
                                        } else {
                                            _progress.value = OfflineDownloadProgress(
                                                errorMessage = "Map tile download failed (${error.reason}): ${error.message}",
                                            )
                                        }
                                    } else {
                                        _progress.value = _progress.value.copy(
                                            stageLabel = "Retrying connection (${error.message})...",
                                        )
                                    }
                                }

                                override fun mapboxTileCountLimitExceeded(limit: Long) {
                                    completedHandled = true
                                    offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                    offlineRegion.setObserver(null)
                                    activeOfflineRegion = null
                                    _progress.value = OfflineDownloadProgress(
                                        errorMessage = "Tile limit exceeded ($limit tiles). Try a smaller radius or z8–z13.",
                                    )
                                }
                            })
                            offlineRegion.setDownloadState(OfflineRegion.STATE_ACTIVE)
                        }

                        override fun onError(error: String) {
                            _progress.value = OfflineDownloadProgress(
                                errorMessage = "Offline map init failed: $error",
                            )
                        }
                    },
                )
            }.onFailure { err ->
                _progress.value = OfflineDownloadProgress(
                    errorMessage = "Offline map error: ${err.message ?: err.javaClass.simpleName}",
                )
            }
        }
    }

    fun cancelActiveDownload() {
        val reg = activeOfflineRegion
        activeOfflineRegion = null
        if (reg != null) {
            scope.launch(Dispatchers.Main) {
                runCatching {
                    reg.setDownloadState(OfflineRegion.STATE_INACTIVE)
                    reg.setObserver(null)
                    reg.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                        override fun onDelete() = Unit
                        override fun onError(error: String) = Unit
                    })
                }
            }
        }
        _progress.value = OfflineDownloadProgress(finishedMessage = "Download cancelled")
    }

    fun retryRoadPack(regionId: String) {
        if (_progress.value.active) return
        val existing = _regions.value.firstOrNull { it.id == regionId } ?: return
        scope.launch(Dispatchers.IO) {
            _progress.value = OfflineDownloadProgress(
                active = true,
                regionName = existing.name,
                stageLabel = "Connecting to Overpass mirror for \"${existing.name}\"...",
                fraction = 0.20f,
                completedTiles = existing.mapTileCount,
                totalTiles = existing.mapTileCount,
                downloadedBytes = existing.mapSizeBytes,
            )
            val res = packStore.downloadRoadAndRallyPack(
                regionId = existing.id,
                regionName = existing.name,
                center = GeoPoint(existing.centerLat, existing.centerLon),
                radiusMiles = existing.radiusMiles,
                onStatus = { statusText ->
                    _progress.value = _progress.value.copy(
                        stageLabel = statusText,
                        fraction = (_progress.value.fraction + 0.12f).coerceAtMost(0.88f),
                    )
                },
            )
            res.onSuccess { pack ->
                val rallyBytes = packStore.packFileSize(existing.id)
                val updated = existing.copy(
                    hasRallyPack = true,
                    roadCount = pack.roads.size,
                    signCount = pack.signs.size,
                    rallyPackBytes = rallyBytes,
                )
                packStore.upsertMeta(updated)
                _regions.value = packStore.listRegions()
                _progress.value = OfflineDownloadProgress(
                    active = false,
                    regionName = existing.name,
                    fraction = 1f,
                    completedTiles = existing.mapTileCount,
                    totalTiles = existing.mapTileCount,
                    downloadedBytes = existing.mapSizeBytes + rallyBytes,
                    finishedMessage = "Updated \"${existing.name}\" (${pack.roads.size} roads, ${pack.signs.size} signs/stops)",
                )
            }.onFailure { err ->
                _progress.value = OfflineDownloadProgress(
                    active = false,
                    regionName = existing.name,
                    errorMessage = "Road pack download failed: ${err.message ?: err.javaClass.simpleName}",
                )
            }
        }
    }

    fun deleteRegion(regionId: String) {
        val target = _regions.value.firstOrNull { it.id == regionId }
        val mlId = target?.mapLibreRegionId
        scope.launch(Dispatchers.IO) {
            packStore.deleteRegion(regionId)
            _regions.value = packStore.listRegions()
        }
        if (mlId != null) {
            scope.launch(Dispatchers.Main) {
                runCatching {
                    MapLibre.getInstance(appContext)
                    OfflineManager.getInstance(appContext).getOfflineRegion(
                        mlId,
                        object : OfflineManager.GetOfflineRegionCallback {
                            override fun onRegion(offlineRegion: OfflineRegion) {
                                offlineRegion.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                                    override fun onDelete() = Unit
                                    override fun onError(error: String) = Unit
                                })
                            }

                            override fun onRegionNotFound() = Unit
                            override fun onError(error: String) = Unit
                        },
                    )
                }
            }
        }
    }

    private fun finalizeAfterMapTiles(
        regionId: String,
        name: String,
        center: GeoPoint,
        radiusMiles: Double,
        bounds: OfflineRegionPackStore.Companion.GeoBounds,
        maxZoom: Int,
        mapRegionId: Long,
        mapTiles: Long,
        mapBytes: Long,
        includeRallyAndPslPack: Boolean,
    ) {
        scope.launch(Dispatchers.IO) {
            var hasRally = false
            var roadCount = 0
            var signCount = 0
            var rallyBytes = 0L
            var note: String? = null

            if (includeRallyAndPslPack) {
                _progress.value = OfflineDownloadProgress(
                    active = true,
                    regionName = name,
                    stageLabel = "Downloading offline roads, speed limits & stop signs...",
                    fraction = 0.84f,
                    completedTiles = mapTiles,
                    totalTiles = mapTiles,
                    downloadedBytes = mapBytes,
                )
                val res = packStore.downloadRoadAndRallyPack(
                    regionId = regionId,
                    regionName = name,
                    center = center,
                    radiusMiles = radiusMiles,
                    onStatus = { statusText ->
                        _progress.value = _progress.value.copy(stageLabel = statusText)
                    },
                )
                res.onSuccess { pack ->
                    hasRally = true
                    roadCount = pack.roads.size
                    signCount = pack.signs.size
                    rallyBytes = packStore.packFileSize(regionId)
                }.onFailure { err ->
                    note = "Map tiles saved (road pack skipped: ${err.message})"
                }
            }

            val meta = OfflineRegionPackMeta(
                id = regionId,
                name = name,
                centerLat = center.lat,
                centerLon = center.lon,
                radiusMiles = radiusMiles,
                minLat = bounds.minLat,
                maxLat = bounds.maxLat,
                minLon = bounds.minLon,
                maxLon = bounds.maxLon,
                minZoom = 8,
                maxZoom = maxZoom,
                mapLibreRegionId = mapRegionId,
                mapTileCount = mapTiles,
                mapSizeBytes = mapBytes,
                hasRallyPack = hasRally,
                roadCount = roadCount,
                signCount = signCount,
                rallyPackBytes = rallyBytes,
            )
            packStore.upsertMeta(meta)
            _regions.value = packStore.listRegions()

            _progress.value = OfflineDownloadProgress(
                active = false,
                regionName = name,
                fraction = 1f,
                completedTiles = mapTiles,
                totalTiles = mapTiles,
                downloadedBytes = mapBytes + rallyBytes,
                finishedMessage = note ?: "Preloaded \"$name\" (${formatBytes(mapBytes + rallyBytes)}, $mapTiles tiles, $roadCount roads, $signCount signs)",
            )
        }
    }

    companion object {
        /**
         * Minimal HTTPS style hosted on OpenRadar GitHub Pages referencing the exact OpenFreeMap
         * vector source (`https://tiles.openfreemap.org/planet`) and `Noto Sans Bold` glyphs used by
         * both built-in `asset://` Day & Night styles (MapLibre Native OfflineDownload requires HTTP/HTTPS).
         */
        const val DEFAULT_OFFLINE_HTTPS_STYLE_URL =
            "https://suburbazine.github.io/OpenRadar/styles/openradar_offline_base.json"
        const val FALLBACK_OFFLINE_HTTPS_STYLE_URL =
            "https://tiles.openfreemap.org/styles/positron"
        const val OPENFREEMAP_MAX_NATIVE_ZOOM = 14
        const val OPENFREEMAP_SAFE_TILE_CAP = 2_800L

        fun resolveOfflineStyleUrl(styleUri: String?): String {
            val cleaned = styleUri?.trim().orEmpty()
            return if (cleaned.startsWith("https://", ignoreCase = true) || cleaned.startsWith("http://", ignoreCase = true)) {
                cleaned
            } else {
                DEFAULT_OFFLINE_HTTPS_STYLE_URL
            }
        }

        /**
         * Estimates total vector tiles across z=[minZoom..maxZoom] for a region bounding box.
         */
        fun estimateTileCount(center: GeoPoint, radiusMiles: Double, minZoom: Int = 8, maxZoom: Int = 14): Long {
            val b = OfflineRegionPackStore.computeBoundingBox(center, radiusMiles)
            var total = 0L
            for (z in minZoom..maxZoom) {
                val (xMin, yMin) = latLonToTile(b.maxLat, b.minLon, z)
                val (xMax, yMax) = latLonToTile(b.minLat, b.maxLon, z)
                val w = (xMax - xMin + 1).coerceAtLeast(1).toLong()
                val h = (yMax - yMin + 1).coerceAtLeast(1).toLong()
                total += w * h
            }
            return total
        }

        /**
         * Caps maxZoom to OpenFreeMap's native z14 ceiling and ensures large radii stay safely
         * within OpenFreeMap's polite offline tile limit (< 3,000 tiles per region).
         */
        fun clampSafeMaxZoom(center: GeoPoint, radiusMiles: Double, requestedMaxZoom: Int): Int {
            var z = requestedMaxZoom.coerceIn(10, OPENFREEMAP_MAX_NATIVE_ZOOM)
            while (z > 11 && estimateTileCount(center, radiusMiles, 8, z) > OPENFREEMAP_SAFE_TILE_CAP) {
                z--
            }
            return z
        }

        private fun latLonToTile(lat: Double, lon: Double, z: Int): Pair<Int, Int> {
            val n = 1 shl z
            val clampedLat = lat.coerceIn(-85.0511, 85.0511)
            val x = floor(((lon + 180.0) / 360.0) * n).toInt().coerceIn(0, n - 1)
            val latRad = clampedLat * PI / 180.0
            val y = floor((1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n).toInt().coerceIn(0, n - 1)
            return x to y
        }

        fun formatBytes(bytes: Long): String {
            val kb = bytes / 1024.0
            val mb = kb / 1024.0
            return when {
                mb >= 10.0 -> String.format(Locale.US, "%.1f MB", mb)
                mb >= 1.0 -> String.format(Locale.US, "%.2f MB", mb)
                else -> "${kb.toLong().coerceAtLeast(1)} KB"
            }
        }
    }
}

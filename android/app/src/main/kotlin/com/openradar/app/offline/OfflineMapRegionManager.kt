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
import java.util.UUID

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
        val clampedMaxZoom = maxZoom.coerceIn(11, 15)
        val regionId = UUID.randomUUID().toString().take(8)
        val bounds = OfflineRegionPackStore.computeBoundingBox(center, clampedRadius)

        _progress.value = OfflineDownloadProgress(
            active = true,
            regionName = cleanName,
            stageLabel = "Preparing MapLibre vector tiles...",
            fraction = 0.02f,
        )

        scope.launch(Dispatchers.Main) {
            runCatching {
                MapLibre.getInstance(appContext)
                val manager = OfflineManager.getInstance(appContext)
                manager.setOfflineMapboxTileCountLimit(250_000L)

                val latLngBounds = LatLngBounds.Builder()
                    .include(LatLng(bounds.maxLat, bounds.maxLon))
                    .include(LatLng(bounds.minLat, bounds.minLon))
                    .build()

                val definition = OfflineTilePyramidRegionDefinition(
                    styleUri,
                    latLngBounds,
                    8.0,
                    clampedMaxZoom.toDouble(),
                    appContext.resources.displayMetrics.density.coerceIn(1f, 2f),
                )
                val metadataBytes = "$regionId|$cleanName".toByteArray(Charsets.UTF_8)

                manager.createOfflineRegion(
                    definition,
                    metadataBytes,
                    object : OfflineManager.CreateOfflineRegionCallback {
                        override fun onCreate(offlineRegion: OfflineRegion) {
                            activeOfflineRegion = offlineRegion
                            offlineRegion.setObserver(object : OfflineRegion.OfflineRegionObserver {
                                override fun onStatusChanged(status: OfflineRegionStatus) {
                                    val req = status.requiredResourceCount.coerceAtLeast(1L)
                                    val rawFrac = (status.completedResourceCount.toFloat() / req.toFloat()).coerceIn(0f, 1f)
                                    val mappedFrac = if (includeRallyAndPslPack) rawFrac * 0.78f else rawFrac

                                    _progress.value = OfflineDownloadProgress(
                                        active = true,
                                        regionName = cleanName,
                                        stageLabel = "Map tiles: ${status.completedTileCount} (${formatBytes(status.completedResourceSize)})",
                                        fraction = mappedFrac,
                                        completedTiles = status.completedTileCount,
                                        totalTiles = status.requiredResourceCount,
                                        downloadedBytes = status.completedResourceSize,
                                    )

                                    if (status.isComplete) {
                                        offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                        offlineRegion.setObserver(null)
                                        activeOfflineRegion = null
                                        finalizeAfterMapTiles(
                                            regionId = regionId,
                                            name = cleanName,
                                            center = center,
                                            radiusMiles = clampedRadius,
                                            bounds = bounds,
                                            maxZoom = clampedMaxZoom,
                                            mapRegionId = offlineRegion.id,
                                            mapTiles = status.completedTileCount,
                                            mapBytes = status.completedResourceSize,
                                            includeRallyAndPslPack = includeRallyAndPslPack,
                                        )
                                    }
                                }

                                override fun onError(error: OfflineRegionError) {
                                    // Non-fatal tile retries can emit transient errors; only abort if inactive
                                    if (error.reason == OfflineRegionError.REASON_CONNECTION) {
                                        _progress.value = _progress.value.copy(
                                            stageLabel = "Retrying tile connection (${error.message})...",
                                        )
                                    }
                                }

                                override fun mapboxTileCountLimitExceeded(limit: Long) {
                                    offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                    offlineRegion.setObserver(null)
                                    activeOfflineRegion = null
                                    _progress.value = OfflineDownloadProgress(
                                        errorMessage = "Tile limit exceeded ($limit tiles). Try a smaller radius or max zoom z14.",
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
                val res = packStore.downloadRoadAndRallyPack(regionId, name, center, radiusMiles)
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
                finishedMessage = note ?: "Preloaded \"$name\" (${formatBytes(mapBytes + rallyBytes)}, $roadCount roads, $signCount signs)",
            )
        }
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            val kb = bytes / 1024.0
            val mb = kb / 1024.0
            return when {
                mb >= 10.0 -> String.format(java.util.Locale.US, "%.1f MB", mb)
                mb >= 1.0 -> String.format(java.util.Locale.US, "%.2f MB", mb)
                else -> "${kb.toLong().coerceAtLeast(1)} KB"
            }
        }
    }
}

package com.openradar.core.data.rally

import com.openradar.core.data.offline.OfflineRegionPackStore
import com.openradar.core.data.overpass.OverpassClient
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.rally.RallyRoadSegment
import com.openradar.core.engine.rally.RallyRoadSign
import okhttp3.OkHttpClient
import java.util.Locale

data class RallyCorridorData(
    val sourceLabel: String,
    val segments: List<RallyRoadSegment>,
    val signs: List<RallyRoadSign>,
)

/**
 * Offline-first Rally Co-Pilot road & traffic sign corridor provider.
 *
 * 1. First queries [OfflineRegionPackStore] (0 ms, works with ZERO internet!).
 * 2. When outside a preloaded offline region, politely fetches and caches a 1.5 km
 *    live OSM Overpass corridor around the driver (refreshed only every ~800 m or 45 s).
 */
class RallyCorridorProvider(
    private val offlineStore: OfflineRegionPackStore? = null,
    private val overpassClient: OverpassClient = OverpassClient(),
) {
    constructor(
        offlineStore: OfflineRegionPackStore?,
        client: OkHttpClient,
    ) : this(offlineStore, OverpassClient(baseClient = client))
    @Volatile
    private var lastLivePos: GeoPoint? = null
    @Volatile
    private var lastLiveFetchMs: Long = 0L
    @Volatile
    private var lastFailureMs: Long = 0L
    @Volatile
    private var cachedLive: RallyCorridorData? = null

    fun fetchCorridor(
        pos: GeoPoint,
        nowMs: Long = System.currentTimeMillis(),
        forceRefresh: Boolean = false,
    ): RallyCorridorData {
        if (!pos.isValid()) return RallyCorridorData("Waiting GPS", emptyList(), emptyList())

        // 1. Offline-first preloaded regional pack (0 ms, works with zero internet)
        offlineStore?.queryCorridor(pos, radiusMeters = 1_500.0)?.let { (regionName, roads, signs) ->
            if (roads.isNotEmpty()) {
                return RallyCorridorData(
                    sourceLabel = "Offline · $regionName",
                    segments = roads,
                    signs = signs,
                )
            }
        }

        // 2. Live Overpass corridor cache (polite 800 m / 45 s throttle, plus 20 s retry backoff on outage)
        val prev = lastLivePos
        val movedEnough = prev == null || prev.distanceMetersTo(pos) >= 800.0
        val expired = (nowMs - lastLiveFetchMs) >= 45_000L
        if (!forceRefresh && !movedEnough && !expired && cachedLive != null) {
            return cachedLive!!
        }
        if (!forceRefresh && cachedLive == null && lastFailureMs > 0L && (nowMs - lastFailureMs) < FAILURE_RETRY_MS) {
            return RallyCorridorData("Offline (No Pack)", emptyList(), emptyList())
        }

        lastLivePos = pos
        lastLiveFetchMs = nowMs

        val fetched = runCatching {
            val query = String.format(
                Locale.US,
                """
                [out:json][timeout:12];
                (
                  way(around:1500,%.5f,%.5f)["highway"~"motorway|trunk|primary|secondary|tertiary|unclassified|residential"];
                  node(around:1500,%.5f,%.5f)["highway"~"stop|give_way|traffic_signals"];
                  node(around:1500,%.5f,%.5f)["railway"="level_crossing"];
                );
                out tags geom qt;
                """.trimIndent(),
                pos.lat, pos.lon,
                pos.lat, pos.lon,
                pos.lat, pos.lon,
            )
            val result = overpassClient.query(
                overpassQl = query,
                anchor = pos,
                connectTimeoutSec = 7,
                readTimeoutSec = 15,
            ).getOrNull() ?: return@runCatching null
            val (roads, signs) = OfflineRegionPackStore.parseOverpassCorridorDto(result.response)
            RallyCorridorData("Live OSM Corridor", roads, signs)
        }.getOrNull()

        if (fetched != null) {
            cachedLive = fetched
            lastFailureMs = 0L
        } else {
            lastFailureMs = nowMs
        }
        return cachedLive ?: RallyCorridorData("Offline (No Pack)", emptyList(), emptyList())
    }

    companion object {
        private const val FAILURE_RETRY_MS = 20_000L
    }
}

package com.openradar.core.data.rally

import com.openradar.core.data.offline.OfflineRegionPackStore
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.rally.RallyRoadSegment
import com.openradar.core.engine.rally.RallyRoadSign
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.TimeUnit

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
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build(),
) {
    @Volatile
    private var lastLivePos: GeoPoint? = null
    @Volatile
    private var lastLiveFetchMs: Long = 0L
    @Volatile
    private var cachedLive: RallyCorridorData? = null

    fun fetchCorridor(
        pos: GeoPoint,
        nowMs: Long = System.currentTimeMillis(),
    ): RallyCorridorData {
        if (!pos.isValid()) return RallyCorridorData("Waiting GPS", emptyList(), emptyList())

        // 1. Offline-first preloaded regional pack
        offlineStore?.queryCorridor(pos, radiusMeters = 1_500.0)?.let { (regionName, roads, signs) ->
            if (roads.isNotEmpty()) {
                return RallyCorridorData(
                    sourceLabel = "Offline · $regionName",
                    segments = roads,
                    signs = signs,
                )
            }
        }

        // 2. Live Overpass corridor cache (polite 800 m / 45 s throttle)
        val prev = lastLivePos
        val movedEnough = prev == null || prev.distanceMetersTo(pos) >= 800.0
        val expired = (nowMs - lastLiveFetchMs) >= 45_000L
        if (!movedEnough && !expired && cachedLive != null) {
            return cachedLive!!
        }

        lastLivePos = pos
        lastLiveFetchMs = nowMs

        val fetched = runCatching {
            val query = String.format(
                Locale.US,
                """
                [out:json][timeout:10];
                (
                  way(around:1500,%.5f,%.5f)["highway"~"motorway|trunk|primary|secondary|tertiary|unclassified|residential"];
                  node(around:1500,%.5f,%.5f)["highway"~"stop|give_way|traffic_signals"];
                  node(around:1500,%.5f,%.5f)["railway"="level_crossing"];
                );
                out body geom;
                """.trimIndent(),
                pos.lat, pos.lon,
                pos.lat, pos.lon,
                pos.lat, pos.lon,
            )
            val req = Request.Builder()
                .url("https://overpass-api.de/api/interpreter")
                .header("User-Agent", "OpenRadar-Android/1.1")
                .post(("data=$query").toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                val (roads, signs) = OfflineRegionPackStore.parseOverpassCorridorJson(body)
                RallyCorridorData("Live OSM Corridor", roads, signs)
            }
        }.getOrNull()

        if (fetched != null) {
            cachedLive = fetched
        }
        return cachedLive ?: RallyCorridorData("Offline (No Pack)", emptyList(), emptyList())
    }
}

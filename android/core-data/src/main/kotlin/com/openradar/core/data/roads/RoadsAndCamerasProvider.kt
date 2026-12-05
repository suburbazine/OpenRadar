package com.openradar.core.data.roads

import com.openradar.core.data.offline.OfflineRegionPackStore
import com.openradar.core.data.overpass.OverpassClient
import com.openradar.core.data.overpass.OverpassResponseDto
import com.openradar.core.data.pmtiles.HttpByteRangeFetcher
import com.openradar.core.data.pmtiles.LocalFileByteRangeFetcher
import com.openradar.core.data.pmtiles.MvtTileDecoder
import com.openradar.core.data.pmtiles.PmTilesV3Reader
import com.openradar.core.data.pmtiles.RoadMatchResult
import com.openradar.core.engine.manifest.TilePackSource
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.threat.FixedCameraRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Resolves current road name, Posted Speed Limit (PSL), and nearby fixed speed/red-light cameras
 * from user-configured PMTiles packs (HTTP Range or offline file://) with optional Overpass fallback.
 */
class RoadsAndCamerasProvider(
    private val offlinePackStore: OfflineRegionPackStore? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build(),
    private val overpassClient: OverpassClient = OverpassClient(baseClient = client),
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Volatile
    private var roadsConfig: TilePackSource? = null
    @Volatile
    private var camerasConfig: TilePackSource? = null
    @Volatile
    private var roadsReader: PmTilesV3Reader? = null
    @Volatile
    private var camerasReader: PmTilesV3Reader? = null

    @Volatile
    private var lastOverpassPos: GeoPoint? = null
    @Volatile
    private var lastOverpassMs: Long = 0L
    @Volatile
    private var cachedOverpassRoad: RoadMatchResult? = null

    @Synchronized
    fun configure(roadsSource: TilePackSource?, camerasSource: TilePackSource?) {
        if (roadsConfig != roadsSource) {
            roadsConfig = roadsSource
            roadsReader = buildReader(roadsSource)
        }
        if (camerasConfig != camerasSource) {
            camerasConfig = camerasSource
            camerasReader = buildReader(camerasSource)
        }
    }

    fun queryRoadContext(pos: GeoPoint, nowMs: Long = System.currentTimeMillis()): RoadMatchResult? {
        if (!pos.isValid()) return null

        // 1. Primary: PMTiles vector road+PSL archive (zero-backend Range or local file)
        roadsReader?.let { reader ->
            runCatching {
                val hdr = reader.getHeader()
                val z = 14.coerceIn(hdr.minZoom, hdr.maxZoom)
                val (tx, ty) = PmTilesV3Reader.latLonToTileXY(pos.lat, pos.lon, z)
                val bytes = reader.getTile(z, tx, ty)
                if (bytes != null) {
                    return MvtTileDecoder.findNearestRoad(bytes, z, tx, ty, pos)
                }
            }
        }

        // 1b. Preloaded Offline Region Pack (zero internet street name & Posted Speed Limit)
        offlinePackStore?.findNearestRoad(pos)?.let { return it }

        // 2. Fallback: Rate-limited Overpass API lookup when enabled in manifest
        val cfg = roadsConfig
        if (cfg?.fallbackOverpass == true) {
            val prevPos = lastOverpassPos
            val movedEnough = prevPos == null || prevPos.distanceMetersTo(pos) >= 220.0
            val expired = (nowMs - lastOverpassMs) >= 25_000L
            if (!movedEnough && !expired) {
                return cachedOverpassRoad
            }
            lastOverpassPos = pos
            lastOverpassMs = nowMs
            val fetched = queryOverpassRoad(pos)
            if (fetched != null) {
                cachedOverpassRoad = fetched
            }
            return cachedOverpassRoad
        }
        return null
    }

    fun queryNearbyCameras(pos: GeoPoint): List<FixedCameraRecord> {
        if (!pos.isValid()) return emptyList()
        val reader = camerasReader ?: return emptyList()

        return runCatching {
            val hdr = reader.getHeader()
            val z = 12.coerceIn(hdr.minZoom, hdr.maxZoom)
            val (cx, cy) = PmTilesV3Reader.latLonToTileXY(pos.lat, pos.lon, z)
            val maxCoord = (1 shl z) - 1
            val out = mutableListOf<FixedCameraRecord>()
            // Inspect 3x3 tile neighborhood so cameras just across a tile boundary are never dropped
            for (dx in -1..1) {
                for (dy in -1..1) {
                    val tx = (cx + dx).coerceIn(0, maxCoord)
                    val ty = (cy + dy).coerceIn(0, maxCoord)
                    val bytes = reader.getTile(z, tx, ty) ?: continue
                    out.addAll(MvtTileDecoder.decodeCameras(bytes, z, tx, ty))
                }
            }
            out
        }.getOrElse { emptyList() }
    }

    private fun buildReader(source: TilePackSource?): PmTilesV3Reader? {
        if (source == null) return null
        val local = source.localPath?.takeIf { it.isNotBlank() }
        if (local != null) {
            val f = File(local)
            if (f.exists() && f.isFile) {
                return PmTilesV3Reader(LocalFileByteRangeFetcher(f))
            }
        }
        val url = source.url?.takeIf { it.isNotBlank() } ?: return null
        return when {
            url.startsWith("file://", ignoreCase = true) -> {
                val f = runCatching { File(URI(url)) }.getOrNull() ?: return null
                if (f.exists()) PmTilesV3Reader(LocalFileByteRangeFetcher(f)) else null
            }
            url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) -> {
                PmTilesV3Reader(HttpByteRangeFetcher(url, client))
            }
            else -> null
        }
    }

    private fun queryOverpassRoad(pos: GeoPoint): RoadMatchResult? = runCatching {
        val query = String.format(
            Locale.US,
            "[out:json][timeout:8];way(around:45,%.5f,%.5f)[\"highway\"];out tags center 4;",
            pos.lat,
            pos.lon,
        )
        val result = overpassClient.query(
            overpassQl = query,
            anchor = pos,
            connectTimeoutSec = 6,
            readTimeoutSec = 10,
        ).getOrNull() ?: return@runCatching null
        parseOverpassRoadDto(result.response, pos)
    }.getOrNull()

    companion object {
        private val overpassJson = Json { ignoreUnknownKeys = true; isLenient = true }

        fun parseOverpassRoadDto(response: OverpassResponseDto, driverPos: GeoPoint): RoadMatchResult? {
            var best: RoadMatchResult? = null
            for (el in response.elements) {
                val tags = el.tags ?: continue
                val name = tags["name"]?.takeIf { it.isNotBlank() }
                    ?: tags["ref"]?.takeIf { it.isNotBlank() }
                val psl = MvtTileDecoder.parseOsmMaxSpeedMps(tags["maxspeed"])
                if (name == null && psl == null) continue

                val c = el.center
                val dist = if (c != null && !c.lat.isNaN() && !c.lon.isNaN()) {
                    driverPos.distanceMetersTo(GeoPoint(c.lat, c.lon))
                } else {
                    25.0
                }

                val candidate = RoadMatchResult(name, psl, dist)
                if (best == null || (psl != null && best.postedSpeedLimitMps == null) || dist < best.distanceMeters) {
                    best = candidate
                }
            }
            return best
        }

        fun parseOverpassRoadJson(rawJson: String, driverPos: GeoPoint): RoadMatchResult? {
            val root = overpassJson.parseToJsonElement(rawJson).jsonObject
            val elements = root["elements"]?.jsonArray ?: return null
            var best: RoadMatchResult? = null
            for (el in elements) {
                val obj = el as? JsonObject ?: continue
                val tags = obj["tags"] as? JsonObject ?: continue
                val name = tags["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: tags["ref"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val psl = MvtTileDecoder.parseOsmMaxSpeedMps(tags["maxspeed"]?.jsonPrimitive?.contentOrNull)
                if (name == null && psl == null) continue

                val centerObj = obj["center"] as? JsonObject
                val dist = if (centerObj != null) {
                    val lat = centerObj["lat"]?.jsonPrimitive?.doubleOrNull
                    val lon = centerObj["lon"]?.jsonPrimitive?.doubleOrNull
                    if (lat != null && lon != null) driverPos.distanceMetersTo(GeoPoint(lat, lon)) else 25.0
                } else 25.0

                val candidate = RoadMatchResult(name, psl, dist)
                if (best == null || (psl != null && best.postedSpeedLimitMps == null) || dist < best.distanceMeters) {
                    best = candidate
                }
            }
            return best
        }
    }
}

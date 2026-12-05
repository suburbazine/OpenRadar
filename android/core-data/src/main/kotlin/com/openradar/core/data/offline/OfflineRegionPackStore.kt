package com.openradar.core.data.offline

import com.openradar.core.data.pmtiles.MvtTileDecoder
import com.openradar.core.data.pmtiles.RoadMatchResult
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.rally.RallyRoadSegment
import com.openradar.core.engine.rally.RallyRoadSign
import com.openradar.core.engine.rally.RallySignKind
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min

@Serializable
data class OfflineRegionPackMeta(
    val id: String,
    val name: String,
    val centerLat: Double,
    val centerLon: Double,
    val radiusMiles: Double,
    val minLat: Double,
    val maxLat: Double,
    val minLon: Double,
    val maxLon: Double,
    val minZoom: Int = 8,
    val maxZoom: Int = 14,
    val mapLibreRegionId: Long? = null,
    val mapTileCount: Long = 0L,
    val mapSizeBytes: Long = 0L,
    val hasRallyPack: Boolean = false,
    val roadCount: Int = 0,
    val signCount: Int = 0,
    val rallyPackBytes: Long = 0L,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    fun contains(pos: GeoPoint): Boolean =
        pos.lat in minLat..maxLat && pos.lon in minLon..maxLon

    val totalSizeBytes: Long get() = mapSizeBytes + rallyPackBytes
}

@Serializable
data class OfflineRegionRoadPack(
    val regionId: String,
    val name: String,
    val minLat: Double,
    val maxLat: Double,
    val minLon: Double,
    val maxLon: Double,
    val roads: List<RallyRoadSegment>,
    val signs: List<RallyRoadSign>,
)

/**
 * Manages preloaded offline region road/PSL/rally packs on local storage so that:
 * 1. Street names & Posted Speed Limits (PSL) work with ZERO internet.
 * 2. Rally Co-Pilot curve grading, turn rates, intersections, and stop-sign callouts work
 *    with ZERO internet in remote canyons / mountain regions.
 */
class OfflineRegionPackStore(
    private val rootDir: File,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build(),
) {
    private val indexFile = File(rootDir, "regions_index.json")
    private val loadedPacks = ConcurrentHashMap<String, OfflineRegionRoadPack>()

    @Volatile
    private var cachedMetas: List<OfflineRegionPackMeta> = loadIndexFromDisk()

    fun listRegions(): List<OfflineRegionPackMeta> = cachedMetas

    @Synchronized
    fun upsertMeta(meta: OfflineRegionPackMeta) {
        val next = cachedMetas.filterNot { it.id == meta.id } + meta
        cachedMetas = next.sortedByDescending { it.createdAtMs }
        saveIndexToDisk(cachedMetas)
    }

    @Synchronized
    fun deleteRegion(regionId: String) {
        cachedMetas = cachedMetas.filterNot { it.id == regionId }
        loadedPacks.remove(regionId)
        val packFile = packFileFor(regionId)
        if (packFile.exists()) packFile.delete()
        saveIndexToDisk(cachedMetas)
    }

    /**
     * Downloads drivable road geometry, posted speed limits (`maxspeed`), stop signs,
     * yield signs, traffic signals, and rail crossings inside the region bounding box
     * and persists them atomically for 100% offline use.
     */
    fun downloadRoadAndRallyPack(
        regionId: String,
        regionName: String,
        center: GeoPoint,
        radiusMiles: Double,
    ): Result<OfflineRegionRoadPack> = runCatching {
        val bounds = computeBoundingBox(center, radiusMiles.coerceIn(2.0, 40.0))
        val bbox = String.format(
            Locale.US,
            "%.5f,%.5f,%.5f,%.5f",
            bounds.minLat,
            bounds.minLon,
            bounds.maxLat,
            bounds.maxLon,
        )
        // Compact Overpass query: drivable ways (geom + maxspeed/name/ref) + road signs
        val highwayRegex = if (radiusMiles > 20.0) {
            "motorway|trunk|primary|secondary|tertiary|unclassified"
        } else {
            "motorway|trunk|primary|secondary|tertiary|unclassified|residential"
        }
        val query = """
            [out:json][timeout:35];
            (
              way["highway"~"$highwayRegex"]($bbox);
              node["highway"~"stop|give_way|traffic_signals"]($bbox);
              node["railway"="level_crossing"]($bbox);
            );
            out body geom;
        """.trimIndent()

        val req = Request.Builder()
            .url("https://overpass-api.de/api/interpreter")
            .header("User-Agent", "OpenRadar-Android/1.1")
            .post(("data=$query").toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()

        val (roads, signs) = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Offline road pack download failed (HTTP ${resp.code})")
            val body = resp.body?.string().orEmpty()
            parseOverpassCorridorJson(body)
        }

        val pack = OfflineRegionRoadPack(
            regionId = regionId,
            name = regionName,
            minLat = bounds.minLat,
            maxLat = bounds.maxLat,
            minLon = bounds.minLon,
            maxLon = bounds.maxLon,
            roads = roads,
            signs = signs,
        )
        savePackToDisk(pack)
        loadedPacks[regionId] = pack
        pack
    }

    fun packFileSize(regionId: String): Long = packFileFor(regionId).takeIf { it.exists() }?.length() ?: 0L

    /**
     * Offline road name + Posted Speed Limit lookup for [RoadsAndCamerasProvider].
     */
    fun findNearestRoad(pos: GeoPoint): RoadMatchResult? {
        if (!pos.isValid()) return null
        val pack = findLoadedPackCovering(pos) ?: return null
        var best: RoadMatchResult? = null
        var bestDist = 45.0

        for (road in pack.roads) {
            val name = road.name ?: road.ref
            if (name == null && road.maxSpeedMps == null) continue
            val d = minDistanceToPolyline(pos, road.points)
            if (d < bestDist) {
                bestDist = d
                best = RoadMatchResult(
                    streetName = name,
                    postedSpeedLimitMps = road.maxSpeedMps,
                    distanceMeters = d,
                )
            }
        }
        return best
    }

    /**
     * Offline Rally Co-Pilot corridor query returning all roads and traffic signs within [radiusMeters].
     */
    fun queryCorridor(pos: GeoPoint, radiusMeters: Double = 1_500.0): Triple<String, List<RallyRoadSegment>, List<RallyRoadSign>>? {
        if (!pos.isValid()) return null
        val pack = findLoadedPackCovering(pos) ?: return null
        val dLat = radiusMeters / 111_320.0
        val dLon = radiusMeters / (111_320.0 * cos(pos.lat * PI / 180.0).coerceAtLeast(0.15))
        val minLat = pos.lat - dLat
        val maxLat = pos.lat + dLat
        val minLon = pos.lon - dLon
        val maxLon = pos.lon + dLon

        val nearRoads = pack.roads.filter { seg ->
            seg.points.any { it.lat in minLat..maxLat && it.lon in minLon..maxLon }
        }
        val nearSigns = pack.signs.filter { s ->
            s.position.lat in minLat..maxLat && s.position.lon in minLon..maxLon
        }
        return Triple(pack.name, nearRoads, nearSigns)
    }

    private fun findLoadedPackCovering(pos: GeoPoint): OfflineRegionRoadPack? {
        val meta = cachedMetas.firstOrNull { it.hasRallyPack && it.contains(pos) } ?: return null
        loadedPacks[meta.id]?.let { return it }
        val f = packFileFor(meta.id)
        if (!f.exists()) return null
        val decoded = runCatching {
            val raw = f.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            json.decodeFromString<OfflineRegionRoadPack>(raw)
        }.getOrNull() ?: return null
        loadedPacks[meta.id] = decoded
        return decoded
    }

    private fun packFileFor(regionId: String): File = File(rootDir, "pack_$regionId.json")

    private fun savePackToDisk(pack: OfflineRegionRoadPack) {
        rootDir.mkdirs()
        writeAtomic(packFileFor(pack.regionId), json.encodeToString(pack))
    }

    private fun saveIndexToDisk(metas: List<OfflineRegionPackMeta>) {
        rootDir.mkdirs()
        writeAtomic(indexFile, json.encodeToString(metas))
    }

    private fun loadIndexFromDisk(): List<OfflineRegionPackMeta> {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            val raw = indexFile.readText(Charsets.UTF_8).removePrefix("\uFEFF").trim()
            if (raw.isBlank()) emptyList() else json.decodeFromString<List<OfflineRegionPackMeta>>(raw)
        }.getOrElse { emptyList() }
    }

    private fun writeAtomic(target: File, content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(bytes)
            fos.flush()
            fos.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            FileOutputStream(target).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            tmp.delete()
        }
    }

    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

        data class GeoBounds(
            val minLat: Double,
            val maxLat: Double,
            val minLon: Double,
            val maxLon: Double,
        )

        fun computeBoundingBox(center: GeoPoint, radiusMiles: Double): GeoBounds {
            val radiusMeters = radiusMiles * MILE_TO_METERS
            val dLat = radiusMeters / 111_320.0
            val dLon = radiusMeters / (111_320.0 * cos(center.lat * PI / 180.0).coerceAtLeast(0.15))
            return GeoBounds(
                minLat = (center.lat - dLat).coerceIn(-85.0, 85.0),
                maxLat = (center.lat + dLat).coerceIn(-85.0, 85.0),
                minLon = (center.lon - dLon).coerceIn(-180.0, 180.0),
                maxLon = (center.lon + dLon).coerceIn(-180.0, 180.0),
            )
        }

        /**
         * Parses an Overpass `out body geom;` response into [RallyRoadSegment]s (with PSL)
         * and [RallyRoadSign]s (stop signs, yield signs, traffic signals, rail crossings, roundabouts).
         */
        fun parseOverpassCorridorJson(rawJson: String): Pair<List<RallyRoadSegment>, List<RallyRoadSign>> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return emptyList<RallyRoadSegment>() to emptyList()
            val elements = root["elements"]?.jsonArray ?: return emptyList<RallyRoadSegment>() to emptyList()

            val roads = mutableListOf<RallyRoadSegment>()
            val signs = mutableListOf<RallyRoadSign>()

            for (el in elements) {
                val obj = el as? JsonObject ?: continue
                val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: continue
                val id = obj["id"]?.jsonPrimitive?.longOrNull ?: continue
                val tags = obj["tags"] as? JsonObject ?: continue

                if (type == "way") {
                    val geomArr = obj["geometry"]?.jsonArray ?: continue
                    val pts = ArrayList<GeoPoint>(geomArr.size)
                    for (g in geomArr) {
                        val ptObj = g as? JsonObject ?: continue
                        val lat = ptObj["lat"]?.jsonPrimitive?.doubleOrNull ?: continue
                        val lon = ptObj["lon"]?.jsonPrimitive?.doubleOrNull ?: continue
                        pts.add(GeoPoint(lat, lon))
                    }
                    if (pts.size < 2) continue

                    val hw = tags["highway"]?.jsonPrimitive?.contentOrNull ?: "unclassified"
                    val name = tags["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    val ref = tags["ref"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    val maxSpeedMps = MvtTileDecoder.parseOsmMaxSpeedMps(tags["maxspeed"]?.jsonPrimitive?.contentOrNull)
                    roads += RallyRoadSegment(
                        id = id,
                        name = name,
                        ref = ref,
                        highway = hw,
                        maxSpeedMps = maxSpeedMps,
                        points = pts,
                    )

                    val junction = tags["junction"]?.jsonPrimitive?.contentOrNull
                    if (junction.equals("roundabout", ignoreCase = true) || junction.equals("circular", ignoreCase = true)) {
                        val avgLat = pts.map { it.lat }.average()
                        val avgLon = pts.map { it.lon }.average()
                        signs += RallyRoadSign(
                            id = "rnd_$id",
                            kind = RallySignKind.ROUNDABOUT,
                            position = GeoPoint(avgLat, avgLon),
                            label = name,
                        )
                    }
                } else if (type == "node") {
                    val lat = obj["lat"]?.jsonPrimitive?.doubleOrNull ?: continue
                    val lon = obj["lon"]?.jsonPrimitive?.doubleOrNull ?: continue
                    val hw = tags["highway"]?.jsonPrimitive?.contentOrNull
                    val rw = tags["railway"]?.jsonPrimitive?.contentOrNull
                    val kind = when {
                        hw.equals("stop", ignoreCase = true) -> RallySignKind.STOP_SIGN
                        hw.equals("give_way", ignoreCase = true) -> RallySignKind.YIELD_SIGN
                        hw.equals("traffic_signals", ignoreCase = true) -> RallySignKind.TRAFFIC_SIGNAL
                        rw.equals("level_crossing", ignoreCase = true) -> RallySignKind.RAIL_CROSSING
                        else -> null
                    } ?: continue
                    signs += RallyRoadSign(
                        id = "node_$id",
                        kind = kind,
                        position = GeoPoint(lat, lon),
                        label = tags["name"]?.jsonPrimitive?.contentOrNull,
                    )
                }
            }
            return roads to signs
        }

        private fun minDistanceToPolyline(pos: GeoPoint, pts: List<GeoPoint>): Double {
            if (pts.isEmpty()) return Double.MAX_VALUE
            var best = Double.MAX_VALUE
            for (pt in pts) {
                best = min(best, pos.distanceMetersTo(pt))
            }
            return best
        }
    }
}

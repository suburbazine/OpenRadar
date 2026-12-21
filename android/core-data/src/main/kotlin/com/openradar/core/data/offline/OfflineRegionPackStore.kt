package com.openradar.core.data.offline

import com.openradar.core.data.overpass.OverpassClient
import com.openradar.core.data.overpass.OverpassResponseDto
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
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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
    private val overpassClient: OverpassClient = OverpassClient(),
) {
    constructor(
        rootDir: File,
        client: OkHttpClient,
    ) : this(rootDir, OverpassClient(baseClient = client))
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
        onStatus: ((String) -> Unit)? = null,
    ): Result<OfflineRegionRoadPack> = runCatching {
        val clampedRadius = radiusMiles.coerceIn(2.0, 50.0)
        val bounds = computeBoundingBox(center, clampedRadius)
        val bbox = String.format(
            Locale.US,
            "%.5f,%.5f,%.5f,%.5f",
            bounds.minLat,
            bounds.minLon,
            bounds.maxLat,
            bounds.maxLon,
        )
        // Compact Overpass query: include residential streets up to 10 mi; for 11-50 mi regional
        // packs stick to highways, state/county routes, backroads & arterials so dense metro areas
        // stay fast and well within mobile memory limits.
        val primaryHighwayRegex = if (clampedRadius > 10.0) {
            "motorway|trunk|primary|secondary|tertiary|unclassified"
        } else {
            "motorway|trunk|primary|secondary|tertiary|unclassified|residential"
        }

        fun buildQuery(hwRegex: String): String = """
            [out:json][timeout:40];
            (
              way["highway"~"$hwRegex"]($bbox);
              node["highway"~"stop|give_way|traffic_signals"]($bbox);
              node["railway"="level_crossing"]($bbox);
            );
            out tags geom qt;
        """.trimIndent()

        var queryRes = overpassClient.query(
            overpassQl = buildQuery(primaryHighwayRegex),
            anchor = center,
            connectTimeoutSec = 10,
            readTimeoutSec = 50,
            onMirrorAttempt = { host ->
                onStatus?.invoke("Downloading offline roads & signs ($host)...")
            },
        )

        // If a very large/dense metro region still timed out, fall back to arterial/highway roads + signs
        if (queryRes.isFailure && clampedRadius >= 15.0) {
            val fallbackRegex = "motorway|trunk|primary|secondary|tertiary"
            queryRes = overpassClient.query(
                overpassQl = buildQuery(fallbackRegex),
                anchor = center,
                connectTimeoutSec = 10,
                readTimeoutSec = 45,
                onMirrorAttempt = { host ->
                    onStatus?.invoke("Retrying compact road pack ($host)...")
                },
            )
        }

        val dto = queryRes.getOrThrow().response
        val (roads, signs) = parseOverpassCorridorDto(dto)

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
     * Uses heading-aligned on-road priority (<= 20 m) and distance+heading scoring off-road (20..55 m)
     * so GPS drift or parking lots never hijack onto a farther parallel trunk/motorway.
     */
    fun findNearestRoad(
        pos: GeoPoint,
        headingDeg: Double? = null,
        preferredRoadName: String? = null,
    ): RoadMatchResult? {
        if (!pos.isValid()) return null
        val pack = findLoadedPackCovering(pos) ?: return null

        data class OfflineCandidate(
            val name: String?,
            val explicit: Double?,
            val resolved: Double?,
            val distM: Double,
            val headingDiffDeg: Double?,
            val rank: Int,
            val matchesPreferred: Boolean,
        ) {
            val onRoad: Boolean get() = distM <= 20.0
            val majorTier: Int
                get() = when {
                    rank >= 5 -> 3
                    rank >= 3 -> 2
                    else -> 1
                }
            val hasExplicit: Boolean get() = explicit != null
            val headingAligned: Boolean get() = headingDiffDeg == null || headingDiffDeg <= 40.0
            val headingPerpendicular: Boolean get() = headingDiffDeg != null && headingDiffDeg >= 55.0
            val bucket: Int
                get() = when {
                    onRoad && !headingPerpendicular -> 0
                    !onRoad && headingAligned && distM <= 35.0 -> 1
                    onRoad && headingPerpendicular -> 2
                    else -> 3
                }
            val offRoadScore: Double
                get() = distM +
                    (headingDiffDeg ?: 0.0) * 0.35 -
                    (if (matchesPreferred) 8.0 else 0.0) -
                    (if (hasExplicit) 3.0 else 0.0)
        }

        val comparator = Comparator<OfflineCandidate> { a, b ->
            if (a.bucket != b.bucket) return@Comparator a.bucket.compareTo(b.bucket)
            if (a.bucket == 1 || a.bucket == 3) {
                return@Comparator a.offRoadScore.compareTo(b.offRoadScore)
            }
            if (a.majorTier != b.majorTier) return@Comparator b.majorTier.compareTo(a.majorTier)
            if (a.hasExplicit != b.hasExplicit) return@Comparator if (a.hasExplicit) -1 else 1
            if (a.rank != b.rank) return@Comparator b.rank.compareTo(a.rank)
            if (a.matchesPreferred != b.matchesPreferred) return@Comparator if (a.matchesPreferred) -1 else 1
            val aHasAny = a.resolved != null
            val bHasAny = b.resolved != null
            if (aHasAny != bHasAny) return@Comparator if (aHasAny) -1 else 1
            a.distM.compareTo(b.distM)
        }

        var best: OfflineCandidate? = null
        for (road in pack.roads) {
            if (MvtTileDecoder.isNonDrivableHighway(road.highway)) continue
            val name = road.name ?: road.ref
            val explicit = road.maxSpeedMps
            val inferred = if (explicit == null) {
                MvtTileDecoder.inferStatutorySpeedLimitMps(
                    buildMap {
                        put("highway", road.highway)
                        road.ref?.let { put("ref", it) }
                    },
                )
            } else null
            val resolved = explicit ?: inferred
            if (name == null && resolved == null) continue

            val snap = MvtTileDecoder.snapToPolyline(pos, road.points) ?: continue
            if (snap.distanceMeters > 55.0) continue

            val cand = OfflineCandidate(
                name = name,
                explicit = explicit,
                resolved = resolved,
                distM = snap.distanceMeters,
                headingDiffDeg = MvtTileDecoder.headingDiffForRoad(headingDeg, snap.tangentBearingDeg),
                rank = MvtTileDecoder.highwayClassRank(road.highway),
                matchesPreferred = !preferredRoadName.isNullOrBlank() &&
                    name != null &&
                    name.equals(preferredRoadName, ignoreCase = true),
            )
            if (best == null || comparator.compare(cand, best) < 0) {
                best = cand
            }
        }
        return best?.let {
            RoadMatchResult(
                streetName = it.name,
                postedSpeedLimitMps = it.resolved,
                distanceMeters = it.distM,
                isEstimatedDefault = (it.explicit == null && it.resolved != null),
            )
        }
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
         * Converts a streamed [OverpassResponseDto] into [RallyRoadSegment]s (with PSL)
         * and [RallyRoadSign]s without intermediate JSON DOM allocation.
         */
        fun parseOverpassCorridorDto(response: OverpassResponseDto): Pair<List<RallyRoadSegment>, List<RallyRoadSign>> {
            val roads = mutableListOf<RallyRoadSegment>()
            val signs = mutableListOf<RallyRoadSign>()

            for (el in response.elements) {
                val tags = el.tags ?: continue
                if (el.type == "way") {
                    val geom = el.geometry ?: continue
                    val pts = ArrayList<GeoPoint>(geom.size)
                    for (g in geom) {
                        if (!g.lat.isNaN() && !g.lon.isNaN()) {
                            pts.add(GeoPoint(g.lat, g.lon))
                        }
                    }
                    if (pts.size < 2) continue

                    val hw = tags["highway"] ?: "unclassified"
                    val name = tags["name"]?.takeIf { it.isNotBlank() }
                    val ref = tags["ref"]?.takeIf { it.isNotBlank() }
                    val maxSpeedMps = MvtTileDecoder.parseOsmMaxSpeedMps(tags["maxspeed"])
                    roads += RallyRoadSegment(
                        id = el.id,
                        name = name,
                        ref = ref,
                        highway = hw,
                        maxSpeedMps = maxSpeedMps,
                        points = pts,
                    )

                    val junction = tags["junction"]
                    if (junction.equals("roundabout", ignoreCase = true) || junction.equals("circular", ignoreCase = true)) {
                        val avgLat = pts.map { it.lat }.average()
                        val avgLon = pts.map { it.lon }.average()
                        signs += RallyRoadSign(
                            id = "rnd_${el.id}",
                            kind = RallySignKind.ROUNDABOUT,
                            position = GeoPoint(avgLat, avgLon),
                            label = name,
                        )
                    }
                } else if (el.type == "node") {
                    val lat = el.lat ?: continue
                    val lon = el.lon ?: continue
                    val hw = tags["highway"]
                    val rw = tags["railway"]
                    val kind = when {
                        hw.equals("stop", ignoreCase = true) -> RallySignKind.STOP_SIGN
                        hw.equals("give_way", ignoreCase = true) -> RallySignKind.YIELD_SIGN
                        hw.equals("traffic_signals", ignoreCase = true) -> RallySignKind.TRAFFIC_SIGNAL
                        rw.equals("level_crossing", ignoreCase = true) -> RallySignKind.RAIL_CROSSING
                        else -> null
                    } ?: continue
                    signs += RallyRoadSign(
                        id = "node_${el.id}",
                        kind = kind,
                        position = GeoPoint(lat, lon),
                        label = tags["name"],
                    )
                }
            }
            return roads to signs
        }

        /**
         * Parses an Overpass `out body geom;` or `out tags geom qt;` response into [RallyRoadSegment]s (with PSL)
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
    }
}

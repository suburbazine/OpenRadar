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
    @Volatile
    private var cachedOverpassResponse: OverpassResponseDto? = null
    @Volatile
    private var cachedTrafficSignals: List<GeoPoint> = emptyList()

    fun nearbyTrafficSignals(): List<GeoPoint> = cachedTrafficSignals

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

    fun queryRoadContext(
        pos: GeoPoint,
        nowMs: Long = System.currentTimeMillis(),
        headingDeg: Double? = null,
        preferredRoadName: String? = null,
    ): RoadMatchResult? {
        if (!pos.isValid()) return null

        // 1. Primary: PMTiles vector road+PSL archive (zero-backend Range or local file)
        roadsReader?.let { reader ->
            runCatching {
                val hdr = reader.getHeader()
                val z = 14.coerceIn(hdr.minZoom, hdr.maxZoom)
                val (tx, ty) = PmTilesV3Reader.latLonToTileXY(pos.lat, pos.lon, z)
                val bytes = reader.getTile(z, tx, ty)
                if (bytes != null) {
                    return MvtTileDecoder.findNearestRoad(
                        mvtBytes = bytes,
                        z = z,
                        x = tx,
                        y = ty,
                        driverPos = pos,
                        headingDeg = headingDeg,
                        preferredRoadName = preferredRoadName,
                    )
                }
            }
        }

        // 1b. Preloaded Offline Region Pack (zero internet street name & Posted Speed Limit)
        offlinePackStore?.findNearestRoad(
            pos = pos,
            headingDeg = headingDeg,
            preferredRoadName = preferredRoadName,
        )?.let { return it }

        // 2. Fallback: Rate-limited Overpass API lookup when enabled in manifest
        val cfg = roadsConfig
        if (cfg?.fallbackOverpass == true) {
            val prevPos = lastOverpassPos
            val movedEnough = prevPos == null || prevPos.distanceMetersTo(pos) >= 220.0
            val cooldownMs = if (cachedOverpassRoad == null && cachedOverpassResponse == null) 6_000L else 25_000L
            val expired = (nowMs - lastOverpassMs) >= cooldownMs
            if (!movedEnough && !expired) {
                val cachedDto = cachedOverpassResponse
                if (cachedDto != null) {
                    val reEvaluated = parseOverpassRoadDto(
                        response = cachedDto,
                        driverPos = pos,
                        headingDeg = headingDeg,
                        preferredRoadName = preferredRoadName,
                    )
                    if (reEvaluated != null) {
                        cachedOverpassRoad = reEvaluated
                    }
                    return reEvaluated
                }
                return cachedOverpassRoad
            }
            lastOverpassPos = pos
            lastOverpassMs = nowMs
            val fetched = queryOverpassRoad(pos, headingDeg, preferredRoadName)
            if (fetched != null) {
                cachedOverpassRoad = fetched
            }
            return fetched ?: cachedOverpassRoad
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

    private fun queryOverpassRoad(
        pos: GeoPoint,
        headingDeg: Double? = null,
        preferredRoadName: String? = null,
    ): RoadMatchResult? = runCatching {
        val query = String.format(
            Locale.US,
            "[out:json][timeout:8];(way(around:160,%.5f,%.5f)[\"highway\"~\"^(motorway|motorway_link|trunk|trunk_link|primary|primary_link|secondary|secondary_link|tertiary|tertiary_link|unclassified|residential|living_street|road)$\"];node(around:240,%.5f,%.5f)[\"highway\"=\"traffic_signals\"];);out tags geom 50;",
            pos.lat,
            pos.lon,
            pos.lat,
            pos.lon,
        )
        val result = overpassClient.query(
            overpassQl = query,
            anchor = pos,
            connectTimeoutSec = 6,
            readTimeoutSec = 10,
        ).getOrNull() ?: return@runCatching null
        cachedOverpassResponse = result.response
        cachedTrafficSignals = result.response.elements.mapNotNull { el ->
            if (el.type == "node" && el.tags?.get("highway") == "traffic_signals") {
                val lat = el.lat
                val lon = el.lon
                if (lat != null && lon != null && !lat.isNaN() && !lon.isNaN()) GeoPoint(lat, lon) else null
            } else {
                null
            }
        }
        parseOverpassRoadDto(
            response = result.response,
            driverPos = pos,
            headingDeg = headingDeg,
            preferredRoadName = preferredRoadName,
        )
    }.getOrNull()

    companion object {
        private val overpassJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private const val ON_ROAD_POLYLINE_SNAP_M = 20.0
        private const val MAX_EXACT_ROAD_SNAP_M = 55.0

        private data class RoadCandidate(
            val streetName: String?,
            val explicitPslMps: Double?,
            val inferredPslMps: Double?,
            val classRank: Int,
            val distanceMeters: Double,
            val hasExactGeometry: Boolean,
            val headingDiffDeg: Double?,
            val matchesPreferred: Boolean,
        ) {
            val resolvedPslMps: Double? get() = explicitPslMps ?: inferredPslMps
            val onRoad: Boolean get() = if (hasExactGeometry) distanceMeters <= ON_ROAD_POLYLINE_SNAP_M else true
            val majorTier: Int
                get() = when {
                    classRank >= 5 -> 3
                    classRank >= 3 -> 2
                    else -> 1
                }
            val hasExplicitPsl: Boolean get() = explicitPslMps != null
            val headingAligned: Boolean get() = headingDiffDeg == null || headingDiffDeg <= 40.0
            val headingPerpendicular: Boolean get() = headingDiffDeg != null && headingDiffDeg >= 55.0

            /**
             * Lexicographic snap bucket guaranteeing strict weak ordering:
             * - `0`: On-road (<= 20 m) and heading-compatible (or legacy center-only geometry)
             * - `1`: Slightly off-road (20..35 m) due to GPS jitter, but heading-aligned (beats perpendicular cross-roads)
             * - `2`: On-road (<= 20 m) but perpendicular / opposite one-way direction (overpass/intersection cross street)
             * - `3`: Farther off-road (35..55 m), ranked purely by distance + heading score (never major-tier hijacked!)
             */
            val bucket: Int
                get() = when {
                    onRoad && !headingPerpendicular -> 0
                    !onRoad && headingAligned && distanceMeters <= 35.0 -> 1
                    onRoad && headingPerpendicular -> 2
                    else -> 3
                }

            val offRoadScore: Double
                get() = distanceMeters +
                    (headingDiffDeg ?: 0.0) * 0.35 -
                    (if (matchesPreferred) 8.0 else 0.0) -
                    (if (hasExplicitPsl) 3.0 else 0.0)

            fun toRoadMatchResult(): RoadMatchResult = RoadMatchResult(
                streetName = streetName,
                postedSpeedLimitMps = resolvedPslMps,
                distanceMeters = distanceMeters,
                isEstimatedDefault = (explicitPslMps == null && inferredPslMps != null),
            )
        }

        private val candidateComparator = Comparator<RoadCandidate> { a, b ->
            // 1. Heading-aligned on-road ways always beat off-road and perpendicular crossing ways
            if (a.bucket != b.bucket) return@Comparator a.bucket.compareTo(b.bucket)
            // 2. When off-road (> 20 m), rank strictly by distance + heading alignment instead of letting
            //    a distant motorway/trunk (up to 160 m away) hijack a closer local street or parking lot!
            if (a.bucket == 1 || a.bucket == 3) {
                return@Comparator a.offRoadScore.compareTo(b.offRoadScore)
            }
            // 3. Within on-road ways (<= 20 m), major highway tier prevents side streets or ramps
            //    at intersections from hijacking a highway's speed limit
            if (a.majorTier != b.majorTier) return@Comparator b.majorTier.compareTo(a.majorTier)
            // 4. Explicit OSM maxspeed ALWAYS beats untagged/inferred ways within the same tier
            if (a.hasExplicitPsl != b.hasExplicitPsl) return@Comparator if (a.hasExplicitPsl) -1 else 1
            // 5. Higher highway class rank within tier (motorway > trunk, primary > secondary, etc.)
            if (a.classRank != b.classRank) return@Comparator b.classRank.compareTo(a.classRank)
            // 6. Road-name continuity with previous road
            if (a.matchesPreferred != b.matchesPreferred) return@Comparator if (a.matchesPreferred) -1 else 1
            // 7. Prefer candidates with a resolved speed limit over those without one
            val aHasAny = a.resolvedPslMps != null
            val bHasAny = b.resolvedPslMps != null
            if (aHasAny != bHasAny) return@Comparator if (aHasAny) -1 else 1
            // 8. Tie-break by closest distance
            a.distanceMeters.compareTo(b.distanceMeters)
        }

        private fun buildCandidate(
            tags: Map<String, String>,
            geometry: List<GeoPoint>?,
            center: GeoPoint?,
            driverPos: GeoPoint,
            headingDeg: Double? = null,
            preferredRoadName: String? = null,
        ): RoadCandidate? {
            val highway = tags["highway"]
            if (MvtTileDecoder.isNonDrivableHighway(highway)) return null

            val name = tags["name"]?.takeIf { it.isNotBlank() }
                ?: tags["ref"]?.takeIf { it.isNotBlank() }
            val explicitPsl = MvtTileDecoder.parseExplicitMaxSpeedMps(tags)
            val inferredPsl = if (explicitPsl == null) MvtTileDecoder.inferStatutorySpeedLimitMps(tags) else null
            if (name == null && explicitPsl == null && inferredPsl == null) return null

            val hasExactGeom = !geometry.isNullOrEmpty()
            val snap = if (hasExactGeom) MvtTileDecoder.snapToPolyline(driverPos, geometry!!) else null
            val dist = when {
                snap != null -> snap.distanceMeters
                center != null && !center.lat.isNaN() && !center.lon.isNaN() -> driverPos.distanceMetersTo(center)
                else -> 25.0
            }
            if (hasExactGeom && dist > MAX_EXACT_ROAD_SNAP_M) return null

            val hdgDiff = if (snap != null) {
                MvtTileDecoder.headingDiffForRoad(headingDeg, snap.tangentBearingDeg, tags["oneway"])
            } else null

            return RoadCandidate(
                streetName = name,
                explicitPslMps = explicitPsl,
                inferredPslMps = inferredPsl,
                classRank = MvtTileDecoder.highwayClassRank(highway),
                distanceMeters = dist,
                hasExactGeometry = hasExactGeom,
                headingDiffDeg = hdgDiff,
                matchesPreferred = !preferredRoadName.isNullOrBlank() &&
                    name != null &&
                    name.equals(preferredRoadName, ignoreCase = true),
            )
        }

        fun parseOverpassRoadDto(
            response: OverpassResponseDto,
            driverPos: GeoPoint,
            headingDeg: Double? = null,
            preferredRoadName: String? = null,
        ): RoadMatchResult? {
            val candidates = ArrayList<RoadCandidate>(response.elements.size)
            for (el in response.elements) {
                if (el.type == "node") continue
                val tags = el.tags ?: continue
                val geomPts = el.geometry?.mapNotNull { g ->
                    if (!g.lat.isNaN() && !g.lon.isNaN()) GeoPoint(g.lat, g.lon) else null
                }
                val centerPt = el.center?.let { c ->
                    if (!c.lat.isNaN() && !c.lon.isNaN()) GeoPoint(c.lat, c.lon) else null
                }
                buildCandidate(
                    tags = tags,
                    geometry = geomPts,
                    center = centerPt,
                    driverPos = driverPos,
                    headingDeg = headingDeg,
                    preferredRoadName = preferredRoadName,
                )?.let { candidates.add(it) }
            }
            return candidates.minWithOrNull(candidateComparator)?.toRoadMatchResult()
        }

        fun parseOverpassRoadJson(
            rawJson: String,
            driverPos: GeoPoint,
            headingDeg: Double? = null,
            preferredRoadName: String? = null,
        ): RoadMatchResult? {
            val root = overpassJson.parseToJsonElement(rawJson).jsonObject
            val elements = root["elements"]?.jsonArray ?: return null
            val candidates = ArrayList<RoadCandidate>(elements.size)
            for (el in elements) {
                val obj = el as? JsonObject ?: continue
                val tagsObj = obj["tags"] as? JsonObject ?: continue
                val tags = HashMap<String, String>(tagsObj.size)
                for ((k, v) in tagsObj) {
                    v.jsonPrimitive.contentOrNull?.let { tags[k] = it }
                }

                val geomPts = (obj["geometry"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { g ->
                    val gObj = g as? JsonObject ?: return@mapNotNull null
                    val lat = gObj["lat"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                    val lon = gObj["lon"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                    GeoPoint(lat, lon)
                }
                val centerObj = obj["center"] as? JsonObject
                val centerPt = if (centerObj != null) {
                    val lat = centerObj["lat"]?.jsonPrimitive?.doubleOrNull
                    val lon = centerObj["lon"]?.jsonPrimitive?.doubleOrNull
                    if (lat != null && lon != null) GeoPoint(lat, lon) else null
                } else null

                buildCandidate(
                    tags = tags,
                    geometry = geomPts,
                    center = centerPt,
                    driverPos = driverPos,
                    headingDeg = headingDeg,
                    preferredRoadName = preferredRoadName,
                )?.let { candidates.add(it) }
            }
            return candidates.minWithOrNull(candidateComparator)?.toRoadMatchResult()
        }
    }
}

package com.openradar.core.data.roads

import com.openradar.core.data.offline.OfflineRegionPackStore
import com.openradar.core.data.overpass.OverpassClient
import com.openradar.core.data.overpass.OverpassResponseDto
import com.openradar.core.data.pmtiles.HttpByteRangeFetcher
import com.openradar.core.data.pmtiles.LocalFileByteRangeFetcher
import com.openradar.core.data.pmtiles.MvtTileDecoder
import com.openradar.core.data.pmtiles.PmTilesV3Reader
import com.openradar.core.data.pmtiles.RoadMatchResult
import com.openradar.core.engine.ar.VisualNavMapContext
import com.openradar.core.engine.ar.VisualRoadWay
import com.openradar.core.engine.ar.VisualSpeedZoneBoundary
import com.openradar.core.engine.manifest.TilePackSource
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.navigation.NavStep
import com.openradar.core.engine.rally.RallySignKind
import com.openradar.core.engine.threat.FixedCameraRecord
import kotlin.math.abs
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
    private var cachedOverpassTrafficSignals: List<GeoPoint> = emptyList()
    @Volatile
    private var cachedOverpassStopSigns: List<GeoPoint> = emptyList()
    @Volatile
    private var cachedOverpassWays: List<VisualRoadWay> = emptyList()
    @Volatile
    private var cachedOverpassSpeedBoundaries: List<VisualSpeedZoneBoundary> = emptyList()

    fun nearbyTrafficSignals(): List<GeoPoint> = cachedOverpassTrafficSignals

    /**
     * Builds a lightweight [VisualNavMapContext] for GPS-denied map-matching and visual landmark
     * anchoring from the active navigation route, preloaded offline region packs (zero internet),
     * and cached Overpass road/signal geometry.
     */
    fun queryVisualMapContext(
        pos: GeoPoint?,
        routeGeometry: List<GeoPoint>,
        routeSteps: List<NavStep>,
    ): VisualNavMapContext {
        val ways = ArrayList<VisualRoadWay>(cachedOverpassWays.size + 32)
        val signals = ArrayList<GeoPoint>(cachedOverpassTrafficSignals.size + 16)
        val stops = ArrayList<GeoPoint>(cachedOverpassStopSigns.size + 16)
        val speedBounds = ArrayList<VisualSpeedZoneBoundary>(cachedOverpassSpeedBoundaries.size + 16)

        if (pos != null && pos.isValid()) {
            offlinePackStore?.queryCorridor(pos, radiusMeters = 1_500.0)?.let { (_, offRoads, offSigns) ->
                val offWays = offRoads.mapNotNull { seg ->
                    if (seg.points.size < 2) return@mapNotNull null
                    VisualRoadWay(
                        id = "off_${seg.id}",
                        name = seg.name ?: seg.ref,
                        points = seg.points,
                        speedLimitMps = seg.maxSpeedMps,
                        isRampOrLink = seg.highway.endsWith("_link", ignoreCase = true),
                    )
                }
                ways.addAll(offWays)
                speedBounds.addAll(extractSpeedZoneBoundaries(offWays))
                for (s in offSigns) {
                    when (s.kind) {
                        RallySignKind.TRAFFIC_SIGNAL -> signals.add(s.position)
                        RallySignKind.STOP_SIGN -> stops.add(s.position)
                        else -> Unit
                    }
                }
            }
        }

        if (ways.isEmpty()) {
            ways.addAll(cachedOverpassWays)
            speedBounds.addAll(cachedOverpassSpeedBoundaries)
        } else if (cachedOverpassWays.isNotEmpty()) {
            // Merge any fresh live Overpass ways not already covered by offline packs
            val seen = ways.mapTo(HashSet(ways.size)) { it.id }
            for (w in cachedOverpassWays) {
                if (seen.add(w.id)) ways.add(w)
            }
            speedBounds.addAll(cachedOverpassSpeedBoundaries)
        }
        signals.addAll(cachedOverpassTrafficSignals)
        stops.addAll(cachedOverpassStopSigns)

        return VisualNavMapContext(
            routeGeometry = routeGeometry,
            routeSteps = routeSteps,
            roadWays = ways,
            trafficSignals = signals,
            stopSigns = stops,
            speedZoneBoundaries = speedBounds,
        )
    }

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
            val cooldownMs = if (cachedOverpassRoad == null) 6_000L else 25_000L
            val expired = (nowMs - lastOverpassMs) >= cooldownMs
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
            "[out:json][timeout:8];(way(around:160,%.5f,%.5f)[\"highway\"~\"^(motorway|motorway_link|trunk|trunk_link|primary|primary_link|secondary|secondary_link|tertiary|tertiary_link|unclassified|residential|living_street|road)$\"];node(around:350,%.5f,%.5f)[\"highway\"~\"^(traffic_signals|stop)$\"];);out tags geom 40;",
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
        cachedOverpassTrafficSignals = extractTrafficSignalsFromDto(result.response)
        cachedOverpassStopSigns = extractStopSignsFromDto(result.response)
        val extractedWays = extractVisualRoadWaysFromDto(result.response)
        cachedOverpassWays = extractedWays
        cachedOverpassSpeedBoundaries = extractSpeedZoneBoundaries(extractedWays)
        parseOverpassRoadDto(result.response, pos)
    }.getOrNull()

    companion object {
        private val overpassJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private const val ON_ROAD_POLYLINE_SNAP_M = 20.0

        private data class RoadCandidate(
            val streetName: String?,
            val explicitPslMps: Double?,
            val inferredPslMps: Double?,
            val classRank: Int,
            val distanceMeters: Double,
            val hasExactGeometry: Boolean,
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

            fun toRoadMatchResult(): RoadMatchResult = RoadMatchResult(
                streetName = streetName,
                postedSpeedLimitMps = resolvedPslMps,
                distanceMeters = distanceMeters,
                isEstimatedDefault = (explicitPslMps == null && inferredPslMps != null),
            )
        }

        private val candidateComparator = Comparator<RoadCandidate> { a, b ->
            // 1. Ways directly under the vehicle (polyline <= 20 m) always beat farther parallel roads
            if (a.onRoad != b.onRoad) return@Comparator if (a.onRoad) -1 else 1
            // 2. Major highway tier (motorway/trunk > primary/secondary > local/link) prevents side streets
            //    or ramps at intersections from hijacking a highway's speed limit
            if (a.majorTier != b.majorTier) return@Comparator b.majorTier.compareTo(a.majorTier)
            // 3. Explicit OSM maxspeed ALWAYS beats untagged/inferred ways within the same tier,
            //    regardless of segment centroid distance
            if (a.hasExplicitPsl != b.hasExplicitPsl) return@Comparator if (a.hasExplicitPsl) -1 else 1
            // 4. Higher highway class rank within tier (motorway > trunk, primary > secondary, etc.)
            if (a.classRank != b.classRank) return@Comparator b.classRank.compareTo(a.classRank)
            // 5. Prefer candidates with a resolved speed limit over those without one
            val aHasAny = a.resolvedPslMps != null
            val bHasAny = b.resolvedPslMps != null
            if (aHasAny != bHasAny) return@Comparator if (aHasAny) -1 else 1
            // 6. Tie-break by closest distance
            a.distanceMeters.compareTo(b.distanceMeters)
        }

        private fun buildCandidate(
            tags: Map<String, String>,
            geometry: List<GeoPoint>?,
            center: GeoPoint?,
            driverPos: GeoPoint,
        ): RoadCandidate? {
            val highway = tags["highway"]
            if (MvtTileDecoder.isNonDrivableHighway(highway)) return null

            val name = tags["name"]?.takeIf { it.isNotBlank() }
                ?: tags["ref"]?.takeIf { it.isNotBlank() }
            val explicitPsl = MvtTileDecoder.parseExplicitMaxSpeedMps(tags)
            val inferredPsl = if (explicitPsl == null) MvtTileDecoder.inferStatutorySpeedLimitMps(tags) else null
            if (name == null && explicitPsl == null && inferredPsl == null) return null

            val hasExactGeom = !geometry.isNullOrEmpty()
            val dist = when {
                hasExactGeom -> MvtTileDecoder.distanceToPolylineMeters(driverPos, geometry!!)
                center != null && !center.lat.isNaN() && !center.lon.isNaN() -> driverPos.distanceMetersTo(center)
                else -> 25.0
            }

            return RoadCandidate(
                streetName = name,
                explicitPslMps = explicitPsl,
                inferredPslMps = inferredPsl,
                classRank = MvtTileDecoder.highwayClassRank(highway),
                distanceMeters = dist,
                hasExactGeometry = hasExactGeom,
            )
        }

        fun extractTrafficSignalsFromDto(response: OverpassResponseDto): List<GeoPoint> {
            val out = ArrayList<GeoPoint>()
            for (el in response.elements) {
                val tags = el.tags ?: continue
                if (tags["highway"] != "traffic_signals") continue
                val lat = el.lat ?: el.center?.lat ?: continue
                val lon = el.lon ?: el.center?.lon ?: continue
                if (!lat.isNaN() && !lon.isNaN()) {
                    out.add(GeoPoint(lat, lon))
                }
            }
            return out
        }

        fun extractStopSignsFromDto(response: OverpassResponseDto): List<GeoPoint> {
            val out = ArrayList<GeoPoint>()
            for (el in response.elements) {
                val tags = el.tags ?: continue
                if (tags["highway"] != "stop") continue
                val lat = el.lat ?: el.center?.lat ?: continue
                val lon = el.lon ?: el.center?.lon ?: continue
                if (!lat.isNaN() && !lon.isNaN()) {
                    out.add(GeoPoint(lat, lon))
                }
            }
            return out
        }

        fun extractVisualRoadWaysFromDto(response: OverpassResponseDto): List<VisualRoadWay> {
            val out = ArrayList<VisualRoadWay>()
            for (el in response.elements) {
                if (el.type == "node") continue
                val tags = el.tags ?: continue
                val highway = tags["highway"]
                if (MvtTileDecoder.isNonDrivableHighway(highway)) continue
                val pts = el.geometry?.mapNotNull { g ->
                    if (!g.lat.isNaN() && !g.lon.isNaN()) GeoPoint(g.lat, g.lon) else null
                } ?: continue
                if (pts.size < 2) continue
                val name = tags["name"]?.takeIf { it.isNotBlank() } ?: tags["ref"]?.takeIf { it.isNotBlank() }
                val explicitPsl = MvtTileDecoder.parseExplicitMaxSpeedMps(tags)
                out.add(
                    VisualRoadWay(
                        id = "ovp_${el.id}",
                        name = name,
                        points = pts,
                        speedLimitMps = explicitPsl,
                        isRampOrLink = highway?.endsWith("_link", ignoreCase = true) == true,
                    ),
                )
            }
            return out
        }

        /**
         * Identifies junctions where adjacent road ways change explicit `maxspeed` (within 25 m),
         * producing mapped speed-limit sign boundaries for Phase 2 visual OCR anchoring.
         */
        fun extractSpeedZoneBoundaries(ways: List<VisualRoadWay>): List<VisualSpeedZoneBoundary> {
            val speedWays = ways.filter { it.speedLimitMps != null && it.points.size >= 2 }
            if (speedWays.size < 2) return emptyList()
            val out = ArrayList<VisualSpeedZoneBoundary>()
            for (i in speedWays.indices) {
                val a = speedWays[i]
                val spdA = a.speedLimitMps ?: continue
                val aEnds = arrayOf(a.points.first(), a.points.last())
                for (j in (i + 1) until speedWays.size) {
                    val b = speedWays[j]
                    val spdB = b.speedLimitMps ?: continue
                    if (abs(spdA - spdB) < 2.0) continue
                    val bEnds = arrayOf(b.points.first(), b.points.last())
                    var junction: GeoPoint? = null
                    for (pa in aEnds) {
                        for (pb in bEnds) {
                            if (pa.distanceMetersTo(pb) <= 25.0) {
                                junction = GeoPoint((pa.lat + pb.lat) * 0.5, (pa.lon + pb.lon) * 0.5)
                                break
                            }
                        }
                        if (junction != null) break
                    }
                    if (junction != null) {
                        out.add(VisualSpeedZoneBoundary(junction, spdA, a.name))
                        out.add(VisualSpeedZoneBoundary(junction, spdB, b.name))
                    }
                }
            }
            return out
        }

        fun parseOverpassRoadDto(response: OverpassResponseDto, driverPos: GeoPoint): RoadMatchResult? {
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
                buildCandidate(tags, geomPts, centerPt, driverPos)?.let { candidates.add(it) }
            }
            return candidates.minWithOrNull(candidateComparator)?.toRoadMatchResult()
        }

        fun parseOverpassRoadJson(rawJson: String, driverPos: GeoPoint): RoadMatchResult? {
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

                buildCandidate(tags, geomPts, centerPt, driverPos)?.let { candidates.add(it) }
            }
            return candidates.minWithOrNull(candidateComparator)?.toRoadMatchResult()
        }
    }
}

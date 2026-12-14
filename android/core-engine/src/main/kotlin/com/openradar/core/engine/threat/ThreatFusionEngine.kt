package com.openradar.core.engine.threat

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.model.normalizeSignedDeltaDeg
import com.openradar.core.engine.settings.AlertFilterSettings
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class AircraftTrack(
    val hex: String,
    val callsign: String?,
    val registration: String?,
    val position: GeoPoint,
    val altitudeFeet: Int?,
    val groundSpeedKnots: Double?,
    val trackDeg: Double?,
    val category: String?,
    val isOrbiting: Boolean = false,
    val cumulativeTurnDeg: Double = 0.0,
)

data class FixedCameraRecord(
    val id: String,
    val position: GeoPoint,
    val kind: String, // speed_camera, red_light, combined, average_speed, alpr, bus_lane, pedestrian, etc.
    val speedLimitMph: Int? = null,
    val bearingDeg: Double? = null,
)

data class CrowdsourcedAlertRecord(
    val id: String,
    val kind: ThreatKind,
    val position: GeoPoint,
    val title: String,
    val confidence: Int = 1,
    val reliability: Int = 5,
    val timestampMs: Long = 0L,
    val oppositeSide: Boolean = false,
    val sabreAlertId: String? = null,
    val alertSource: String? = null,
    val canVote: Boolean = false,
    val confirmations: Int = 0,
    val headingDeg: Double? = null,
    val speedLimitMps: Double? = null,
)

data class DetectorBogeyInput(
    val id: String,
    val bandLabel: String,
    val isLaser: Boolean,
    val isKa: Boolean,
    val frequencyLabel: String,
    val strength: Int,
    val directionLabel: String,
    val muted: Boolean,
    val audioDucked: Boolean = false,
    val prioritized: Boolean = false,
)

/**
 * Pure-Kotlin Spatial Threat Fusion & Patrol Aircraft Scoring Engine.
 *
 * Unifies hardware radar detector bogeys, fixed enforcement cameras (PMTiles + ExCam),
 * ADS-B aircraft (orbiting/low-altitude/law-enforcement callsign/tail watchlist heuristics),
 * and crowdsourced police/hazard feeds into one priority-sorted threat list with 1..5 severity dots.
 */
object ThreatFusionEngine {

    private val PATROL_CALLSIGN_HINTS = listOf(
        "TROOP", "STATE", "POLICE", "SHERIFF", "CHP", "OHP", "FHP", "DPS", "GSP",
        "MSP", "NSP", "VSP", "ASP", "KHP", "THP", "WSP", "ISP", "NCBP", "SHP",
        "AIR1", "AIR2", "AIR3", "CBP", "GUARD", "HAWK", "EAGLE", "PATROL", "POL",
    )

    fun isLikelyPatrolAircraft(
        ac: AircraftTrack,
        maxAltitudeFt: Int = 5_500,
        watchlist: List<String> = emptyList(),
        blocklist: List<String> = emptyList(),
    ): Boolean {
        val cs = (ac.callsign ?: "").uppercase(Locale.US).trim()
        val reg = (ac.registration ?: "").uppercase(Locale.US).trim()
        val hex = ac.hex.uppercase(Locale.US).trim()

        if (blocklist.any { b ->
                val t = b.trim().uppercase(Locale.US)
                t.isNotEmpty() && (cs == t || reg == t || hex == t)
            }
        ) {
            return false
        }
        if (watchlist.any { w ->
                val t = w.trim().uppercase(Locale.US)
                t.isNotEmpty() && (cs.contains(t) || reg.contains(t) || hex == t)
            }
        ) {
            return true
        }
        if (PATROL_CALLSIGN_HINTS.any { cs.contains(it) || reg.endsWith("HP") || reg.endsWith("SP") || reg.endsWith("PD") }) {
            return true
        }
        val alt = ac.altitudeFeet ?: return false
        val spd = ac.groundSpeedKnots ?: 120.0
        val lowAlt = alt in 300..maxAltitudeFt
        val patrolSpeed = spd in 35.0..150.0
        val circling = ac.isOrbiting || abs(ac.cumulativeTurnDeg) >= 210.0
        val rotorcraft = ac.category.equals("A7", ignoreCase = true)
        return lowAlt && ((patrolSpeed && circling) || (rotorcraft && alt <= 3_500))
    }

    fun fuse(
        driverPos: GeoPoint,
        driverBearingDeg: Double,
        detectorBogeys: List<DetectorBogeyInput> = emptyList(),
        cameras: List<FixedCameraRecord> = emptyList(),
        aircraft: List<AircraftTrack> = emptyList(),
        crowdsourced: List<CrowdsourcedAlertRecord> = emptyList(),
        maxCameraRangeMeters: Double = 2.0 * MILE_TO_METERS,
        maxPoliceRangeMeters: Double = 5.0 * MILE_TO_METERS,
        maxAircraftRangeMeters: Double = 8.0 * MILE_TO_METERS,
        filters: AlertFilterSettings? = null,
        driverSpeedMph: Double = 60.0,
        acknowledgedIds: Set<String> = emptySet(),
        unitMetric: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        forwardPath: List<GeoPoint> = emptyList(),
    ): List<MapThreat> {
        val effCameraRange = filters?.let { it.cameraRangeMiles * MILE_TO_METERS } ?: maxCameraRangeMeters
        val effPoliceRange = filters?.let { it.policeRangeMiles * MILE_TO_METERS } ?: maxPoliceRangeMeters
        val effAircraftRange = filters?.let { it.aircraftRangeMiles * MILE_TO_METERS } ?: maxAircraftRangeMeters
        val aheadCone = filters?.aheadConeDegrees ?: 60.0
        val activationMph = filters?.activationSpeedMph ?: 0
        val belowActivationSpeed = activationMph > 0 && driverSpeedMph < activationMph
        val maxAgeMs = (filters?.maxReportAgeMinutes ?: 45) * 60_000L
        val pathLengthMeters = polylineLengthMeters(forwardPath)

        val out = mutableListOf<MapThreat>()

        // 1. Hardware Radar Detector Bogeys (Laser and strong Ka ALWAYS bypass activation speed gate!)
        for (b in detectorBogeys) {
            val id = "rd_${b.id}"
            val ack = id in acknowledgedIds
            val sev = when {
                b.isLaser -> ThreatSeverity.CRITICAL
                b.isKa && (b.strength >= 4 || b.prioritized) -> ThreatSeverity.CRITICAL
                b.isKa -> ThreatSeverity.HIGH
                b.prioritized || b.strength >= 5 -> ThreatSeverity.MEDIUM
                else -> ThreatSeverity.ADVISORY
            }
            val dots = when {
                b.isLaser -> 5
                b.isKa && b.strength >= 6 -> 5
                b.isKa -> 4
                b.strength >= 5 -> 3
                b.strength >= 3 -> 2
                else -> 1
            }
            val title = if (b.isLaser) {
                "LASER · ${b.frequencyLabel}"
            } else {
                "${b.bandLabel} ${b.frequencyLabel} (${b.directionLabel})"
            }
            out.add(
                MapThreat(
                    id = id,
                    kind = if (b.isLaser) ThreatKind.LASER else ThreatKind.RADAR,
                    severity = sev,
                    position = driverPos,
                    title = title,
                    subtitle = buildString {
                        append("Signal ${b.strength}/8")
                        if (b.muted) append(" · Muted")
                        else if (b.audioDucked) append(" · Ducked")
                    },
                    distanceMeters = 0.0,
                    relativeBearingDeg = 0.0,
                    active = true,
                    muted = b.muted || ack,
                    audioDucked = b.audioDucked && !b.muted && !ack,
                    acknowledged = ack,
                    severityDots = dots,
                ),
            )
        }

        // 2. Crowdsourced Police & Road Hazards (strict path-of-travel gating — never notify behind or off-path!)
        for (cs in crowdsourced) {
            val dist = driverPos.distanceMetersTo(cs.position)
            if (dist > effPoliceRange) continue

            val bearingTo = driverPos.bearingDegreesTo(cs.position)
            val relBearing = normalizeSignedDeltaDeg(driverBearingDeg, bearingTo)
            val parked = driverSpeedMph < 3.0

            val pathEval = evaluatePathOfTravel(
                driverPos = driverPos,
                driverBearingDeg = driverBearingDeg,
                driverSpeedMph = driverSpeedMph,
                targetPos = cs.position,
                targetHeadingDeg = cs.headingDeg,
                explicitOpposite = cs.oppositeSide,
                allowOpposite = cs.kind == ThreatKind.POLICE && (filters?.alertPoliceOpposite ?: true),
                aheadConeDeg = aheadCone,
                forwardPath = forwardPath,
                pathLengthMeters = pathLengthMeters,
            )

            val isOpposite = pathEval.isOpposite
            val isLearnedPothole = cs.kind == ThreatKind.POTHOLE &&
                cs.id.startsWith(PotholeAutoMapEngine.LEARNED_POTHOLE_ID_PREFIX)
            if (filters != null) {
                if (!isLearnedPothole && cs.timestampMs > 0L && (nowMs - cs.timestampMs) > maxAgeMs) continue
                val allowed = when (cs.kind) {
                    ThreatKind.POLICE -> filters.alertPolice && (!isOpposite || filters.alertPoliceOpposite)
                    ThreatKind.ACCIDENT -> filters.alertAccidents
                    ThreatKind.ANIMAL -> filters.alertAnimals
                    ThreatKind.POTHOLE -> isLearnedPothole || filters.alertPotholes
                    ThreatKind.STOPPED_VEHICLE, ThreatKind.OBJECT_ON_ROAD, ThreatKind.HAZARD -> filters.alertHazards
                    ThreatKind.CAMERA -> filters.alertCameras
                    ThreatKind.ALPR -> filters.alertAlprCameras
                    else -> true
                }
                if (!allowed) continue
            }

            val inPath = pathEval.inPathOfTravel
            // Keep off-path / parked alerts as quiet map markers within configured radius (closer cutoff behind)
            // while keeping inPathOfTravel=false & muted=true so they never trigger audio or tactical rail banners.
            val offPathMaxDist = if (abs(relBearing) > 120.0) 1.0 * MILE_TO_METERS else min(effPoliceRange, 4.0 * MILE_TO_METERS)
            if (!inPath && !parked && dist > offPathMaxDist) continue
            // Learned potholes on opposite side of divided roads should never alert
            if (isLearnedPothole && isOpposite) continue

            val id = "cs_${cs.id}"
            val ack = id in acknowledgedIds
            val sev = when {
                cs.kind == ThreatKind.POLICE && inPath && dist <= 1.2 * MILE_TO_METERS -> ThreatSeverity.HIGH
                cs.kind == ThreatKind.POLICE && inPath -> ThreatSeverity.MEDIUM
                isLearnedPothole && inPath && dist <= 350.0 && cs.confidence >= 3 -> ThreatSeverity.HIGH
                isLearnedPothole && inPath && dist <= 650.0 -> ThreatSeverity.MEDIUM
                cs.kind == ThreatKind.ACCIDENT && inPath && dist <= 1.0 * MILE_TO_METERS -> ThreatSeverity.MEDIUM
                else -> ThreatSeverity.ADVISORY
            }
            val dots = when {
                cs.kind == ThreatKind.POLICE && inPath && dist <= 0.8 * MILE_TO_METERS -> 5
                cs.kind == ThreatKind.POLICE && inPath && dist <= 2.0 * MILE_TO_METERS -> 4
                cs.kind == ThreatKind.POLICE && inPath -> 3
                isLearnedPothole && inPath && dist <= 350.0 -> 4
                isLearnedPothole && inPath -> 3
                cs.kind == ThreatKind.ACCIDENT && inPath -> 3
                else -> (cs.confidence.coerceIn(1, 2))
            }
            val baseSub = formatDistanceDirection(dist, relBearing, unitMetric)
            val sub = buildString {
                append(baseSub)
                if (isOpposite && cs.kind == ThreatKind.POLICE) append(" · Opp")
                if (isLearnedPothole) {
                    append(" · ${cs.confirmations.coerceAtLeast(1)}×")
                } else if (cs.confirmations > 0) {
                    append(" · ${cs.confirmations}👍")
                }
            }
            out.add(
                MapThreat(
                    id = id,
                    kind = cs.kind,
                    severity = sev,
                    position = cs.position,
                    title = cs.title,
                    subtitle = sub,
                    distanceMeters = dist,
                    relativeBearingDeg = relBearing,
                    active = true,
                    muted = ack || belowActivationSpeed || !inPath,
                    acknowledged = ack,
                    severityDots = dots,
                    sabreAlertId = cs.sabreAlertId,
                    canVote = cs.canVote && cs.sabreAlertId != null,
                    confirmations = cs.confirmations,
                    inPathOfTravel = inPath,
                ),
            )
        }

        // 3. Fixed Speed, Red-Light, Section & ALPR Cameras
        for (cam in cameras) {
            val isAlpr = cam.kind.equals("alpr", ignoreCase = true) || cam.kind.equals("flock", ignoreCase = true)
            if (filters != null) {
                if (isAlpr && !filters.alertAlprCameras) continue
                if (!isAlpr && !filters.alertCameras) continue
            }
            val dist = driverPos.distanceMetersTo(cam.position)
            if (dist > effCameraRange) continue
            val bearingTo = driverPos.bearingDegreesTo(cam.position)
            val relBearing = normalizeSignedDeltaDeg(driverBearingDeg, bearingTo)
            val parked = driverSpeedMph < 3.0
            val camPath = evaluatePathOfTravel(
                driverPos = driverPos,
                driverBearingDeg = driverBearingDeg,
                driverSpeedMph = driverSpeedMph,
                targetPos = cam.position,
                targetHeadingDeg = cam.bearingDeg,
                explicitOpposite = false,
                allowOpposite = false,
                aheadConeDeg = aheadCone.coerceAtMost(50.0),
                forwardPath = forwardPath,
                pathLengthMeters = pathLengthMeters,
            )
            val inPath = camPath.inPathOfTravel
            if (!inPath && !parked && dist > 400.0) continue

            val id = "cam_${cam.id}"
            val ack = id in acknowledgedIds
            val label = buildString {
                append(
                    when (cam.kind.lowercase(Locale.US)) {
                        "traffic_signals", "red_light" -> "Red Light Camera"
                        "combined", "red_light_speed" -> "Speed + Red Light Cam"
                        "average_speed", "section_start", "section_end" -> "Avg Speed Zone"
                        "alpr", "flock" -> "ALPR / Plate Reader"
                        "bus_lane" -> "Bus Lane Camera"
                        "pedestrian" -> "Crosswalk Camera"
                        "lane_control" -> "Lane Control Camera"
                        "weight", "height" -> "Weight/Height Camera"
                        "overtaking" -> "No-Overtaking Cam"
                        "distance" -> "Following Dist Cam"
                        else -> "Speed Camera"
                    },
                )
                if (cam.speedLimitMph != null) {
                    val spdTxt = if (unitMetric) "${(cam.speedLimitMph * 1.60934).toInt()} km/h" else "${cam.speedLimitMph} mph"
                    append(" ($spdTxt)")
                }
            }
            val closeAhead = inPath && dist <= 800.0
            out.add(
                MapThreat(
                    id = id,
                    kind = if (isAlpr) ThreatKind.ALPR else ThreatKind.CAMERA,
                    severity = if (closeAhead && !isAlpr) ThreatSeverity.MEDIUM else ThreatSeverity.ADVISORY,
                    position = cam.position,
                    title = label,
                    subtitle = formatDistanceDirection(dist, relBearing, unitMetric),
                    distanceMeters = dist,
                    relativeBearingDeg = relBearing,
                    active = true,
                    muted = ack || belowActivationSpeed || !inPath,
                    acknowledged = ack,
                    severityDots = if (closeAhead && !isAlpr) 3 else 2,
                    inPathOfTravel = inPath,
                ),
            )
        }

        // 4. ADS-B Patrol Aircraft
        if (filters == null || filters.alertAircraft) {
            val maxAlt = filters?.maxAircraftAltitudeFt ?: 5_500
            val patrolOnly = filters?.patrolAircraftOnly ?: false
            val watch = filters?.aircraftWatchlist ?: emptyList()
            val block = filters?.aircraftBlocklist ?: emptyList()

            for (ac in aircraft) {
                val dist = driverPos.distanceMetersTo(ac.position)
                if (dist > effAircraftRange) continue
                val patrol = isLikelyPatrolAircraft(ac, maxAlt, watch, block)
                val alt = ac.altitudeFeet ?: 10_000
                if (patrolOnly && !patrol) continue
                if (!patrol && alt > maxAlt.coerceAtMost(4_000)) continue

                val id = "ac_${ac.hex}"
                val ack = id in acknowledgedIds
                val bearingTo = driverPos.bearingDegreesTo(ac.position)
                val relBearing = normalizeSignedDeltaDeg(driverBearingDeg, bearingTo)
                val tag = ac.callsign?.takeIf { it.isNotBlank() } ?: ac.registration ?: ac.hex.uppercase(Locale.US)
                val isHeli = ac.category.equals("A7", ignoreCase = true)
                val typeWord = if (isHeli) "Heli" else "Aircraft"
                val sev = if (patrol && dist <= 4.0 * MILE_TO_METERS) ThreatSeverity.HIGH else ThreatSeverity.ADVISORY
                val dots = when {
                    patrol && ac.isOrbiting && dist <= 4.0 * MILE_TO_METERS -> 5
                    patrol && dist <= 4.0 * MILE_TO_METERS -> 4
                    patrol -> 3
                    else -> 2
                }

                out.add(
                    MapThreat(
                        id = id,
                        kind = ThreatKind.AIRCRAFT,
                        severity = sev,
                        position = ac.position,
                        title = if (patrol) "Patrol $typeWord $tag" else "Low $typeWord $tag",
                        subtitle = "${formatDistance(dist, unitMetric)} · ${alt} ft" + if (ac.isOrbiting) " · Orbiting" else "",
                        distanceMeters = dist,
                        relativeBearingDeg = relBearing,
                        active = true,
                        muted = ack || belowActivationSpeed,
                        acknowledged = ack,
                        severityDots = dots,
                    ),
                )
            }
        }

        // Sort: unmuted/in-path first, then highest severity, then most severity dots, then closest distance
        return out.sortedWith(
            compareBy<MapThreat> { it.muted || it.acknowledged || !it.inPathOfTravel }
                .thenBy { it.severity.ordinal }
                .thenByDescending { it.severityDots }
                .thenBy { it.distanceMeters },
        )
    }

    private data class PathEvalResult(
        val inPathOfTravel: Boolean,
        val isOpposite: Boolean,
    )

    private data class PathProjection(
        val distToPathMeters: Double,
        val alongPathMeters: Double,
        val localBearingDeg: Double,
    )

    /**
     * Evaluates whether a spatial report/camera is genuinely ahead in the driver's path of travel.
     *
     * - While parked (< 3 mph): never notifies (no defined path of travel).
     * - When a forward route/road polyline covers the target's distance: requires matching within
     *   a tight 55 m corridor ahead along the polyline AND aligned road heading (rejecting cross
     *   streets, overpasses, and parallel roads).
     * - When free-driving without a path polyline: strictly rejects anything behind/beside the
     *   vehicle (`forwardM <= 20 m` or `|relBearing| > 75°`), enforces a tapered lateral corridor
     *   (never a multi-mile-wide cone), and rejects perpendicular cross-street headings (`50°..130°`).
     */
    private fun evaluatePathOfTravel(
        driverPos: GeoPoint,
        driverBearingDeg: Double,
        driverSpeedMph: Double,
        targetPos: GeoPoint,
        targetHeadingDeg: Double?,
        explicitOpposite: Boolean,
        allowOpposite: Boolean,
        aheadConeDeg: Double,
        forwardPath: List<GeoPoint>,
        pathLengthMeters: Double,
    ): PathEvalResult {
        val rawHeadingDiff = targetHeadingDeg?.let { abs(normalizeSignedDeltaDeg(driverBearingDeg, it)) }
        val defaultOpposite = explicitOpposite || (rawHeadingDiff != null && rawHeadingDiff >= 130.0)

        // When parked (< 3 mph), GPS bearing is unreliable and there is no active path of travel
        if (driverSpeedMph < 3.0) {
            return PathEvalResult(inPathOfTravel = false, isOpposite = defaultOpposite)
        }

        val dist = driverPos.distanceMetersTo(targetPos)
        val bearingTo = driverPos.bearingDegreesTo(targetPos)
        val relBearing = normalizeSignedDeltaDeg(driverBearingDeg, bearingTo)
        val absRel = abs(relBearing)

        // 1. If we have a forward road / active navigation route covering this range, match strictly to it
        if (forwardPath.size >= 2 && dist <= pathLengthMeters + 80.0) {
            val proj = projectOntoForwardPath(targetPos, forwardPath)
            if (proj != null) {
                val localHeadingDiff = targetHeadingDeg?.let { abs(normalizeSignedDeltaDeg(proj.localBearingDeg, it)) }
                val isOpp = explicitOpposite || (localHeadingDiff != null && localHeadingDiff >= 130.0)
                val isPerpendicular = localHeadingDiff != null && localHeadingDiff in 50.0..130.0

                // Must be ahead along our route/road (not behind us), inside the road corridor,
                // not on a crossing street, and either same-direction or allowed opposite-side police.
                // Divided interstates often separate opposing carriageways by 60–110 m, so allow a wider
                // lateral corridor specifically for opposite-side police when alertPoliceOpposite is enabled.
                val aheadAlongPath = proj.alongPathMeters >= 15.0 && !(proj.alongPathMeters < 80.0 && absRel > 95.0)
                val corridorWidth = if (isOpp && allowOpposite) {
                    OPPOSITE_POLICE_CORRIDOR_WIDTH_METERS
                } else {
                    ROUTE_CORRIDOR_WIDTH_METERS
                }
                val onRoadCorridor = proj.distToPathMeters <= corridorWidth
                val directionOk = !isPerpendicular && (!isOpp || allowOpposite)
                return PathEvalResult(
                    inPathOfTravel = aheadAlongPath && onRoadCorridor && directionOk,
                    isOpposite = isOpp,
                )
            }
        }

        // 2. Dead-reckoning path-of-travel corridor (when free-driving or beyond traced road length)
        val relRad = absRel * PI / 180.0
        val forwardM = dist * cos(relRad)
        val crossTrackM = dist * sin(relRad)

        // Strictly reject anything behind or beside the driver
        if (forwardM <= 20.0 || absRel > 75.0) {
            return PathEvalResult(inPathOfTravel = false, isOpposite = defaultOpposite)
        }

        // Reject perpendicular cross-street / overpass traffic when WzSabre provides alert heading
        val isPerpendicular = rawHeadingDiff != null && rawHeadingDiff in 50.0..130.0
        if (isPerpendicular) {
            return PathEvalResult(inPathOfTravel = false, isOpposite = false)
        }
        if (defaultOpposite && !allowOpposite) {
            return PathEvalResult(inPathOfTravel = false, isOpposite = true)
        }

        // Tapered forward corridor: tracks road curves closely without alerting on parallel highways
        val effectiveCone = aheadConeDeg.coerceIn(15.0, 45.0)
        val corridorOk = when {
            dist <= 160.0 -> absRel <= effectiveCone.coerceAtLeast(35.0) && crossTrackM <= 75.0
            dist <= 450.0 -> absRel <= effectiveCone.coerceAtMost(32.0) && crossTrackM <= 150.0
            else -> {
                val maxCrossTrack = max(150.0, dist * 0.20).coerceAtMost(500.0)
                absRel <= effectiveCone.coerceAtMost(26.0) && crossTrackM <= maxCrossTrack
            }
        }
        return PathEvalResult(inPathOfTravel = corridorOk, isOpposite = defaultOpposite)
    }

    private fun polylineLengthMeters(points: List<GeoPoint>): Double {
        if (points.size < 2) return 0.0
        var total = 0.0
        for (i in 0 until points.lastIndex) {
            total += points[i].distanceMetersTo(points[i + 1])
        }
        return total
    }

    private fun projectOntoForwardPath(target: GeoPoint, path: List<GeoPoint>): PathProjection? {
        if (path.size < 2) return null
        val cosLat = cos(target.lat * PI / 180.0).coerceAtLeast(0.1)
        val mLat = 111_320.0
        val mLon = 111_320.0 * cosLat

        var bestDist = Double.MAX_VALUE
        var bestAlong = 0.0
        var bestBearing = 0.0
        var accAlong = 0.0

        for (i in 0 until path.lastIndex) {
            val a = path[i]
            val b = path[i + 1]
            val segLen = a.distanceMetersTo(b)
            if (segLen < 0.5) continue

            val ax = (a.lon - target.lon) * mLon
            val ay = (a.lat - target.lat) * mLat
            val bx = (b.lon - target.lon) * mLon
            val by = (b.lat - target.lat) * mLat
            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq > 1e-6) (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0) else 0.0
            val px = ax + dx * t
            val py = ay + dy * t
            val d = sqrt(px * px + py * py)
            if (d < bestDist) {
                bestDist = d
                bestAlong = accAlong + segLen * t
                bestBearing = a.bearingDegreesTo(b)
            }
            accAlong += segLen
        }
        return if (bestDist.isFinite() && bestDist < Double.MAX_VALUE) {
            PathProjection(bestDist, bestAlong, bestBearing)
        } else null
    }

    private const val ROUTE_CORRIDOR_WIDTH_METERS = 65.0
    private const val OPPOSITE_POLICE_CORRIDOR_WIDTH_METERS = 115.0

    private fun formatDistance(meters: Double, metric: Boolean): String {
        return if (metric) {
            val km = meters / 1000.0
            if (km < 0.4) "${meters.toInt()} m" else String.format(Locale.US, "%.1f km", km)
        } else {
            val mi = meters / MILE_TO_METERS
            if (mi < 0.2) "${(meters * 3.28084).toInt()} ft" else String.format(Locale.US, "%.1f mi", mi)
        }
    }

    private fun formatDistanceDirection(meters: Double, relBearingDeg: Double, metric: Boolean): String {
        val dir = when {
            abs(relBearingDeg) <= 35.0 -> "ahead"
            relBearingDeg in 35.0..135.0 -> "right"
            relBearingDeg in -135.0..-35.0 -> "left"
            else -> "behind"
        }
        return "${formatDistance(meters, metric)} $dir"
    }
}

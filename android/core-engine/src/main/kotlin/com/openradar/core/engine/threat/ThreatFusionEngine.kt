package com.openradar.core.engine.threat

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.model.normalizeSignedDeltaDeg
import com.openradar.core.engine.settings.AlertFilterSettings
import java.util.Locale
import kotlin.math.abs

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
    ): List<MapThreat> {
        val effCameraRange = filters?.let { it.cameraRangeMiles * MILE_TO_METERS } ?: maxCameraRangeMeters
        val effPoliceRange = filters?.let { it.policeRangeMiles * MILE_TO_METERS } ?: maxPoliceRangeMeters
        val effAircraftRange = filters?.let { it.aircraftRangeMiles * MILE_TO_METERS } ?: maxAircraftRangeMeters
        val aheadCone = filters?.aheadConeDegrees ?: 60.0
        val activationMph = filters?.activationSpeedMph ?: 0
        val belowActivationSpeed = activationMph > 0 && driverSpeedMph < activationMph
        val maxAgeMs = (filters?.maxReportAgeMinutes ?: 45) * 60_000L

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
                    subtitle = "Signal ${b.strength}/8" + if (b.muted) " · Muted" else "",
                    distanceMeters = 0.0,
                    relativeBearingDeg = 0.0,
                    active = true,
                    muted = b.muted || ack,
                    acknowledged = ack,
                    severityDots = dots,
                ),
            )
        }

        // 2. Crowdsourced Police & Road Hazards
        for (cs in crowdsourced) {
            val isOpposite = cs.oppositeSide || (
                cs.headingDeg != null &&
                    abs(normalizeSignedDeltaDeg(driverBearingDeg, cs.headingDeg)) > 135.0
                )
            if (filters != null) {
                if (cs.timestampMs > 0L && (nowMs - cs.timestampMs) > maxAgeMs) continue
                val allowed = when (cs.kind) {
                    ThreatKind.POLICE -> filters.alertPolice && (!isOpposite || filters.alertPoliceOpposite)
                    ThreatKind.ACCIDENT -> filters.alertAccidents
                    ThreatKind.ANIMAL -> filters.alertAnimals
                    ThreatKind.POTHOLE -> filters.alertPotholes
                    ThreatKind.STOPPED_VEHICLE, ThreatKind.OBJECT_ON_ROAD, ThreatKind.HAZARD -> filters.alertHazards
                    ThreatKind.CAMERA -> filters.alertCameras
                    ThreatKind.ALPR -> filters.alertAlprCameras
                    else -> true
                }
                if (!allowed) continue
            }

            val dist = driverPos.distanceMetersTo(cs.position)
            if (dist > effPoliceRange) continue
            val bearingTo = driverPos.bearingDegreesTo(cs.position)
            val relBearing = normalizeSignedDeltaDeg(driverBearingDeg, bearingTo)
            val parked = driverSpeedMph < 3.0
            val ahead = parked || abs(relBearing) <= aheadCone
            if (!ahead && dist > 1.0 * MILE_TO_METERS) continue

            val id = "cs_${cs.id}"
            val ack = id in acknowledgedIds
            val sev = when {
                cs.kind == ThreatKind.POLICE && ahead && dist <= 1.2 * MILE_TO_METERS -> ThreatSeverity.HIGH
                cs.kind == ThreatKind.POLICE && ahead -> ThreatSeverity.MEDIUM
                cs.kind == ThreatKind.ACCIDENT && ahead && dist <= 1.0 * MILE_TO_METERS -> ThreatSeverity.MEDIUM
                else -> ThreatSeverity.ADVISORY
            }
            val dots = when {
                cs.kind == ThreatKind.POLICE && ahead && dist <= 0.8 * MILE_TO_METERS -> 5
                cs.kind == ThreatKind.POLICE && ahead && dist <= 2.0 * MILE_TO_METERS -> 4
                cs.kind == ThreatKind.POLICE -> 3
                cs.kind == ThreatKind.ACCIDENT -> 3
                else -> (cs.confidence.coerceIn(1, 3))
            }
            val baseSub = formatDistanceDirection(dist, relBearing, unitMetric)
            val sub = buildString {
                append(baseSub)
                if (isOpposite && cs.kind == ThreatKind.POLICE) append(" · Opp")
                if (cs.confirmations > 0) append(" · ${cs.confirmations}👍")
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
                    muted = ack || belowActivationSpeed,
                    acknowledged = ack,
                    severityDots = dots,
                    sabreAlertId = cs.sabreAlertId,
                    canVote = cs.canVote && cs.sabreAlertId != null,
                    confirmations = cs.confirmations,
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
            val ahead = parked || abs(relBearing) <= aheadCone.coerceAtMost(55.0)
            if (!ahead && dist > 400.0) continue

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
            val closeAhead = ahead && dist <= 800.0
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
                    muted = ack || belowActivationSpeed,
                    acknowledged = ack,
                    severityDots = if (closeAhead && !isAlpr) 3 else 2,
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

        // Sort: unmuted/unacknowledged first, then highest severity, then most severity dots, then closest distance
        return out.sortedWith(
            compareBy<MapThreat> { it.muted || it.acknowledged }
                .thenBy { it.severity.ordinal }
                .thenByDescending { it.severityDots }
                .thenBy { it.distanceMeters },
        )
    }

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

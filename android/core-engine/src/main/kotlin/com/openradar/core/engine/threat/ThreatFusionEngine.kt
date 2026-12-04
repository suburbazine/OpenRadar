package com.openradar.core.engine.threat

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.model.normalizeSignedDeltaDeg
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
    val kind: String, // speed_camera, red_light, average_speed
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
)

/**
 * Pure-Kotlin Spatial Threat Fusion & Patrol Aircraft Scoring Engine.
 *
 * Unifies hardware radar detector bogeys, fixed enforcement cameras, ADS-B aircraft
 * (with low-altitude / orbiting / law-enforcement callsign patrol heuristics), and
 * crowdsourced police/hazard feeds into one priority-sorted threat list.
 */
object ThreatFusionEngine {

    private val PATROL_CALLSIGN_HINTS = listOf(
        "TROOP", "STATE", "POLICE", "SHERIFF", "CHP", "OHP", "FHP", "DPS", "GSP",
        "MSP", "NSP", "VSP", "ASP", "KHP", "AIR1", "AIR2", "CBP", "GUARD",
    )

    fun isLikelyPatrolAircraft(ac: AircraftTrack): Boolean {
        val cs = (ac.callsign ?: "").uppercase(Locale.US).trim()
        val reg = (ac.registration ?: "").uppercase(Locale.US).trim()
        if (PATROL_CALLSIGN_HINTS.any { cs.contains(it) || reg.endsWith("HP") || reg.endsWith("SP") }) {
            return true
        }
        val alt = ac.altitudeFeet ?: return false
        val spd = ac.groundSpeedKnots ?: 120.0
        val lowAlt = alt in 300..5_500
        val patrolSpeed = spd in 35.0..145.0
        val circling = ac.isOrbiting || abs(ac.cumulativeTurnDeg) >= 210.0
        val rotorcraft = ac.category.equals("A7", ignoreCase = true)
        return lowAlt && ((patrolSpeed && circling) || (rotorcraft && alt <= 3_000))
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
    ): List<MapThreat> {
        val out = mutableListOf<MapThreat>()

        // 1. Hardware Radar Detector Bogeys (anchored slightly ahead/behind driver for map visibility)
        for (b in detectorBogeys) {
            val sev = when {
                b.isLaser -> ThreatSeverity.CRITICAL
                b.isKa && b.strength >= 4 -> ThreatSeverity.CRITICAL
                b.isKa -> ThreatSeverity.HIGH
                b.strength >= 5 -> ThreatSeverity.MEDIUM
                else -> ThreatSeverity.ADVISORY
            }
            val title = if (b.isLaser) {
                "LASER · ${b.frequencyLabel}"
            } else {
                "${b.bandLabel} ${b.frequencyLabel} (${b.directionLabel})"
            }
            out.add(
                MapThreat(
                    id = "rd_${b.id}",
                    kind = if (b.isLaser) ThreatKind.LASER else ThreatKind.RADAR,
                    severity = sev,
                    position = driverPos,
                    title = title,
                    subtitle = "Signal ${b.strength}/8" + if (b.muted) " · Muted" else "",
                    distanceMeters = 0.0,
                    relativeBearingDeg = 0.0,
                    active = true,
                    muted = b.muted,
                ),
            )
        }

        // 2. Crowdsourced Police & Hazards
        for (cs in crowdsourced) {
            val dist = driverPos.distanceMetersTo(cs.position)
            if (dist > maxPoliceRangeMeters) continue
            val bearingTo = driverPos.bearingDegreesTo(cs.position)
            val relBearing = normalizeSignedDeltaDeg(driverBearingDeg, bearingTo)
            val ahead = abs(relBearing) <= 60.0
            if (!ahead && dist > 1.0 * MILE_TO_METERS) continue

            val sev = when {
                cs.kind == ThreatKind.POLICE && ahead && dist <= 1.2 * MILE_TO_METERS -> ThreatSeverity.HIGH
                cs.kind == ThreatKind.POLICE && ahead -> ThreatSeverity.MEDIUM
                else -> ThreatSeverity.ADVISORY
            }
            out.add(
                MapThreat(
                    id = "cs_${cs.id}",
                    kind = cs.kind,
                    severity = sev,
                    position = cs.position,
                    title = cs.title,
                    subtitle = formatDistanceDirection(dist, relBearing),
                    distanceMeters = dist,
                    relativeBearingDeg = relBearing,
                    active = true,
                ),
            )
        }

        // 3. Fixed Speed & Red-Light Cameras
        for (cam in cameras) {
            val dist = driverPos.distanceMetersTo(cam.position)
            if (dist > maxCameraRangeMeters) continue
            val bearingTo = driverPos.bearingDegreesTo(cam.position)
            val relBearing = normalizeSignedDeltaDeg(driverBearingDeg, bearingTo)
            val ahead = abs(relBearing) <= 55.0
            if (!ahead && dist > 400.0) continue

            val label = buildString {
                append(
                    when (cam.kind.lowercase(Locale.US)) {
                        "traffic_signals", "red_light" -> "Red Light Camera"
                        "average_speed" -> "Avg Speed Zone"
                        else -> "Speed Camera"
                    },
                )
                if (cam.speedLimitMph != null) append(" (${cam.speedLimitMph} mph)")
            }
            out.add(
                MapThreat(
                    id = "cam_${cam.id}",
                    kind = ThreatKind.CAMERA,
                    severity = if (ahead && dist <= 800.0) ThreatSeverity.MEDIUM else ThreatSeverity.ADVISORY,
                    position = cam.position,
                    title = label,
                    subtitle = formatDistanceDirection(dist, relBearing),
                    distanceMeters = dist,
                    relativeBearingDeg = relBearing,
                    active = true,
                ),
            )
        }

        // 4. ADS-B Patrol Aircraft
        for (ac in aircraft) {
            val dist = driverPos.distanceMetersTo(ac.position)
            if (dist > maxAircraftRangeMeters) continue
            val patrol = isLikelyPatrolAircraft(ac)
            val alt = ac.altitudeFeet ?: 10_000
            if (!patrol && alt > 4_000) continue

            val bearingTo = driverPos.bearingDegreesTo(ac.position)
            val relBearing = normalizeSignedDeltaDeg(driverBearingDeg, bearingTo)
            val tag = ac.callsign?.takeIf { it.isNotBlank() } ?: ac.registration ?: ac.hex.uppercase(Locale.US)
            val sev = if (patrol && dist <= 4.0 * MILE_TO_METERS) ThreatSeverity.HIGH else ThreatSeverity.ADVISORY

            out.add(
                MapThreat(
                    id = "ac_${ac.hex}",
                    kind = ThreatKind.AIRCRAFT,
                    severity = sev,
                    position = ac.position,
                    title = if (patrol) "Patrol Aircraft $tag" else "Low Aircraft $tag",
                    subtitle = "${formatMiles(dist)} · ${alt} ft" + if (ac.isOrbiting) " · Orbiting" else "",
                    distanceMeters = dist,
                    relativeBearingDeg = relBearing,
                    active = true,
                ),
            )
        }

        // Sort: unmuted first, then highest severity, then closest distance
        return out.sortedWith(
            compareBy<MapThreat> { it.muted }
                .thenBy { it.severity.ordinal }
                .thenBy { it.distanceMeters },
        )
    }

    private fun formatMiles(meters: Double): String {
        val mi = meters / MILE_TO_METERS
        return if (mi < 0.2) "${(meters * 3.28084).toInt()} ft" else String.format(Locale.US, "%.1f mi", mi)
    }

    private fun formatDistanceDirection(meters: Double, relBearingDeg: Double): String {
        val dir = when {
            abs(relBearingDeg) <= 35.0 -> "ahead"
            relBearingDeg in 35.0..135.0 -> "right"
            relBearingDeg in -135.0..-35.0 -> "left"
            else -> "behind"
        }
        return "${formatMiles(meters)} $dir"
    }
}

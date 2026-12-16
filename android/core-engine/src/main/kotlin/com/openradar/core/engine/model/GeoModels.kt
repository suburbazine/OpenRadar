package com.openradar.core.engine.model

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

const val EARTH_RADIUS_M = 6_371_008.8
const val MPS_TO_MPH = 2.2369362920544
const val MPS_TO_KPH = 3.6
const val MILE_TO_METERS = 1_609.344

@Serializable
data class GeoPoint(
    val lat: Double,
    val lon: Double,
) {
    fun isValid(): Boolean =
        lat.isFinite() && lon.isFinite() &&
            lat in -90.0..90.0 && lon in -180.0..180.0 &&
            !(kotlin.math.abs(lat) < 1e-6 && kotlin.math.abs(lon) < 1e-6)

    fun distanceMetersTo(other: GeoPoint): Double {
        val lat1 = Math.toRadians(lat)
        val lat2 = Math.toRadians(other.lat)
        val dLat = lat2 - lat1
        val dLon = Math.toRadians(other.lon - lon)
        val sinLat = sin(dLat * 0.5)
        val sinLon = sin(dLon * 0.5)
        val a = sinLat * sinLat + cos(lat1) * cos(lat2) * sinLon * sinLon
        val c = 2.0 * atan2(sqrt(a.coerceIn(0.0, 1.0)), sqrt((1.0 - a).coerceIn(0.0, 1.0)))
        return EARTH_RADIUS_M * c
    }

    fun bearingDegreesTo(other: GeoPoint): Double {
        val lat1 = Math.toRadians(lat)
        val lat2 = Math.toRadians(other.lat)
        val dLon = Math.toRadians(other.lon - lon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return normalizeBearingDeg(Math.toDegrees(atan2(y, x)))
    }

    fun offsetBy(distanceMeters: Double, bearingDeg: Double): GeoPoint {
        if (kotlin.math.abs(distanceMeters) < 1e-6) return this
        val angDist = distanceMeters / EARTH_RADIUS_M
        val brng = Math.toRadians(bearingDeg)
        val lat1 = Math.toRadians(lat)
        val lon1 = Math.toRadians(lon)

        val sinLat1 = sin(lat1)
        val cosLat1 = cos(lat1)
        val sinAng = sin(angDist)
        val cosAng = cos(angDist)

        val sinLat2 = (sinLat1 * cosAng + cosLat1 * sinAng * cos(brng)).coerceIn(-1.0, 1.0)
        val lat2 = asin(sinLat2)
        val y = sin(brng) * sinAng * cosLat1
        val x = cosAng - sinLat1 * sinLat2
        val lon2 = lon1 + atan2(y, x)

        val normLon = ((Math.toDegrees(lon2) + 540.0) % 360.0) - 180.0
        return GeoPoint(
            lat = Math.toDegrees(lat2).coerceIn(-85.0511, 85.0511),
            lon = normLon,
        )
    }

    companion object {
        private const val WORLD_CIRCUMFERENCE_M = 40_075_016.686

        /** MapLibre 512px tile meters-per-dp-pixel at latitude & zoom. */
        fun metersPerDpPixel(lat: Double, zoom: Double): Double {
            val cosLat = cos(Math.toRadians(lat.coerceIn(-85.0, 85.0))).coerceAtLeast(0.05)
            return (WORLD_CIRCUMFERENCE_M * cosLat) / (512.0 * Math.pow(2.0, zoom))
        }

        /** Solve MapLibre zoom level so [meters] spans [dpPixels]. */
        fun zoomForMeters(lat: Double, meters: Double, dpPixels: Double): Double {
            val safeMeters = meters.coerceAtLeast(10.0)
            val safeDp = dpPixels.coerceAtLeast(16.0)
            val cosLat = cos(Math.toRadians(lat.coerceIn(-85.0, 85.0))).coerceAtLeast(0.05)
            val mPerDp = safeMeters / safeDp
            val ratio = (WORLD_CIRCUMFERENCE_M * cosLat) / (512.0 * mPerDp)
            return (ln(ratio.coerceAtLeast(1.0)) / ln(2.0))
        }
    }
}

fun normalizeBearingDeg(deg: Double): Double {
    if (!deg.isFinite()) return 0.0
    val m = deg % 360.0
    return if (m < 0.0) m + 360.0 else m
}

/** Shortest signed delta from [fromDeg] to [toDeg] in [-180.0, +180.0]. */
fun normalizeSignedDeltaDeg(fromDeg: Double, toDeg: Double): Double {
    var d = (toDeg - fromDeg) % 360.0
    if (d > 180.0) d -= 360.0
    if (d < -180.0) d += 360.0
    return d
}

enum class GpsHealthState {
    RACEBOX_LOCK,
    SYSTEM_LOCK,
    VISUAL_DR,
    ACQUIRING,
    NO_FIX,
}

enum class GpsSourceKind {
    RACEBOX_BLE,
    SYSTEM_HIGH_RATE,
    SYSTEM_GPS,
    COMMA_GNSS,
    VISUAL_DR,
    NONE,
}

data class LocationSample(
    val position: GeoPoint,
    val speedMps: Double,
    val bearingDeg: Double,
    val hasBearing: Boolean,
    val accuracyM: Double,
    val altitudeM: Double = 0.0,
    val elapsedRealtimeNanos: Long,
    val source: GpsSourceKind,
    val updateRateHz: Double = 1.0,
)

data class KinematicPose(
    val position: GeoPoint,
    val bearingDeg: Double,
    val speedMps: Double,
    val accuracyM: Double,
    val frameNanos: Long,
    val source: GpsSourceKind,
    val health: GpsHealthState,
    val updateRateHz: Double,
    val altitudeM: Double = 0.0,
) {
    val speedMph: Double get() = speedMps * MPS_TO_MPH
    val speedKph: Double get() = speedMps * MPS_TO_KPH
}

enum class ThreatKind {
    RADAR,
    LASER,
    POLICE,
    CAMERA,
    ALPR,
    AIRCRAFT,
    ACCIDENT,
    STOPPED_VEHICLE,
    OBJECT_ON_ROAD,
    ANIMAL,
    POTHOLE,
    HAZARD,
}

enum class ThreatSeverity {
    CRITICAL,
    HIGH,
    MEDIUM,
    ADVISORY,
}

data class MapThreat(
    val id: String,
    val kind: ThreatKind,
    val severity: ThreatSeverity,
    val position: GeoPoint,
    val title: String,
    val subtitle: String = "",
    val distanceMeters: Double = 0.0,
    val relativeBearingDeg: Double = 0.0,
    val active: Boolean = true,
    val muted: Boolean = false,
    val audioDucked: Boolean = false,
    val acknowledged: Boolean = false,
    val severityDots: Int = when (severity) {
        ThreatSeverity.CRITICAL -> 5
        ThreatSeverity.HIGH -> 4
        ThreatSeverity.MEDIUM -> 3
        ThreatSeverity.ADVISORY -> 2
    },
    val sabreAlertId: String? = null,
    val canVote: Boolean = false,
    val confirmations: Int = 0,
    val inPathOfTravel: Boolean = true,
) {
    /**
     * True for world-localized threats (police, cameras, aircraft, hazards) that have an independent
     * map coordinate. Hardware detector bogeys ([ThreatKind.RADAR], [ThreatKind.LASER]) only carry
     * ego GPS position for alert/risk/audio fusion and must not be pinned onto the map.
     */
    val isSpatialMapThreat: Boolean
        get() = kind != ThreatKind.RADAR && kind != ThreatKind.LASER
}

enum class SpeedLimitSource {
    NONE,
    /** Live camera OCR confirmed a speed limit sign recently (green border). */
    OCR_FRESH,
    /** Live map / OSM road database confirmed the current road speed limit recently (yellow border). */
    MAP_FRESH,
    /** Speed limit is aged or carried over without recent OCR or map confirmation (red border). */
    STALE,
}

object SpeedLimitSourceEvaluator {
    const val OCR_FRESH_MS = 120_000L
    const val MAP_FRESH_MS = 45_000L

    fun resolve(
        postedSpeedLimitMps: Double?,
        fromOcr: Boolean,
        ocrConfirmedAtMs: Long,
        mapConfirmedAtMs: Long,
        mapCarriedOverWithoutMatch: Boolean,
        nowMs: Long,
    ): SpeedLimitSource {
        if (postedSpeedLimitMps == null || !postedSpeedLimitMps.isFinite() || postedSpeedLimitMps <= 0.0) {
            return SpeedLimitSource.NONE
        }
        if (fromOcr) {
            return if (ocrConfirmedAtMs > 0L && (nowMs - ocrConfirmedAtMs) <= OCR_FRESH_MS) {
                SpeedLimitSource.OCR_FRESH
            } else {
                SpeedLimitSource.STALE
            }
        }
        if (mapCarriedOverWithoutMatch) {
            return SpeedLimitSource.STALE
        }
        return if (mapConfirmedAtMs > 0L && (nowMs - mapConfirmedAtMs) <= MAP_FRESH_MS) {
            SpeedLimitSource.MAP_FRESH
        } else {
            SpeedLimitSource.STALE
        }
    }
}

data class EngineState(
    val pose: KinematicPose? = null,
    val health: GpsHealthState = GpsHealthState.NO_FIX,
    val activeSource: GpsSourceKind = GpsSourceKind.NONE,
    val gpsRateHz: Double = 0.0,
    val activeThreats: List<MapThreat> = emptyList(),
    val postedSpeedLimitMps: Double? = null,
    val speedLimitFromOcr: Boolean = false,
    val speedLimitSource: SpeedLimitSource = SpeedLimitSource.NONE,
    val currentStreetName: String? = null,
    val detectorConnected: Boolean = false,
    val detectorLabel: String = "Standalone",
    val manifestName: String = "Open Defaults",
    val manifestUrl: String? = null,
    val darkTheme: Boolean = true,
    val audioMuted: Boolean = false,
    val weatherOverlayEnabled: Boolean = false,
    val terrainOverlayEnabled: Boolean = true,
    val buildings3dEnabled: Boolean = true,
    val heatmapOverlayEnabled: Boolean = true,
    val trafficOverlayEnabled: Boolean = true,
    val showRangeRings: Boolean = true,
    val showRiskScoreGauge: Boolean = true,
    val unitMetric: Boolean = false,
    val riskScore: Double = 0.8,
    val riskLabel: String = "LOW",
    val activeProfileName: String = "Custom",
    val criticalFlashEpochMs: Long = 0L,
    val rangeRingDistancesMeters: List<Double> = listOf(
        0.5 * MILE_TO_METERS,
        1.0 * MILE_TO_METERS,
        2.0 * MILE_TO_METERS,
    ),
)

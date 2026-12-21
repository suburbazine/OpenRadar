package com.openradar.core.data.sabre

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.threat.CrowdsourcedAlertRecord
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * SABRE Protocol v1.2 (https://sabre.app/tech) JSON wire DTOs, alert-type mapping,
 * and multi-batch response assembly for two-way integration with `app.sabre.wzsabre`
 * (wzSabre) and compatible `app.sabre.*` plugins.
 */
object SabreProtocol {

    const val PROTOCOL_VERSION = 1
    const val PACKAGE_PREFIX = "app.sabre."
    const val WZSABRE_PACKAGE = "app.sabre.wzsabre"
    const val RECEIVER_CLASS_SUFFIX = ".MainBroadcastReceiver"
    const val EXTRA_DATA = "data"
    const val EXTRA_CALLBACK_APP = "callback_app"
    const val EXTRA_CALLBACK_COMPONENT = "callback_component"

    const val ACTION_HOST_DISCOVERY_RESPONSE = "com.openradar.action.SABRE_DISCOVERY_RESPONSE"
    const val ACTION_HOST_FETCH_RESPONSE = "com.openradar.action.SABRE_FETCH_RESPONSE"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun handshakeActionFor(packageName: String): String = "$packageName.HANDSHAKE"

    fun encodeDiscoveryRequest(responseAction: String = ACTION_HOST_DISCOVERY_RESPONSE): String =
        json.encodeToString(
            SabreDiscoveryRequest(
                protocolVersion = PROTOCOL_VERSION,
                responseAction = responseAction,
            ),
        )

    fun parseDiscoveryResponse(rawJson: String): SabreDiscoveryResponse? =
        parseDiscoveryResponseResult(rawJson).getOrNull()

    fun parseDiscoveryResponseResult(rawJson: String): Result<SabreDiscoveryResponse> = runCatching {
        json.decodeFromString<SabreDiscoveryResponse>(rawJson.removePrefix("\uFEFF").trim())
    }

    fun encodeFetchRequest(
        requestId: String,
        pos: GeoPoint,
        radiusMeters: Double,
        responseAction: String = ACTION_HOST_FETCH_RESPONSE,
    ): String = json.encodeToString(
        SabreFetchRequest(
            requestId = requestId,
            lat = pos.lat,
            lon = pos.lon,
            radiusMeters = radiusMeters.coerceIn(500.0, 80_000.0),
            responseAction = responseAction,
        ),
    )

    fun parseFetchResponse(rawJson: String): SabreFetchResponse? =
        parseFetchResponseResult(rawJson).getOrNull()

    fun parseFetchResponseResult(rawJson: String): Result<SabreFetchResponse> = runCatching {
        json.decodeFromString<SabreFetchResponse>(rawJson.removePrefix("\uFEFF").trim())
    }

    fun encodeReportRequest(
        pos: GeoPoint,
        headingDeg: Double,
        altitudeMeters: Double,
        reportType: SabreReportType,
        isOpposite: Boolean = false,
        timeDeltaSeconds: Int = 0,
        test: Boolean = false,
    ): String = json.encodeToString(
        SabreReportRequest(
            lat = pos.lat,
            lon = pos.lon,
            headingDeg = if (headingDeg.isFinite()) headingDeg else 0.0,
            altitudeMeters = if (altitudeMeters.isFinite()) altitudeMeters else 0.0,
            type = reportType.wireType,
            isOpposite = isOpposite,
            timeDeltaSeconds = timeDeltaSeconds.coerceAtLeast(0),
            test = test,
        ),
    )

    fun encodeConfirmRequest(
        pos: GeoPoint,
        alertId: String,
        test: Boolean = false,
    ): String = json.encodeToString(
        SabreConfirmRequest(
            lat = pos.lat,
            lon = pos.lon,
            alertId = alertId,
            test = test,
        ),
    )

    fun encodeDiscardRequest(
        pos: GeoPoint,
        alertId: String,
        test: Boolean = false,
    ): String = json.encodeToString(
        SabreDiscardRequest(
            lat = pos.lat,
            lon = pos.lon,
            alertId = alertId,
            test = test,
        ),
    )

    /**
     * Converts a SABRE v1.2 wire alert into OpenRadar's unified [CrowdsourcedAlertRecord].
     * Handles both official SABRE v1.2 enum names (including documented spec typos such as
     * `HARARD_ON_ROAD_CAR_STOPPED` / `HAZRAD_ON_ROAD_CONSTRUCTION`) and raw Waze type strings.
     */
    fun toCrowdsourcedRecord(
        alert: SabreFetchResponseAlert,
        nowMs: Long = System.currentTimeMillis(),
    ): CrowdsourcedAlertRecord? {
        val pos = GeoPoint(alert.lat, alert.lon)
        if (!pos.isValid()) return null

        val rawType = alert.type.uppercase(Locale.US).trim()
        val kind = mapAlertTypeToThreatKind(rawType)
        val title = formatAlertTitle(rawType, kind, alert.streetName)

        // SABRE spec uses UNIX epoch seconds (int or float); prefer the newest valid timestamp and normalize ms.
        val reportLong = alert.reportTs.takeIf { it.isFinite() && it > 0.0 }?.toLong() ?: 0L
        val confirmLong = alert.confirmTs?.takeIf { it.isFinite() && it > 0.0 }?.toLong() ?: 0L
        val rawTs = maxOf(confirmLong, reportLong)
        val timestampMs = when {
            rawTs <= 0L -> nowMs
            rawTs < 10_000_000_000L -> rawTs * 1000L
            else -> rawTs
        }

        // Official wzSabre sends -720.0 when direction is unknown; treat outside [0, 360] as directionless.
        val validHeading = alert.headingDeg.takeIf { it.isFinite() && it in 0.0..360.0 }
        val alertId = alert.alertId.trim().ifBlank {
            "${alert.alertSource}_${(alert.lat * 10000).toInt()}_${(alert.lon * 10000).toInt()}"
        }
        val confirms = alert.confirmations.coerceAtLeast(0)
        val reliability = (5 + confirms).coerceAtMost(10)

        return CrowdsourcedAlertRecord(
            id = "sabre_$alertId",
            kind = kind,
            position = pos,
            title = title,
            confidence = (1 + confirms).coerceAtMost(5),
            reliability = reliability,
            timestampMs = timestampMs,
            oppositeSide = false,
            sabreAlertId = alert.alertId.takeIf { it.isNotBlank() },
            alertSource = alert.alertSource.takeIf { it.isNotBlank() },
            canVote = alert.isResponseAccepted && alert.alertId.isNotBlank(),
            confirmations = confirms,
            headingDeg = validHeading,
            speedLimitMps = alert.speedLimit?.takeIf { it.isFinite() && it > 0.0 },
        )
    }

    fun mapAlertTypeToThreatKind(rawType: String): ThreatKind {
        val u = rawType.uppercase(Locale.US).trim()
        return when {
            u.startsWith("POLICE") -> ThreatKind.POLICE
            u == "FIXED_CAMERA" || u == "MOBILE_CAMERA" || u.contains("CAMERA") -> ThreatKind.CAMERA
            u.startsWith("ACCIDENT") -> ThreatKind.ACCIDENT
            u.contains("POT_HOLE") || u.contains("POTHOLE") -> ThreatKind.POTHOLE
            u.contains("ROAD_KILL") || u.contains("ANIMAL") -> ThreatKind.ANIMAL
            u.contains("CAR_STOPPED") || u.contains("STOPPED") -> ThreatKind.STOPPED_VEHICLE
            u.contains("OBJECT") || u.contains("DEBRIS") -> ThreatKind.OBJECT_ON_ROAD
            else -> ThreatKind.HAZARD
        }
    }

    fun formatAlertTitle(rawType: String, kind: ThreatKind, streetName: String?): String {
        val u = rawType.uppercase(Locale.US).trim()
        val base = when {
            u == "POLICE_HIDING" || u == "POLICE_HIDDEN" -> "Police Hidden"
            u == "POLICE_WITH_MOBILE_CAMERA" -> "Police Mobile Cam"
            kind == ThreatKind.POLICE -> "Police Ahead"
            u == "MOBILE_CAMERA" -> "Mobile Speed Cam"
            u == "FIXED_CAMERA" -> "Fixed Camera"
            u == "ACCIDENT_MAJOR" -> "Major Accident"
            u == "ACCIDENT_MINOR" -> "Minor Accident"
            kind == ThreatKind.ACCIDENT -> "Accident"
            kind == ThreatKind.POTHOLE -> "Pothole"
            u.contains("ROAD_KILL") -> "Roadkill"
            kind == ThreatKind.ANIMAL -> "Animals on Road"
            u.contains("SHOULDER") && kind == ThreatKind.STOPPED_VEHICLE -> "Car on Shoulder"
            kind == ThreatKind.STOPPED_VEHICLE -> "Stopped Vehicle"
            kind == ThreatKind.OBJECT_ON_ROAD -> "Object on Road"
            u.contains("CONSTRUCTION") -> "Construction"
            u.contains("LANE_CLOSED") -> "Lane Closed"
            u.contains("END_OF_TAILBACK") -> "Traffic Tailback"
            u.contains("ICE") || u.contains("FREEZING") -> "Ice Hazard"
            u.contains("FOG") -> "Dense Fog"
            u.contains("FLOOD") -> "Flooded Road"
            u.contains("WEATHER") -> "Weather Hazard"
            else -> "Road Hazard"
        }
        val cleanStreet = streetName?.trim()?.takeIf { it.isNotBlank() }
        return if (cleanStreet != null) "$base · $cleanStreet" else base
    }
}

enum class SabreReportType(
    val wireType: String,
    val label: String,
    val shortLabel: String,
) {
    POLICE_VISIBLE("POLICE_VISIBLE", "Police (Visible)", "Police"),
    POLICE_HIDING("POLICE_HIDING", "Police (Hidden)", "Hidden Cop"),
    ACCIDENT_MAJOR("ACCIDENT_MAJOR", "Accident", "Accident"),
    STOPPED_SHOULDER("HAZARD_ON_SHOULDER_CAR_STOPPED", "Stopped Car", "Stopped Car"),
    OBJECT_ON_ROAD("HAZARD_ON_ROAD_OBJECT", "Object on Road", "Object"),
    POTHOLE("HAZARD_ON_ROAD_POT_HOLE", "Pothole", "Pothole"),
    ROADKILL("HAZARD_ON_ROAD_ROAD_KILL", "Animal / Roadkill", "Animal"),
    WEATHER_HAZARD("HAZARD_WEATHER", "Weather Hazard", "Weather"),
}

@Serializable
data class SabreDiscoveryRequest(
    @SerialName("protocol_version") val protocolVersion: Int = SabreProtocol.PROTOCOL_VERSION,
    @SerialName("response_action") val responseAction: String,
)

@Serializable
data class SabreSourceDto(
    val id: String = "",
    val name: String = "",
)

@Serializable
data class SabreDiscoveryResponse(
    val id: String = "",
    val name: String = "",
    @SerialName("package_name") val packageName: String? = null,
    val version: String = "",
    @SerialName("supported_sources") val supportedSources: List<SabreSourceDto> = emptyList(),
    @SerialName("request_action") val requestAction: String = "",
    @SerialName("report_action") val reportAction: String? = null,
    @SerialName("confirm_action") val confirmAction: String? = null,
    @SerialName("discard_action") val discardAction: String? = null,
    @SerialName("shutdown_action") val shutdownAction: String? = null,
    @SerialName("alternative_startup_activity") val alternativeStartupActivity: String? = null,
)

@Serializable
data class SabreFetchRequest(
    @SerialName("request_id") val requestId: String,
    val lat: Double,
    val lon: Double,
    @SerialName("radius_m") val radiusMeters: Double,
    @SerialName("response_action") val responseAction: String,
)

@Serializable
data class SabreFetchResponse(
    @SerialName("request_id") val requestId: String = "",
    @SerialName("error_message") val errorMessage: String? = null,
    val response: SabreFetchResponseData? = null,
)

@Serializable
data class SabreFetchResponseData(
    @SerialName("n_batches") val totalBatches: Int = 1,
    @SerialName("batch_id") val batchId: Int = 0,
    val alerts: List<SabreFetchResponseAlert> = emptyList(),
)

@Serializable
data class SabreFetchResponseAlert(
    @SerialName("alert_source") val alertSource: String = "",
    @SerialName("alert_id") val alertId: String = "",
    val type: String = "",
    val lat: Double = Double.NaN,
    val lon: Double = Double.NaN,
    @SerialName("heading_deg") val headingDeg: Double = -720.0,
    @SerialName("street_name") val streetName: String? = null,
    @SerialName("report_ts") val reportTs: Double = 0.0,
    @SerialName("confirm_ts") val confirmTs: Double? = null,
    @SerialName("n_confirmations") val confirmations: Int = 0,
    @SerialName("is_response_accepted") val isResponseAccepted: Boolean = true,
    @SerialName("speed_limit") val speedLimit: Double? = null,
)

@Serializable
data class SabreReportRequest(
    val lat: Double,
    val lon: Double,
    @SerialName("heading_deg") val headingDeg: Double,
    @SerialName("altitude_m") val altitudeMeters: Double,
    val type: String,
    @SerialName("is_opposite") val isOpposite: Boolean,
    @SerialName("time_delta_s") val timeDeltaSeconds: Int,
    val test: Boolean = false,
)

@Serializable
data class SabreConfirmRequest(
    val lat: Double,
    val lon: Double,
    @SerialName("alert_id") val alertId: String,
    val test: Boolean = false,
)

@Serializable
data class SabreDiscardRequest(
    val lat: Double,
    val lon: Double,
    @SerialName("alert_id") val alertId: String,
    val test: Boolean = false,
)

/**
 * Reassembles multi-batch SABRE fetch responses (`n_batches` / `batch_id`) keyed by `request_id`
 * so large areas (>200 alerts) commit atomically without flicker or dropped batches.
 */
class SabreBatchAssembler {
    private data class PendingFetch(
        val totalBatches: Int,
        val createdAtMs: Long,
        val receivedBatches: MutableMap<Int, List<CrowdsourcedAlertRecord>> = LinkedHashMap(),
    )

    private val pending = LinkedHashMap<String, PendingFetch>()

    @Synchronized
    fun onResponse(
        response: SabreFetchResponse,
        nowMs: Long = System.currentTimeMillis(),
    ): List<CrowdsourcedAlertRecord>? {
        val data = response.response ?: return null
        val total = data.totalBatches.coerceAtLeast(1)
        val batchIdx = data.batchId.coerceAtLeast(0)
        val converted = data.alerts.mapNotNull { SabreProtocol.toCrowdsourcedRecord(it, nowMs) }

        if (total == 1) {
            pending.remove(response.requestId)
            return deduplicate(converted)
        }

        // Prune stale incomplete requests older than 30 seconds
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            if ((nowMs - it.next().value.createdAtMs) > 30_000L) it.remove()
        }

        val reqKey = response.requestId.ifBlank { "default" }
        val entry = pending.getOrPut(reqKey) { PendingFetch(total, nowMs) }
        entry.receivedBatches[batchIdx] = converted

        if (entry.receivedBatches.size >= entry.totalBatches) {
            pending.remove(reqKey)
            val merged = entry.receivedBatches.toSortedMap().values.flatten()
            return deduplicate(merged)
        }
        return null
    }

    @Synchronized
    fun clear() {
        pending.clear()
    }

    private fun deduplicate(list: List<CrowdsourcedAlertRecord>): List<CrowdsourcedAlertRecord> {
        val map = LinkedHashMap<String, CrowdsourcedAlertRecord>(list.size)
        for (item in list) {
            map[item.id] = item
        }
        return map.values.toList()
    }
}

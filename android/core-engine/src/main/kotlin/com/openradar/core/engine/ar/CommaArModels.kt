package com.openradar.core.engine.ar

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import kotlin.math.abs

@Serializable
enum class ArDisplayMode {
    OFF,
    AUTO_TURN,
    SPLIT,
    FULLSCREEN,
}

@Serializable
enum class ArCameraLens {
    AUTO,
    WIDE,
    NARROW,
    QCAM,
    ;

    val wireName: String
        get() = when (this) {
            AUTO, WIDE -> "wide"
            NARROW -> "narrow"
            QCAM -> "qcam"
        }

    companion object {
        fun fromWireName(name: String?): ArCameraLens = when (name?.trim()?.lowercase(Locale.US)) {
            "wide", "wide_road", "ecam" -> WIDE
            "narrow", "road", "fcam" -> NARROW
            "qcam" -> QCAM
            else -> AUTO
        }
    }
}

@Serializable
enum class LeadAssistSensitivity {
    EARLY,
    NORMAL,
    LATE,
}

@Serializable
data class CommaArSettings(
    val enabled: Boolean = true,
    val autoDiscover: Boolean = true,
    val manualHost: String = "",
    val wsPort: Int = 8091,
    val discoveryPort: Int = 8092,
    val displayMode: ArDisplayMode = ArDisplayMode.AUTO_TURN,
    val cameraLens: ArCameraLens = ArCameraLens.AUTO,
    val autoArTriggerDistanceMeters: Double = 280.0,
    val autoArHoldAfterTurnSeconds: Double = 4.0,
    val wideLensBelowMph: Double = 28.0,
    val splitMapFraction: Float = 0.42f,
    val showChronosPath: Boolean = true,
    val showLaneLines: Boolean = true,
    val showLeadBrackets: Boolean = true,
    val showNavRouteCarpet: Boolean = true,
    val showNavTurnArrows: Boolean = true,
    val showRoadThreats: Boolean = true,
    val showSkyAircraft: Boolean = true,
    val showCommaStatusPills: Boolean = true,
    // Comma Driver Assistance (Lead-Vehicle Closing Speed / FCW & Cut-In Warnings)
    val leadAssistEnabled: Boolean = true,
    val closingSpeedWarningEnabled: Boolean = true,
    val cutInWarningEnabled: Boolean = true,
    val leadAssistSensitivity: LeadAssistSensitivity = LeadAssistSensitivity.NORMAL,
    val leadAssistAudioAlerts: Boolean = true,
    val leadAssistVoiceWarnings: Boolean = false,
    val leadAssistMinSpeedMph: Int = 15,
    // Tbox NPU Vision Co-Processor (5 FPS INT8 on Qualcomm Hexagon NNAPI + ML Kit OCR)
    val tboxVisionEnabled: Boolean = true,
    val visionTrafficLightsEnabled: Boolean = true,
    val visionEmergencyLightsEnabled: Boolean = true,
    val visionSpeedSignOcrEnabled: Boolean = true,
    val visionHazardsEnabled: Boolean = true,
    // Multi-Entity All-Vehicle 3D Kalman Tracking, Trajectory Plotting & Path-Intersect Alerts
    val visionMultiEntityTrackingEnabled: Boolean = true,
    val visionEntityPathPlotEnabled: Boolean = true,
    val visionPathIntersectAlertsEnabled: Boolean = true,
    val visionThermalThrottleEnabled: Boolean = true,
    // Bidirectional Tactical & Vision Bridge back to Comma (sunnypilot advisory uplink)
    val tboxTelemetryBridgeEnabled: Boolean = true,
    val bridgeEnforcementSlowdownEnabled: Boolean = true,
    val bridgeTrafficSlowdownEnabled: Boolean = true,
    val bridgeRainHeadwayEnabled: Boolean = true,
)

/**
 * UDP discovery beacon broadcast by Comma AR Link v1 on `discoveryPort` (default 8092).
 */
@Serializable
data class CommaArBeacon(
    val proto: String,
    val dongleId: String = "",
    val deviceType: String = "",
    val carFingerprint: String = "",
    val wsPort: Int = 8091,
    val cameras: List<String> = emptyList(),
    val started: Boolean = false,
)

/**
 * Lane line or road edge polyline in calibrated device/car coordinates (`[xFwd, yRight, zDown]`).
 */
@Serializable
data class CommaArLane(
    val prob: Double = 0.0,
    val pts: List<List<Double>> = emptyList(),
)

/**
 * Accepts standard `CommaArLane` JSON objects (`{"prob": ..., "pts": [...]}`), road-edge objects
 * using `"std"` instead of `"prob"`, or bare point arrays (`[[x, y, z], ...]`).
 */
object FlexibleCommaArLaneSerializer : JsonTransformingSerializer<CommaArLane>(CommaArLane.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement = when (element) {
        is JsonArray -> buildJsonObject {
            put("prob", JsonPrimitive(1.0))
            put("pts", element)
        }
        is JsonObject -> {
            if ("prob" !in element && "std" in element) {
                val std = element["std"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                buildJsonObject {
                    element.forEach { (k, v) -> put(k, v) }
                    put("prob", JsonPrimitive((1.0 - std).coerceIn(0.0, 1.0)))
                }
            } else {
                element
            }
        }
        else -> element
    }
}

/**
 * Lead vehicle track following openpilot `radarState` conventions:
 * [dRel] forward distance in meters, [yRel] lateral offset in meters (positive = left,
 * negated to `yRight = -yRel` when projecting in device frame), [vRel] relative speed in m/s.
 */
@Serializable
data class CommaArLead(
    val dRel: Double = 0.0,
    val yRel: Double = 0.0,
    val vRel: Double = 0.0,
    val prob: Double = 0.0,
    val radar: Boolean = false,
)

/**
 * Native millimeter-wave radar track exported by Comma AR Link v1 (`radarTracks` shim, up to 32 tracks at 20 Hz).
 *
 * Coordinate convention matches [CommaArLead] 1:1:
 * - [dRel]: meters forward from front bumper (`0.1°` azimuth-corrected on Mando)
 * - [yRel]: meters lateral **positive-LEFT** (negate to `yRight = -yRel` in OpenRadar car frame)
 * - [vRel]: relative longitudinal velocity (m/s; negative = closing)
 * - [vLead]: absolute longitudinal velocity (`vEgo + vRel`, m/s)
 * - [aRel]: on-chip Doppler relative longitudinal acceleration (`REL_ACCEL`, m/s²; negative = braking)
 * - [yvRel]: lateral velocity **positive-LEFT** (negate to `vyRight = -yvRel`)
 * - [leadIndex]: `0` (`leadOne`), `1` (`leadTwo`), or `-1` (adjacent / non-lead track)
 * - [rcs]: 77 GHz Radar Cross-Section in dBsm (`UNKNOWN_1`; typical cars `+8..+15 dBsm`, trucks `>= +20 dBsm`, clutter lower; `null` on non-Mando radars)
 * - [state]: Mando `STATE` (`3` = standard active track, `4` = alternate active state)
 * - [state2]: Mando `STATE_2` (`3` strongly correlates with moving vehicles; `0` more often stationary/clutter)
 */
@Serializable
data class CommaArRadarTrack(
    val trackId: Int = -1,
    val dRel: Double = 0.0,
    val yRel: Double = 0.0,
    val vRel: Double = 0.0,
    val vLead: Double = 0.0,
    val aRel: Double = 0.0,
    val yvRel: Double = 0.0,
    val leadIndex: Int = -1,
    val rcs: Int? = null,
    val state: Int = 0,
    val state2: Int = 0,
) {
    /** Lateral offset in OpenRadar car frame (meters positive-RIGHT). */
    val yRightM: Double get() = -yRel

    /** Lateral velocity in OpenRadar car frame (m/s positive-RIGHT). */
    val vyRightMps: Double get() = -yvRel

    /** True when openpilot `radard` promoted this track as `leadOne` (`0`) or `leadTwo` (`1`). */
    val isConfirmedLead: Boolean get() = leadIndex in 0..1

    /** True when extended Mando IPC metadata (`rcs`, `state`, `state2`) is present on this track. */
    val hasMandoMetadata: Boolean get() = rcs != null || state != 0 || state2 != 0

    /**
     * Hardware-level clutter discriminator using Mando `STATE_2` + 77 GHz `RCS`:
     * rejects weak curbs/guardrails/poles (`rcs <= -2`, or `state2 == 0` with `rcs < 4`)
     * while always passing confirmed leads and falling back cleanly when metadata is absent.
     */
    val isLikelyClutter: Boolean
        get() {
            if (isConfirmedLead || !hasMandoMetadata) return false
            if (rcs != null && rcs <= -2) return true
            if (state2 == 0 && rcs != null && rcs < 4) return true
            return false
        }

    /** Resolved absolute longitudinal speed (m/s), falling back to `vEgo + vRel` if `vLead` is zeroed. */
    fun resolvedWorldSpeedMps(vEgoMps: Double): Double =
        if (vLead.isFinite() && abs(vLead) > 1e-3) vLead else (vEgoMps + vRel)

    /**
     * Returns true when this radar track represents a real vehicle rather than stationary roadside
     * guardrail/curb/bridge clutter, combining `leadIndex`, Mando `STATE_2`, 77 GHz `RCS`, and speed.
     */
    fun isLikelyVehicle(vEgoMps: Double): Boolean {
        if (isConfirmedLead) return true
        if (isLikelyClutter) return false
        val worldSpeed = abs(resolvedWorldSpeedMps(vEgoMps))
        if (!hasMandoMetadata) {
            return worldSpeed >= 3.5
        }
        return when (state2) {
            3 -> (rcs == null || rcs >= 2) && worldSpeed >= 2.2
            0 -> (rcs == null || rcs >= 8) && worldSpeed >= 5.0
            else -> (rcs == null || rcs >= 3) && worldSpeed >= 3.5
        }
    }

    /** Infers baseline vehicle class for radar-only tracks prior to camera classification. */
    fun inferredRadarVehicleKind(): TrackedEntityKind =
        if (rcs != null && rcs >= 20) TrackedEntityKind.TRUCK else TrackedEntityKind.CAR
}

/**
 * Real-time telemetry frame sent over WebSocket text messages in Comma AR Link v1.
 */
@Serializable
data class CommaArTelemetry(
    val type: String = "telemetry",
    val tsNs: Long = 0L,
    val frameId: Long = 0L,
    val cam: String = "wide",
    val camWidth: Int = 1928,
    val camHeight: Int = 1208,
    val focalPx: Double = 567.0,
    val isFisheye: Boolean = false,
    val calibTransform: List<Double> = emptyList(),
    val rpyCalib: List<Double> = emptyList(),
    val wideFromDeviceEuler: List<Double> = emptyList(),
    val camHeightM: Double = 1.22,
    val vEgoMps: Double = 0.0,
    val steerDeg: Double = 0.0,
    val leftBlinker: Boolean = false,
    val rightBlinker: Boolean = false,
    val engaged: Boolean = false,
    val latActive: Boolean = false,
    val latMode: String = "",
    val hbaActive: Boolean = false,
    val hbaHigh: Boolean = false,
    val hbaReason: String = "",
    val started: Boolean = false,
    val gpsValid: Boolean = false,
    val gpsLat: Double = 0.0,
    val gpsLon: Double = 0.0,
    val gpsBearingDeg: Double = 0.0,
    val gpsAltM: Double = 0.0,
    val path: List<List<Double>> = emptyList(),
    val lanes: List<CommaArLane> = emptyList(),
    val edges: List<@Serializable(with = FlexibleCommaArLaneSerializer::class) CommaArLane> = emptyList(),
    val leads: List<CommaArLead> = emptyList(),
    /** True when native vehicle millimeter-wave radar is configured/active with zero errors. */
    val radarAvailable: Boolean = false,
    /** Active flags from `RadarData.Error` (e.g. `canError`, `radarFault`, `radarUnavailableTemporary`). */
    val radarErrors: List<String> = emptyList(),
    /** Up to 32 nearest active native radar tracks sorted by `(dRel, |yRel|, trackId)` at 20 Hz. */
    val radarTracks: List<CommaArRadarTrack> = emptyList(),
    /** Optional 3-axis Comma Four windshield IMU acceleration `[ax, ay, az]` in m/s² (`accelerometer.acceleration.v`). */
    val accelMps2: List<Double> = emptyList(),
) {
    /**
     * Returns finite-checked, in-bounds native radar tracks ONLY when hardware radar is available
     * with zero active errors; returns an empty list on older C4 builds or radar faults.
     */
    fun activeRadarTracks(): List<CommaArRadarTrack> {
        if (!radarAvailable || radarErrors.isNotEmpty() || radarTracks.isEmpty()) return emptyList()
        return radarTracks.filter {
            it.dRel.isFinite() &&
                it.yRel.isFinite() &&
                it.vRel.isFinite() &&
                it.vLead.isFinite() &&
                it.aRel.isFinite() &&
                it.yvRel.isFinite() &&
                it.dRel in 0.5..200.0 &&
                abs(it.yRel) <= 40.0 &&
                abs(it.vRel) <= 100.0
        }
    }
}

/**
 * Exact 28-byte little-endian binary header for Comma AR Link v1 video packets (`<4sBBBBHHIQI`).
 *
 * Layout:
 * - `[0..3]`   magic: `"CARV"` (ASCII)
 * - `[4]`      version: uint8 (`1`)
 * - `[5]`      camId: uint8 (`0` = wide, `1` = narrow, `2` = qcam)
 * - `[6]`      codec: uint8 (`1` = H264, `2` = HEVC)
 * - `[7]`      flags: uint8 (bit 0 = keyframe)
 * - `[8..9]`   width: uint16 LE
 * - `[10..11]` height: uint16 LE
 * - `[12..15]` frameId: uint32 LE (stored as unsigned [Long])
 * - `[16..23]` timestampEofNs: uint64/int64 LE
 * - `[24..27]` payloadLen: uint32 LE (validated `<= Int.MAX_VALUE` and within packet bounds)
 */
data class CommaArVideoFrameHeader(
    val version: Int = VERSION_1,
    val camId: Int,
    val codec: Int,
    val flags: Int,
    val width: Int,
    val height: Int,
    val frameId: Long,
    val timestampEofNs: Long,
    val payloadLen: Int,
) {
    val isKeyframe: Boolean
        get() = (flags and FLAG_KEYFRAME) != 0

    val camName: String
        get() = when (camId) {
            CAM_WIDE -> "wide"
            CAM_NARROW -> "narrow"
            CAM_QCAM -> "qcam"
            else -> "cam_$camId"
        }

    val codecName: String
        get() = when (codec) {
            CODEC_H264 -> "H264"
            CODEC_HEVC -> "HEVC"
            else -> "UNKNOWN($codec)"
        }

    fun toHeaderBytes(): ByteArray {
        val out = ByteArray(HEADER_SIZE)
        out[0] = MAGIC_B0
        out[1] = MAGIC_B1
        out[2] = MAGIC_B2
        out[3] = MAGIC_B3
        out[4] = (version and 0xFF).toByte()
        out[5] = (camId and 0xFF).toByte()
        out[6] = (codec and 0xFF).toByte()
        out[7] = (flags and 0xFF).toByte()
        writeU16Le(out, 8, width)
        writeU16Le(out, 10, height)
        writeU32Le(out, 12, frameId)
        writeI64Le(out, 16, timestampEofNs)
        writeU32Le(out, 24, payloadLen.toLong())
        return out
    }

    fun encodePacket(payload: ByteArray): ByteArray {
        val sizedHeader = if (payloadLen == payload.size) this else copy(payloadLen = payload.size)
        val out = ByteArray(HEADER_SIZE + payload.size)
        sizedHeader.toHeaderBytes().copyInto(out, destinationOffset = 0)
        payload.copyInto(out, destinationOffset = HEADER_SIZE)
        return out
    }

    companion object {
        const val MAGIC = "CARV"
        const val HEADER_SIZE = 28
        const val VERSION_1 = 1

        const val CAM_WIDE = 0
        const val CAM_NARROW = 1
        const val CAM_QCAM = 2

        const val CODEC_H264 = 1
        const val CODEC_HEVC = 2

        const val FLAG_KEYFRAME = 0x01

        private const val MAGIC_B0: Byte = 'C'.code.toByte()
        private const val MAGIC_B1: Byte = 'A'.code.toByte()
        private const val MAGIC_B2: Byte = 'R'.code.toByte()
        private const val MAGIC_B3: Byte = 'V'.code.toByte()

        /**
         * Parses a binary `CARV` video packet, validating magic, protocol version, and payload bounds.
         * Returns `null` for any malformed or truncated packet.
         */
        fun parse(bytes: ByteArray): Pair<CommaArVideoFrameHeader, ByteArray>? {
            if (bytes.size < HEADER_SIZE) return null
            if (bytes[0] != MAGIC_B0 || bytes[1] != MAGIC_B1 || bytes[2] != MAGIC_B2 || bytes[3] != MAGIC_B3) {
                return null
            }

            val version = bytes[4].toInt() and 0xFF
            if (version != VERSION_1) return null

            val camId = bytes[5].toInt() and 0xFF
            val codec = bytes[6].toInt() and 0xFF
            val flags = bytes[7].toInt() and 0xFF
            val width = readU16Le(bytes, 8)
            val height = readU16Le(bytes, 10)
            val frameId = readU32Le(bytes, 12)
            val timestampEofNs = readI64Le(bytes, 16)
            val payloadLenUnsigned = readU32Le(bytes, 24)

            if (payloadLenUnsigned > Int.MAX_VALUE.toLong()) return null
            val totalNeeded = HEADER_SIZE.toLong() + payloadLenUnsigned
            if (totalNeeded > bytes.size.toLong()) return null

            val payloadLen = payloadLenUnsigned.toInt()
            val payload = if (payloadLen == 0) {
                ByteArray(0)
            } else {
                bytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + payloadLen)
            }

            val header = CommaArVideoFrameHeader(
                version = version,
                camId = camId,
                codec = codec,
                flags = flags,
                width = width,
                height = height,
                frameId = frameId,
                timestampEofNs = timestampEofNs,
                payloadLen = payloadLen,
            )
            return header to payload
        }

        private fun readU16Le(buf: ByteArray, off: Int): Int =
            (buf[off].toInt() and 0xFF) or
                ((buf[off + 1].toInt() and 0xFF) shl 8)

        private fun readU32Le(buf: ByteArray, off: Int): Long =
            (buf[off].toLong() and 0xFFL) or
                ((buf[off + 1].toLong() and 0xFFL) shl 8) or
                ((buf[off + 2].toLong() and 0xFFL) shl 16) or
                ((buf[off + 3].toLong() and 0xFFL) shl 24)

        private fun readI64Le(buf: ByteArray, off: Int): Long =
            (buf[off].toLong() and 0xFFL) or
                ((buf[off + 1].toLong() and 0xFFL) shl 8) or
                ((buf[off + 2].toLong() and 0xFFL) shl 16) or
                ((buf[off + 3].toLong() and 0xFFL) shl 24) or
                ((buf[off + 4].toLong() and 0xFFL) shl 32) or
                ((buf[off + 5].toLong() and 0xFFL) shl 40) or
                ((buf[off + 6].toLong() and 0xFFL) shl 48) or
                ((buf[off + 7].toLong() and 0xFFL) shl 56)

        private fun writeU16Le(buf: ByteArray, off: Int, value: Int) {
            buf[off] = (value and 0xFF).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        private fun writeU32Le(buf: ByteArray, off: Int, value: Long) {
            buf[off] = (value and 0xFFL).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFFL).toByte()
            buf[off + 2] = ((value ushr 16) and 0xFFL).toByte()
            buf[off + 3] = ((value ushr 24) and 0xFFL).toByte()
        }

        private fun writeI64Le(buf: ByteArray, off: Int, value: Long) {
            buf[off] = (value and 0xFFL).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFFL).toByte()
            buf[off + 2] = ((value ushr 16) and 0xFFL).toByte()
            buf[off + 3] = ((value ushr 24) and 0xFFL).toByte()
            buf[off + 4] = ((value ushr 32) and 0xFFL).toByte()
            buf[off + 5] = ((value ushr 40) and 0xFFL).toByte()
            buf[off + 6] = ((value ushr 48) and 0xFFL).toByte()
            buf[off + 7] = ((value ushr 56) and 0xFFL).toByte()
        }
    }
}

enum class CommaArConnectionStatus {
    DISABLED,
    DISCOVERING,
    CONNECTING,
    CONNECTED_IDLE,
    STREAMING,
    RECONNECTING,
    ERROR,
}

data class CommaArLinkState(
    val status: CommaArConnectionStatus = CommaArConnectionStatus.DISABLED,
    val host: String? = null,
    val dongleId: String? = null,
    val carFingerprint: String? = null,
    val activeCamera: String = "wide",
    val codecName: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoFps: Float = 0f,
    val latencyMs: Int = 0,
    val frameId: Long = 0L,
    val telemetry: CommaArTelemetry? = null,
    val lastError: String? = null,
)

object CommaArCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        encodeDefaults = true
    }

    fun parseBeacon(rawJson: String): Result<CommaArBeacon> = runCatching {
        json.decodeFromString<CommaArBeacon>(rawJson.removePrefix("\uFEFF").trim())
    }

    fun parseTelemetry(rawJson: String): Result<CommaArTelemetry> = runCatching {
        json.decodeFromString<CommaArTelemetry>(rawJson.removePrefix("\uFEFF").trim())
    }

    fun encodeBeacon(beacon: CommaArBeacon): String = json.encodeToString(beacon)

    fun encodeTelemetry(telemetry: CommaArTelemetry): String = json.encodeToString(telemetry)
}

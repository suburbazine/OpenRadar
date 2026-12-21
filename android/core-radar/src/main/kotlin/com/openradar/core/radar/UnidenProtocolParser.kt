package com.openradar.core.radar

import java.util.Locale
import java.util.UUID

object UnidenGattUuids {
    val DATA_SERVICE: UUID = UUID.fromString("18424398-7cbc-11e9-8f9e-2a86e4085a59")
    val COMMAND_SERVICE: UUID = UUID.fromString("1842467c-7cbc-11e9-8f9e-2a86e4085a59")
    val DEVICE_INFO_SERVICE: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")

    val CHAR_TELEMETRY: UUID = UUID.fromString("6c290d2e-1c03-aca1-ab48-a9b908bae79e")
    val CHAR_ALERTS: UUID = UUID.fromString("6eb675ab-8bd1-1b9a-7444-621e52ec6823")
    val CHAR_POI: UUID = UUID.fromString("15005991-b131-3396-014c-664c9867b917")
    val CHAR_SETTINGS_1: UUID = UUID.fromString("2d86686a-53dc-25b3-0c4a-f0e10c8dee20")
    val CHAR_SETTINGS_2: UUID = UUID.fromString("5a87b4ef-3bfa-76a8-e642-92933c31434f")

    val CHAR_CMD_WRITE: UUID = UUID.fromString("2c86686a-53dc-25b3-0c4a-f0e10c8dee20")
    val CHAR_CMD_RESPONSE: UUID = UUID.fromString("5987b4ef-3bfa-76a8-e642-92933c31434f")

    val CHAR_MODEL_NUMBER: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
    val CHAR_FIRMWARE_REV: UUID = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb")
    val CHAR_SOFTWARE_REV: UUID = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

data class UnidenPoiWarning(
    val kind: String,
    val distanceFeet: Int?,
    val speedLimitMph: Int?,
)

data class UnidenTelemetry(
    val voltageVolts: Double?,
    val poiWarning: UnidenPoiWarning?,
    val gpsCompass: String?,
    val gpsSpeedMph: Int?,
    val gpsConnected: Boolean,
)

/**
 * Clean-room UTF-8 / binary protocol parser for Uniden R8 / R8w / R4 / R4w / R9 BLE packets.
 * Never throws on malformed packets so a single corrupted notification never drops a live session.
 */
object UnidenProtocolParser {

    private val LASER_GUN_NAMES = mapOf(
        0 to "Generic Laser",
        1 to "LTI 20/20",
        2 to "Stalker",
        3 to "RIEGL",
        4 to "Laser Ally",
        5 to "Kustom",
        6 to "Atlanta",
        7 to "Laveg",
        8 to "SL700",
        9 to "SCS-102",
        10 to "TraffiPat",
        11 to "Truspeed S",
        12 to "Stealth",
        13 to "TruCam",
        14 to "XLR",
        15 to "DragonEye Compact",
        16 to "DragonEye",
        17 to "PoliScan",
        18 to "Traffistar s350",
        19 to "Vitronic Poliscan",
    )

    /**
     * Parses the Alerts characteristic (`6eb675ab-...`):
     * e.g. `1,00,KA,3,33,33.7850,R,1&1,00,K,4,45,24.1500,F,1&0&0`
     */
    fun parseAlerts(rawText: String): List<RadarBogey> {
        val cleaned = rawText.trim().trim('\u0000')
        if (cleaned.isEmpty()) return emptyList()

        val result = mutableListOf<RadarBogey>()
        val segments = cleaned.split('&')
        segments.forEachIndexed { idx, seg ->
            val trimmed = seg.trim()
            if (trimmed.isEmpty() || trimmed == "0") return@forEachIndexed
            val parts = trimmed.split(',')
            if (parts.size < 8) return@forEachIndexed
            if (parts[0].trim() != "1") return@forEachIndexed

            val band = parseBand(parts[2].trim())
            val strength = parts[3].trim().toIntOrNull()?.coerceIn(0, 8) ?: 1
            val rawSignal = parts[4].trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
            val infoField = parts[5].trim()
            val direction = parseDirection(parts[6].trim())
            val muteReason = parseMuteReason(parts[7].trim().toIntOrNull() ?: 1)

            var freqMhz: Double? = null
            var laserGun: String? = null
            if (band == RadarBand.LASER) {
                val gunId = infoField.toIntOrNull()
                laserGun = gunId?.let { LASER_GUN_NAMES[it] } ?: "Laser"
            } else {
                val freqVal = infoField.toDoubleOrNull()
                if (freqVal != null && freqVal > 0.0) {
                    // Wire frequency is GHz (e.g. 33.7850 GHz -> 33785.0 MHz); handle MHz input gracefully too
                    freqMhz = if (freqVal < 200.0) freqVal * 1000.0 else freqVal
                }
            }

            // Stable tracking ID using band + direction + rounded frequency (wire alert_id is often "00")
            val freqKey = freqMhz?.let { String.format(Locale.US, "%.0f", it) } ?: (laserGun ?: "0")
            val stableId = "${band.name}_${direction.name}_${freqKey}_$idx"

            result.add(
                RadarBogey(
                    id = stableId,
                    band = band,
                    frequencyMhz = freqMhz,
                    signalStrength = strength,
                    rawSignal = rawSignal,
                    direction = direction,
                    muteReason = muteReason,
                    laserGunName = laserGun,
                ),
            )
        }
        return result
    }

    /**
     * Parses the Telemetry ("ETC") characteristic (`6c290d2e-...`):
     * e.g. `14.1&SPEEDCAM,500,35&N,45,312,C&0&5&D&D`
     */
    fun parseTelemetry(rawText: String): UnidenTelemetry? {
        val cleaned = rawText.trim().trim('\u0000')
        if (cleaned.isEmpty()) return null
        val fields = cleaned.split('&')
        if (fields.size < 3) return null

        val voltage = fields[0].trim().toDoubleOrNull()?.takeIf { it in 5.0..20.0 }

        val poiStr = fields[1].trim()
        val poi = if (poiStr.isNotEmpty() && poiStr != "0") {
            val p = poiStr.split(',')
            UnidenPoiWarning(
                kind = p.getOrNull(0)?.trim().orEmpty(),
                distanceFeet = p.getOrNull(1)?.trim()?.toIntOrNull(),
                speedLimitMph = p.getOrNull(2)?.trim()?.toIntOrNull(),
            )
        } else null

        val gpsStr = fields[2].trim()
        var compass: String? = null
        var speedMph: Int? = null
        var gpsConnected = false
        if (gpsStr.isNotEmpty() && gpsStr != "0") {
            val g = gpsStr.split(',')
            compass = g.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() }
            speedMph = g.getOrNull(1)?.trim()?.toIntOrNull()
            gpsConnected = g.getOrNull(3)?.trim().equals("C", ignoreCase = true)
        }

        return UnidenTelemetry(
            voltageVolts = voltage,
            poiWarning = poi,
            gpsCompass = compass,
            gpsSpeedMph = speedMph,
            gpsConnected = gpsConnected,
        )
    }

    /**
     * Unsigned bounds-safe reader for Uniden binary Settings 1 payload.
     * Returns -1 when out-of-bounds or marked unsupported/deprecated (`0xFF` sentinel in first byte).
     */
    fun readSettingUnsigned(blob: ByteArray, rawOffset: Int, twoByteBigEndian: Boolean = false): Int {
        if (rawOffset < 0) return -1
        return if (twoByteBigEndian) {
            if (rawOffset + 1 >= blob.size) return -1
            val hi = blob[rawOffset].toInt() and 0xFF
            if (hi == 0xFF) return -1
            val lo = blob[rawOffset + 1].toInt() and 0xFF
            val v = (hi shl 8) or lo
            if (v == 0xFFFF) -1 else v
        } else {
            if (rawOffset >= blob.size) return -1
            val v = blob[rawOffset].toInt() and 0xFF
            if (v == 0xFF) -1 else v
        }
    }

    fun cmdMute(mute: Boolean): ByteArray =
        (if (mute) "BTreqMUTE:1" else "BTreqMUTE:0").toByteArray(Charsets.US_ASCII)

    fun cmdMuteMemory(add: Boolean): ByteArray =
        (if (add) "BTreqMMEM:1" else "BTreqMMEM:0").toByteArray(Charsets.US_ASCII)

    fun cmdUserMark(add: Boolean): ByteArray =
        (if (add) "BTreqUMRK:1" else "BTreqUMRK:0").toByteArray(Charsets.US_ASCII)

    fun cmdSetSetting(writeIndex: Int, value: Int): ByteArray =
        "BTreqSETC:$writeIndex=$value".toByteArray(Charsets.US_ASCII)

    private fun parseBand(token: String): RadarBand = when (token.uppercase(Locale.US)) {
        "X" -> RadarBand.X
        "K" -> RadarBand.K
        "KA" -> RadarBand.KA
        "LASER", "LIDAR" -> RadarBand.LASER
        "MRCD" -> RadarBand.MRCD
        "MRCT" -> RadarBand.MRCT
        "RT3", "RT4", "GATSO" -> RadarBand.GATSO
        "K POP", "KPOP" -> RadarBand.K_POP
        "KA POP", "KAPOP" -> RadarBand.KA_POP
        else -> RadarBand.UNKNOWN
    }

    private fun parseDirection(token: String): RadarDirection = when (token.uppercase(Locale.US)) {
        "F", "FRONT" -> RadarDirection.FRONT
        "S", "SIDE" -> RadarDirection.SIDE
        "R", "REAR" -> RadarDirection.REAR
        else -> RadarDirection.UNKNOWN
    }

    private fun parseMuteReason(code: Int): MuteReason = when (code) {
        1 -> MuteReason.NOT_MUTED
        2 -> MuteReason.USER_MUTED
        3 -> MuteReason.MUTE_MEMORY
        4 -> MuteReason.AUTO_MUTE_MEMORY
        5 -> MuteReason.BLOCKED_MUTE
        6 -> MuteReason.QUIET_RIDE_MUTE
        else -> MuteReason.NOT_MUTED
    }
}

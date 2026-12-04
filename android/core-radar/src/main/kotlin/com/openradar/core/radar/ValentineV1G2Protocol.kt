package com.openradar.core.radar

import java.util.UUID

/**
 * Valentine One Gen 2 (V1G2) BLE GATT UUIDs and ESP protocol framing/decoding.
 */
object ValentineV1G2Uuids {
    val ESP_SERVICE: UUID = UUID.fromString("92a0aff4-9e05-11e2-aa59-f23c91aec05e")
    val CHAR_CLIENT_IN: UUID = UUID.fromString("92a0b2d4-9e05-11e2-aa59-f23c91aec05e")  // Notify from V1G2
    val CHAR_CLIENT_OUT: UUID = UUID.fromString("92a0b6d4-9e05-11e2-aa59-f23c91aec05e") // Write to V1G2
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

data class V1G2EspPacket(
    val destId: Int,
    val origId: Int,
    val packetId: Int,
    val payload: ByteArray,
)

data class V1G2AlertRow(
    val index: Int,
    val totalCount: Int,
    val bogey: RadarBogey,
)

object ValentineV1G2Protocol {
    const val SOF: Int = 0xAA
    const val EOF: Int = 0xAB
    const val DEST_V1: Int = 0xDA // 0xD0 | 0x0A (V1 with checksum)
    const val ORIG_APP: Int = 0xE4 // 0xE0 | 0x04 (V1connection LE app)

    // ESP Packet IDs
    const val REQ_TURN_OFF_DISPLAY = 0x32
    const val REQ_TURN_ON_DISPLAY = 0x33
    const val REQ_MUTE_ON = 0x34
    const val REQ_MUTE_OFF = 0x35
    const val REQ_START_ALERT_DATA = 0x41
    const val RESP_ALERT_DATA = 0x43
    const val REQ_BATTERY_VOLTAGE = 0x62
    const val RESP_BATTERY_VOLTAGE = 0x63

    /** Builds a checksum-protected V1G2 ESP binary frame. */
    fun buildCommand(packetId: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val payloadLenWithChecksum = payload.size + 1
        val out = ByteArray(5 + payload.size + 2)
        out[0] = SOF.toByte()
        out[1] = DEST_V1.toByte()
        out[2] = ORIG_APP.toByte()
        out[3] = packetId.toByte()
        out[4] = payloadLenWithChecksum.toByte()
        var sum = DEST_V1 + ORIG_APP + packetId + payloadLenWithChecksum
        for (i in payload.indices) {
            out[5 + i] = payload[i]
            sum += payload[i].toInt() and 0xFF
        }
        out[5 + payload.size] = (sum and 0xFF).toByte()
        out[6 + payload.size] = EOF.toByte()
        return out
    }

    fun cmdStartAlertData(): ByteArray = buildCommand(REQ_START_ALERT_DATA)
    fun cmdMute(mute: Boolean): ByteArray = buildCommand(if (mute) REQ_MUTE_ON else REQ_MUTE_OFF)
    fun cmdDarkMode(dark: Boolean): ByteArray = buildCommand(if (dark) REQ_TURN_OFF_DISPLAY else REQ_TURN_ON_DISPLAY)
    fun cmdBatteryVoltage(): ByteArray = buildCommand(REQ_BATTERY_VOLTAGE)

    /** Decodes a single V1G2 ESP packet with checksum validation. */
    fun decodePacket(frame: ByteArray): V1G2EspPacket? {
        if (frame.size < 7) return null
        if ((frame[0].toInt() and 0xFF) != SOF) return null
        if ((frame[frame.size - 1].toInt() and 0xFF) != EOF) return null

        val dest = frame[1].toInt() and 0xFF
        val orig = frame[2].toInt() and 0xFF
        val pktId = frame[3].toInt() and 0xFF
        val lenWithChk = frame[4].toInt() and 0xFF
        if (lenWithChk < 1 || 5 + lenWithChk + 1 != frame.size) return null

        val payloadLen = lenWithChk - 1
        var calcSum = dest + orig + pktId + lenWithChk
        val payload = ByteArray(payloadLen)
        for (i in 0 until payloadLen) {
            val b = frame[5 + i]
            payload[i] = b
            calcSum += b.toInt() and 0xFF
        }
        val expectedChk = frame[5 + payloadLen].toInt() and 0xFF
        if ((calcSum and 0xFF) != expectedChk) return null

        return V1G2EspPacket(dest, orig, pktId, payload)
    }

    /**
     * Decodes a V1G2 `respAlertData` (0x43) payload into a bogey table row.
     * Payload layout (7 bytes):
     *   [0] countIndex: high nibble = index (1..15), low nibble = count (0..15)
     *   [1..2] freqMhz: unsigned 16-bit big-endian MHz
     *   [3] frontStrength (0..255)
     *   [4] rearStrength (0..255)
     *   [5] bandArrow: bits 0..4 band (0x01=Laser, 0x02=Ka, 0x04=K, 0x08=X, 0x10=Ku),
     *                  bits 5..7 arrow (0x20=Front, 0x40=Side, 0x80=Rear)
     *   [6] aux0: bit 7 = priority alert
     */
    fun decodeAlertData(payload: ByteArray): V1G2AlertRow? {
        if (payload.size < 7) return null
        val countIdx = payload[0].toInt() and 0xFF
        val index = (countIdx ushr 4) and 0x0F
        val total = countIdx and 0x0F
        if (total == 0) return null

        val freqMhz = (((payload[1].toInt() and 0xFF) shl 8) or (payload[2].toInt() and 0xFF)).toDouble()
        val frontRaw = payload[3].toInt() and 0xFF
        val rearRaw = payload[4].toInt() and 0xFF
        val rawMax = maxOf(frontRaw, rearRaw)
        val bars = ((rawMax * 8 + 127) / 255).coerceIn(1, 8)

        val bandArrow = payload[5].toInt() and 0xFF
        val band = when {
            (bandArrow and 0x01) != 0 -> RadarBand.LASER
            (bandArrow and 0x02) != 0 -> RadarBand.KA
            (bandArrow and 0x04) != 0 -> RadarBand.K
            (bandArrow and 0x08) != 0 -> RadarBand.X
            else -> RadarBand.UNKNOWN
        }
        val dir = when {
            (bandArrow and 0x20) != 0 -> RadarDirection.FRONT
            (bandArrow and 0x40) != 0 -> RadarDirection.SIDE
            (bandArrow and 0x80) != 0 -> RadarDirection.REAR
            else -> RadarDirection.UNKNOWN
        }
        val prioritized = (payload[6].toInt() and 0x80) != 0

        return V1G2AlertRow(
            index = index,
            totalCount = total,
            bogey = RadarBogey(
                id = "v1g2_${band.name}_${freqMhz.toInt()}_$index",
                band = band,
                frequencyMhz = if (band == RadarBand.LASER || freqMhz <= 0.0) null else freqMhz,
                signalStrength = if (band == RadarBand.LASER) 8 else bars,
                rawSignal = rawMax,
                direction = dir,
                prioritized = prioritized,
            ),
        )
    }

    /** Decodes V1G2 `respBatteryVoltage` (0x63): [0]=whole volts, [1]=hundredths. */
    fun decodeBatteryVoltage(payload: ByteArray): Double? {
        if (payload.size < 2) return null
        val whole = payload[0].toInt() and 0xFF
        val frac = payload[1].toInt() and 0xFF
        if (whole !in 6..20 || frac > 99) return null
        return whole + (frac / 100.0)
    }
}

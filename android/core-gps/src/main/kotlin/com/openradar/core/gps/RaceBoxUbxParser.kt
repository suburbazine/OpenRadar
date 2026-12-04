package com.openradar.core.gps

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Clean-room UBX binary parser for RaceBox Mini / Mini S Data Message (Class 0xFF, ID 0x01, 80-byte payload)
 * received over Nordic UART Service BLE notifications.
 */
data class RaceBoxFix(
    val iTowMs: Long,
    val fixStatus: Int,
    val numSatellites: Int,
    val latDeg: Double,
    val lonDeg: Double,
    val mslAltitudeM: Double,
    val horizontalAccuracyM: Double,
    val speedMps: Double,
    val headingDeg: Double,
    val gForceX: Double,
    val gForceY: Double,
    val gForceZ: Double,
    val batteryPercent: Int,
    val isCharging: Boolean,
) {
    val hasValidFix: Boolean get() = fixStatus >= 2
}

class RaceBoxUbxParser {
    private val buffer = ByteArray(1024)
    private var length = 0

    fun reset() {
        length = 0
    }

    /**
     * Appends an incoming BLE notification chunk and returns any complete, checksum-verified [RaceBoxFix] packets.
     */
    fun append(chunk: ByteArray): List<RaceBoxFix> {
        if (chunk.isEmpty()) return emptyList()
        if (length + chunk.size > buffer.size) {
            // Prevent unbounded overflow on corrupt stream
            length = 0
            if (chunk.size > buffer.size) return emptyList()
        }
        System.arraycopy(chunk, 0, buffer, length, chunk.size)
        length += chunk.size

        val out = mutableListOf<RaceBoxFix>()
        var offset = 0

        while (length - offset >= HEADER_LEN + CHECKSUM_LEN) {
            // Scan for UBX sync bytes 0xB5 0x62
            if ((buffer[offset].toInt() and 0xFF) != SYNC_1 ||
                (buffer[offset + 1].toInt() and 0xFF) != SYNC_2
            ) {
                offset++
                continue
            }

            val msgClass = buffer[offset + 2].toInt() and 0xFF
            val msgId = buffer[offset + 3].toInt() and 0xFF
            val payloadLen = (buffer[offset + 4].toInt() and 0xFF) or
                ((buffer[offset + 5].toInt() and 0xFF) shl 8)

            if (payloadLen > MAX_PAYLOAD_LEN) {
                // Corrupt header; advance past sync byte
                offset++
                continue
            }

            val frameLen = HEADER_LEN + payloadLen + CHECKSUM_LEN
            if (length - offset < frameLen) {
                break // Wait for more bytes
            }

            if (verifyChecksum(buffer, offset + 2, 4 + payloadLen, buffer[offset + HEADER_LEN + payloadLen], buffer[offset + HEADER_LEN + payloadLen + 1])) {
                if (msgClass == CLASS_RACEBOX && msgId == ID_DATA && payloadLen == RACEBOX_PAYLOAD_LEN) {
                    parsePayload(buffer, offset + HEADER_LEN)?.let { out.add(it) }
                }
                offset += frameLen
            } else {
                // Checksum failed; advance by 1 byte to resync
                offset++
            }
        }

        if (offset > 0) {
            val remaining = length - offset
            if (remaining > 0) {
                System.arraycopy(buffer, offset, buffer, 0, remaining)
            }
            length = remaining
        }
        return out
    }

    private fun parsePayload(data: ByteArray, start: Int): RaceBoxFix? {
        val bb = ByteBuffer.wrap(data, start, RACEBOX_PAYLOAD_LEN).slice().order(ByteOrder.LITTLE_ENDIAN)
        val iTow = bb.getInt(0).toLong() and 0xFFFF_FFFFL
        val fixStatus = bb.get(20).toInt() and 0xFF
        val numSats = bb.get(23).toInt() and 0xFF
        val lonDeg = bb.getInt(24) / 1e7
        val latDeg = bb.getInt(28) / 1e7
        val mslAltM = bb.getInt(36) / 1000.0
        val hAccM = (bb.getInt(40).toLong() and 0xFFFF_FFFFL) / 1000.0
        val speedMps = bb.getInt(48) / 1000.0
        val headingDeg = bb.getInt(52) / 1e5
        val batteryByte = bb.get(67).toInt() and 0xFF
        val isCharging = (batteryByte and 0x80) != 0
        val batteryPct = batteryByte and 0x7F
        val gx = bb.getShort(68) / 1000.0
        val gy = bb.getShort(70) / 1000.0
        val gz = bb.getShort(72) / 1000.0

        return RaceBoxFix(
            iTowMs = iTow,
            fixStatus = fixStatus,
            numSatellites = numSats,
            latDeg = latDeg,
            lonDeg = lonDeg,
            mslAltitudeM = mslAltM,
            horizontalAccuracyM = hAccM,
            speedMps = speedMps.coerceAtLeast(0.0),
            headingDeg = headingDeg,
            gForceX = gx,
            gForceY = gy,
            gForceZ = gz,
            batteryPercent = batteryPct,
            isCharging = isCharging,
        )
    }

    companion object {
        const val NUS_SERVICE_UUID = "6E400001-B5A3-F393-E0A9-E50E24DCCA9E"
        const val NUS_RX_CHAR_UUID = "6E400002-B5A3-F393-E0A9-E50E24DCCA9E"
        const val NUS_TX_CHAR_UUID = "6E400003-B5A3-F393-E0A9-E50E24DCCA9E"
        const val CCCD_UUID = "00002902-0000-1000-8000-00805F9B34FB"

        private const val SYNC_1 = 0xB5
        private const val SYNC_2 = 0x62
        private const val CLASS_RACEBOX = 0xFF
        private const val ID_DATA = 0x01
        private const val HEADER_LEN = 6
        private const val CHECKSUM_LEN = 2
        private const val RACEBOX_PAYLOAD_LEN = 80
        private const val MAX_PAYLOAD_LEN = 256

        fun computeChecksum(data: ByteArray, start: Int, len: Int): Pair<Byte, Byte> {
            var ckA = 0
            var ckB = 0
            for (i in start until (start + len)) {
                ckA = (ckA + (data[i].toInt() and 0xFF)) and 0xFF
                ckB = (ckB + ckA) and 0xFF
            }
            return ckA.toByte() to ckB.toByte()
        }

        private fun verifyChecksum(
            data: ByteArray,
            start: Int,
            len: Int,
            expectedA: Byte,
            expectedB: Byte,
        ): Boolean {
            val (ckA, ckB) = computeChecksum(data, start, len)
            return ckA == expectedA && ckB == expectedB
        }

        /** Helper for tests & diagnostics: builds a valid 88-byte RaceBox UBX frame. */
        fun encodeFrameForTest(
            latDeg: Double,
            lonDeg: Double,
            speedMps: Double,
            headingDeg: Double,
            hAccM: Double = 1.5,
            fixStatus: Int = 3,
            numSats: Int = 14,
            iTowMs: Long = 1000L,
            batteryPct: Int = 92,
            charging: Boolean = false,
        ): ByteArray {
            val frame = ByteArray(HEADER_LEN + RACEBOX_PAYLOAD_LEN + CHECKSUM_LEN)
            frame[0] = SYNC_1.toByte()
            frame[1] = SYNC_2.toByte()
            frame[2] = CLASS_RACEBOX.toByte()
            frame[3] = ID_DATA.toByte()
            frame[4] = (RACEBOX_PAYLOAD_LEN and 0xFF).toByte()
            frame[5] = ((RACEBOX_PAYLOAD_LEN shr 8) and 0xFF).toByte()

            val bb = ByteBuffer.wrap(frame, HEADER_LEN, RACEBOX_PAYLOAD_LEN).slice().order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, iTowMs.toInt())
            bb.put(20, fixStatus.toByte())
            bb.put(23, numSats.toByte())
            bb.putInt(24, (lonDeg * 1e7).toInt())
            bb.putInt(28, (latDeg * 1e7).toInt())
            bb.putInt(36, 250_000) // 250m MSL
            bb.putInt(40, (hAccM * 1000.0).toInt())
            bb.putInt(48, (speedMps * 1000.0).toInt())
            bb.putInt(52, (headingDeg * 1e5).toInt())
            val bat = (batteryPct and 0x7F) or (if (charging) 0x80 else 0)
            bb.put(67, bat.toByte())

            val (ckA, ckB) = computeChecksum(frame, 2, 4 + RACEBOX_PAYLOAD_LEN)
            frame[HEADER_LEN + RACEBOX_PAYLOAD_LEN] = ckA
            frame[HEADER_LEN + RACEBOX_PAYLOAD_LEN + 1] = ckB
            return frame
        }
    }
}

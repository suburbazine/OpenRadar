package com.openradar.core.engine.ar

import java.io.ByteArrayOutputStream

/**
 * Extracted codec-specific configuration buffers (`csd-0` / `csd-1`) from an Annex-B HEVC or H.264
 * keyframe payload so Android `MediaMuxer` can write zero-reencode MP4 containers (`hvcC` / `avcC`).
 */
data class AnnexBCsd(
    val codec: Int,
    val csd0: ByteArray,
    val csd1: ByteArray? = null,
    val hasKeySlice: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AnnexBCsd) return false
        return codec == other.codec &&
            csd0.contentEquals(other.csd0) &&
            ((csd1 == null && other.csd1 == null) || (csd1 != null && other.csd1 != null && csd1.contentEquals(other.csd1))) &&
            hasKeySlice == other.hasKeySlice
    }

    override fun hashCode(): Int {
        var r = codec
        r = 31 * r + csd0.contentHashCode()
        r = 31 * r + (csd1?.contentHashCode() ?: 0)
        r = 31 * r + hasKeySlice.hashCode()
        return r
    }
}

/**
 * Pure-Kotlin Annex-B NALU scanner for Comma AR Link v1 binary video frames (`CARV` v1).
 *
 * Per the Comma AR Link v1 4MP extension contract, every keyframe (`flags & 0x01 != 0`) carries
 * inline `VPS+SPS+PPS` (HEVC NALU types 32/33/34) or `SPS+PPS` (H.264 NALU types 7/8) before the
 * random-access IDR slice (`NALU 19` HEVC / `NALU 5` H.264).
 */
object AnnexBCsdExtractor {

    private val START_CODE_4 = byteArrayOf(0x00, 0x00, 0x00, 0x01)

    /**
     * Extracts `csd-0` (and `csd-1` for H.264) from an Annex-B bitstream payload.
     * Returns `null` if required parameter sets are not present.
     */
    fun extract(codec: Int, payload: ByteArray): AnnexBCsd? {
        if (payload.size < 6) return null
        val nalus = splitNalus(payload)
        if (nalus.isEmpty()) return null

        return when (codec) {
            CommaArVideoFrameHeader.CODEC_HEVC -> {
                val csdOut = ByteArrayOutputStream(256)
                var hasVps = false
                var hasSps = false
                var hasPps = false
                var hasIdr = false
                for ((off, len) in nalus) {
                    if (len < 2) continue
                    val naluType = (payload[off].toInt() ushr 1) and 0x3F
                    when (naluType) {
                        32 -> {
                            hasVps = true
                            csdOut.write(START_CODE_4)
                            csdOut.write(payload, off, len)
                        }
                        33 -> {
                            hasSps = true
                            csdOut.write(START_CODE_4)
                            csdOut.write(payload, off, len)
                        }
                        34 -> {
                            hasPps = true
                            csdOut.write(START_CODE_4)
                            csdOut.write(payload, off, len)
                        }
                        in 16..21 -> hasIdr = true
                    }
                }
                if (!hasSps || !hasPps) return null
                // VPS is strongly recommended by ISO/IEC 14496-15 hvcC; mainline Venus always emits VPS+SPS+PPS
                if (!hasVps && csdOut.size() == 0) return null
                AnnexBCsd(
                    codec = codec,
                    csd0 = csdOut.toByteArray(),
                    csd1 = null,
                    hasKeySlice = hasIdr,
                )
            }
            CommaArVideoFrameHeader.CODEC_H264 -> {
                var sps: ByteArray? = null
                var pps: ByteArray? = null
                var hasIdr = false
                for ((off, len) in nalus) {
                    if (len < 1) continue
                    val naluType = payload[off].toInt() and 0x1F
                    when (naluType) {
                        7 -> {
                            val buf = ByteArray(4 + len)
                            START_CODE_4.copyInto(buf, 0)
                            payload.copyInto(buf, 4, off, off + len)
                            sps = buf
                        }
                        8 -> {
                            val buf = ByteArray(4 + len)
                            START_CODE_4.copyInto(buf, 0)
                            payload.copyInto(buf, 4, off, off + len)
                            pps = buf
                        }
                        5 -> hasIdr = true
                    }
                }
                val s = sps ?: return null
                val p = pps ?: return null
                AnnexBCsd(
                    codec = codec,
                    csd0 = s,
                    csd1 = p,
                    hasKeySlice = hasIdr,
                )
            }
            else -> null
        }
    }

    /**
     * Scans Annex-B byte array and returns `(naluPayloadOffset, naluPayloadLength)` pairs
     * (excluding the 3-byte or 4-byte start code prefix).
     */
    internal fun splitNalus(data: ByteArray): List<Pair<Int, Int>> {
        val starts = ArrayList<Pair<Int, Int>>(8) // (startCodeOffset, payloadOffset)
        var i = 0
        val n = data.size
        while (i + 3 < n) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    starts.add(i to (i + 3))
                    i += 3
                    continue
                } else if (i + 3 < n && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts.add(i to (i + 4))
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return emptyList()
        val out = ArrayList<Pair<Int, Int>>(starts.size)
        for (idx in starts.indices) {
            val payloadOff = starts[idx].second
            val end = if (idx + 1 < starts.size) starts[idx + 1].first else n
            if (end > payloadOff) {
                out.add(payloadOff to (end - payloadOff))
            }
        }
        return out
    }
}

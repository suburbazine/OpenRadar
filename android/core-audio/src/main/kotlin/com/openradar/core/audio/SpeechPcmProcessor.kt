package com.openradar.core.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

data class DecodedWavPcm(
    val sampleRateHz: Int,
    val channels: Int,
    val samples: ShortArray,
)

/**
 * Pure-Kotlin WAV PCM16 parser and broadcast-grade speech loudness normalizer / soft-knee limiter.
 *
 * Raw Android TTS engines typically synthesize speech around -22 to -26 dBFS RMS, which sounds
 * buried next to mastered streaming music (~ -10 to -12 dBFS RMS) on single-loopback CarPlay AI
 * boxes. Normalizing active-speech RMS into broadcast loudness (~ -11 dBFS at 100%, up to -7 dBFS
 * at 200% boost) with a transparent soft-knee limiter above 0.78 FS keeps speech punchy and clear
 * with zero harsh digital clipping.
 */
object SpeechPcmProcessor {
    private const val SILENCE_THRESHOLD = 0.015
    private const val TARGET_RMS_AT_UNITY = 0.28 // ~ -11.0 dBFS active speech RMS
    private const val MAX_GAIN_MULTIPLIER = 12.0 // +21.6 dB ceiling to avoid amplifying noise floor
    private const val LIMITER_KNEE = 0.78
    private const val LIMITER_HEADROOM = 0.20 // asymptotic ceiling 0.98 FS (-0.17 dBFS)

    /**
     * Parses a standard little-endian 16-bit PCM RIFF/WAVE file, skipping arbitrary metadata chunks
     * (`JUNK`, `LIST`, `fact`, etc.) until both `fmt ` and `data` are located.
     */
    fun parseWavPcm16(bytes: ByteArray): DecodedWavPcm? {
        if (bytes.size < 44) return null
        if (bytes[0] != 'R'.code.toByte() ||
            bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() ||
            bytes[3] != 'F'.code.toByte()
        ) return null
        if (bytes[8] != 'W'.code.toByte() ||
            bytes[9] != 'A'.code.toByte() ||
            bytes[10] != 'V'.code.toByte() ||
            bytes[11] != 'E'.code.toByte()
        ) return null

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var audioFormat = -1
        var channels = -1
        var sampleRate = -1
        var bitsPerSample = -1
        var dataOffset = -1
        var dataSize = -1

        while (pos + 8 <= bytes.size) {
            val c0 = bytes[pos].toInt().toChar()
            val c1 = bytes[pos + 1].toInt().toChar()
            val c2 = bytes[pos + 2].toInt().toChar()
            val c3 = bytes[pos + 3].toInt().toChar()
            val chunkSize = buf.getInt(pos + 4)
            val payloadStart = pos + 8
            if (chunkSize < 0 || payloadStart > bytes.size) break
            val safeSize = min(chunkSize, bytes.size - payloadStart)

            if (c0 == 'f' && c1 == 'm' && c2 == 't' && c3 == ' ' && safeSize >= 16) {
                audioFormat = buf.getShort(payloadStart).toInt() and 0xFFFF
                channels = buf.getShort(payloadStart + 2).toInt() and 0xFFFF
                sampleRate = buf.getInt(payloadStart + 4)
                bitsPerSample = buf.getShort(payloadStart + 14).toInt() and 0xFFFF
            } else if (c0 == 'd' && c1 == 'a' && c2 == 't' && c3 == 'a') {
                dataOffset = payloadStart
                dataSize = safeSize
                break
            }

            // RIFF chunks are word-aligned (pad byte when odd)
            val padded = if ((chunkSize and 1) == 1) chunkSize + 1 else chunkSize
            pos = payloadStart + padded
        }

        if (audioFormat != 1 || bitsPerSample != 16) return null
        if (channels !in 1..2 || sampleRate !in 8_000..96_000) return null
        if (dataOffset < 0 || dataSize < 2) return null

        val sampleCount = dataSize / 2
        val samples = ShortArray(sampleCount)
        var byteCursor = dataOffset
        for (i in 0 until sampleCount) {
            samples[i] = buf.getShort(byteCursor)
            byteCursor += 2
        }
        return DecodedWavPcm(sampleRateHz = sampleRate, channels = channels, samples = samples)
    }

    /**
     * Trims excessive silence, measures active-speech RMS, scales smoothly to broadcast target
     * modulated by [volumeGain] (`0.25f..2.0f`), and applies a transparent soft-knee peak limiter.
     */
    fun normalizeAndBoostSpeech(
        samples: ShortArray,
        volumeGain: Float,
        sampleRateHz: Int = 22_050,
        channels: Int = 1,
    ): ShortArray {
        if (samples.isEmpty()) return ShortArray(0)
        val userScale = volumeGain.coerceIn(0.25f, 2.0f).toDouble()

        var sumSq = 0.0
        var activeCount = 0
        var peakAbs = 0.0
        for (s in samples) {
            val f = s / 32768.0
            val a = abs(f)
            if (a > peakAbs) peakAbs = a
            if (a >= SILENCE_THRESHOLD) {
                sumSq += f * f
                activeCount++
            }
        }

        // Pure silence or near-zero buffer: return unmodified copy
        if (peakAbs < 0.002 || activeCount == 0) {
            return samples.copyOf()
        }

        val activeRms = sqrt(sumSq / activeCount).coerceAtLeast(0.01)
        val desiredRms = TARGET_RMS_AT_UNITY * userScale
        val gain = (desiredRms / activeRms).coerceIn(0.25, MAX_GAIN_MULTIPLIER)

        val out = ShortArray(samples.size)
        val fadeSamples = ((sampleRateHz * 0.004).toInt().coerceAtLeast(1)) * channels.coerceIn(1, 2)
        val safeFade = min(fadeSamples, samples.size / 2)

        for (i in samples.indices) {
            val x = (samples[i] / 32768.0) * gain
            val limited = softLimit(x)
            val env = when {
                safeFade > 0 && i < safeFade -> i.toDouble() / safeFade
                safeFade > 0 && i >= samples.size - safeFade -> (samples.size - 1 - i).toDouble() / safeFade
                else -> 1.0
            }
            val scaled = (limited * env * 32767.0).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i] = scaled.toShort()
        }
        return out
    }

    /** Linear up to [LIMITER_KNEE], then smooth hyperbolic tangent saturation up to 0.98 FS. */
    fun softLimit(x: Double): Double {
        val a = abs(x)
        if (a <= LIMITER_KNEE) return x
        val excess = (a - LIMITER_KNEE) / LIMITER_HEADROOM
        val shaped = LIMITER_KNEE + LIMITER_HEADROOM * tanh(excess)
        return if (x >= 0.0) shaped else -shaped
    }
}

package com.openradar.core.audio

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.settings.AudioSettings
import com.openradar.core.engine.settings.TtsVoiceAccent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class AudioPolicyTests {

    @Test
    fun criticalAlertsDuckMusic_andAdvisoryAlertsSoftMix() {
        val policy = AlertAudioPolicy()
        val laser = MapThreat("l1", ThreatKind.LASER, ThreatSeverity.CRITICAL, GeoPoint(40.0, -83.0), "Kustom Laser")
        val cam = MapThreat("c1", ThreatKind.CAMERA, ThreatSeverity.ADVISORY, GeoPoint(40.01, -83.0), "Speed Camera", distanceMeters = 900.0)

        val laserPlan = policy.planForThreat(laser, muted = false, nowMs = 1_000L)
        assertNotNull(laserPlan)
        assertEquals(AlertAudioPriority.CRITICAL_DUCK, laserPlan!!.priority)
        assertTrue(laserPlan.spokenText!!.contains("Laser"))

        val camPlan = policy.planForThreat(cam, muted = false, nowMs = 1_000L)
        assertNotNull(camPlan)
        assertEquals(AlertAudioPriority.ADVISORY_MIX, camPlan!!.priority)

        // Cooldown prevents spamming the same alert within 6 seconds
        assertNull(policy.planForThreat(laser, muted = false, nowMs = 3_000L))
        // After cooldown expires, re-announces cleanly
        assertNotNull(policy.planForThreat(laser, muted = false, nowMs = 8_000L))
    }

    @Test
    fun mutedStateOrLockedOutThreat_producesNoAudio() {
        val policy = AlertAudioPolicy()
        val police = MapThreat("p1", ThreatKind.POLICE, ThreatSeverity.HIGH, GeoPoint(40.0, -83.0), "Police Ahead", distanceMeters = 800.0)
        assertNull(policy.planForThreat(police, muted = true, nowMs = 1_000L))
        assertNull(policy.planForThreat(police.copy(muted = true), muted = false, nowMs = 1_000L))
    }

    @Test
    fun pcmToneSynth_generatesNonZeroSamples() {
        val pcm = PriorityAudioRouter.synthesizePcm(listOf(ToneSegment(1480.0, 100, 20, 0.7f)), 22_050)
        assertTrue(pcm.size > 2_000)
        assertTrue(pcm.any { it > 5_000 })
    }

    @Test
    fun dynamicBeeperAcceleratesWithSignalStrengthAndRespectsToneProfiles() {
        val policy = AlertAudioPolicy()
        val cfg = com.openradar.core.engine.settings.AudioSettings(
            dynamicBeeperEnabled = true,
            toneProfile = com.openradar.core.engine.settings.ToneProfile.UNIDEN_CLASSIC,
        )
        val weak = policy.planDynamicBeep(strength = 2, isCriticalBand = true, nowMs = 1_000L, audioSettings = cfg)
        assertNotNull(weak)
        // Too soon for strength=2 (~776ms cadence)
        assertNull(policy.planDynamicBeep(strength = 2, isCriticalBand = true, nowMs = 1_300L, audioSettings = cfg))
        // Strength=8 (~164ms cadence) triggers immediately at +220ms
        val strong = policy.planDynamicBeep(strength = 8, isCriticalBand = true, nowMs = 1_250L, audioSettings = cfg)
        assertNotNull(strong)
        assertTrue(strong!!.freqHz > weak!!.freqHz)
    }

    @Test
    fun wavParser_handlesMetadataChunks_andRejectsMalformed() {
        val pcmSamples = shortArrayOf(0, 1200, -1200, 4096, -4096, 0)
        val wavBytes = buildWav16(sampleRate = 24_000, channels = 1, samples = pcmSamples, includeListChunk = true)

        val decoded = SpeechPcmProcessor.parseWavPcm16(wavBytes)
        assertNotNull(decoded)
        assertEquals(24_000, decoded!!.sampleRateHz)
        assertEquals(1, decoded.channels)
        assertEquals(pcmSamples.size, decoded.samples.size)
        for (i in pcmSamples.indices) {
            assertEquals(pcmSamples[i], decoded.samples[i])
        }

        assertNull(SpeechPcmProcessor.parseWavPcm16(ByteArray(12)))
        assertNull(SpeechPcmProcessor.parseWavPcm16("NOT_A_WAV_FILE_AT_ALL_1234567890123456789012345".toByteArray()))
    }

    @Test
    fun speechNormalizer_boostsQuietTtsToBroadcastLoudnessWithoutClipping() {
        // Simulate typical quiet Google TTS speech (~ -26 dBFS RMS, peak ~0.07 FS) surrounded by leading/trailing silence
        val sampleRate = 22_050
        val quietSpeech = ShortArray(sampleRate) { idx ->
            if (idx < 3_000 || idx > sampleRate - 3_000) {
                0
            } else {
                val env = if (idx % 4_000 < 500) 0.1 else 1.0
                (sin(2.0 * PI * 440.0 * idx / sampleRate) * 2_200.0 * env).toInt().toShort()
            }
        }
        val rawRms = activeRms(quietSpeech)
        assertTrue("Expected quiet raw TTS RMS < 0.08, got $rawRms", rawRms < 0.08)

        val normalized100 = SpeechPcmProcessor.normalizeAndBoostSpeech(quietSpeech, volumeGain = 1.0f, sampleRateHz = sampleRate)
        val rms100 = activeRms(normalized100)
        val peak100 = normalized100.maxOf { abs(it.toInt()) }
        assertTrue("Expected >= 3x loudness boost at 100%, got raw=$rawRms -> norm=$rms100", rms100 >= rawRms * 3.0)
        assertTrue("Expected broadcast RMS >= 0.22 at 100%, got $rms100", rms100 >= 0.22)
        assertTrue("Soft limiter must prevent hard digital clipping (peak=$peak100)", peak100 < Short.MAX_VALUE)

        val boosted175 = SpeechPcmProcessor.normalizeAndBoostSpeech(quietSpeech, volumeGain = 1.75f, sampleRateHz = sampleRate)
        val rms175 = activeRms(boosted175)
        val peak175 = boosted175.maxOf { abs(it.toInt()) }
        assertTrue("Expected 175% boost RMS ($rms175) > 100% RMS ($rms100)", rms175 > rms100)
        assertTrue("Soft limiter must cap peak below hard clip at 175% (peak=$peak175)", peak175 < Short.MAX_VALUE)
    }

    @Test
    fun speechNormalizer_preservesSilenceWithoutAmplifyingNoise() {
        val silence = ShortArray(2_000) { 0 }
        val out = SpeechPcmProcessor.normalizeAndBoostSpeech(silence, volumeGain = 2.0f)
        assertEquals(silence.size, out.size)
        assertTrue(out.all { it == 0.toShort() })
    }

    @Test
    fun alertPolicy_supportsBoostGainAbove100PercentSafely() {
        val policy = AlertAudioPolicy()
        val boostedCfg = com.openradar.core.engine.settings.AudioSettings(volumeGain = 1.8f)
        val cam = MapThreat("c2", ThreatKind.CAMERA, ThreatSeverity.ADVISORY, GeoPoint(40.01, -83.0), "Speed Camera", distanceMeters = 600.0)
        val plan = policy.planForThreat(cam, muted = false, nowMs = 5_000L, audioSettings = boostedCfg)
        assertNotNull(plan)
        assertTrue(plan!!.tones.all { it.gain in 0.08f..0.95f })
    }

    @Test
    fun audioTrackPrefillAndStaticTail_preventStartupAndShortToneUnderruns() {
        // Stereo prefill aligns to 2-sample frame boundary and caps at buffer capacity
        assertEquals(4096, PriorityAudioRouter.computePrefillSampleCount(totalSamples = 48_000, bufferBytes = 8192, channels = 2))
        assertEquals(1000, PriorityAudioRouter.computePrefillSampleCount(totalSamples = 1001, bufferBytes = 8192, channels = 2))
        assertEquals(0, PriorityAudioRouter.computePrefillSampleCount(totalSamples = 0, bufferBytes = 8192, channels = 1))

        // Short 40ms radar beep padded cleanly with >=25ms silent tail and >= minBufferBytes
        val shortBeep = ShortArray(882) { 4000 }
        val padded = PriorityAudioRouter.padStaticToneTail(shortBeep, sampleRate = 22_050, minBufferBytes = 3584)
        assertTrue("Padded size (${padded.size * 2} B) must meet minBufferBytes", padded.size * 2 >= 3584)
        assertTrue("Padded size must include >=25ms silent tail", padded.size >= shortBeep.size + 551)
        assertEquals(4000.toShort(), padded[881])
        assertEquals(0.toShort(), padded[882])
        assertEquals(0.toShort(), padded.last())

        // MODE_STATIC AudioTracks start in STATE_NO_STATIC_DATA (2) before write(), not STATE_INITIALIZED (1)
        assertTrue(PriorityAudioRouter.isStaticTrackReadyForWrite(android.media.AudioTrack.STATE_NO_STATIC_DATA))
        assertTrue(PriorityAudioRouter.isStaticTrackReadyForWrite(android.media.AudioTrack.STATE_INITIALIZED))
        assertEquals(false, PriorityAudioRouter.isStaticTrackReadyForWrite(android.media.AudioTrack.STATE_UNINITIALIZED))
    }

    @Test
    fun crispVoiceSelection_prefersInstalledOfflineBritishWrcAndFallsBackCleanly() {
        val defaultAudio = AudioSettings()
        assertEquals(TtsVoiceAccent.BRITISH_WRC, defaultAudio.ttsVoiceAccent)
        assertEquals(1.12f, defaultAudio.ttsSpeechRate, 0.001f)

        val voices = listOf(
            PriorityAudioRouter.VoiceCandidate("en-us-x-sfg-local", "en", "US", 400, 200, networkRequired = false, notInstalled = false),
            PriorityAudioRouter.VoiceCandidate("en-gb-x-rjs-network", "en", "GB", 500, 300, networkRequired = true, notInstalled = false),
            PriorityAudioRouter.VoiceCandidate("en-gb-x-gba-local", "en", "GB", 400, 200, networkRequired = false, notInstalled = false),
            PriorityAudioRouter.VoiceCandidate("en-gb-x-rjs-local", "en", "GB", 400, 200, networkRequired = false, notInstalled = false),
            PriorityAudioRouter.VoiceCandidate("en-gb-x-gbd-local", "en", "GB", 500, 100, networkRequired = false, notInstalled = true),
            PriorityAudioRouter.VoiceCandidate("en-au-x-aub-local", "en", "AU", 400, 200, networkRequired = false, notInstalled = false),
        )

        // Prefers installed offline crisp en-GB voice over network/notInstalled/en-US voices
        assertEquals(
            "en-gb-x-rjs-local",
            PriorityAudioRouter.pickCrispestVoiceName(TtsVoiceAccent.BRITISH_WRC, voices, Locale.US),
        )
        // Australian selection picks installed en-AU voice
        assertEquals(
            "en-au-x-aub-local",
            PriorityAudioRouter.pickCrispestVoiceName(TtsVoiceAccent.AUSTRALIAN, voices, Locale.US),
        )
        // Falls back cleanly to offline en-AU -> offline en-US when offline en-GB is not installed
        // (never picks a network-only en-GB voice over an offline local voice!)
        val noOfflineGb = voices.filterNot { it.country == "GB" && !it.notInstalled && !it.networkRequired }
        assertEquals(
            "en-au-x-aub-local",
            PriorityAudioRouter.pickCrispestVoiceName(TtsVoiceAccent.BRITISH_WRC, noOfflineGb, Locale.US),
        )
        val usOfflinePlusGbNetwork = listOf(voices[0], voices[1])
        assertEquals(
            "en-us-x-sfg-local",
            PriorityAudioRouter.pickCrispestVoiceName(TtsVoiceAccent.BRITISH_WRC, usOfflinePlusGbNetwork, Locale.US),
        )
    }

    private fun activeRms(samples: ShortArray): Double {
        var sumSq = 0.0
        var count = 0
        for (s in samples) {
            val f = s / 32768.0
            if (abs(f) >= 0.015) {
                sumSq += f * f
                count++
            }
        }
        return if (count == 0) 0.0 else sqrt(sumSq / count)
    }

    private fun buildWav16(
        sampleRate: Int,
        channels: Int,
        samples: ShortArray,
        includeListChunk: Boolean = false,
    ): ByteArray {
        val body = ByteArrayOutputStream()
        fun writeFourCC(s: String) = body.write(s.toByteArray(Charsets.US_ASCII))
        fun writeIntLE(v: Int) = body.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun writeShortLE(v: Int) = body.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array())

        writeFourCC("WAVE")
        writeFourCC("fmt ")
        writeIntLE(16)
        writeShortLE(1) // PCM
        writeShortLE(channels)
        writeIntLE(sampleRate)
        writeIntLE(sampleRate * channels * 2)
        writeShortLE(channels * 2)
        writeShortLE(16)

        if (includeListChunk) {
            writeFourCC("JUNK")
            writeIntLE(4)
            writeIntLE(0)
        }

        writeFourCC("data")
        writeIntLE(samples.size * 2)
        for (s in samples) {
            writeShortLE(s.toInt())
        }

        val payload = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(payload.size).array())
        out.write(payload)
        return out.toByteArray()
    }
}

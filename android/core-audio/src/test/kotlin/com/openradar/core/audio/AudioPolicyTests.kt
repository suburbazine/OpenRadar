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

    @Test
    fun priorityArbiter_blocksLowerPriority_andImmediatelyPreemptsOnHigherPriority() {
        val arbiter = AudioPriorityArbiter()

        // Start a low-priority navigation announcement
        val navGrant = arbiter.tryAcquire(AlertSoundCategory.NAVIGATION_ADVISORY, 3_000L, nowMs = 1_000L)
        assertNotNull(navGrant)
        assertEquals(false, navGrant!!.preemptedPrevious)

        // Green light (26) is lower than Navigation Advisory (30) -> suppressed!
        assertNull(arbiter.tryAcquire(AlertSoundCategory.GREEN_LIGHT, 500L, nowMs = 1_100L))

        // Pothole (56) > Navigation Advisory (30) -> immediately preempts navigation!
        val potholeGrant = arbiter.tryAcquire(AlertSoundCategory.POTHOLE, 1_200L, nowMs = 1_200L)
        assertNotNull(potholeGrant)
        assertTrue(potholeGrant!!.preemptedPrevious)
        assertEquals(AlertSoundCategory.NAVIGATION_ADVISORY, potholeGrant.preemptedCategory)

        // Stale completion of preempted nav token MUST NOT release pothole's slot
        arbiter.markCompleted(navGrant.token, nowMs = 1_250L)
        assertEquals(potholeGrant.token, arbiter.currentToken())
        assertNull(arbiter.tryAcquire(AlertSoundCategory.CAMERA_ALPR, 800L, nowMs = 1_300L))

        // Critical FCW Collision (100) preempts Pothole (56) immediately!
        val fcwGrant = arbiter.tryAcquire(AlertSoundCategory.COLLISION_CRITICAL, 2_000L, nowMs = 1_350L)
        assertNotNull(fcwGrant)
        assertTrue(fcwGrant!!.preemptedPrevious)
        assertEquals(AlertSoundCategory.POTHOLE, fcwGrant.preemptedCategory)

        // During FCW playback & tail guard, Laser (96), Ka (88), Police (70), and Ka Beeper (64) are suppressed
        assertNull(arbiter.tryAcquire(AlertSoundCategory.LASER, 1_500L, nowMs = 1_500L))
        assertNull(arbiter.tryAcquire(AlertSoundCategory.RADAR_KA, 1_500L, nowMs = 1_600L))
        assertNull(arbiter.tryAcquire(AlertSoundCategory.RADAR_BEEP_CRITICAL, 250L, nowMs = 1_700L))

        // After FCW finishes at t=2_500ms, its 1_400ms tail guard still blocks lower alerts until t=3_900ms
        arbiter.markCompleted(fcwGrant.token, nowMs = 2_500L)
        assertNull(arbiter.tryAcquire(AlertSoundCategory.POTHOLE, 1_000L, nowMs = 3_200L))
        // Once tail guard expires, Police (70) is cleanly granted
        val policeGrant = arbiter.tryAcquire(AlertSoundCategory.POLICE, 1_200L, nowMs = 4_000L)
        assertNotNull(policeGrant)
        assertEquals(false, policeGrant!!.preemptedPrevious)
    }

    @Test
    fun priorityArbiter_allowsKaBeeperPromptlyAfterKaVoiceCompletes_andSupportsForcePreempt() {
        val arbiter = AudioPriorityArbiter()

        val kaGrant = arbiter.tryAcquire(AlertSoundCategory.RADAR_KA, 2_000L, nowMs = 1_000L)
        assertNotNull(kaGrant)
        // While RADAR_KA speech is actively playing, Ka beeper MUST NOT talk over it
        assertNull(arbiter.tryAcquire(AlertSoundCategory.RADAR_BEEP_CRITICAL, 220L, nowMs = 1_400L))

        // Once RADAR_KA playback completes, Ka/Laser beeper resumes immediately while lower alerts stay blocked
        arbiter.markCompleted(kaGrant!!.token, nowMs = 2_200L)
        assertNull(arbiter.tryAcquire(AlertSoundCategory.POTHOLE, 900L, nowMs = 2_300L))
        val beepGrant = arbiter.tryAcquire(AlertSoundCategory.RADAR_BEEP_CRITICAL, 220L, nowMs = 2_350L)
        assertNotNull(beepGrant)

        // Manual Settings preview (forcePreempt = true) always preempts cleanly
        val previewGrant = arbiter.tryAcquire(
            AlertSoundCategory.GREEN_LIGHT,
            600L,
            nowMs = 2_400L,
            forcePreempt = true,
        )
        assertNotNull(previewGrant)
    }

    @Test
    fun uniqueAlertTones_produceDistinctSignaturesAndCleanSynthesizedPcm() {
        val audited = listOf(
            AlertSoundCategory.COLLISION_CRITICAL,
            AlertSoundCategory.CUT_IN_CRITICAL,
            AlertSoundCategory.LASER,
            AlertSoundCategory.BLIND_SPOT_CRITICAL,
            AlertSoundCategory.EMERGENCY_VEHICLE,
            AlertSoundCategory.RADAR_KA,
            AlertSoundCategory.VISION_HAZARD,
            AlertSoundCategory.COLLISION_CAUTION,
            AlertSoundCategory.CUT_IN_CAUTION,
            AlertSoundCategory.ROAD_INCIDENT,
            AlertSoundCategory.POLICE,
            AlertSoundCategory.AIRCRAFT,
            AlertSoundCategory.RADAR_KX,
            AlertSoundCategory.POTHOLE,
            AlertSoundCategory.CAMERA_ALPR,
            AlertSoundCategory.WORK_ZONE_HAZARD,
            AlertSoundCategory.GREEN_LIGHT,
            AlertSoundCategory.UI_FEEDBACK,
        )

        val signatures = HashSet<String>()
        for (cat in audited) {
            val tones = AlertAudioPolicy.buildTonesForCategory(
                cat,
                com.openradar.core.engine.settings.ToneProfile.TACTICAL,
                gainScale = 1.0f,
            )
            assertTrue("Expected non-empty tone motif for $cat", tones.isNotEmpty())
            val sig = tones.joinToString("|") { "${it.freqHz.toInt()}->${it.freqEndHz.toInt()}:${it.durationMs}" }
            assertTrue("Duplicate acoustic signature for $cat ($sig)", signatures.add(sig))

            // Verify glide + harmonic PCM synthesis produces audible, non-clipping audio
            val pcm = PriorityAudioRouter.synthesizePcm(tones, 22_050)
            assertTrue("Expected PCM samples for $cat", pcm.size > 1_000)
            val peak = pcm.maxOf { abs(it.toInt()) }
            assertTrue("Expected audible peak (> 4000) for $cat, got $peak", peak > 4_000)
            assertTrue("Expected no hard clipping for $cat, got $peak", peak <= Short.MAX_VALUE)
        }

        // Verify band-specific dynamic beeper pitch hierarchy (Laser > Ka > MRCD > K > X)
        val policy = AlertAudioPolicy()
        val cfg = AudioSettings(dynamicBeeperEnabled = true, toneProfile = com.openradar.core.engine.settings.ToneProfile.TACTICAL)
        val laser = policy.planDynamicBeep(5, RadarBeepBand.LASER, 1_000L, cfg)!!
        val ka = policy.planDynamicBeep(5, RadarBeepBand.KA, 2_000L, cfg)!!
        val mrcd = policy.planDynamicBeep(5, RadarBeepBand.MRCD, 3_000L, cfg)!!
        val k = policy.planDynamicBeep(5, RadarBeepBand.K, 4_000L, cfg)!!
        val x = policy.planDynamicBeep(5, RadarBeepBand.X, 5_000L, cfg)!!
        assertTrue(laser.freqHz > ka.freqHz && ka.freqHz > mrcd.freqHz && mrcd.freqHz > k.freqHz && k.freqHz > x.freqHz)

        // Verify suppressed threat cooldown rollback lets it alert once channel frees up
        val pothole = MapThreat("ph_1", ThreatKind.POTHOLE, ThreatSeverity.MEDIUM, GeoPoint(40.0, -83.0), "Pothole Ahead", distanceMeters = 180.0)
        val p1 = policy.planForThreat(pothole, muted = false, nowMs = 10_000L)
        assertNotNull(p1)
        assertEquals(AlertSoundCategory.POTHOLE, p1!!.category)
        policy.revertAnnouncement(pothole.id, 10_000L)
        assertNotNull(policy.planForThreat(pothole, muted = false, nowMs = 11_000L))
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

    @Test
    fun autoDuckedKaThreatSuppressesRepeatFullVolumeThreatAnnouncementsUntilBreakout() {
        val policy = AlertAudioPolicy()
        val kaThreat = MapThreat(
            id = "radar_ka_34720",
            kind = ThreatKind.RADAR,
            severity = ThreatSeverity.HIGH,
            position = GeoPoint(33.45, -88.81),
            title = "KA 34.720 GHz (FRONT)",
            subtitle = "Signal 4/8",
            active = true,
            muted = false,
            audioDucked = false,
        )

        // Initial un-ducked Ka announces normally at full priority
        val initialPlan = policy.planForThreat(kaThreat, muted = false, nowMs = 1_000L)
        assertNotNull("Initial Ka threat must announce at full volume", initialPlan)
        assertEquals(AlertSoundCategory.RADAR_KA, initialPlan!!.category)

        // Once auto-ducked after delay, even after cooldown expires (10s later), do NOT re-blast full siren + TTS!
        val duckedPlan = policy.planForThreat(kaThreat.copy(audioDucked = true), muted = false, nowMs = 11_000L)
        assertNull("Auto-ducked Ka threat must NOT re-blast full-volume siren/TTS after cooldown", duckedPlan)

        // If signal breaks out (audioDucked = false), full-volume announcement immediately resumes
        val breakoutPlan = policy.planForThreat(kaThreat.copy(audioDucked = false), muted = false, nowMs = 12_000L)
        assertNotNull("Breakout from auto-duck must immediately resume full-volume Ka alert", breakoutPlan)
    }
}

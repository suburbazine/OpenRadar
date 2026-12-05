package com.openradar.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.settings.AudioSettings
import com.openradar.core.engine.settings.AudioStreamMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Priority-aware Audio Router featuring:
 * - Zero-asset cosine-enveloped 16-bit PCM tone synthesis & dynamic proximity/strength beeper
 * - Configurable audio stream usage (Navigation / Media / Alarm / Notification)
 * - Android TTS with granular band/frequency/distance toggles
 * - Safe music coexistence (transient ducking vs soft mix) & critical haptic vibration
 */
class PriorityAudioRouter(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val policy = AlertAudioPolicy()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var muted: Boolean = false

    @Volatile
    var audioSettings: AudioSettings = AudioSettings()
        set(value) {
            field = value
            muted = value.masterMuted
            if (ttsReady) {
                runCatching { tts?.setAudioAttributes(buildAudioAttributes(value.streamMode)) }
            }
        }

    @Volatile
    var unitMetric: Boolean = false

    @Volatile
    private var ttsReady = false
    @Volatile
    private var lastCriticalAlertMs = 0L
    private var tts: TextToSpeech? = null
    private var activeDuckFocus: AudioFocusRequest? = null

    private val releaseFocusFailsafe = Runnable {
        releaseDuckFocus()
    }

    init {
        initTts()
    }

    private fun buildAudioAttributes(mode: AudioStreamMode): AudioAttributes {
        val usage = when (mode) {
            AudioStreamMode.NAVIGATION -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
            AudioStreamMode.MEDIA -> AudioAttributes.USAGE_MEDIA
            AudioStreamMode.ALARM -> AudioAttributes.USAGE_ALARM
            AudioStreamMode.NOTIFICATION -> AudioAttributes.USAGE_NOTIFICATION_EVENT
        }
        return AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private fun initTts() {
        runCatching {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.US
                    tts?.setAudioAttributes(buildAudioAttributes(audioSettings.streamMode))
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) = releaseDuckFocus()
                        @Deprecated("Deprecated in API 21")
                        override fun onError(utteranceId: String?) = releaseDuckFocus()
                        override fun onError(utteranceId: String?, errorCode: Int) = releaseDuckFocus()
                    })
                    ttsReady = true
                }
            }
        }
    }

    fun onThreatsUpdated(threats: List<MapThreat>, nowMs: Long = System.currentTimeMillis()) {
        if (muted || audioSettings.masterMuted || threats.isEmpty()) return
        val sorted = threats.sortedBy { it.severity.ordinal }
        for (threat in sorted) {
            val plan = policy.planForThreat(
                threat = threat,
                muted = muted,
                nowMs = nowMs,
                audioSettings = audioSettings,
                unitMetric = unitMetric,
            ) ?: continue
            playPlan(plan)
            if (threat.severity == com.openradar.core.engine.model.ThreatSeverity.CRITICAL) {
                lastCriticalAlertMs = nowMs
            }
            break
        }
    }

    /**
     * Speaks a Navigation turn-by-turn instruction or Rally Co-Pilot pacenote without
     * ever preempting an active critical radar/laser warning.
     */
    fun speakGuidance(text: String, urgent: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
        if (muted || audioSettings.masterMuted || !audioSettings.ttsEnabled || !ttsReady) return
        if (text.isBlank()) return
        // Critical radar/laser warnings always keep top audio priority for 2.5 seconds
        if ((nowMs - lastCriticalAlertMs) < 2_500L) return

        val attrs = buildAudioAttributes(audioSettings.streamMode)
        scope.launch {
            if (urgent && audioSettings.duckMusicOnCritical) {
                acquireDuckFocus(attrs)
            }
            val utteranceId = UUID.randomUUID().toString()
            tts?.setAudioAttributes(attrs)
            val queueMode = if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            tts?.speak(text, queueMode, null, utteranceId)
            if (urgent && audioSettings.duckMusicOnCritical) {
                mainHandler.removeCallbacks(releaseFocusFailsafe)
                mainHandler.postDelayed(releaseFocusFailsafe, 4_500L)
            }
        }
    }

    /** Fires a scaled dynamic beeper tick while an unmuted radar detector bogey is active. */
    fun onRadarStrengthTick(
        maxUnmutedStrength: Int,
        isCriticalBand: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (muted || audioSettings.masterMuted) return
        val seg = policy.planDynamicBeep(maxUnmutedStrength, isCriticalBand, nowMs, audioSettings) ?: return
        scope.launch {
            playPcmTones(listOf(seg), buildAudioAttributes(audioSettings.streamMode))
        }
    }

    /** Triggered from the Obsidian Settings Studio to live-test tones, TTS, ducking, and vibration. */
    fun playTestAlert(critical: Boolean) {
        val cfg = audioSettings
        val g = cfg.volumeGain.coerceIn(0.2f, 1.0f)
        val plan = if (critical) {
            AudioAlertPlan(
                alertKey = "test_crit",
                priority = if (cfg.duckMusicOnCritical) AlertAudioPriority.CRITICAL_DUCK else AlertAudioPriority.ADVISORY_MIX,
                tones = listOf(
                    ToneSegment(1480.0, 100, 35, 0.8f * g),
                    ToneSegment(1860.0, 120, 35, 0.8f * g),
                ),
                spokenText = if (cfg.ttsEnabled) "Critical Ka band 34.7 gigahertz ahead" else null,
                triggerVibrate = cfg.vibrateOnCritical,
            )
        } else {
            AudioAlertPlan(
                alertKey = "test_adv",
                priority = AlertAudioPriority.ADVISORY_MIX,
                tones = listOf(ToneSegment(880.0, 90, 35, 0.55f * g)),
                spokenText = if (cfg.ttsEnabled) "Speed camera, half mile ahead" else null,
                triggerVibrate = false,
            )
        }
        playPlan(plan)
    }

    fun playPlan(plan: AudioAlertPlan) {
        if (muted || audioSettings.masterMuted) return
        val attrs = buildAudioAttributes(audioSettings.streamMode)
        if (plan.triggerVibrate) vibratePulse()
        scope.launch {
            val needDuck = plan.priority == AlertAudioPriority.CRITICAL_DUCK
            if (needDuck) acquireDuckFocus(attrs)
            playPcmTones(plan.tones, attrs)
            val text = plan.spokenText
            if (!text.isNullOrBlank() && ttsReady && !muted && !audioSettings.masterMuted) {
                val utteranceId = UUID.randomUUID().toString()
                tts?.setAudioAttributes(attrs)
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                mainHandler.removeCallbacks(releaseFocusFailsafe)
                mainHandler.postDelayed(releaseFocusFailsafe, 5_000L)
            } else if (needDuck) {
                releaseDuckFocus()
            }
        }
    }

    fun shutdown() {
        mainHandler.removeCallbacks(releaseFocusFailsafe)
        releaseDuckFocus()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        ttsReady = false
    }

    private fun vibratePulse() {
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vib?.vibrate(VibrationEffect.createOneShot(180L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    @Synchronized
    private fun acquireDuckFocus(attrs: AudioAttributes) {
        val am = audioManager ?: return
        if (activeDuckFocus != null) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(false)
            .build()
        if (am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            activeDuckFocus = req
        }
    }

    @Synchronized
    private fun releaseDuckFocus() {
        mainHandler.removeCallbacks(releaseFocusFailsafe)
        val req = activeDuckFocus ?: return
        activeDuckFocus = null
        runCatching { audioManager?.abandonAudioFocusRequest(req) }
    }

    private fun playPcmTones(segments: List<ToneSegment>, attrs: AudioAttributes) {
        if (segments.isEmpty()) return
        val sampleRate = 22_050
        val pcm = synthesizePcm(segments, sampleRate)
        if (pcm.isEmpty()) return

        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            val totalMs = (pcm.size * 1000L) / sampleRate
            Thread.sleep((totalMs + 25L).coerceAtMost(1_500L))
            track.stop()
            track.release()
        }
    }

    companion object {
        /** Synthesizes click-free cosine-enveloped 16-bit PCM tone sequence. */
        fun synthesizePcm(segments: List<ToneSegment>, sampleRate: Int = 22_050): ShortArray {
            val totalSamples = segments.sumOf { ((it.durationMs + it.pauseAfterMs) * sampleRate) / 1000 }
            if (totalSamples <= 0) return ShortArray(0)
            val out = ShortArray(totalSamples)
            var cursor = 0
            val rampSamples = (sampleRate * 0.008).toInt().coerceAtLeast(1)

            for (seg in segments) {
                val toneSamples = (seg.durationMs * sampleRate) / 1000
                val pauseSamples = (seg.pauseAfterMs * sampleRate) / 1000
                val amp = (Short.MAX_VALUE * seg.gain.coerceIn(0.05f, 0.95f)).toDouble()
                for (i in 0 until toneSamples) {
                    if (cursor >= out.size) break
                    val envIn = min(1.0, i.toDouble() / rampSamples)
                    val envOut = min(1.0, (toneSamples - 1 - i).toDouble() / rampSamples)
                    val env = min(envIn, envOut)
                    val s = sin(2.0 * PI * seg.freqHz * i / sampleRate) * amp * env
                    out[cursor++] = s.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                cursor = (cursor + pauseSamples).coerceAtMost(out.size)
            }
            return out
        }
    }
}

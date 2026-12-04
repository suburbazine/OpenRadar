package com.openradar.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.openradar.core.engine.model.MapThreat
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
 * Priority-aware Audio Router featuring zero-asset PCM tone synthesis + Android TTS
 * and safe music coexistence (transient ducking for critical threats, non-ducking mix for advisories).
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
    private var ttsReady = false
    private var tts: TextToSpeech? = null
    private var activeDuckFocus: AudioFocusRequest? = null

    private val releaseFocusFailsafe = Runnable {
        releaseDuckFocus()
    }

    private val navAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        initTts()
    }

    private fun initTts() {
        runCatching {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.US
                    tts?.setAudioAttributes(navAttributes)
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
        if (muted || threats.isEmpty()) return
        // Announce highest-priority eligible threat first
        val sorted = threats.sortedBy { it.severity.ordinal }
        for (threat in sorted) {
            val plan = policy.planForThreat(threat, muted = muted, nowMs = nowMs) ?: continue
            playPlan(plan)
            break
        }
    }

    fun playPlan(plan: AudioAlertPlan) {
        if (muted) return
        scope.launch {
            val needDuck = plan.priority == AlertAudioPriority.CRITICAL_DUCK
            if (needDuck) {
                acquireDuckFocus()
            }
            playPcmTones(plan.tones)
            val text = plan.spokenText
            if (!text.isNullOrBlank() && ttsReady && !muted) {
                val utteranceId = UUID.randomUUID().toString()
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                // Failsafe: never leave music ducked longer than 5 seconds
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

    @Synchronized
    private fun acquireDuckFocus() {
        val am = audioManager ?: return
        if (activeDuckFocus != null) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(navAttributes)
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

    private fun playPcmTones(segments: List<ToneSegment>) {
        if (segments.isEmpty()) return
        val sampleRate = 22_050
        val pcm = synthesizePcm(segments, sampleRate)
        if (pcm.isEmpty()) return

        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(navAttributes)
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
            val rampSamples = (sampleRate * 0.008).toInt().coerceAtLeast(1) // 8ms anti-click fade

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

package com.openradar.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

data class TtsEngineState(
    val ready: Boolean = false,
    val initializing: Boolean = true,
    val engineName: String? = null,
    val statusLabel: String = "Initializing TTS...",
    val lastError: String? = null,
)

/**
 * Priority-aware Audio Router featuring:
 * - Zero-asset cosine-enveloped 16-bit PCM tone synthesis & dynamic proximity/strength beeper
 * - Configurable audio stream usage (Navigation / Media / Alarm / Notification) with
 *   proper `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` transient audio focus across all alerts,
 *   beeper ticks, and TTS speech so Android Auto & CarPlay Tboxes route onto the Navigation channel
 * - Resilient Android TTS with automatic retry, locale fallback, volume scaling & live state
 * - Safe music coexistence (transient ducking vs soft mix) & critical haptic vibration
 */
class PriorityAudioRouter(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val policy = AlertAudioPolicy()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _ttsState = MutableStateFlow(TtsEngineState())
    val ttsState: StateFlow<TtsEngineState> = _ttsState.asStateFlow()

    @Volatile
    var muted: Boolean = false

    @Volatile
    var audioSettings: AudioSettings = AudioSettings()
        set(value) {
            val streamChanged = field.streamMode != value.streamMode
            field = value
            muted = value.masterMuted
            if (streamChanged) {
                releaseDuckFocus()
            }
            if (ttsReady) {
                runCatching { tts?.setAudioAttributes(buildAudioAttributes(value.streamMode)) }
            }
        }

    @Volatile
    var unitMetric: Boolean = false

    @Volatile
    private var ttsReady = false
    @Volatile
    private var ttsInitInProgress = false
    @Volatile
    private var lastTtsInitAttemptMs = 0L
    @Volatile
    private var lastCriticalAlertMs = 0L
    @Volatile
    private var pendingGuidanceSpeech: Pair<String, Boolean>? = null
    @Volatile
    private var activeUtteranceId: String? = null
    private var tts: TextToSpeech? = null
    private var activeDuckFocus: AudioFocusRequest? = null
    private var activeFocusStreamMode: AudioStreamMode? = null

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            releaseDuckFocus()
        }
    }

    private val releaseFocusFailsafe = Runnable {
        releaseDuckFocus()
    }

    init {
        initTts(force = true)
    }

    private fun buildAudioAttributes(mode: AudioStreamMode): AudioAttributes {
        val (usage, contentType) = when (mode) {
            AudioStreamMode.NAVIGATION ->
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE to AudioAttributes.CONTENT_TYPE_SPEECH
            AudioStreamMode.MEDIA ->
                AudioAttributes.USAGE_MEDIA to AudioAttributes.CONTENT_TYPE_SPEECH
            AudioStreamMode.ALARM ->
                AudioAttributes.USAGE_ALARM to AudioAttributes.CONTENT_TYPE_SONIFICATION
            AudioStreamMode.NOTIFICATION ->
                AudioAttributes.USAGE_NOTIFICATION_EVENT to AudioAttributes.CONTENT_TYPE_SONIFICATION
        }
        return AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(contentType)
            .build()
    }

    private fun buildTtsParams(cfg: AudioSettings): Bundle = Bundle().apply {
        putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, cfg.volumeGain.coerceIn(0.25f, 1.0f))
    }

    @Synchronized
    fun ensureTtsInitialized(force: Boolean = false) {
        if (ttsReady && tts != null) return
        val now = System.currentTimeMillis()
        if (!force && (ttsInitInProgress || (now - lastTtsInitAttemptMs) < 4_000L)) return
        initTts(force = force)
    }

    @Synchronized
    private fun initTts(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && (ttsInitInProgress || (now - lastTtsInitAttemptMs) < 4_000L)) return
        lastTtsInitAttemptMs = now
        ttsInitInProgress = true
        ttsReady = false
        _ttsState.value = TtsEngineState(
            ready = false,
            initializing = true,
            statusLabel = "Initializing TTS...",
        )

        val oldTts = tts
        tts = null
        if (oldTts != null) {
            runCatching { oldTts.shutdown() }
        }

        mainHandler.post {
            runCatching {
                var instance: TextToSpeech? = null
                instance = TextToSpeech(appContext) { status ->
                    ttsInitInProgress = false
                    if (status == TextToSpeech.SUCCESS) {
                        val engine = instance ?: tts
                        val langRes = selectBestLanguage(engine)
                        val enginePkg = runCatching { engine?.defaultEngine }.getOrNull()
                        runCatching { engine?.setAudioAttributes(buildAudioAttributes(audioSettings.streamMode)) }
                        runCatching {
                            engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) = Unit
                                override fun onDone(utteranceId: String?) {
                                    if (utteranceId == null || utteranceId == activeUtteranceId) {
                                        activeUtteranceId = null
                                        // Hold Navigation channel briefly so trailing syllables never clip over USB/BT
                                        scheduleFocusRelease(260L)
                                    }
                                }
                                @Deprecated("Deprecated in API 21")
                                override fun onError(utteranceId: String?) {
                                    if (utteranceId == null || utteranceId == activeUtteranceId) {
                                        activeUtteranceId = null
                                        scheduleFocusRelease(200L)
                                    }
                                    _ttsState.value = _ttsState.value.copy(lastError = "TTS utterance failed")
                                }
                                override fun onError(utteranceId: String?, errorCode: Int) {
                                    if (utteranceId == null || utteranceId == activeUtteranceId) {
                                        activeUtteranceId = null
                                        scheduleFocusRelease(200L)
                                    }
                                    _ttsState.value = _ttsState.value.copy(lastError = "TTS error code $errorCode")
                                }
                            })
                        }
                        ttsReady = true
                        val friendlyEngine = enginePkg?.substringAfterLast('.')?.uppercase(Locale.US) ?: "SYSTEM"
                        val langWarn = if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            "Voice data missing for locale"
                        } else null
                        _ttsState.value = TtsEngineState(
                            ready = true,
                            initializing = false,
                            engineName = enginePkg,
                            statusLabel = if (langWarn == null) "Ready ($friendlyEngine)" else "No voice data ($friendlyEngine)",
                            lastError = langWarn,
                        )
                        val pending = pendingGuidanceSpeech
                        pendingGuidanceSpeech = null
                        if (pending != null) {
                            speakGuidance(pending.first, urgent = pending.second, ignoreCriticalWindow = true)
                        }
                    } else {
                        ttsReady = false
                        _ttsState.value = TtsEngineState(
                            ready = false,
                            initializing = false,
                            statusLabel = "TTS Unavailable (code $status)",
                            lastError = "Install/enable Google Speech Services in Android TTS settings",
                        )
                    }
                }
                tts = instance
            }.onFailure { err ->
                ttsInitInProgress = false
                ttsReady = false
                _ttsState.value = TtsEngineState(
                    ready = false,
                    initializing = false,
                    statusLabel = "TTS Init Failed",
                    lastError = err.message ?: "Unable to bind TTS service",
                )
            }
        }
    }

    private fun selectBestLanguage(engine: TextToSpeech?): Int {
        if (engine == null) return TextToSpeech.LANG_NOT_SUPPORTED
        val candidates = listOf(Locale.US, Locale.getDefault(), Locale.ENGLISH).distinct()
        var lastCode = TextToSpeech.LANG_NOT_SUPPORTED
        for (locale in candidates) {
            val code = runCatching { engine.setLanguage(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            lastCode = code
            if (code != TextToSpeech.LANG_MISSING_DATA && code != TextToSpeech.LANG_NOT_SUPPORTED) {
                return code
            }
        }
        return lastCode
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
     * Speaks a Navigation turn-by-turn instruction, Rally Co-Pilot pacenote, or voice confirmation
     * without ever preempting an active critical radar/laser warning.
     *
     * Does NOT require radar threat TTS (`audioSettings.ttsEnabled`) so users who mute radar voice
     * alerts still hear Co-Pilot pacenotes and turn-by-turn guidance.
     *
     * @return `true` if queued for speech, `false` if suppressed or waiting for TTS init.
     */
    fun speakGuidance(
        text: String,
        urgent: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        ignoreCriticalWindow: Boolean = false,
        flushQueue: Boolean = urgent,
    ): Boolean {
        if (muted || audioSettings.masterMuted) return false
        if (text.isBlank()) return false
        // Critical radar/laser warnings always keep top audio priority for 2.5 seconds
        if (!ignoreCriticalWindow && (nowMs - lastCriticalAlertMs) < 2_500L) return false

        if (!ttsReady || tts == null) {
            pendingGuidanceSpeech = text to urgent
            ensureTtsInitialized()
            return false
        }

        val cfg = audioSettings
        val attrs = buildAudioAttributes(cfg.streamMode)
        val params = buildTtsParams(cfg)
        scope.launch {
            val needFocus = cfg.streamMode == AudioStreamMode.NAVIGATION || cfg.duckMusicOnCritical
            if (needFocus) {
                val newlyAcquired = acquireDuckFocus(attrs, cfg.streamMode)
                if (newlyAcquired && cfg.streamMode == AudioStreamMode.NAVIGATION) {
                    delay(NAV_CHANNEL_WARMUP_MS)
                }
            }
            val utteranceId = UUID.randomUUID().toString()
            activeUtteranceId = utteranceId
            runCatching { tts?.setAudioAttributes(attrs) }
            val queueMode = if (flushQueue) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val speakResult = runCatching {
                tts?.speak(text, queueMode, params, utteranceId) ?: TextToSpeech.ERROR
            }.getOrDefault(TextToSpeech.ERROR)
            if (speakResult == TextToSpeech.ERROR) {
                activeUtteranceId = null
                releaseDuckFocus()
                ttsReady = false
                _ttsState.value = _ttsState.value.copy(
                    ready = false,
                    statusLabel = "TTS Reconnecting...",
                    lastError = "Speech engine disconnected; retrying",
                )
                pendingGuidanceSpeech = text to urgent
                ensureTtsInitialized(force = true)
            } else if (needFocus) {
                scheduleFocusRelease(6_500L)
            }
        }
        return true
    }

    /** Short two-note ascending chime for Voice / Car Assistant ready feedback (no TTS speech). */
    fun playReadyChime() {
        val cfg = audioSettings
        if (muted || cfg.masterMuted) return
        val g = cfg.volumeGain.coerceIn(0.2f, 1.0f)
        val segs = listOf(
            ToneSegment(740.0, 45, 15, 0.50f * g),
            ToneSegment(1046.5, 65, 5, 0.55f * g),
        )
        val attrs = buildAudioAttributes(cfg.streamMode)
        scope.launch {
            val needFocus = cfg.streamMode == AudioStreamMode.NAVIGATION
            if (needFocus) {
                val newlyAcquired = acquireDuckFocus(attrs, cfg.streamMode)
                if (newlyAcquired) delay(NAV_CHANNEL_WARMUP_MS)
            }
            playPcmTones(segs, attrs)
            if (needFocus) {
                releaseDuckFocus()
            }
        }
    }

    /** Plays a sample WRC Rally Co-Pilot pacenote immediately for in-car audio/TTS verification. */
    fun playTestCopilotCallout(): Boolean {
        val cfg = audioSettings
        if (muted || cfg.masterMuted) return false
        return speakGuidance(
            text = "Caution, Left 3 tightens, 500 feet, 18 degrees per second, into Right 2",
            urgent = true,
            ignoreCriticalWindow = true,
        )
    }

    /** Fires a scaled dynamic beeper tick while an unmuted radar detector bogey is active. */
    fun onRadarStrengthTick(
        maxUnmutedStrength: Int,
        isCriticalBand: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (muted || audioSettings.masterMuted) return
        val cfg = audioSettings
        val seg = policy.planDynamicBeep(maxUnmutedStrength, isCriticalBand, nowMs, cfg) ?: return
        val attrs = buildAudioAttributes(cfg.streamMode)
        scope.launch {
            val needFocus = cfg.streamMode == AudioStreamMode.NAVIGATION
            if (needFocus) {
                val newlyAcquired = acquireDuckFocus(attrs, cfg.streamMode)
                if (newlyAcquired) delay(NAV_CHANNEL_WARMUP_MS)
                // Keep Navigation channel smoothly open across consecutive radar beeps
                scheduleFocusRelease(950L)
            }
            playPcmTones(listOf(seg), attrs)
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
        val cfg = audioSettings
        val attrs = buildAudioAttributes(cfg.streamMode)
        val params = buildTtsParams(cfg)
        if (plan.triggerVibrate) vibratePulse()
        scope.launch {
            // In NAVIGATION mode, ALWAYS request transient Navigation Guidance focus so Android Auto
            // and CarPlay AI boxes route alerts onto the Navigation (altAudio) channel instead of Media.
            val needFocus = cfg.streamMode == AudioStreamMode.NAVIGATION ||
                plan.priority == AlertAudioPriority.CRITICAL_DUCK
            if (needFocus) {
                val newlyAcquired = acquireDuckFocus(attrs, cfg.streamMode)
                if (newlyAcquired && cfg.streamMode == AudioStreamMode.NAVIGATION) {
                    delay(NAV_CHANNEL_WARMUP_MS)
                }
            }
            playPcmTones(plan.tones, attrs)
            val text = plan.spokenText
            if (!text.isNullOrBlank() && !muted && !audioSettings.masterMuted) {
                if (ttsReady && tts != null) {
                    val utteranceId = UUID.randomUUID().toString()
                    activeUtteranceId = utteranceId
                    runCatching { tts?.setAudioAttributes(attrs) }
                    val res = runCatching {
                        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId) ?: TextToSpeech.ERROR
                    }.getOrDefault(TextToSpeech.ERROR)
                    if (res == TextToSpeech.ERROR) {
                        activeUtteranceId = null
                        if (needFocus) scheduleFocusRelease(350L)
                        ttsReady = false
                        ensureTtsInitialized()
                    } else if (needFocus) {
                        scheduleFocusRelease(6_500L)
                    }
                } else {
                    if (needFocus) scheduleFocusRelease(450L)
                    pendingGuidanceSpeech = text to needFocus
                    ensureTtsInitialized()
                }
            } else if (needFocus) {
                scheduleFocusRelease(550L)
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
        ttsInitInProgress = false
        pendingGuidanceSpeech = null
        activeUtteranceId = null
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

    /**
     * Acquires transient ducking audio focus with [attrs].
     * @return `true` if a new focus session was just opened (caller may wait briefly for CarPlay/AA bus warmup).
     */
    @Synchronized
    private fun acquireDuckFocus(attrs: AudioAttributes, mode: AudioStreamMode): Boolean {
        val am = audioManager ?: return false
        mainHandler.removeCallbacks(releaseFocusFailsafe)
        if (activeDuckFocus != null && activeFocusStreamMode == mode) {
            return false
        }
        if (activeDuckFocus != null) {
            runCatching { am.abandonAudioFocusRequest(activeDuckFocus!!) }
            activeDuckFocus = null
            activeFocusStreamMode = null
        }
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setWillPauseWhenDucked(false)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
            .build()
        return if (am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            activeDuckFocus = req
            activeFocusStreamMode = mode
            true
        } else {
            false
        }
    }

    private fun scheduleFocusRelease(delayMs: Long) {
        mainHandler.removeCallbacks(releaseFocusFailsafe)
        mainHandler.postDelayed(releaseFocusFailsafe, delayMs.coerceAtLeast(100L))
    }

    @Synchronized
    private fun releaseDuckFocus() {
        mainHandler.removeCallbacks(releaseFocusFailsafe)
        val req = activeDuckFocus ?: return
        activeDuckFocus = null
        activeFocusStreamMode = null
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
        private const val NAV_CHANNEL_WARMUP_MS = 65L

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
                    val env = min(envIn, envOut).coerceIn(0.0, 1.0)
                    val sample = sin(2.0 * PI * seg.freqHz * i / sampleRate) * amp * env
                    out[cursor++] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                cursor = min(out.size, cursor + pauseSamples)
            }
            return out
        }
    }
}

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
import com.openradar.core.engine.ar.LeadAssistAlertKind
import com.openradar.core.engine.ar.LeadAssistSeverity
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.settings.AudioSettings
import com.openradar.core.engine.settings.AudioStreamMode
import com.openradar.core.engine.settings.TtsVoiceAccent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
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
    private val arbiter = AudioPriorityArbiter()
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
            val voiceChanged = field.ttsVoiceAccent != value.ttsVoiceAccent ||
                abs(field.ttsSpeechRate - value.ttsSpeechRate) > 0.005f
            field = value
            muted = value.masterMuted
            if (streamChanged) {
                releaseDuckFocus()
            }
            if (voiceChanged) {
                synchronized(wavCacheLock) { wavCache.clear() }
            }
            if (ttsReady) {
                runCatching { tts?.setAudioAttributes(buildAudioAttributes(value.streamMode)) }
                if (voiceChanged) {
                    applyVoiceConfig(tts, value)
                }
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
    private var pendingGuidanceSpeech: Pair<String, Boolean>? = null
    @Volatile
    private var activeUtteranceId: String? = null
    @Volatile
    private var activeUtteranceToken: Long = 0L
    private val trackLock = Any()
    @Volatile
    private var activeSpeechTrack: AudioTrack? = null
    @Volatile
    private var activeToneTrack: AudioTrack? = null
    private val playbackMutex = Mutex()
    private val pendingSyntheses = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val wavCacheLock = Any()
    private val wavCache = object : LinkedHashMap<String, DecodedWavPcm>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DecodedWavPcm>?): Boolean =
            size > MAX_CACHED_PHRASES
    }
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
        synchronized(wavCacheLock) { wavCache.clear() }
        failAllPendingSyntheses()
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
                        val cfg = audioSettings
                        val voiceResult = applyVoiceConfig(engine, cfg, updateState = false)
                        val enginePkg = runCatching { engine?.defaultEngine }.getOrNull()
                        runCatching { engine?.setAudioAttributes(buildAudioAttributes(cfg.streamMode)) }
                        runCatching {
                            engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) = Unit
                                override fun onDone(utteranceId: String?) {
                                    val synth = utteranceId?.let { pendingSyntheses.remove(it) }
                                    if (synth != null) {
                                        synth.complete(true)
                                        return
                                    }
                                    if (utteranceId == null || utteranceId == activeUtteranceId) {
                                        activeUtteranceId = null
                                        val tok = activeUtteranceToken
                                        activeUtteranceToken = 0L
                                        if (tok != 0L) arbiter.markCompleted(tok, System.currentTimeMillis())
                                        // Hold Navigation channel briefly so trailing syllables never clip over USB/BT
                                        scheduleFocusRelease(260L)
                                    }
                                }
                                @Deprecated("Deprecated in API 21")
                                override fun onError(utteranceId: String?) {
                                    val synth = utteranceId?.let { pendingSyntheses.remove(it) }
                                    if (synth != null) {
                                        synth.complete(false)
                                        return
                                    }
                                    if (utteranceId == null || utteranceId == activeUtteranceId) {
                                        activeUtteranceId = null
                                        val tok = activeUtteranceToken
                                        activeUtteranceToken = 0L
                                        if (tok != 0L) arbiter.markCancelled(tok)
                                        scheduleFocusRelease(200L)
                                    }
                                    _ttsState.value = _ttsState.value.copy(lastError = "TTS utterance failed")
                                }
                                override fun onError(utteranceId: String?, errorCode: Int) {
                                    val synth = utteranceId?.let { pendingSyntheses.remove(it) }
                                    if (synth != null) {
                                        synth.complete(false)
                                        return
                                    }
                                    if (utteranceId == null || utteranceId == activeUtteranceId) {
                                        activeUtteranceId = null
                                        val tok = activeUtteranceToken
                                        activeUtteranceToken = 0L
                                        if (tok != 0L) arbiter.markCancelled(tok)
                                        scheduleFocusRelease(200L)
                                    }
                                    _ttsState.value = _ttsState.value.copy(lastError = "TTS error code $errorCode")
                                }
                            })
                        }
                        ttsReady = true
                        val friendlyEngine = enginePkg?.substringAfterLast('.')?.uppercase(Locale.US) ?: "SYSTEM"
                        val activeTag = voiceResult.activeLocaleTag
                        val labelSuffix = if (activeTag != null) "$friendlyEngine · $activeTag" else friendlyEngine
                        val langWarn = when {
                            !voiceResult.supported -> "Voice data missing for locale"
                            voiceResult.fallbackNote != null -> voiceResult.fallbackNote
                            else -> null
                        }
                        _ttsState.value = TtsEngineState(
                            ready = true,
                            initializing = false,
                            engineName = enginePkg,
                            statusLabel = if (voiceResult.supported) "Ready ($labelSuffix)" else "No voice data ($friendlyEngine)",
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

    private data class VoiceApplyResult(
        val supported: Boolean,
        val activeLocaleTag: String?,
        val fallbackNote: String? = null,
    )

    private fun applyVoiceConfig(
        engine: TextToSpeech?,
        cfg: AudioSettings,
        updateState: Boolean = true,
    ): VoiceApplyResult {
        if (engine == null) return VoiceApplyResult(supported = false, activeLocaleTag = null)
        val rate = cfg.ttsSpeechRate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE)
        runCatching { engine.setSpeechRate(rate) }
        runCatching { engine.setPitch(CRISP_VOICE_PITCH) }

        val desiredTag = cfg.ttsVoiceAccent.languageTag
        var activeLocale: Locale? = null
        var supported = false

        // Prefer an installed, offline, high-quality voice matching the chosen crisp accent
        val rawVoices = runCatching { engine.voices }.getOrNull().orEmpty()
        if (rawVoices.isNotEmpty()) {
            val candidates = rawVoices.map { v ->
                VoiceCandidate(
                    name = v.name,
                    language = v.locale?.language.orEmpty(),
                    country = v.locale?.country.orEmpty(),
                    quality = v.quality,
                    latency = v.latency,
                    networkRequired = v.isNetworkConnectionRequired,
                    notInstalled = v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true,
                )
            }
            val bestName = pickCrispestVoiceName(cfg.ttsVoiceAccent, candidates)
            val chosen = bestName?.let { n -> rawVoices.firstOrNull { it.name == n } }
            if (chosen != null) {
                val res = runCatching { engine.setVoice(chosen) }.getOrDefault(TextToSpeech.ERROR)
                if (res == TextToSpeech.SUCCESS) {
                    supported = true
                    activeLocale = chosen.locale
                }
            }
        }

        if (!supported) {
            for (locale in buildLocaleCandidates(cfg.ttsVoiceAccent)) {
                val code = runCatching { engine.setLanguage(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
                if (code != TextToSpeech.LANG_MISSING_DATA && code != TextToSpeech.LANG_NOT_SUPPORTED) {
                    supported = true
                    activeLocale = locale
                    break
                }
            }
        }

        val activeTag = activeLocale?.toLanguageTag()?.takeIf { it.isNotBlank() }
        val fallbackNote = if (supported &&
            desiredTag.isNotBlank() &&
            activeTag != null &&
            !activeTag.equals(desiredTag, ignoreCase = true)
        ) {
            "${cfg.ttsVoiceAccent.displayName} ($desiredTag) offline pack not installed — using $activeTag (tap Install Voices below)"
        } else null

        val result = VoiceApplyResult(supported = supported, activeLocaleTag = activeTag, fallbackNote = fallbackNote)
        if (updateState && ttsReady) {
            val cur = _ttsState.value
            val friendlyEngine = cur.engineName?.substringAfterLast('.')?.uppercase(Locale.US) ?: "SYSTEM"
            val labelSuffix = if (activeTag != null) "$friendlyEngine · $activeTag" else friendlyEngine
            _ttsState.value = cur.copy(
                statusLabel = if (supported) "Ready ($labelSuffix)" else "No voice data ($friendlyEngine)",
                lastError = if (!supported) "Voice data missing for locale" else fallbackNote,
            )
        }
        return result
    }

    fun onThreatsUpdated(threats: List<MapThreat>, nowMs: Long = System.currentTimeMillis()) {
        if (muted || audioSettings.masterMuted || threats.isEmpty()) return
        val sorted = threats.sortedWith(
            compareByDescending<MapThreat> { AlertAudioPolicy.classifyThreat(it).priorityRank }
                .thenBy { it.severity.ordinal }
                .thenBy { it.distanceMeters },
        )
        for (threat in sorted) {
            val plan = policy.planForThreat(
                threat = threat,
                muted = muted,
                nowMs = nowMs,
                audioSettings = audioSettings,
                unitMetric = unitMetric,
            ) ?: continue
            val played = playPlan(plan, nowMs)
            if (!played) {
                // Suppressed by a higher-priority active sound: keep cooldown free and do not
                // fall through to even lower-priority threats on this tick.
                policy.revertAnnouncement(threat.id, nowMs)
            }
            break
        }
    }

    /**
     * Speaks a Navigation turn-by-turn instruction, Rally Co-Pilot pacenote, or voice confirmation
     * through the unified priority arbiter so it never interrupts or overlaps higher-priority alerts.
     *
     * Does NOT require radar threat TTS (`audioSettings.ttsEnabled`) so users who mute radar voice
     * alerts still hear Co-Pilot pacenotes and turn-by-turn guidance.
     *
     * @return `true` if granted the audio slot and queued for speech, `false` if suppressed or waiting for TTS init.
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

        if (!ttsReady || tts == null) {
            pendingGuidanceSpeech = text to urgent
            ensureTtsInitialized()
            return false
        }

        val category = if (urgent) AlertSoundCategory.NAVIGATION_URGENT else AlertSoundCategory.NAVIGATION_ADVISORY
        val grant = arbiter.tryAcquire(
            category = category,
            estimatedMaxDurationMs = 5_500L,
            nowMs = nowMs,
            forcePreempt = ignoreCriticalWindow,
            allowSameRankPreempt = flushQueue || category.allowSameRankPreempt,
        ) ?: return false

        val token = grant.token
        if (grant.preemptedPrevious || flushQueue) {
            interruptActiveOutput()
        }

        scope.launch {
            // Synthesize WAV *before* ducking music so Spotify stays full volume during ~40-80ms TTS synth
            val decoded = synthesizeSpeechPcm(text)
            if (arbiter.currentToken() != token || muted || audioSettings.masterMuted) {
                arbiter.markCancelled(token)
                return@launch
            }

            var deferredDirectTts = false
            try {
                playbackMutex.withLock {
                    if (arbiter.currentToken() != token || muted || audioSettings.masterMuted) {
                        arbiter.markCancelled(token)
                        return@withLock
                    }
                    val liveCfg = audioSettings
                    val liveAttrs = buildAudioAttributes(liveCfg.streamMode)
                    val needFocus = liveCfg.duckMusicOnCritical
                    if (needFocus) {
                        val newlyAcquired = acquireDuckFocus(liveAttrs, liveCfg.streamMode)
                        if (newlyAcquired && liveCfg.streamMode == AudioStreamMode.NAVIGATION) {
                            delay(NAV_CHANNEL_WARMUP_MS)
                        }
                    }
                    if (arbiter.currentToken() != token) return@withLock
                    if (decoded != null) {
                        playSpeechPcm(decoded, liveCfg.volumeGain, liveAttrs, token)
                        if (needFocus && arbiter.currentToken() == token) {
                            scheduleFocusRelease(240L)
                        }
                    } else {
                        deferredDirectTts = true
                        speakDirectFallback(
                            text = text,
                            cfg = liveCfg,
                            attrs = liveAttrs,
                            needFocus = needFocus,
                            flushQueue = true,
                            urgent = urgent,
                            token = token,
                        )
                    }
                }
            } finally {
                if (!deferredDirectTts) {
                    arbiter.markCompleted(token, System.currentTimeMillis())
                }
            }
        }
        return true
    }

    /** Short two-note ascending chime for Voice / Car Assistant ready feedback (no TTS speech). */
    fun playReadyChime(nowMs: Long = System.currentTimeMillis()) {
        val cfg = audioSettings
        if (muted || cfg.masterMuted) return
        val g = cfg.volumeGain.coerceIn(0.25f, 2.0f)
        val plan = AudioAlertPlan(
            alertKey = "ui_voice_ready",
            priority = AlertAudioPriority.ADVISORY_MIX,
            tones = AlertAudioPolicy.buildTonesForCategory(AlertSoundCategory.UI_FEEDBACK, cfg.toneProfile, g),
            spokenText = null,
            triggerVibrate = false,
            category = AlertSoundCategory.UI_FEEDBACK,
        )
        playPlan(plan, nowMs)
    }

    /** Plays a sample WRC Rally Co-Pilot pacenote immediately for in-car audio/TTS verification. */
    fun playTestCopilotCallout(): Boolean {
        val cfg = audioSettings
        if (muted || cfg.masterMuted) return false
        return speakGuidance(
            text = "Left 3, tightens, into Right 2",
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
        onRadarStrengthTick(
            maxUnmutedStrength = maxUnmutedStrength,
            band = if (isCriticalBand) RadarBeepBand.KA else RadarBeepBand.K,
            nowMs = nowMs,
        )
    }

    /** Fires a band-distinct dynamic beeper tick gated by the unified priority arbiter. */
    fun onRadarStrengthTick(
        maxUnmutedStrength: Int,
        band: RadarBeepBand,
        nowMs: Long = System.currentTimeMillis(),
        gainMultiplier: Float = 1.0f,
    ) {
        if (muted || audioSettings.masterMuted) return
        val cfg = audioSettings
        val category = when (band) {
            RadarBeepBand.LASER, RadarBeepBand.KA, RadarBeepBand.MRCD -> AlertSoundCategory.RADAR_BEEP_CRITICAL
            RadarBeepBand.K, RadarBeepBand.X -> AlertSoundCategory.RADAR_BEEP_STANDARD
        }
        val rawSeg = policy.planDynamicBeep(maxUnmutedStrength, band, nowMs, cfg) ?: return
        val scaledGain = (rawSeg.gain * gainMultiplier.coerceIn(0.15f, 1.0f)).coerceIn(0.08f, 0.95f)
        val seg = if (scaledGain != rawSeg.gain) rawSeg.copy(gain = scaledGain) else rawSeg
        val toneDurMs = (seg.durationMs + seg.pauseAfterMs + 140L).coerceAtLeast(220L)
        val grant = arbiter.tryAcquire(
            category = category,
            estimatedMaxDurationMs = toneDurMs,
            nowMs = nowMs,
        ) ?: return

        val token = grant.token
        if (grant.preemptedPrevious) {
            interruptActiveOutput()
        }
        val attrs = buildAudioAttributes(cfg.streamMode)
        scope.launch {
            try {
                playbackMutex.withLock {
                    if (arbiter.currentToken() != token || muted || audioSettings.masterMuted) {
                        arbiter.markCancelled(token)
                        return@withLock
                    }
                    val needFocus = cfg.streamMode == AudioStreamMode.NAVIGATION && cfg.duckMusicOnCritical
                    if (needFocus) {
                        val newlyAcquired = acquireDuckFocus(attrs, cfg.streamMode)
                        if (newlyAcquired) delay(NAV_CHANNEL_WARMUP_MS)
                        // Keep Navigation channel smoothly open across consecutive radar beeps
                        scheduleFocusRelease(950L)
                    }
                    if (arbiter.currentToken() != token) return@withLock
                    playPcmTones(listOf(seg), attrs, token)
                }
            } finally {
                arbiter.markCompleted(token, System.currentTimeMillis())
            }
        }
    }

    /**
     * Fires an immediate, distinct automotive ADAS chime (and optional voice callout) for Comma
     * lead-vehicle driver assistance warnings (High Closing Speed / FCW and Vehicle Cut-In).
     */
    fun playDriverAssistAlert(
        kind: LeadAssistAlertKind,
        severity: LeadAssistSeverity,
        spokenText: String?,
        speakVoice: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (muted || audioSettings.masterMuted) return
        val cfg = audioSettings
        val g = cfg.volumeGain.coerceIn(0.25f, 2.0f)
        val isCrit = severity == LeadAssistSeverity.CRITICAL
        val category = when (kind) {
            LeadAssistAlertKind.CLOSING_FAST -> if (isCrit) AlertSoundCategory.COLLISION_CRITICAL else AlertSoundCategory.COLLISION_CAUTION
            LeadAssistAlertKind.CUT_IN -> if (isCrit) AlertSoundCategory.CUT_IN_CRITICAL else AlertSoundCategory.CUT_IN_CAUTION
        }
        val tones = AlertAudioPolicy.buildTonesForCategory(category, cfg.toneProfile, g)
        val plan = AudioAlertPlan(
            alertKey = "adas_${kind.name}_${severity.name}",
            priority = if (isCrit && cfg.duckMusicOnCritical) {
                AlertAudioPriority.CRITICAL_DUCK
            } else {
                AlertAudioPriority.ADVISORY_MIX
            },
            tones = tones,
            spokenText = if (speakVoice) spokenText?.takeIf { it.isNotBlank() } else null,
            triggerVibrate = isCrit && cfg.vibrateOnCritical,
            category = category,
        )
        playPlan(plan, nowMs)
    }

    /**
     * Fires a crisp side-radar warning tone (and optional voice callout) for Stage 2 Blind-Spot
     * blinker conflicts, Rear Cross-Traffic Alerts (RCTA), or Rear Collision Warnings (RCW).
     */
    fun playBlindSpotAlert(
        spokenText: String?,
        isRcta: Boolean,
        speakVoice: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (muted || audioSettings.masterMuted) return
        val cfg = audioSettings
        val g = cfg.volumeGain.coerceIn(0.25f, 2.0f)
        val tones = AlertAudioPolicy.buildTonesForCategory(
            AlertSoundCategory.BLIND_SPOT_CRITICAL,
            cfg.toneProfile,
            g,
        )
        val plan = AudioAlertPlan(
            alertKey = if (isRcta) "adas_rcta_critical" else "adas_bsm_critical",
            priority = if (cfg.duckMusicOnCritical) {
                AlertAudioPriority.CRITICAL_DUCK
            } else {
                AlertAudioPriority.ADVISORY_MIX
            },
            tones = tones,
            spokenText = if (speakVoice) spokenText?.takeIf { it.isNotBlank() } else null,
            triggerVibrate = cfg.vibrateOnCritical,
            category = AlertSoundCategory.BLIND_SPOT_CRITICAL,
        )
        playPlan(plan, nowMs)
    }

    /** Pleasant airy 3-note ascending chime when a stopped vehicle's red traffic light turns green. */
    fun playGreenLightChime(nowMs: Long = System.currentTimeMillis()) {
        if (muted || audioSettings.masterMuted) return
        val cfg = audioSettings
        val g = cfg.volumeGain.coerceIn(0.25f, 2.0f)
        val plan = AudioAlertPlan(
            alertKey = "vision_green_light",
            priority = AlertAudioPriority.ADVISORY_MIX,
            tones = AlertAudioPolicy.buildTonesForCategory(AlertSoundCategory.GREEN_LIGHT, cfg.toneProfile, g),
            spokenText = null,
            triggerVibrate = false,
            category = AlertSoundCategory.GREEN_LIGHT,
        )
        playPlan(plan, nowMs)
    }

    /** Distinct alert chime when Tbox NPU vision detects an emergency lightbar or corridor road hazard. */
    fun playVisionHazardChime(
        spokenText: String?,
        isEmergency: Boolean,
        speakVoice: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (muted || audioSettings.masterMuted) return
        val cfg = audioSettings
        val g = cfg.volumeGain.coerceIn(0.25f, 2.0f)
        val category = if (isEmergency) AlertSoundCategory.EMERGENCY_VEHICLE else AlertSoundCategory.VISION_HAZARD
        val tones = AlertAudioPolicy.buildTonesForCategory(category, cfg.toneProfile, g)
        val plan = AudioAlertPlan(
            alertKey = if (isEmergency) "vision_emergency" else "vision_hazard",
            priority = if (isEmergency && cfg.duckMusicOnCritical) {
                AlertAudioPriority.CRITICAL_DUCK
            } else {
                AlertAudioPriority.ADVISORY_MIX
            },
            tones = tones,
            spokenText = if (speakVoice) spokenText?.takeIf { it.isNotBlank() } else null,
            triggerVibrate = isEmergency && cfg.vibrateOnCritical,
            category = category,
        )
        playPlan(plan, nowMs)
    }

    /** Auditions a single alert category's unique tone immediately from Settings (preempts prior preview). */
    fun previewCategoryTone(category: AlertSoundCategory) {
        val cfg = audioSettings
        if (muted || cfg.masterMuted) return
        val g = cfg.volumeGain.coerceIn(0.25f, 2.0f)
        val plan = AudioAlertPlan(
            alertKey = "preview_${category.name}",
            priority = if (category.priorityRank >= AlertSoundCategory.RADAR_KA.priorityRank && cfg.duckMusicOnCritical) {
                AlertAudioPriority.CRITICAL_DUCK
            } else {
                AlertAudioPriority.ADVISORY_MIX
            },
            tones = AlertAudioPolicy.buildTonesForCategory(category, cfg.toneProfile, g),
            spokenText = null,
            triggerVibrate = false,
            category = category,
            forcePreempt = true,
        )
        playPlan(plan)
    }

    /** Triggered from the Obsidian Settings Studio to live-test tones, TTS, ducking, and vibration. */
    fun playTestAlert(critical: Boolean) {
        val cfg = audioSettings
        val g = cfg.volumeGain.coerceIn(0.25f, 2.0f)
        val plan = if (critical) {
            AudioAlertPlan(
                alertKey = "test_crit",
                priority = if (cfg.duckMusicOnCritical) AlertAudioPriority.CRITICAL_DUCK else AlertAudioPriority.ADVISORY_MIX,
                tones = AlertAudioPolicy.buildTonesForCategory(AlertSoundCategory.RADAR_KA, cfg.toneProfile, g),
                spokenText = if (cfg.ttsEnabled) "Critical Ka band 34.7 gigahertz ahead" else null,
                triggerVibrate = cfg.vibrateOnCritical,
                category = AlertSoundCategory.RADAR_KA,
                forcePreempt = true,
            )
        } else {
            AudioAlertPlan(
                alertKey = "test_adv",
                priority = AlertAudioPriority.ADVISORY_MIX,
                tones = AlertAudioPolicy.buildTonesForCategory(AlertSoundCategory.CAMERA_ALPR, cfg.toneProfile, g),
                spokenText = if (cfg.ttsEnabled) "Speed camera, half mile ahead" else null,
                triggerVibrate = false,
                category = AlertSoundCategory.CAMERA_ALPR,
                forcePreempt = true,
            )
        }
        playPlan(plan)
    }

    fun playPlan(plan: AudioAlertPlan, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (muted || audioSettings.masterMuted) return false
        val text = plan.spokenText
        val toneMs = plan.tones.sumOf { (it.durationMs + it.pauseAfterMs).toLong() }
        val maxDurMs = toneMs + if (text.isNullOrBlank()) 450L else 5_500L
        val grant = arbiter.tryAcquire(
            category = plan.category,
            estimatedMaxDurationMs = maxDurMs,
            nowMs = nowMs,
            forcePreempt = plan.forcePreempt,
        ) ?: return false

        val token = grant.token
        if (grant.preemptedPrevious) {
            interruptActiveOutput()
        }
        if (plan.triggerVibrate) vibratePulse()

        scope.launch {
            // Overlap TTS WAV synthesis with alert chime playback so voice follows chime with ~0ms lag
            val synthJob = if (!text.isNullOrBlank() && ttsReady && tts != null) {
                async { synthesizeSpeechPcm(text) }
            } else {
                null
            }
            var deferredDirectTts = false
            try {
                playbackMutex.withLock {
                    if (arbiter.currentToken() != token || muted || audioSettings.masterMuted) {
                        synthJob?.cancel()
                        arbiter.markCancelled(token)
                        return@withLock
                    }
                    val liveCfg = audioSettings
                    val liveAttrs = buildAudioAttributes(liveCfg.streamMode)
                    val needFocus = liveCfg.duckMusicOnCritical &&
                        (liveCfg.streamMode == AudioStreamMode.NAVIGATION || plan.priority == AlertAudioPriority.CRITICAL_DUCK)
                    if (needFocus) {
                        val newlyAcquired = acquireDuckFocus(liveAttrs, liveCfg.streamMode)
                        if (newlyAcquired && liveCfg.streamMode == AudioStreamMode.NAVIGATION) {
                            delay(NAV_CHANNEL_WARMUP_MS)
                        }
                    }
                    if (arbiter.currentToken() != token) {
                        synthJob?.cancel()
                        return@withLock
                    }
                    playPcmTones(plan.tones, liveAttrs, token)
                    if (arbiter.currentToken() != token) {
                        synthJob?.cancel()
                        return@withLock
                    }
                    if (!text.isNullOrBlank() && !muted && !audioSettings.masterMuted) {
                        if (ttsReady && tts != null) {
                            val decoded = synthJob?.await()
                            if (arbiter.currentToken() != token) return@withLock
                            if (decoded != null) {
                                playSpeechPcm(decoded, liveCfg.volumeGain, liveAttrs, token)
                                if (needFocus && arbiter.currentToken() == token) {
                                    scheduleFocusRelease(240L)
                                }
                            } else {
                                deferredDirectTts = true
                                speakDirectFallback(
                                    text = text,
                                    cfg = liveCfg,
                                    attrs = liveAttrs,
                                    needFocus = needFocus,
                                    flushQueue = true,
                                    urgent = needFocus,
                                    token = token,
                                )
                            }
                        } else {
                            if (needFocus) scheduleFocusRelease(450L)
                            pendingGuidanceSpeech = text to needFocus
                            ensureTtsInitialized()
                        }
                    } else if (needFocus && arbiter.currentToken() == token) {
                        scheduleFocusRelease(400L)
                    }
                }
            } finally {
                if (!deferredDirectTts) {
                    arbiter.markCompleted(token, System.currentTimeMillis())
                }
            }
        }
        return true
    }

    fun shutdown() {
        arbiter.reset()
        interruptActiveOutput()
        failAllPendingSyntheses()
        synchronized(wavCacheLock) { wavCache.clear() }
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
        activeUtteranceToken = 0L
    }

    private fun interruptActiveOutput() {
        activeUtteranceToken = 0L
        synchronized(trackLock) {
            activeToneTrack?.let { trk ->
                runCatching {
                    if (trk.state == AudioTrack.STATE_INITIALIZED) {
                        trk.pause()
                        trk.flush()
                    }
                }
            }
            activeSpeechTrack?.let { trk ->
                runCatching {
                    if (trk.state == AudioTrack.STATE_INITIALIZED) {
                        trk.pause()
                        trk.flush()
                    }
                }
            }
        }
        runCatching { tts?.stop() }
    }

    private fun failAllPendingSyntheses() {
        val keys = pendingSyntheses.keys.toList()
        for (k in keys) {
            pendingSyntheses.remove(k)?.complete(false)
        }
    }

    private suspend fun synthesizeSpeechPcm(text: String): DecodedWavPcm? {
        val engine = tts ?: return null
        if (!ttsReady) return null
        val cfg = audioSettings
        val rateBucket = (cfg.ttsSpeechRate.coerceIn(MIN_SPEECH_RATE, MAX_SPEECH_RATE) * 100f).roundToInt()
        val cacheKey = "${_ttsState.value.engineName.orEmpty()}|${cfg.ttsVoiceAccent.name}|$rateBucket|$text"
        synchronized(wavCacheLock) {
            wavCache[cacheKey]?.let { return it }
        }
        val cacheDir = runCatching {
            File(appContext.cacheDir, "tts_pcm").apply { mkdirs() }
        }.getOrNull() ?: return null

        val synthId = "synth_${UUID.randomUUID()}"
        val wavFile = File(cacheDir, "$synthId.wav")
        val deferred = CompletableDeferred<Boolean>()
        pendingSyntheses[synthId] = deferred
        return try {
            val res = runCatching {
                engine.synthesizeToFile(text, Bundle(), wavFile, synthId)
            }.getOrDefault(TextToSpeech.ERROR)
            if (res != TextToSpeech.SUCCESS) {
                null
            } else {
                val ok = withTimeoutOrNull(SYNTH_TIMEOUT_MS) { deferred.await() } == true
                if (!ok || !wavFile.exists() || wavFile.length() < 44L) {
                    null
                } else {
                    val decoded = runCatching {
                        SpeechPcmProcessor.parseWavPcm16(wavFile.readBytes())
                    }.getOrNull()
                    if (decoded != null) {
                        synchronized(wavCacheLock) {
                            wavCache[cacheKey] = decoded
                        }
                    }
                    decoded
                }
            }
        } finally {
            pendingSyntheses.remove(synthId)
            runCatching { wavFile.delete() }
        }
    }

    private fun playSpeechPcm(
        decoded: DecodedWavPcm,
        volumeGain: Float,
        attrs: AudioAttributes,
        token: Long,
    ) {
        val boosted = SpeechPcmProcessor.normalizeAndBoostSpeech(
            samples = decoded.samples,
            volumeGain = volumeGain,
            sampleRateHz = decoded.sampleRateHz,
            channels = decoded.channels,
        )
        if (boosted.isEmpty()) return
        val channels = decoded.channels.coerceIn(1, 2)
        val channelMask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(
            decoded.sampleRateHz,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        val chunkSamples = ((decoded.sampleRateHz * channels) / 25).coerceAtLeast(512)
        val bufferBytes = maxOf(minBuf * 3, chunkSamples * 2 * 4)

        var track: AudioTrack? = null
        try {
            track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(decoded.sampleRateHz)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) return

            synchronized(trackLock) {
                activeSpeechTrack = track
            }

            // Pre-fill the AudioTrack buffer BEFORE track.play() so AudioFlinger never
            // hits a startup underrun on the first 1-2 mixer cycles when overlapping alerts fire.
            var offset = 0
            var preempted = false
            val prefillTarget = computePrefillSampleCount(boosted.size, bufferBytes, channels)
            while (offset < prefillTarget) {
                if (arbiter.currentToken() != token || muted || audioSettings.masterMuted) {
                    preempted = true
                    break
                }
                val count = min(chunkSamples, prefillTarget - offset)
                val written = track.write(boosted, offset, count, AudioTrack.WRITE_NON_BLOCKING)
                if (written <= 0) break
                offset += written
            }
            if (preempted) return

            track.play()

            while (offset < boosted.size) {
                if (arbiter.currentToken() != token || muted || audioSettings.masterMuted) {
                    preempted = true
                    break
                }
                val count = min(chunkSamples, boosted.size - offset)
                val written = track.write(boosted, offset, count, AudioTrack.WRITE_NON_BLOCKING)
                if (written < 0) {
                    preempted = true
                    break
                }
                if (written == 0) {
                    Thread.sleep(10L)
                } else {
                    offset += written
                }
            }

            if (!preempted) {
                // Append 40 ms silent tail and wait for playback head to drain so the last syllable never clips
                val tailSamples = ((decoded.sampleRateHz * channels) / 25).coerceAtLeast(256)
                track.write(ShortArray(tailSamples), 0, tailSamples, AudioTrack.WRITE_BLOCKING)
                val totalFrames = (boosted.size + tailSamples) / channels
                val deadlineMs = System.currentTimeMillis() + ((totalFrames * 1000L) / decoded.sampleRateHz) + 450L
                while (System.currentTimeMillis() < deadlineMs) {
                    if (arbiter.currentToken() != token || muted || audioSettings.masterMuted) break
                    val head = runCatching { track.playbackHeadPosition }.getOrDefault(totalFrames)
                    if (head >= totalFrames - (decoded.sampleRateHz / 50)) break
                    Thread.sleep(20L)
                }
            }
        } catch (_: Throwable) {
            // Best-effort playback; never crash caller
        } finally {
            synchronized(trackLock) {
                if (activeSpeechTrack === track) {
                    activeSpeechTrack = null
                }
                runCatching { track?.stop() }
                runCatching { track?.release() }
            }
        }
    }

    private fun speakDirectFallback(
        text: String,
        cfg: AudioSettings,
        attrs: AudioAttributes,
        needFocus: Boolean,
        flushQueue: Boolean,
        urgent: Boolean,
        token: Long,
    ) {
        val utteranceId = UUID.randomUUID().toString()
        activeUtteranceId = utteranceId
        activeUtteranceToken = token
        runCatching { tts?.setAudioAttributes(attrs) }
        val queueMode = if (flushQueue) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val speakResult = runCatching {
            tts?.speak(text, queueMode, buildTtsParams(cfg), utteranceId) ?: TextToSpeech.ERROR
        }.getOrDefault(TextToSpeech.ERROR)
        if (speakResult == TextToSpeech.ERROR) {
            activeUtteranceId = null
            activeUtteranceToken = 0L
            arbiter.markCancelled(token)
            if (needFocus) scheduleFocusRelease(300L)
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

    private fun playPcmTones(segments: List<ToneSegment>, attrs: AudioAttributes, token: Long) {
        if (segments.isEmpty() || arbiter.currentToken() != token) return
        val sampleRate = 22_050
        val rawPcm = synthesizePcm(segments, sampleRate)
        if (rawPcm.isEmpty()) return

        runCatching {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(2048)
            val pcm = padStaticToneTail(rawPcm, sampleRate, minBuf)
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
            if (!isStaticTrackReadyForWrite(track.state)) {
                track.release()
                return
            }
            synchronized(trackLock) {
                activeToneTrack = track
            }
            try {
                if (arbiter.currentToken() != token) return
                track.write(pcm, 0, pcm.size)
                if (track.state != AudioTrack.STATE_INITIALIZED || arbiter.currentToken() != token) {
                    return
                }
                track.play()
                val totalMs = (pcm.size * 1000L) / sampleRate
                val deadlineMs = System.currentTimeMillis() + (totalMs + 160L).coerceAtMost(1_800L)
                val targetHead = (pcm.size - (sampleRate / 100)).coerceAtLeast(1)
                while (System.currentTimeMillis() < deadlineMs) {
                    if (arbiter.currentToken() != token || muted || audioSettings.masterMuted) break
                    val head = runCatching { track.playbackHeadPosition }.getOrDefault(pcm.size)
                    if (head >= targetHead) break
                    Thread.sleep(15L)
                }
            } finally {
                synchronized(trackLock) {
                    if (activeToneTrack === track) {
                        activeToneTrack = null
                    }
                    runCatching { track.stop() }
                    runCatching { track.release() }
                }
            }
        }
    }

    internal data class VoiceCandidate(
        val name: String,
        val language: String,
        val country: String,
        val quality: Int,
        val latency: Int,
        val networkRequired: Boolean,
        val notInstalled: Boolean,
    )

    companion object {
        private const val NAV_CHANNEL_WARMUP_MS = 65L
        private const val SYNTH_TIMEOUT_MS = 2_500L
        private const val MAX_CACHED_PHRASES = 24
        internal const val MIN_SPEECH_RATE = 0.85f
        internal const val MAX_SPEECH_RATE = 1.50f
        private const val CRISP_VOICE_PITCH = 1.02f

        /** Ordered locale preference for crisp enunciation (defaults to British WRC en-GB). */
        internal fun buildLocaleCandidates(
            accent: TtsVoiceAccent,
            systemLocale: Locale = Locale.getDefault(),
        ): List<Locale> {
            val au = Locale.forLanguageTag("en-AU")
            return when (accent) {
                TtsVoiceAccent.BRITISH_WRC -> listOf(Locale.UK, au, Locale.US, Locale.ENGLISH)
                TtsVoiceAccent.AUSTRALIAN -> listOf(au, Locale.UK, Locale.US, Locale.ENGLISH)
                TtsVoiceAccent.US_ENGLISH -> listOf(Locale.US, Locale.UK, Locale.ENGLISH)
                TtsVoiceAccent.SYSTEM_DEFAULT -> listOf(systemLocale, Locale.UK, Locale.US, Locale.ENGLISH)
            }.distinct()
        }

        /**
         * Picks the crispest installed offline TTS voice for [accent], favoring local low-latency
         * high-quality voices (and punchy Google UK voices like rjs/gbd/gbb for en-GB).
         */
        internal fun pickCrispestVoiceName(
            accent: TtsVoiceAccent,
            voices: Collection<VoiceCandidate>,
            systemLocale: Locale = Locale.getDefault(),
        ): String? {
            if (voices.isEmpty()) return null
            val installed = voices.filter { !it.notInstalled }
            if (installed.isEmpty()) return null

            val candidates = buildLocaleCandidates(accent, systemLocale)
            // Pass 1: Strictly prefer offline (!networkRequired) voices so Co-Pilot never goes silent in dead-signal canyons
            val offlinePool = installed.filter { !it.networkRequired }
            for (pool in listOf(offlinePool, installed)) {
                if (pool.isEmpty()) continue
                for (target in candidates) {
                    val tLang = target.language.lowercase(Locale.US)
                    val tCountry = target.country.uppercase(Locale.US)
                    val matching = pool.filter { v ->
                        v.language.equals(tLang, ignoreCase = true) &&
                            (tCountry.isEmpty() || v.country.equals(tCountry, ignoreCase = true))
                    }
                    if (matching.isNotEmpty()) {
                        return matching.maxWith(
                            compareBy<VoiceCandidate> { scoreVoiceCandidate(it) }
                                .thenByDescending { it.name },
                        ).name
                    }
                }
            }
            return null
        }

        private fun scoreVoiceCandidate(v: VoiceCandidate): Int {
            var score = 0
            if (!v.networkRequired) score += 10_000
            score += v.quality * 10
            score -= v.latency
            val lower = v.name.lowercase(Locale.US)
            if (lower.contains("-local")) score += 400
            // Crisp, well-enunciated Google UK / AU local voices (clear medial /t/ in "tightens")
            if (lower.contains("en-gb-x-rjs") || lower.contains("en-gb-x-gbd") || lower.contains("en-gb-x-gbb")) {
                score += 350
            } else if (lower.contains("en-gb-x-gba") || lower.contains("en-gb-x-fis") || lower.contains("en-au-x-aub")) {
                score += 200
            }
            return score
        }

        /** Computes frame-aligned PCM16 sample count to pre-fill into a MODE_STREAM AudioTrack before play(). */
        internal fun computePrefillSampleCount(totalSamples: Int, bufferBytes: Int, channels: Int): Int {
            if (totalSamples <= 0 || bufferBytes <= 0) return 0
            val ch = channels.coerceIn(1, 2)
            val bufSamples = (bufferBytes / 2)
            val raw = min(totalSamples, bufSamples)
            return raw - (raw % ch)
        }

        /** MODE_STATIC AudioTracks start in STATE_NO_STATIC_DATA until write() populates PCM. */
        internal fun isStaticTrackReadyForWrite(trackState: Int): Boolean =
            trackState == AudioTrack.STATE_NO_STATIC_DATA || trackState == AudioTrack.STATE_INITIALIZED

        /** Pads a MODE_STATIC tone buffer with >=25 ms clean silence and ensures >= minBufferBytes. */
        internal fun padStaticToneTail(pcm: ShortArray, sampleRate: Int, minBufferBytes: Int): ShortArray {
            if (pcm.isEmpty()) return pcm
            val tailSamples = (sampleRate / 40).coerceAtLeast(256) // 25 ms clean silent tail
            val minSamples = (minBufferBytes + 1) / 2
            val targetSize = maxOf(pcm.size + tailSamples, minSamples)
            return pcm.copyOf(targetSize)
        }

        /**
         * Synthesizes click-free cosine-enveloped 16-bit PCM tone sequences supporting
         * phase-continuous frequency glides (`freqHz -> freqEndHz`) and musical harmonic overtones.
         */
        fun synthesizePcm(segments: List<ToneSegment>, sampleRate: Int = 22_050): ShortArray {
            val totalSamples = segments.sumOf { ((it.durationMs + it.pauseAfterMs) * sampleRate) / 1000 }
            if (totalSamples <= 0) return ShortArray(0)
            val out = ShortArray(totalSamples)
            var cursor = 0
            val rampSamples = (sampleRate * 0.008).toInt().coerceAtLeast(1)

            for (seg in segments) {
                val toneSamples = (seg.durationMs * sampleRate) / 1000
                val pauseSamples = (seg.pauseAfterMs * sampleRate) / 1000
                val amp = (Short.MAX_VALUE * seg.gain.coerceIn(0.05f, 0.96f)).toDouble()
                val hasHarmonic = seg.harmonicFreqHz > 0.0 && seg.harmonicGain > 0f && seg.freqHz > 0.0
                val harmRatio = if (hasHarmonic) seg.harmonicFreqHz / seg.freqHz else 0.0
                val harmMix = if (hasHarmonic) seg.harmonicGain.coerceIn(0f, 0.8f).toDouble() else 0.0
                val normFactor = 1.0 / (1.0 + harmMix)
                val denom = (toneSamples - 1).coerceAtLeast(1).toDouble()

                var phase = 0.0
                var harmPhase = 0.0
                for (i in 0 until toneSamples) {
                    if (cursor >= out.size) break
                    val frac = i / denom
                    val instFreq = seg.freqHz + (seg.freqEndHz - seg.freqHz) * frac
                    phase += (2.0 * PI * instFreq) / sampleRate
                    val wave = if (hasHarmonic) {
                        harmPhase += (2.0 * PI * instFreq * harmRatio) / sampleRate
                        (sin(phase) + harmMix * sin(harmPhase)) * normFactor
                    } else {
                        sin(phase)
                    }
                    val envIn = if (i < rampSamples) {
                        0.5 * (1.0 - cos(PI * i / rampSamples))
                    } else 1.0
                    val rem = toneSamples - 1 - i
                    val envOut = if (rem < rampSamples) {
                        0.5 * (1.0 - cos(PI * rem / rampSamples))
                    } else 1.0
                    val env = min(envIn, envOut).coerceIn(0.0, 1.0)
                    val sample = wave * amp * env
                    out[cursor++] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                cursor = min(out.size, cursor + pauseSamples)
            }
            return out
        }
    }
}

package com.openradar.app.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.openradar.core.engine.voice.VoiceCommandParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class VoiceListenMode {
    OFF,
    WAKE_STANDBY,
    AWAITING_COMMAND,
    UNAVAILABLE,
}

data class VoiceListenerState(
    val mode: VoiceListenMode = VoiceListenMode.OFF,
    val wakePhrase: String = "Hey Radar",
    val lastHeardText: String? = null,
    val statusNote: String? = null,
)

/**
 * Hands-free custom wake-word & push-to-talk speech recognizer built on Android's
 * on-device `SpeechRecognizer`.
 *
 * Avoids waking other Android devices in the cabin by listening specifically for a
 * user-configurable wake phrase (default `"Hey Radar"`, or `"Co-Pilot"`, `"Scout"`, etc.):
 * - One-breath command: `"Hey Radar, report hidden police"` -> executes immediately.
 * - Two-step command: `"Hey Radar"` -> opens 7.5 s active command window -> `"still there"`.
 * - Push-to-talk: tapping the HUD Mic pill immediately enters `AWAITING_COMMAND` with no wake word needed.
 */
class HandsFreeVoiceListener(
    context: Context,
    private val onWakeTriggered: () -> Unit,
    private val onCommandText: (spokenText: String, fromManualMic: Boolean) -> Unit,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(VoiceListenerState())
    val state: StateFlow<VoiceListenerState> = _state.asStateFlow()

    private var recognizer: SpeechRecognizer? = null
    private var continuousWakeEnabled: Boolean = false
    private var preferOffline: Boolean = true
    private var wakePhrase: String = "Hey Radar"
    private var activeCommandWindowUntilMs: Long = 0L
    private var manualOneShot: Boolean = false
    private var pausedUntilMs: Long = 0L
    private var isListening: Boolean = false

    private val restartRunnable = Runnable { startNextCycleOnMain() }

    fun configure(
        handsFreeEnabled: Boolean,
        phrase: String,
        offlinePreferred: Boolean,
    ) {
        mainHandler.post {
            val cleanPhrase = phrase.trim().ifBlank { "Hey Radar" }
            continuousWakeEnabled = handsFreeEnabled
            wakePhrase = cleanPhrase
            preferOffline = offlinePreferred

            if (!handsFreeEnabled) {
                if (!manualOneShot) {
                    stopInternal()
                    _state.value = VoiceListenerState(
                        mode = VoiceListenMode.OFF,
                        wakePhrase = cleanPhrase,
                    )
                }
                return@post
            }

            if (!hasAudioPermission()) {
                stopInternal()
                _state.value = VoiceListenerState(
                    mode = VoiceListenMode.OFF,
                    wakePhrase = cleanPhrase,
                    statusNote = "Microphone permission needed for \"$cleanPhrase\"",
                )
                return@post
            }

            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                stopInternal()
                _state.value = VoiceListenerState(
                    mode = VoiceListenMode.UNAVAILABLE,
                    wakePhrase = cleanPhrase,
                    statusNote = "Speech recognition service unavailable on this device",
                )
                return@post
            }

            _state.value = _state.value.copy(
                mode = VoiceListenMode.WAKE_STANDBY,
                wakePhrase = cleanPhrase,
                statusNote = null,
            )
            if (!isListening) {
                scheduleRestart(250L)
            }
        }
    }

    /**
     * Immediately opens a single-command listening window (no wake phrase required)
     * for the car's steering-wheel Assistant/Voice button or the 1-tap HUD Mic pill.
     * Immediately destroys and releases the microphone as soon as the command finishes
     * when continuous wake-word mode is off.
     */
    fun startManualListening(startDelayMs: Long = 120L): Boolean {
        if (!hasAudioPermission() || !SpeechRecognizer.isRecognitionAvailable(appContext)) {
            return false
        }
        mainHandler.post {
            manualOneShot = true
            activeCommandWindowUntilMs = System.currentTimeMillis() + COMMAND_WINDOW_MS
            pausedUntilMs = 0L
            _state.value = _state.value.copy(
                mode = VoiceListenMode.AWAITING_COMMAND,
                statusNote = "Listening...",
            )
            cancelCurrentAndRestart(startDelayMs)
        }
        return true
    }

    fun cancelManualListening() {
        mainHandler.post {
            manualOneShot = false
            activeCommandWindowUntilMs = 0L
            if (continuousWakeEnabled) {
                cancelCurrentAndRestart(300L)
            } else {
                stopInternal()
                _state.value = _state.value.copy(
                    mode = VoiceListenMode.OFF,
                    statusNote = "Cancelled",
                )
            }
        }
    }

    /** Temporarily suppresses recognition while OpenRadar's TTS is speaking so it never hears itself. */
    fun pauseForTts(durationMs: Long = 2_400L) {
        mainHandler.post {
            val until = System.currentTimeMillis() + durationMs.coerceIn(500L, 6_000L)
            if (until > pausedUntilMs) pausedUntilMs = until
            if (isListening && !manualOneShot) {
                runCatching { recognizer?.cancel() }
                isListening = false
                if (continuousWakeEnabled) {
                    scheduleRestart(durationMs + 200L)
                }
            }
        }
    }

    fun stop() {
        mainHandler.post {
            continuousWakeEnabled = false
            manualOneShot = false
            activeCommandWindowUntilMs = 0L
            stopInternal()
            _state.value = VoiceListenerState(mode = VoiceListenMode.OFF, wakePhrase = wakePhrase)
        }
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun cancelCurrentAndRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        runCatching { recognizer?.cancel() }
        isListening = false
        scheduleRestart(delayMs)
    }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs.coerceAtLeast(50L))
    }

    private fun stopInternal() {
        mainHandler.removeCallbacks(restartRunnable)
        isListening = false
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        if (recognizer != null) return recognizer
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) return null
        val sr = SpeechRecognizer.createSpeechRecognizer(appContext)
        sr.setRecognitionListener(listener)
        recognizer = sr
        return sr
    }

    private fun startNextCycleOnMain() {
        val now = System.currentTimeMillis()
        if (!continuousWakeEnabled && !manualOneShot) return
        if (!hasAudioPermission()) return

        if (now < pausedUntilMs && !manualOneShot) {
            scheduleRestart((pausedUntilMs - now) + 150L)
            return
        }

        val sr = ensureRecognizer() ?: run {
            _state.value = _state.value.copy(mode = VoiceListenMode.UNAVAILABLE)
            return
        }

        val awaitingCmd = manualOneShot || now < activeCommandWindowUntilMs
        _state.value = _state.value.copy(
            mode = if (awaitingCmd) VoiceListenMode.AWAITING_COMMAND else VoiceListenMode.WAKE_STANDBY,
            wakePhrase = wakePhrase,
        )

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            // Keep passive background wake-word standby offline, but allow cloud ASR during
            // active command / manual destination dictation so street names & numbers transcribe accurately.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, if (awaitingCmd) false else preferOffline)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (awaitingCmd) 1_900L else 1_300L,
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                if (awaitingCmd) 1_400L else 900L,
            )
        }

        runCatching {
            isListening = true
            sr.startListening(intent)
        }.onFailure { err ->
            isListening = false
            _state.value = _state.value.copy(statusNote = err.message)
            if (continuousWakeEnabled) {
                scheduleRestart(2_500L)
            } else {
                manualOneShot = false
                activeCommandWindowUntilMs = 0L
                stopInternal()
                _state.value = _state.value.copy(mode = VoiceListenMode.OFF)
            }
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val top = partials.firstOrNull()?.trim().orEmpty()
            if (top.isBlank()) return
            val now = System.currentTimeMillis()
            val awaitingCmd = manualOneShot || now < activeCommandWindowUntilMs
            if (!awaitingCmd) {
                val wake = VoiceCommandParser.matchWakePhrase(top, wakePhrase)
                if (wake != null && wake.commandRemainder.isBlank()) {
                    // Instant visual wake indicator as soon as wake phrase is heard
                    _state.value = _state.value.copy(
                        mode = VoiceListenMode.AWAITING_COMMAND,
                        lastHeardText = top,
                        statusNote = "Listening...",
                    )
                }
            }
        }

        override fun onResults(results: Bundle?) {
            isListening = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val now = System.currentTimeMillis()
            val wasManual = manualOneShot
            val awaitingCmd = wasManual || now < activeCommandWindowUntilMs
            manualOneShot = false
            if (wasManual) {
                activeCommandWindowUntilMs = 0L
            }

            if (matches.isNotEmpty()) {
                val top = matches.first().trim()
                _state.value = _state.value.copy(lastHeardText = top, statusNote = null)

                if (awaitingCmd) {
                    activeCommandWindowUntilMs = 0L
                    // Prefer an explicit clean command parse (e.g. "navigate to 619..." over "navigate 2619..."),
                    // then any valid command parse, else fall back to top transcription.
                    val explicitNav = matches.firstOrNull { candidate ->
                        val lc = candidate.trim().lowercase()
                        lc.startsWith("navigate to ") ||
                            lc.startsWith("take me to ") ||
                            lc.startsWith("directions to ") ||
                            lc.startsWith("drive to ") ||
                            lc.startsWith("route to ") ||
                            lc.startsWith("go to ")
                    }
                    val best = explicitNav ?: matches.firstOrNull { VoiceCommandParser.parse(it) != null } ?: top
                    onCommandText(best, wasManual)
                } else {
                    val matchedWake = matches.firstNotNullOfOrNull { VoiceCommandParser.matchWakePhrase(it, wakePhrase) }
                    if (matchedWake != null) {
                        if (matchedWake.commandRemainder.isNotBlank()) {
                            onCommandText(matchedWake.commandRemainder, false)
                        } else {
                            activeCommandWindowUntilMs = now + COMMAND_WINDOW_MS
                            onWakeTriggered()
                        }
                    }
                }
            }

            finishCycleAndMaybeContinue(errorBackoffMs = 420L)
        }

        override fun onError(error: Int) {
            isListening = false
            val wasManual = manualOneShot
            manualOneShot = false
            if (wasManual) {
                activeCommandWindowUntilMs = 0L
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    _state.value = _state.value.copy(statusNote = "No speech heard")
                }
            }
            val delayMs = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 450L
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                SpeechRecognizer.ERROR_AUDIO -> 2_500L
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    continuousWakeEnabled = false
                    stopInternal()
                    _state.value = _state.value.copy(
                        mode = VoiceListenMode.OFF,
                        statusNote = "Microphone permission required",
                    )
                    return
                }
                else -> 1_800L
            }
            finishCycleAndMaybeContinue(errorBackoffMs = delayMs)
        }
    }

    private fun finishCycleAndMaybeContinue(errorBackoffMs: Long) {
        val now = System.currentTimeMillis()
        if (continuousWakeEnabled || now < activeCommandWindowUntilMs) {
            val stillAwaiting = now < activeCommandWindowUntilMs
            _state.value = _state.value.copy(
                mode = if (stillAwaiting) VoiceListenMode.AWAITING_COMMAND else VoiceListenMode.WAKE_STANDBY,
            )
            scheduleRestart(if (stillAwaiting) 200L else errorBackoffMs)
        } else {
            // Release SpeechRecognizer & microphone immediately so car stereo/HFP audio is never held
            stopInternal()
            _state.value = _state.value.copy(mode = VoiceListenMode.OFF)
        }
    }

    companion object {
        private const val COMMAND_WINDOW_MS = 7_500L
    }
}

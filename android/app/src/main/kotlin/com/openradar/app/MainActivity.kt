package com.openradar.app

import android.Manifest
import android.app.PictureInPictureParams
import android.app.SearchManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.util.Rational
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.openradar.app.engine.RadarEngineService
import com.openradar.app.overlay.FloatingHudService
import com.openradar.app.ui.hud.TacticalHudScreen
import com.openradar.app.ui.obsidian.Obsidian
import com.openradar.app.voice.VoiceCommandReceiver

class MainActivity : ComponentActivity() {

    private var pendingVoiceTriggerAfterGrant = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        startEngineIfPermitted()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val controller = (application as OpenRadarApp).engineController
        if (granted) {
            controller.refreshVoiceListener()
            if (pendingVoiceTriggerAfterGrant) {
                pendingVoiceTriggerAfterGrant = false
                if (!controller.startManualVoiceCommand(playReadyChime = true)) {
                    launchSystemSpeechDialog()
                }
            }
        } else {
            pendingVoiceTriggerAfterGrant = false
            Toast.makeText(this, "Microphone permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    private val speechRecognizerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS).orEmpty()
        val spoken = com.openradar.core.engine.voice.VoiceCommandParser.selectBestCandidate(matches).orEmpty()
        if (spoken.isNotBlank()) {
            (application as OpenRadarApp).engineController.executeVoiceQuery(spoken, fallbackToNavigation = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val controller = (application as OpenRadarApp).engineController
        requestMissingPermissions()
        handleIncomingIntent(intent)

        val obsidianScheme = darkColorScheme(
            primary = Obsidian.Cyan,
            onPrimary = androidx.compose.ui.graphics.Color(0xFF06131F),
            secondary = Obsidian.Orange,
            background = Obsidian.Bg,
            onBackground = Obsidian.TextPrimary,
            surface = Obsidian.Card,
            onSurface = Obsidian.TextPrimary,
            surfaceVariant = Obsidian.Tile,
            onSurfaceVariant = Obsidian.TextSecondary,
            outline = Obsidian.BorderHi,
            outlineVariant = Obsidian.Border,
            error = Obsidian.Crimson,
        )

        setContent {
            val settings by controller.settings.collectAsState()
            DisposableEffect(settings.display.keepScreenOn) {
                if (settings.display.keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                onDispose { }
            }

            MaterialTheme(colorScheme = obsidianScheme) {
                TacticalHudScreen(
                    controller = controller,
                    onMoveToBackground = {
                        if (settings.automation.launchFloatingHudOnBackground) {
                            FloatingHudService.start(this)
                        }
                        moveTaskToBack(true)
                    },
                    onEnterPip = { enterOpenRadarPip() },
                    onShutdownApp = {
                        FloatingHudService.stop(this)
                        RadarEngineService.stop(this)
                        controller.stopSensors()
                        finishAndRemoveTask()
                    },
                    onLaunchWaze = { launchWazeApp() },
                    onTriggerVoiceCommand = { triggerVoiceInput() },
                    onRequestAudioPermission = {
                        pendingVoiceTriggerAfterGrant = false
                        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val controller = (application as OpenRadarApp).engineController
        if (controller.settings.value.voice.carAssistButtonEnabled &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            (
                event.keyCode == KeyEvent.KEYCODE_VOICE_ASSIST ||
                    event.keyCode == KeyEvent.KEYCODE_ASSIST ||
                    event.keyCode == KeyEvent.KEYCODE_SEARCH
                )
        ) {
            triggerVoiceInput(fromCarAssistButton = true)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val controller = (application as OpenRadarApp).engineController
        val action = intent.action.orEmpty()
        val dataUri = intent.dataString

        if (!dataUri.isNullOrBlank() && controller.executeDeepLinkUri(dataUri)) {
            return
        }

        if (action == Intent.ACTION_ASSIST ||
            action == Intent.ACTION_VOICE_COMMAND ||
            action == ACTION_VOICE_SEARCH_HANDS_FREE ||
            action == Intent.ACTION_SEARCH_LONG_PRESS
        ) {
            if (controller.settings.value.voice.carAssistButtonEnabled) {
                triggerVoiceInput(fromCarAssistButton = true)
            }
            return
        }

        if (action == "com.google.android.gms.actions.SEARCH_ACTION" ||
            action == Intent.ACTION_SEARCH ||
            action == VoiceCommandReceiver.ACTION_VOICE_COMMAND
        ) {
            val query = intent.getStringExtra(SearchManager.QUERY)
                ?: intent.getStringExtra(VoiceCommandReceiver.EXTRA_COMMAND)
                ?: intent.getStringExtra(VoiceCommandReceiver.EXTRA_QUERY)
            if (!query.isNullOrBlank()) {
                controller.executeVoiceQuery(query, fallbackToNavigation = true)
            }
        }
    }

    private fun triggerVoiceInput(fromCarAssistButton: Boolean = false) {
        val controller = (application as OpenRadarApp).engineController
        val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (hasAudio) {
            if (!controller.startManualVoiceCommand(playReadyChime = fromCarAssistButton)) {
                launchSystemSpeechDialog()
            }
        } else {
            pendingVoiceTriggerAfterGrant = true
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun launchSystemSpeechDialog() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Report police, still there, not there, or navigate to...")
        }
        runCatching { speechRecognizerLauncher.launch(intent) }
            .onFailure { Toast.makeText(this, "No speech recognizer available", Toast.LENGTH_SHORT).show() }
    }

    private fun enterOpenRadarPip() {
        runCatching {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }.onFailure {
            Toast.makeText(this, "PiP unavailable on this display", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchWazeApp() {
        val launch = packageManager.getLaunchIntentForPackage("com.waze")
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://waze.com/ul"))
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(launch) }
            .onFailure { Toast.makeText(this, "Waze not installed", Toast.LENGTH_SHORT).show() }
    }

    private fun requestMissingPermissions() {
        val required = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            required += Manifest.permission.BLUETOOTH_SCAN
            required += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            required += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startEngineIfPermitted()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startEngineIfPermitted() {
        val hasLoc = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

        if (hasLoc) {
            RadarEngineService.start(this)
        }
    }

    companion object {
        private const val ACTION_VOICE_SEARCH_HANDS_FREE = "android.speech.action.VOICE_SEARCH_HANDS_FREE"
    }
}

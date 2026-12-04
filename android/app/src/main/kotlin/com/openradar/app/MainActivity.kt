package com.openradar.app

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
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

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        startEngineIfPermitted()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val controller = (application as OpenRadarApp).engineController
        requestMissingPermissions()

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
                )
            }
        }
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
}

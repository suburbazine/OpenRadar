package com.openradar.app.ui.hud

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terrain
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.openradar.app.engine.RadarEngineController
import com.openradar.app.overlay.FloatingHudService
import com.openradar.app.ui.map.LockstepMapSurface
import com.openradar.app.ui.obsidian.Obsidian
import com.openradar.app.ui.settings.ObsidianSettingsStudio
import com.openradar.core.data.update.UpdateState
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.MPS_TO_KPH
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.settings.BackButtonAction
import com.openradar.core.engine.settings.SpeedLimitPosition
import com.openradar.core.engine.settings.SpeedingEvaluator
import com.openradar.core.engine.settings.SpeedingTier
import com.openradar.core.engine.viewport.HudLayoutMode
import com.openradar.core.engine.viewport.ViewportCenteringSolver
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarBogey
import com.openradar.core.radar.RadarDirection
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

private val PanelBg = Color(0xE60B111C)
private val PanelBorder = Color(0xFF1E2D45)
private val AccentCyan = Color(0xFF00D4FF)
private val AccentGreen = Color(0xFF22C55E)
private val AccentYellow = Color(0xFFFACC15)
private val AccentAmber = Color(0xFFF59E0B)
private val AccentRed = Color(0xFFEF4444)
private val TextPrimary = Color(0xFFF8FAFC)
private val TextMuted = Color(0xFF94A3B8)

@Composable
fun TacticalHudScreen(
    controller: RadarEngineController,
    onMoveToBackground: () -> Unit = {},
    onEnterPip: () -> Unit = {},
    onShutdownApp: () -> Unit = {},
    onLaunchWaze: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val engineState by controller.engineState.collectAsState()
    val settings by controller.settings.collectAsState()
    val manifestState by controller.manifestState.collectAsState()
    val detectorStatus by controller.detectorStatus.collectAsState()
    val resolvedWeatherUrl by controller.resolvedWeatherTileUrl.collectAsState()
    val weatherResolution by controller.weatherResolution.collectAsState()
    val floatingHudRunning by controller.floatingHudRunning.collectAsState()
    val updateState by controller.updateState.collectAsState()

    var manualZoomDelta by remember { mutableFloatStateOf(0f) }
    var recenterNonce by remember { mutableIntStateOf(0) }
    var freePanMode by remember { mutableStateOf(false) }
    var showSettingsStudio by remember { mutableStateOf(false) }
    var showBackDialog by remember { mutableStateOf(false) }
    var showFlashFrame by remember { mutableStateOf(false) }

    // Brief 900ms crimson cockpit flash when a CRITICAL threat triggers
    LaunchedEffect(engineState.criticalFlashEpochMs) {
        if (engineState.criticalFlashEpochMs > 0L && settings.audio.visualScreenFlashOnCritical) {
            showFlashFrame = true
            delay(900L)
            showFlashFrame = false
        }
    }

    BackHandler(enabled = !showSettingsStudio) {
        when (settings.display.backButtonAction) {
            BackButtonAction.ASK -> showBackDialog = true
            BackButtonAction.BACKGROUND -> onMoveToBackground()
            BackButtonAction.PIP -> onEnterPip()
            BackButtonAction.SHUTDOWN -> onShutdownApp()
        }
    }

    val activeStyleUri = if (engineState.darkTheme) {
        manifestState.manifest.basemap.styleNightUrl
    } else {
        manifestState.manifest.basemap.styleDayUrl
    }

    val toggleFloatingHud: () -> Unit = {
        if (floatingHudRunning) {
            FloatingHudService.stop(context)
        } else if (Settings.canDrawOverlays(context)) {
            FloatingHudService.start(context)
        } else {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize().background(Color.Black)) {
        val layoutSpec = remember(maxWidth, maxHeight) {
            ViewportCenteringSolver.resolveLayout(maxWidth.value, maxHeight.value)
        }

        // 1. Full-bleed 60 FPS Lockstep MapLibre Surface
        LockstepMapSurface(
            controller = controller,
            engineState = engineState,
            layoutSpec = layoutSpec,
            styleUri = activeStyleUri,
            terrainUrl = manifestState.manifest.terrainHillshade?.urlTemplate,
            weatherTileUrl = resolvedWeatherUrl,
            weatherMaxZoom = weatherResolution.maxZoom,
            weatherOpacity = settings.weather.overlayOpacity,
            heatmapUrl = manifestState.manifest.heatmap?.urlTemplate,
            heatmapOpacity = manifestState.manifest.heatmap?.opacity ?: 0.55f,
            mapTiltDeg = settings.display.mapTiltDeg,
            zoomBias = settings.display.zoomBias,
            manualZoomDelta = manualZoomDelta,
            recenterNonce = recenterNonce,
            onFreePanChanged = { freePanMode = it },
            modifier = Modifier.fillMaxSize(),
        )

        // 2. Adaptive Tactical HUD Chrome
        when (layoutSpec.mode) {
            HudLayoutMode.SIDE_RAIL_LEFT -> {
                LeftTacticalSideRail(
                    state = engineState,
                    railWidthDp = layoutSpec.railWidthDp,
                    dense = layoutSpec.denseTypography,
                    topClearanceDp = settings.display.topLeftOverlayClearanceDp,
                    cautionOffset = settings.display.speedingCautionOffsetMph,
                    severeOffset = settings.display.speedingAlertOffsetMph,
                    speedLimitPosition = settings.display.speedLimitPosition,
                    showStreet = settings.display.showStreetName,
                    onToggleMute = controller::toggleMute,
                    onToggleTheme = controller::toggleDarkTheme,
                    onOpenSettings = { showSettingsStudio = true },
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxHeight()
                        .padding(start = 4.dp, top = 4.dp, bottom = 4.dp),
                )
                RightMapControlStrip(
                    freePanMode = freePanMode,
                    terrainEnabled = engineState.terrainOverlayEnabled,
                    weatherEnabled = engineState.weatherOverlayEnabled,
                    floatingHudRunning = floatingHudRunning,
                    onZoomIn = { manualZoomDelta = (manualZoomDelta + 0.7f).coerceAtMost(3.5f) },
                    onZoomOut = { manualZoomDelta = (manualZoomDelta - 0.7f).coerceAtLeast(-3.0f) },
                    onRecenter = {
                        manualZoomDelta = 0f
                        recenterNonce++
                    },
                    onToggleTerrain = controller::toggleTerrainOverlay,
                    onToggleWeather = controller::toggleWeatherOverlay,
                    onToggleFloatingHud = toggleFloatingHud,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 6.dp),
                )
            }

            HudLayoutMode.COMPACT_OVERLAY -> {
                CompactCornerHud(
                    state = engineState,
                    freePanMode = freePanMode,
                    onRecenter = {
                        manualZoomDelta = 0f
                        recenterNonce++
                    },
                    onOpenSettings = { showSettingsStudio = true },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            HudLayoutMode.BOTTOM_CARD -> {
                TopStatusBanner(
                    state = engineState,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
                RightMapControlStrip(
                    freePanMode = freePanMode,
                    terrainEnabled = engineState.terrainOverlayEnabled,
                    weatherEnabled = engineState.weatherOverlayEnabled,
                    floatingHudRunning = floatingHudRunning,
                    onZoomIn = { manualZoomDelta = (manualZoomDelta + 0.7f).coerceAtMost(3.5f) },
                    onZoomOut = { manualZoomDelta = (manualZoomDelta - 0.7f).coerceAtLeast(-3.0f) },
                    onRecenter = {
                        manualZoomDelta = 0f
                        recenterNonce++
                    },
                    onToggleTerrain = controller::toggleTerrainOverlay,
                    onToggleWeather = controller::toggleWeatherOverlay,
                    onToggleFloatingHud = toggleFloatingHud,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 8.dp),
                )
                BottomTacticalCard(
                    state = engineState,
                    cardHeightDp = layoutSpec.bottomCardHeightDp,
                    cautionOffset = settings.display.speedingCautionOffsetMph,
                    severeOffset = settings.display.speedingAlertOffsetMph,
                    onToggleMute = controller::toggleMute,
                    onToggleTheme = controller::toggleDarkTheme,
                    onOpenSettings = { showSettingsStudio = true },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }

        // 3. Live Uniden/V1G2 Bogey Banner + Multi-Alert Badge Stack (1–5 severity dots + tap-to-acknowledge!)
        val leftPad = if (layoutSpec.mode == HudLayoutMode.SIDE_RAIL_LEFT) {
            (layoutSpec.railWidthDp + 12f).dp
        } else 10.dp
        val topPad = if (layoutSpec.mode == HudLayoutMode.BOTTOM_CARD) 56.dp else 8.dp

        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = leftPad, top = topPad, end = 56.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val primaryBogey = detectorStatus.activeBogeys.firstOrNull()
            if (primaryBogey != null) {
                RadarBogeyBanner(
                    bogey = primaryBogey,
                    extraCount = (detectorStatus.activeBogeys.size - 1).coerceAtLeast(0),
                    onMuteRd = controller::muteDetector,
                    onLockoutRd = { controller.lockoutPrimaryBogey() },
                )
            }

            // Up to 3 active spatial alert badges with 1-5 severity dots (tap to mute/acknowledge)
            val spatialThreats = engineState.activeThreats
                .filter { it.kind != ThreatKind.RADAR && it.kind != ThreatKind.LASER && !it.acknowledged }
                .take(3)
            spatialThreats.forEach { threat ->
                TacticalAlertBadge(
                    threat = threat,
                    onAcknowledge = { controller.acknowledgeThreat(threat.id) },
                )
            }
        }

        // 4. Predictive Risk Score Gauge + Optional 1-Tap Update Ready Pill (bottom of unobstructed map)
        if (layoutSpec.mode != HudLayoutMode.COMPACT_OVERLAY) {
            val bottomPad = if (layoutSpec.mode == HudLayoutMode.BOTTOM_CARD) (layoutSpec.bottomCardHeightDp + 14f).dp else 10.dp
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = leftPad, bottom = bottomPad, end = 56.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (engineState.showRiskScoreGauge) {
                    RiskScorePill(
                        score = engineState.riskScore,
                        label = engineState.riskLabel,
                    )
                }
                val readyUpd = updateState as? UpdateState.ReadyToInstall
                if (readyUpd != null) {
                    Surface(
                        onClick = controller::installReadyUpdate,
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xEE071E26),
                        border = BorderStroke(1.2.dp, AccentCyan),
                    ) {
                        Text(
                            text = "⬆ ${readyUpd.release.tagName} Ready · Install",
                            color = AccentCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        )
                    }
                }
            }
        }

        // 5. Critical Alert Visual Screen-Edge Flash
        AnimatedVisibility(
            visible = showFlashFrame,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(6.dp, AccentRed.copy(alpha = 0.85f)),
            )
        }

        // 6. Full-Screen Module Master Motorsport Obsidian Settings Studio
        if (showSettingsStudio) {
            ObsidianSettingsStudio(
                controller = controller,
                onToggleFloatingHud = toggleFloatingHud,
                onLaunchWaze = onLaunchWaze,
                onEnterPip = {
                    showSettingsStudio = false
                    onEnterPip()
                },
                onClose = { showSettingsStudio = false },
            )
        }

        // 7. Highway Radar–style Back Button Action Dialog
        if (showBackDialog) {
            Dialog(onDismissRequest = { showBackDialog = false }) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Obsidian.Card,
                    border = BorderStroke(1.dp, Obsidian.BorderHi),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("Back Button Action", color = Obsidian.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text("Choose what OpenRadar should do next:", color = Obsidian.TextSecondary, fontSize = 12.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    showBackDialog = false
                                    onMoveToBackground()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color.Black),
                                modifier = Modifier.weight(1f),
                            ) { Text("Background", fontSize = 11.5.sp, fontWeight = FontWeight.Bold) }
                            OutlinedButton(
                                onClick = {
                                    showBackDialog = false
                                    onEnterPip()
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("PiP", color = Obsidian.TextPrimary, fontSize = 11.5.sp) }
                            OutlinedButton(
                                onClick = {
                                    showBackDialog = false
                                    onShutdownApp()
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("Shutdown", color = Obsidian.Crimson, fontSize = 11.5.sp) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TacticalAlertBadge(
    threat: MapThreat,
    onAcknowledge: () -> Unit,
) {
    val accent = when (threat.severity) {
        ThreatSeverity.CRITICAL -> AccentRed
        ThreatSeverity.HIGH -> Color(0xFFF97316)
        ThreatSeverity.MEDIUM -> Color(0xFFFACC15)
        ThreatSeverity.ADVISORY -> AccentCyan
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color(0xE00D1422),
        border = BorderStroke(1.dp, if (threat.muted) PanelBorder else accent.copy(alpha = 0.7f)),
        modifier = Modifier.clickable(onClick = onAcknowledge),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 1–5 Severity Dots (HR Parity)
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                for (i in 1..5) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(if (i <= threat.severityDots) accent else Color(0xFF1E293B)),
                    )
                }
            }
            Column {
                Text(
                    text = threat.title,
                    color = if (threat.muted) TextMuted else TextPrimary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (threat.subtitle.isNotBlank()) {
                    Text(
                        text = threat.subtitle + " · Tap to mute",
                        color = TextMuted,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun RiskScorePill(
    score: Double,
    label: String,
    modifier: Modifier = Modifier,
) {
    val color = when {
        score >= 7.0 -> AccentRed
        score >= 4.0 -> AccentAmber
        else -> AccentGreen
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = PanelBg,
        border = BorderStroke(1.dp, color.copy(alpha = 0.55f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(color))
            Text(
                text = "RISK ${String.format(Locale.US, "%.1f", score)}",
                color = color,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Black,
            )
            Text(label, color = TextMuted, fontSize = 9.5.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun RadarBogeyBanner(
    bogey: RadarBogey,
    extraCount: Int,
    onMuteRd: () -> Unit,
    onLockoutRd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = when {
        bogey.muted -> TextMuted
        bogey.band == RadarBand.LASER || bogey.band == RadarBand.KA || bogey.band == RadarBand.KA_POP -> AccentRed
        bogey.band == RadarBand.K || bogey.band == RadarBand.MRCD || bogey.band == RadarBand.MRCT -> AccentAmber
        else -> AccentCyan
    }
    val dirArrow = when (bogey.direction) {
        RadarDirection.FRONT -> "▲ FRONT"
        RadarDirection.SIDE -> "◄► SIDE"
        RadarDirection.REAR -> "▼ REAR"
        RadarDirection.UNKNOWN -> "•"
    }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = Color(0xEE111827),
        border = BorderStroke(1.5.dp, accent),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "${bogey.band.name} ${bogey.frequencyLabel}",
                        color = accent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(dirArrow, color = TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    if (extraCount > 0) {
                        Text("+$extraCount", color = AccentAmber, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    if (bogey.muted) {
                        Text(
                            text = if (bogey.lockedOut) "LOCKED" else "MUTED",
                            color = TextMuted,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (i in 0 until 8) {
                        val filled = i < bogey.signalStrength
                        val segColor = when {
                            !filled -> Color(0xFF1E293B)
                            i >= 6 -> AccentRed
                            i >= 3 -> AccentAmber
                            else -> AccentGreen
                        }
                        Box(
                            modifier = Modifier
                                .width(14.dp)
                                .height(6.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(segColor),
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(
                    onClick = onMuteRd,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, PanelBorder),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp),
                ) {
                    Text("MUTE", color = TextPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
                if (bogey.band != RadarBand.LASER) {
                    OutlinedButton(
                        onClick = onLockoutRd,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, AccentAmber),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text("LOCK", color = AccentAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

private data class SpeedingBorderStyle(
    val outerBorder: BorderStroke,
    val podBorder: BorderStroke,
    val podBg: Color,
    val speedColor: Color,
    val accentColor: Color?,
)

@Composable
private fun rememberSpeedingBorderStyle(tier: SpeedingTier): SpeedingBorderStyle {
    return when (tier) {
        SpeedingTier.NONE -> SpeedingBorderStyle(
            outerBorder = BorderStroke(1.dp, PanelBorder),
            podBorder = BorderStroke(1.dp, Color(0xFF1F304A)),
            podBg = Color(0xCC0D1626),
            speedColor = TextPrimary,
            accentColor = null,
        )

        SpeedingTier.CAUTION_YELLOW -> {
            val transition = rememberInfiniteTransition(label = "speeding_caution_pulse")
            val pulse by transition.animateFloat(
                initialValue = 0.32f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 720, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "caution_alpha",
            )
            SpeedingBorderStyle(
                outerBorder = BorderStroke(2.2.dp, AccentYellow.copy(alpha = pulse)),
                podBorder = BorderStroke(2.dp, AccentYellow.copy(alpha = (pulse * 0.95f).coerceIn(0.32f, 1f))),
                podBg = Color(0xCC1A1809).copy(alpha = 0.84f + 0.10f * pulse),
                speedColor = AccentYellow,
                accentColor = AccentYellow,
            )
        }

        SpeedingTier.SEVERE_RED -> {
            val transition = rememberInfiniteTransition(label = "speeding_severe_pulse")
            val pulse by transition.animateFloat(
                initialValue = 0.28f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 380, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "severe_alpha",
            )
            SpeedingBorderStyle(
                outerBorder = BorderStroke(2.8.dp, AccentRed.copy(alpha = pulse)),
                podBorder = BorderStroke(2.4.dp, AccentRed.copy(alpha = pulse)),
                podBg = Color(0xCC240B0E).copy(alpha = 0.85f + 0.12f * pulse),
                speedColor = AccentRed,
                accentColor = AccentRed,
            )
        }
    }
}

@Composable
private fun LeftTacticalSideRail(
    state: EngineState,
    railWidthDp: Float,
    dense: Boolean,
    topClearanceDp: Int,
    cautionOffset: Int,
    severeOffset: Int,
    speedLimitPosition: SpeedLimitPosition,
    showStreet: Boolean,
    onToggleMute: () -> Unit,
    onToggleTheme: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val speed = if (state.unitMetric) {
        state.pose?.speedKph?.roundToInt() ?: 0
    } else {
        state.pose?.speedMph?.roundToInt() ?: 0
    }
    val psl = state.postedSpeedLimitMps?.let {
        (it * if (state.unitMetric) MPS_TO_KPH else MPS_TO_MPH).roundToInt()
    }
    val speedingTier = SpeedingEvaluator.evaluate(
        currentSpeed = speed,
        speedLimit = psl,
        cautionOffset = cautionOffset,
        severeOffset = severeOffset,
    )
    val overDelta = if (psl != null && speed > psl) speed - psl else 0
    val pulseStyle = rememberSpeedingBorderStyle(speedingTier)

    Surface(
        modifier = modifier.width(railWidthDp.dp),
        shape = RoundedCornerShape(14.dp),
        color = PanelBg,
        border = pulseStyle.outerBorder,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 8.dp, end = 8.dp, top = (8 + topClearanceDp.coerceIn(0, 80)).dp, bottom = 6.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top Telemetry Header (GPS Lock + Detector Link)
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GpsHealthDot(state.health)
                    Text(
                        text = formatGpsBadge(state),
                        color = TextPrimary,
                        fontSize = if (dense) 11.sp else 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = state.detectorLabel,
                    color = if (state.detectorConnected) AccentCyan else TextMuted,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                HorizontalDivider(color = PanelBorder.copy(alpha = 0.7f), modifier = Modifier.padding(top = 3.dp))
            }

            // Center Speed + Tucked Speed Limit Pod (fills left rail cleanly with zero wasted space)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = pulseStyle.podBg,
                    border = pulseStyle.podBorder,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(if (dense) 6.dp else 8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = if (dense) 8.dp else 10.dp),
                    ) {
                        val speedBlock: @Composable () -> Unit = {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "$speed",
                                    color = pulseStyle.speedColor,
                                    fontSize = if (dense) 44.sp else 54.sp,
                                    fontWeight = FontWeight.Black,
                                    fontFamily = FontFamily.Monospace,
                                    lineHeight = if (dense) 44.sp else 54.sp,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = if (state.unitMetric) "KM/H" else "MPH",
                                        color = pulseStyle.accentColor ?: TextMuted,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.8.sp,
                                    )
                                    if (speedingTier != SpeedingTier.NONE && overDelta > 0) {
                                        val deltaAccent = pulseStyle.accentColor ?: AccentRed
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(deltaAccent.copy(alpha = 0.22f))
                                                .border(1.dp, deltaAccent.copy(alpha = 0.85f), RoundedCornerShape(4.dp))
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                        ) {
                                            Text(
                                                text = "+$overDelta",
                                                color = deltaAccent,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Black,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        val limitBlock: @Composable () -> Unit = {
                            PslSignCard(
                                limitValue = psl,
                                dense = dense,
                                speedingTier = speedingTier,
                            )
                        }

                        if (speedLimitPosition == SpeedLimitPosition.ABOVE) {
                            limitBlock()
                            speedBlock()
                        } else {
                            speedBlock()
                            limitBlock()
                        }
                    }
                }

                if (showStreet && !state.currentStreetName.isNullOrBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = state.currentStreetName!!,
                        color = TextMuted,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 13.sp,
                    )
                }
            }

            // Bottom Quick Controls
            Column {
                HorizontalDivider(color = PanelBorder.copy(alpha = 0.7f), modifier = Modifier.padding(bottom = 3.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    IconButton(onClick = onToggleMute, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = if (state.audioMuted) {
                                Icons.AutoMirrored.Filled.VolumeOff
                            } else {
                                Icons.AutoMirrored.Filled.VolumeUp
                            },
                            contentDescription = "Mute",
                            tint = if (state.audioMuted) AccentAmber else TextPrimary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = onToggleTheme, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = if (state.darkTheme) Icons.Default.LightMode else Icons.Default.DarkMode,
                            contentDescription = "Theme",
                            tint = TextPrimary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = onOpenSettings, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Settings Studio",
                            tint = AccentCyan,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactCornerHud(
    state: EngineState,
    freePanMode: Boolean,
    onRecenter: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.padding(6.dp)) {
        Surface(
            modifier = Modifier.align(Alignment.TopStart),
            shape = RoundedCornerShape(10.dp),
            color = PanelBg,
            border = BorderStroke(1.dp, PanelBorder),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                GpsHealthDot(state.health)
                val speed = if (state.unitMetric) state.pose?.speedKph?.roundToInt() ?: 0 else state.pose?.speedMph?.roundToInt() ?: 0
                Text(
                    text = "$speed ${if (state.unitMetric) "km/h" else "mph"}",
                    color = TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Row(
            modifier = Modifier.align(Alignment.TopEnd),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (freePanMode) {
                SmallMapButton(onClick = onRecenter, highlight = true) {
                    Icon(Icons.Default.MyLocation, "Recenter", tint = AccentCyan, modifier = Modifier.size(18.dp))
                }
            }
            SmallMapButton(onClick = onOpenSettings) {
                Icon(Icons.Default.Settings, "Settings", tint = TextPrimary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun TopStatusBanner(state: EngineState, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = PanelBg,
        border = BorderStroke(1.dp, PanelBorder),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GpsHealthDot(state.health)
                Text(formatGpsBadge(state), color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            Text(
                text = state.currentStreetName ?: state.manifestName,
                color = TextMuted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BottomTacticalCard(
    state: EngineState,
    cardHeightDp: Float,
    cautionOffset: Int,
    severeOffset: Int,
    onToggleMute: () -> Unit,
    onToggleTheme: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val speed = if (state.unitMetric) state.pose?.speedKph?.roundToInt() ?: 0 else state.pose?.speedMph?.roundToInt() ?: 0
    val psl = state.postedSpeedLimitMps?.let {
        (it * if (state.unitMetric) MPS_TO_KPH else MPS_TO_MPH).roundToInt()
    }
    val speedingTier = SpeedingEvaluator.evaluate(
        currentSpeed = speed,
        speedLimit = psl,
        cautionOffset = cautionOffset,
        severeOffset = severeOffset,
    )
    val overDelta = if (psl != null && speed > psl) speed - psl else 0
    val pulseStyle = rememberSpeedingBorderStyle(speedingTier)

    Surface(
        modifier = modifier.height(cardHeightDp.dp),
        shape = RoundedCornerShape(16.dp),
        color = PanelBg,
        border = pulseStyle.outerBorder,
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column {
                    Text(
                        text = "$speed",
                        color = pulseStyle.speedColor,
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 46.sp,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            if (state.unitMetric) "KM/H" else "MPH",
                            color = pulseStyle.accentColor ?: TextMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        if (speedingTier != SpeedingTier.NONE && overDelta > 0) {
                            Text(
                                text = "+$overDelta",
                                color = pulseStyle.accentColor ?: AccentRed,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
                if (psl != null) {
                    PslSignCard(limitValue = psl, dense = true, speedingTier = speedingTier)
                }
            }

            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    state.detectorLabel,
                    color = if (state.detectorConnected) AccentCyan else TextMuted,
                    fontSize = 11.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(onClick = onToggleMute, modifier = Modifier.size(38.dp)) {
                        Icon(
                            if (state.audioMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                            "Mute",
                            tint = if (state.audioMuted) AccentAmber else TextPrimary,
                        )
                    }
                    IconButton(onClick = onToggleTheme, modifier = Modifier.size(38.dp)) {
                        Icon(
                            if (state.darkTheme) Icons.Default.LightMode else Icons.Default.DarkMode,
                            "Theme",
                            tint = TextPrimary,
                        )
                    }
                    IconButton(onClick = onOpenSettings, modifier = Modifier.size(38.dp)) {
                        Icon(Icons.Default.Settings, "Settings Studio", tint = AccentCyan)
                    }
                }
            }
        }
    }
}

@Composable
private fun RightMapControlStrip(
    freePanMode: Boolean,
    terrainEnabled: Boolean,
    weatherEnabled: Boolean,
    floatingHudRunning: Boolean,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onRecenter: () -> Unit,
    onToggleTerrain: () -> Unit,
    onToggleWeather: () -> Unit,
    onToggleFloatingHud: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SmallMapButton(onClick = onZoomIn) {
            Icon(Icons.Default.Add, "Zoom In", tint = TextPrimary, modifier = Modifier.size(20.dp))
        }
        SmallMapButton(onClick = onZoomOut) {
            Icon(Icons.Default.Remove, "Zoom Out", tint = TextPrimary, modifier = Modifier.size(20.dp))
        }
        SmallMapButton(onClick = onRecenter, highlight = freePanMode) {
            Icon(
                Icons.Default.MyLocation,
                "Recenter",
                tint = if (freePanMode) AccentCyan else TextPrimary,
                modifier = Modifier.size(20.dp),
            )
        }
        SmallMapButton(onClick = onToggleTerrain, highlight = terrainEnabled) {
            Icon(
                Icons.Default.Terrain,
                "3D Terrain",
                tint = if (terrainEnabled) AccentGreen else TextMuted,
                modifier = Modifier.size(20.dp),
            )
        }
        SmallMapButton(onClick = onToggleWeather, highlight = weatherEnabled) {
            Icon(
                Icons.Default.WaterDrop,
                "Weather Radar",
                tint = if (weatherEnabled) AccentCyan else TextMuted,
                modifier = Modifier.size(20.dp),
            )
        }
        SmallMapButton(onClick = onToggleFloatingHud, highlight = floatingHudRunning) {
            Icon(
                Icons.Default.Layers,
                "Floating HUD",
                tint = if (floatingHudRunning) AccentAmber else TextMuted,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun SmallMapButton(
    onClick: () -> Unit,
    highlight: Boolean = false,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(38.dp),
        shape = RoundedCornerShape(10.dp),
        color = PanelBg,
        border = BorderStroke(1.dp, if (highlight) AccentCyan else PanelBorder),
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}

@Composable
private fun GpsHealthDot(health: GpsHealthState) {
    val color = when (health) {
        GpsHealthState.RACEBOX_LOCK -> AccentCyan
        GpsHealthState.SYSTEM_LOCK -> AccentGreen
        GpsHealthState.ACQUIRING -> AccentAmber
        GpsHealthState.NO_FIX -> AccentRed
    }
    Box(
        modifier = Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(color),
    )
}

@Composable
private fun PslSignCard(
    limitValue: Int?,
    dense: Boolean,
    speedingTier: SpeedingTier,
) {
    if (limitValue == null) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(Color(0xFF0A101C))
                .border(1.dp, PanelBorder, RoundedCornerShape(7.dp))
                .padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "LIMIT  --",
                color = TextMuted.copy(alpha = 0.7f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.6.sp,
            )
        }
        return
    }

    val outerRingColor = when (speedingTier) {
        SpeedingTier.SEVERE_RED -> AccentRed
        SpeedingTier.CAUTION_YELLOW -> AccentYellow
        SpeedingTier.NONE -> Color(0xFF334155)
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFFF8FAFC))
            .border(
                width = if (speedingTier == SpeedingTier.NONE) 1.5.dp else 2.dp,
                color = outerRingColor,
                shape = RoundedCornerShape(8.dp),
            )
            .padding(2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .border(1.5.dp, Color(0xFF0F172A), RoundedCornerShape(6.dp))
                .padding(
                    horizontal = if (dense) 12.dp else 14.dp,
                    vertical = if (dense) 3.dp else 4.dp,
                ),
        ) {
            Text(
                text = "SPEED LIMIT",
                color = Color(0xFF0F172A),
                fontSize = if (dense) 7.sp else 8.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.5.sp,
                lineHeight = 8.sp,
            )
            Text(
                text = "$limitValue",
                color = Color(0xFF020617),
                fontSize = if (dense) 22.sp else 26.sp,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace,
                lineHeight = if (dense) 23.sp else 27.sp,
            )
        }
    }
}

private fun formatGpsBadge(state: EngineState): String {
    val hz = state.gpsRateHz.roundToInt()
    return when (state.health) {
        GpsHealthState.RACEBOX_LOCK -> if (hz >= 2) "RB ${hz}Hz" else "RB LOCK"
        GpsHealthState.SYSTEM_LOCK -> if (hz >= 2) "GPS ${hz}Hz" else "GPS LOCK"
        GpsHealthState.ACQUIRING -> "ACQUIRING"
        GpsHealthState.NO_FIX -> "NO GPS"
    }
}

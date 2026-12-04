package com.openradar.app.ui.hud

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.openradar.app.engine.RadarEngineController
import com.openradar.app.overlay.FloatingHudService
import com.openradar.app.ui.map.LockstepMapSurface
import com.openradar.core.data.ManifestLoadState
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.viewport.HudLayoutMode
import com.openradar.core.engine.viewport.ViewportCenteringSolver
import com.openradar.core.radar.DetectorStatus
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarBogey
import com.openradar.core.radar.RadarDirection
import kotlin.math.roundToInt

private val PanelBg = Color(0xE60B111C)
private val PanelBorder = Color(0xFF1E2D45)
private val AccentCyan = Color(0xFF00D4FF)
private val AccentGreen = Color(0xFF22C55E)
private val AccentAmber = Color(0xFFF59E0B)
private val AccentRed = Color(0xFFEF4444)
private val TextPrimary = Color(0xFFF8FAFC)
private val TextMuted = Color(0xFF94A3B8)

@Composable
fun TacticalHudScreen(
    controller: RadarEngineController,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val engineState by controller.engineState.collectAsState()
    val manifestState by controller.manifestState.collectAsState()
    val detectorStatus by controller.detectorStatus.collectAsState()
    val unidenBleEnabled by controller.unidenBleEnabled.collectAsState()
    val directBleEnabled by controller.directRaceBoxBleEnabled.collectAsState()
    val simulationEnabled by controller.simulationEnabled.collectAsState()
    val externalBridgeDetected by controller.externalBridgeDetected.collectAsState()
    val lockoutCount by controller.lockoutCount.collectAsState()
    val resolvedWeatherUrl by controller.resolvedWeatherTileUrl.collectAsState()
    val floatingHudRunning by controller.floatingHudRunning.collectAsState()

    var manualZoomDelta by remember { mutableFloatStateOf(0f) }
    var recenterNonce by remember { mutableIntStateOf(0) }
    var freePanMode by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }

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

        // 1. Full-bleed 60 FPS Lockstep MapLibre Surface (true visible-viewport centered)
        LockstepMapSurface(
            controller = controller,
            engineState = engineState,
            layoutSpec = layoutSpec,
            styleUri = activeStyleUri,
            terrainUrl = manifestState.manifest.terrainHillshade?.urlTemplate,
            weatherTileUrl = resolvedWeatherUrl,
            weatherMaxZoom = manifestState.manifest.weather?.maxZoom ?: 7,
            heatmapUrl = manifestState.manifest.heatmap?.urlTemplate,
            heatmapOpacity = manifestState.manifest.heatmap?.opacity ?: 0.55f,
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
                    onToggleMute = controller::toggleMute,
                    onToggleTheme = controller::toggleDarkTheme,
                    onOpenSettings = { showSettingsDialog = true },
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
                    onOpenSettings = { showSettingsDialog = true },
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
                    onToggleMute = controller::toggleMute,
                    onToggleTheme = controller::toggleDarkTheme,
                    onOpenSettings = { showSettingsDialog = true },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }

        // 3. Live Uniden Radar Detector Bogey Tactical Banner (positioned inside unobstructed viewport)
        val primaryBogey = detectorStatus.activeBogeys.firstOrNull()
        if (primaryBogey != null) {
            val leftPad = if (layoutSpec.mode == HudLayoutMode.SIDE_RAIL_LEFT) {
                (layoutSpec.railWidthDp + 12f).dp
            } else 10.dp
            val topPad = if (layoutSpec.mode == HudLayoutMode.BOTTOM_CARD) 56.dp else 8.dp
            RadarBogeyBanner(
                bogey = primaryBogey,
                extraCount = (detectorStatus.activeBogeys.size - 1).coerceAtLeast(0),
                onMuteRd = controller::muteDetector,
                onLockoutRd = { controller.lockoutPrimaryBogey() },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = leftPad, top = topPad, end = 56.dp),
            )
        }

        // 4. Drop-In Data Sources & Controls Dialog
        if (showSettingsDialog) {
            SourcesAndSettingsDialog(
                manifestState = manifestState,
                engineState = engineState,
                detectorStatus = detectorStatus,
                unidenBleEnabled = unidenBleEnabled,
                lockoutCount = lockoutCount,
                directBleEnabled = directBleEnabled,
                externalBridgeDetected = externalBridgeDetected,
                simulationEnabled = simulationEnabled,
                floatingHudRunning = floatingHudRunning,
                onLoadManifestUrl = controller::loadManifestUrl,
                onResetManifest = controller::resetManifestToDefaults,
                onToggleUnidenBle = controller::setUnidenBleEnabled,
                onClearLockouts = controller::clearAllLockouts,
                onToggleDirectBle = controller::setDirectRaceBoxBleEnabled,
                onToggleTerrain = controller::toggleTerrainOverlay,
                onToggleWeather = controller::toggleWeatherOverlay,
                onToggleTheme = controller::toggleDarkTheme,
                onToggleFloatingHud = toggleFloatingHud,
                onToggleSimulation = controller::setSimulationEnabled,
                onDismiss = { showSettingsDialog = false },
            )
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
                    Text(
                        text = dirArrow,
                        color = TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (extraCount > 0) {
                        Text(
                            text = "+$extraCount",
                            color = AccentAmber,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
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
                // 8-segment hardware signal bar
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
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp),
                ) {
                    Text("MUTE", color = TextPrimary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
                if (bogey.band != RadarBand.LASER) {
                    OutlinedButton(
                        onClick = onLockoutRd,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, AccentAmber),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text("LOCK", color = AccentAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun LeftTacticalSideRail(
    state: EngineState,
    railWidthDp: Float,
    dense: Boolean,
    onToggleMute: () -> Unit,
    onToggleTheme: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.width(railWidthDp.dp),
        shape = RoundedCornerShape(14.dp),
        color = PanelBg,
        border = BorderStroke(1.dp, PanelBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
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
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth(),
            ) {
                val speedMph = state.pose?.speedMph?.roundToInt() ?: 0
                val pslMph = state.postedSpeedLimitMps?.times(MPS_TO_MPH)?.roundToInt()
                val speeding = pslMph != null && speedMph >= pslMph + 10

                Text(
                    text = "$speedMph",
                    color = if (speeding) AccentRed else TextPrimary,
                    fontSize = if (dense) 42.sp else 52.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = if (dense) 44.sp else 54.sp,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("MPH", color = TextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    if (pslMph != null) {
                        PslSignBadge(pslMph)
                    }
                }

                val topThreat = state.activeThreats.firstOrNull { !it.muted } ?: state.activeThreats.firstOrNull()
                if (topThreat != null) {
                    Spacer(Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x33F97316))
                            .border(1.dp, Color(0x88F97316), RoundedCornerShape(8.dp))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    ) {
                        Column {
                            Text(
                                text = topThreat.title,
                                color = Color(0xFFFDBA74),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (topThreat.subtitle.isNotBlank()) {
                                Text(
                                    text = topThreat.subtitle,
                                    color = TextPrimary,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                } else if (!state.currentStreetName.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = state.currentStreetName!!,
                        color = TextMuted,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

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
                        contentDescription = "Sources & Settings",
                        tint = AccentCyan,
                        modifier = Modifier.size(18.dp),
                    )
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
                val speedMph = state.pose?.speedMph?.roundToInt() ?: 0
                Text(
                    text = "$speedMph mph",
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
                text = state.activeThreats.firstOrNull()?.let { "${it.title} · ${it.subtitle}" }
                    ?: state.currentStreetName
                    ?: state.manifestName,
                color = if (state.activeThreats.isNotEmpty()) Color(0xFFFDBA74) else TextMuted,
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
    onToggleMute: () -> Unit,
    onToggleTheme: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.height(cardHeightDp.dp),
        shape = RoundedCornerShape(16.dp),
        color = PanelBg,
        border = BorderStroke(1.dp, PanelBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val speedMph = state.pose?.speedMph?.roundToInt() ?: 0
                Column {
                    Text(
                        text = "$speedMph",
                        color = TextPrimary,
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 46.sp,
                    )
                    Text("MPH", color = TextMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
                val pslMph = state.postedSpeedLimitMps?.times(MPS_TO_MPH)?.roundToInt()
                if (pslMph != null) {
                    PslSignBadge(pslMph)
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
                            if (state.audioMuted) {
                                Icons.AutoMirrored.Filled.VolumeOff
                            } else {
                                Icons.AutoMirrored.Filled.VolumeUp
                            },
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
                        Icon(Icons.Default.Settings, "Sources & Settings", tint = AccentCyan)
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
        Box(contentAlignment = Alignment.Center) {
            content()
        }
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
private fun PslSignBadge(limitMph: Int) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Color.White)
            .border(1.5.dp, Color.Black, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "$limitMph",
            color = Color.Black,
            fontSize = 14.sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun SourcesAndSettingsDialog(
    manifestState: ManifestLoadState,
    engineState: EngineState,
    detectorStatus: DetectorStatus,
    unidenBleEnabled: Boolean,
    lockoutCount: Int,
    directBleEnabled: Boolean,
    externalBridgeDetected: Boolean,
    simulationEnabled: Boolean,
    floatingHudRunning: Boolean,
    onLoadManifestUrl: (String) -> Unit,
    onResetManifest: () -> Unit,
    onToggleUnidenBle: (Boolean) -> Unit,
    onClearLockouts: () -> Unit,
    onToggleDirectBle: (Boolean) -> Unit,
    onToggleTerrain: () -> Unit,
    onToggleWeather: () -> Unit,
    onToggleTheme: () -> Unit,
    onToggleFloatingHud: () -> Unit,
    onToggleSimulation: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var urlInput by remember { mutableStateOf(manifestState.sourceUrl ?: "") }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Color(0xFF0F172A),
            border = BorderStroke(1.dp, PanelBorder),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("OpenRadar Sources & Engine", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(manifestState.statusMessage, color = AccentCyan, fontSize = 12.sp)
                if (manifestState.lastError != null) {
                    Text(manifestState.lastError!!, color = AccentRed, fontSize = 11.sp)
                }

                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    label = { Text("Drop-In Manifest URL (WHM / file://)", fontSize = 12.sp) },
                    placeholder = { Text("https://data.yourdomain.com/manifest.json", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { onLoadManifestUrl(urlInput) },
                        colors = ButtonDefaults.buttonColors(containerColor = AccentCyan, contentColor = Color.Black),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Load Manifest", fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = {
                        urlInput = ""
                        onResetManifest()
                    }) {
                        Text("Open Defaults")
                    }
                }

                HorizontalDivider(color = PanelBorder)

                SettingToggleRow(
                    title = "Uniden R8/R4/R9 Direct BLE",
                    subtitle = "${detectorStatus.displayName} · ${detectorStatus.connectionState.name} · $lockoutCount GPS lockouts",
                    checked = unidenBleEnabled,
                    onCheckedChange = onToggleUnidenBle,
                )
                if (lockoutCount > 0) {
                    OutlinedButton(onClick = onClearLockouts, modifier = Modifier.fillMaxWidth()) {
                        Text("Clear $lockoutCount GPS Auto-Lockouts", color = AccentAmber, fontSize = 12.sp)
                    }
                }

                SettingToggleRow(
                    title = "Direct RaceBox 25 Hz BLE",
                    subtitle = if (externalBridgeDetected) "Paused — StingerLauncher high-rate bridge active" else "Scan & connect directly to RaceBox Mini",
                    checked = directBleEnabled,
                    onCheckedChange = onToggleDirectBle,
                )
                SettingToggleRow(
                    title = "Floating HUD Overlay (Maps / Waze)",
                    subtitle = if (floatingHudRunning) "Overlay active — tap × on pill to dismiss" else "Launch draggable speed/RD pill over navigation apps",
                    checked = floatingHudRunning,
                    onCheckedChange = { onToggleFloatingHud() },
                )
                SettingToggleRow(
                    title = "Weather Radar Overlay",
                    subtitle = "Live RainViewer / custom XYZ precipitation layer",
                    checked = engineState.weatherOverlayEnabled,
                    onCheckedChange = { onToggleWeather() },
                )
                SettingToggleRow(
                    title = "3D Terrain Relief",
                    subtitle = "Terrarium DEM hillshade layer",
                    checked = engineState.terrainOverlayEnabled,
                    onCheckedChange = { onToggleTerrain() },
                )
                SettingToggleRow(
                    title = "Tactical Night Map",
                    subtitle = "High-contrast dark WME road palette",
                    checked = engineState.darkTheme,
                    onCheckedChange = { onToggleTheme() },
                )
                SettingToggleRow(
                    title = "Simulate 70 mph Highway Drive (25 Hz)",
                    subtitle = "Test 60 FPS lockstep sync, Uniden R8w Ka bogey, patrol aircraft & Floating HUD",
                    checked = simulationEnabled,
                    onCheckedChange = onToggleSimulation,
                )

                HorizontalDivider(color = PanelBorder)
                Text(
                    text = "Active Layers: Basemap=${manifestState.manifest.name} · Roads=${manifestState.manifest.roadsPsl?.type ?: "none"} · Aircraft=${manifestState.manifest.aircraft.type}",
                    color = TextMuted,
                    fontSize = 11.sp,
                )

                Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                    Text("Done")
                }
            }
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = TextMuted, fontSize = 11.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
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

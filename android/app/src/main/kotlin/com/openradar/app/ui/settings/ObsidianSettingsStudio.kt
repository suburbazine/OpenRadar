package com.openradar.app.ui.settings

import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GpsFixed
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openradar.app.BuildConfig
import com.openradar.app.engine.RadarEngineController
import com.openradar.app.offline.OfflineDownloadProgress
import com.openradar.app.offline.OfflineMapRegionManager
import com.openradar.app.voice.VoiceListenMode
import com.openradar.app.voice.VoiceListenerState
import com.openradar.app.ui.obsidian.AnchoredVerticalScrollColumn
import com.openradar.app.ui.obsidian.Obsidian
import com.openradar.app.ui.obsidian.ObsidianChipSelector
import com.openradar.app.ui.obsidian.ObsidianCollapsibleCard
import com.openradar.app.ui.obsidian.ObsidianDrawerNavRow
import com.openradar.app.ui.obsidian.ObsidianDrawerSectionLabel
import com.openradar.app.ui.obsidian.ObsidianHeroStrip
import com.openradar.app.ui.obsidian.ObsidianMetricTile
import com.openradar.app.ui.obsidian.ObsidianSectionCard
import com.openradar.app.ui.obsidian.ObsidianSliderRow
import com.openradar.app.ui.obsidian.ObsidianStatusPill
import com.openradar.app.ui.obsidian.ObsidianToggleRow
import com.openradar.core.audio.AlertSoundCategory
import com.openradar.core.audio.TtsEngineState
import com.openradar.core.data.offline.OfflineRegionPackMeta
import com.openradar.core.data.sabre.SabrePluginState
import com.openradar.core.data.update.UpdateState
import com.openradar.core.data.weather.ResolvedWeatherTiles
import com.openradar.core.data.weather.WeatherTileResolver
import com.openradar.core.engine.ar.ArCameraLens
import com.openradar.core.engine.ar.ArDisplayMode
import com.openradar.core.engine.ar.CommaArConnectionStatus
import com.openradar.core.engine.ar.DashcamStorageMode
import com.openradar.core.engine.ar.CommaArLinkState
import com.openradar.core.engine.ar.CommaLeadAssistState
import com.openradar.core.engine.ar.LeadAssistAlertKind
import com.openradar.core.engine.ar.LeadAssistSensitivity
import com.openradar.core.engine.ar.TboxBridgeLinkStatus
import com.openradar.core.engine.ar.TboxVisionSnapshot
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import com.openradar.core.engine.rally.RallyCopilotState
import com.openradar.core.engine.settings.AudioStreamMode
import com.openradar.core.engine.settings.BackButtonAction
import com.openradar.core.engine.settings.DetectorDriverMode
import com.openradar.core.engine.threat.PotholeSensitivity
import com.openradar.core.engine.settings.DrivingMode
import com.openradar.core.engine.settings.FrequencyRule
import com.openradar.core.engine.settings.FrequencyRuleAction
import com.openradar.core.engine.settings.MapEngineMode
import com.openradar.core.engine.settings.MesonetNexradLayer
import com.openradar.core.engine.settings.RadarSmoothingMode
import com.openradar.core.engine.settings.SpeedLimitPosition
import com.openradar.core.engine.settings.ThemeMode
import com.openradar.core.engine.settings.ToneProfile
import com.openradar.core.engine.settings.TtsVoiceAccent
import com.openradar.core.engine.settings.UnitSystem
import com.openradar.core.engine.settings.WeatherProviderMode
import com.openradar.core.radar.DetectorConnectionState
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

private enum class SettingsCategory(
    val group: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val accent: Color,
) {
    DISPLAY("MAP & DISPLAY", "Display & Theme", "Auto sun, units, tilt, rings & pill offset", Icons.Default.Map, Obsidian.Cyan),
    OVERLAYS("MAP & DISPLAY", "Overlays & Risk", "3D terrain, weather, heatmap & risk gauge", Icons.Default.Layers, Obsidian.Teal),
    NAV_RALLY("NAVIGATION & RALLY", "Navigation & Rally", "Turn-by-turn, CarPlay HUD & WRC co-pilot", Icons.Default.Navigation, Obsidian.Cyan),
    COMMA_AR("NAVIGATION & RALLY", "Comma AR Link", "Live C4 cameras, 3D nav arrows & sky radar", Icons.Default.Videocam, Obsidian.Emerald),
    OFFLINE("NAVIGATION & RALLY", "Offline Regions", "Preload maps, 3D buildings, PSL & rally roads", Icons.Default.Download, Obsidian.Emerald),
    ALERTS("RADAR & ALERTS", "Alerts & Filters", "Activation speed, ranges, cameras & aircraft", Icons.Default.NotificationsActive, Obsidian.Orange),
    DETECTORS("RADAR & ALERTS", "Radar Detectors", "Uniden R8/R4/R9, Valentine V1G2 & rules", Icons.Default.Radar, Obsidian.Crimson),
    LOCKOUTS("RADAR & ALERTS", "GPS Lockouts", "Auto-learn thresholds & lockout manager", Icons.Default.Lock, Obsidian.Amber),
    SOURCES("DATA SOURCES", "Manifest & Cameras", "Drop-in WHM manifest & ExCam database", Icons.Default.Cloud, Obsidian.Blue),
    GPS("DATA SOURCES", "GPS & Sensors", "RaceBox 25 Hz BLE, bridge & simulator", Icons.Default.GpsFixed, Obsidian.Emerald),
    AUDIO("SYSTEM & AUDIO", "Audio & Haptics", "Stream, tones, beeper, TTS & screen flash", Icons.AutoMirrored.Filled.VolumeUp, Obsidian.Violet),
    AUTOMATION("SYSTEM & AUDIO", "Profiles & Logs", "Settings packs, BT auto-start, Waze & log", Icons.Default.Tune, Obsidian.Rose),
}

/**
 * Full-screen Module Master Motorsport Obsidian Settings Studio.
 *
 * Uses a persistent 228 dp left sidebar on landscape/Tbox (>= 680 dp) and a slide-out
 * ModalNavigationDrawer on narrow portrait phones, keeping every Highway Radar parity
 * setting cleanly organized and zero-scroll-jump anchored.
 */
@Composable
fun ObsidianSettingsStudio(
    controller: RadarEngineController,
    onToggleFloatingHud: () -> Unit,
    onLaunchWaze: () -> Unit,
    onRequestAudioPermission: () -> Unit = {},
    onEnterPip: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val settings by controller.settings.collectAsState()
    val engineState by controller.engineState.collectAsState()
    val manifestState by controller.manifestState.collectAsState()
    val detectorStatus by controller.detectorStatus.collectAsState()
    val unidenHwSettings by controller.unidenHardwareSettings.collectAsState()
    val activeTempLockouts by controller.activeTempLockouts.collectAsState()
    val smartFilterSafetyOverride by controller.smartFilterSafetyOverride.collectAsState()
    val lockoutEntries by controller.lockoutEntries.collectAsState()
    val lockoutCount by controller.lockoutCount.collectAsState()
    val exCamCount by controller.exCamCount.collectAsState()
    val simulationEnabled by controller.simulationEnabled.collectAsState()
    val externalBridgeDetected by controller.externalBridgeDetected.collectAsState()
    val floatingHudRunning by controller.floatingHudRunning.collectAsState()
    val sightings by controller.sightings.collectAsState()
    val alertLog by controller.alertLog.collectAsState()
    val updateState by controller.updateState.collectAsState()
    val weatherResolution by controller.weatherResolution.collectAsState()
    val weatherRefreshing by controller.weatherRefreshing.collectAsState()
    val navigationState by controller.navigationState.collectAsState()
    val rallyState by controller.rallyState.collectAsState()
    val offlineRegions by controller.offlineRegions.collectAsState()
    val offlineProgress by controller.offlineDownloadProgress.collectAsState()
    val sabreState by controller.sabreState.collectAsState()
    val voiceState by controller.voiceState.collectAsState()
    val ttsState by controller.ttsState.collectAsState()
    val commaArState by controller.commaArState.collectAsState()
    val leadAssistState by controller.leadAssistState.collectAsState()
    val visionState by controller.visionState.collectAsState()
    val bridgeLinkStatus by controller.bridgeLinkStatus.collectAsState()
    val arHealthBusy by controller.arHealthTestBusy.collectAsState()
    val arHealthResult by controller.arHealthTestResult.collectAsState()

    var activeCategory by rememberSaveable { mutableStateOf(SettingsCategory.DISPLAY) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    BackHandler {
        if (drawerState.isOpen) {
            scope.launch { drawerState.close() }
        } else {
            onClose()
        }
    }

    val sidebarContent: @Composable (onSelect: (SettingsCategory) -> Unit) -> Unit = { onSelect ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Obsidian.Sidebar)
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(bottom = 14.dp),
        ) {
            // Obsidian Brand Header
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Obsidian.Card)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Obsidian.Cyan.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Default.Radar, null, tint = Obsidian.Cyan, modifier = Modifier.size(17.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text("OpenRadar Studio", color = Obsidian.TextPrimary, fontWeight = FontWeight.ExtraBold, fontSize = 14.sp)
                        Text("v${BuildConfig.VERSION_NAME} · ${engineState.activeProfileName}", color = Obsidian.TextSecondary, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val gpsColor = when (engineState.health) {
                        GpsHealthState.RACEBOX_LOCK -> Obsidian.Cyan
                        GpsHealthState.SYSTEM_LOCK -> Obsidian.Emerald
                        GpsHealthState.VISUAL_DR -> Obsidian.Violet
                        GpsHealthState.ACQUIRING -> Obsidian.Amber
                        GpsHealthState.NO_FIX -> Obsidian.Crimson
                    }
                    val gpsPillText = when {
                        engineState.health == GpsHealthState.VISUAL_DR -> "VIS DR"
                        engineState.activeSource == com.openradar.core.engine.model.GpsSourceKind.COMMA_GNSS ->
                            if (engineState.gpsRateHz >= 2.0) "C4 ${engineState.gpsRateHz.roundToInt()}Hz" else "C4 GPS"
                        engineState.gpsRateHz >= 2.0 -> "${engineState.gpsRateHz.roundToInt()} Hz"
                        else -> engineState.health.name.take(6)
                    }
                    ObsidianStatusPill(
                        label = gpsPillText,
                        color = gpsColor,
                    )
                    detectorStatus.voltageVolts?.let { v ->
                        ObsidianStatusPill(
                            label = String.format(Locale.US, "%.1fV", v),
                            color = if (v >= 12.0) Obsidian.Emerald else Obsidian.Amber,
                        )
                    }
                }
            }
            HorizontalDivider(color = Obsidian.Border)

            val groups = SettingsCategory.entries.groupBy { it.group }
            groups.forEach { (groupName, items) ->
                ObsidianDrawerSectionLabel(groupName)
                items.forEach { cat ->
                    val badge = when (cat) {
                        SettingsCategory.NAV_RALLY -> when {
                            navigationState.isActive && rallyState.active -> "BOTH"
                            navigationState.isActive -> "NAV"
                            rallyState.active -> "RALLY"
                            else -> null
                        }
                        SettingsCategory.COMMA_AR -> when (commaArState.status) {
                            CommaArConnectionStatus.STREAMING -> "LIVE"
                            CommaArConnectionStatus.CONNECTED_IDLE -> "IDLE"
                            CommaArConnectionStatus.DISCOVERING,
                            CommaArConnectionStatus.CONNECTING,
                            CommaArConnectionStatus.RECONNECTING -> "SCAN"
                            else -> null
                        }
                        SettingsCategory.OFFLINE -> when {
                            offlineProgress.active -> "${(offlineProgress.fraction * 100f).roundToInt()}%"
                            offlineRegions.isNotEmpty() -> "${offlineRegions.size}"
                            else -> null
                        }
                        SettingsCategory.SOURCES -> when {
                            sabreState.isConnected -> "WZ ${sabreState.liveAlertCount}"
                            sabreState.isInstalled -> "WZ"
                            else -> null
                        }
                        SettingsCategory.LOCKOUTS -> if (lockoutCount > 0) "$lockoutCount" else null
                        SettingsCategory.DETECTORS -> if (detectorStatus.connectionState == DetectorConnectionState.CONNECTED) "LINK" else null
                        SettingsCategory.AUTOMATION -> when (updateState) {
                            is UpdateState.ReadyToInstall -> "INST"
                            is UpdateState.Available, is UpdateState.Downloading -> "UPD"
                            else -> if (alertLog.isNotEmpty()) "${alertLog.size}" else null
                        }
                        else -> null
                    }
                    ObsidianDrawerNavRow(
                        title = cat.title,
                        subtitle = cat.subtitle,
                        icon = cat.icon,
                        accent = cat.accent,
                        selected = activeCategory == cat,
                        badge = badge,
                        onClick = { onSelect(cat) },
                    )
                }
            }
        }
    }

    val detailPane: @Composable (showBurger: Boolean) -> Unit = { showBurger ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Obsidian.Bg)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Compact Motorsport Top Header Bar
            Surface(
                color = Obsidian.Card,
                border = BorderStroke(1.dp, Obsidian.Border),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showBurger) {
                        IconButton(
                            onClick = { scope.launch { drawerState.open() } },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(Icons.Default.Menu, "Menu", tint = Obsidian.TextPrimary)
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(activeCategory.accent.copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(activeCategory.icon, null, tint = activeCategory.accent, modifier = Modifier.size(17.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(activeCategory.title, color = Obsidian.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1)
                        Text(activeCategory.subtitle, color = Obsidian.TextSecondary, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = onClose,
                        colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color(0xFF03131D)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp),
                    ) {
                        Icon(Icons.Default.Close, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("HUD", fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }
            }

            // Anchored Scroll Detail Body
            AnchoredVerticalScrollColumn(
                modifier = Modifier.fillMaxSize(),
                spacing = 10.dp,
                contentPadding = PaddingValues(12.dp),
            ) {
                when (activeCategory) {
                    SettingsCategory.DISPLAY -> DisplayAndThemePane(controller, settings)
                    SettingsCategory.OVERLAYS -> OverlaysAndRiskPane(
                        controller = controller,
                        settings = settings,
                        engineState = engineState,
                        historicalCount = sightings.size,
                        weatherResolution = weatherResolution,
                        weatherRefreshing = weatherRefreshing,
                    )
                    SettingsCategory.NAV_RALLY -> NavigationAndRallyPane(
                        controller = controller,
                        settings = settings,
                        navState = navigationState,
                        rallyState = rallyState,
                        ttsState = ttsState,
                    )
                    SettingsCategory.COMMA_AR -> CommaArLinkPane(
                        controller = controller,
                        settings = settings,
                        arState = commaArState,
                        leadAssistState = leadAssistState,
                        visionState = visionState,
                        bridgeStatus = bridgeLinkStatus,
                        healthBusy = arHealthBusy,
                        healthResult = arHealthResult,
                    )
                    SettingsCategory.OFFLINE -> OfflineRegionsPane(
                        controller = controller,
                        engineState = engineState,
                        navState = navigationState,
                        regions = offlineRegions,
                        progress = offlineProgress,
                    )
                    SettingsCategory.ALERTS -> AlertsAndFiltersPane(controller, settings)
                    SettingsCategory.DETECTORS -> RadarDetectorsPane(
                        controller = controller,
                        settings = settings,
                        status = detectorStatus,
                        hwSettings = unidenHwSettings,
                        tempLockouts = activeTempLockouts,
                        lockoutEntries = lockoutEntries,
                        safetyOverride = smartFilterSafetyOverride,
                    )
                    SettingsCategory.LOCKOUTS -> GpsLockoutsPane(
                        controller = controller,
                        settings = settings,
                        entries = lockoutEntries,
                        tempLockouts = activeTempLockouts,
                    )
                    SettingsCategory.SOURCES -> ManifestAndCamerasPane(controller, settings, manifestState, exCamCount, sabreState)
                    SettingsCategory.GPS -> GpsAndSensorsPane(controller, settings, engineState, externalBridgeDetected, simulationEnabled)
                    SettingsCategory.AUDIO -> AudioAndHapticsPane(controller, settings, voiceState, ttsState, onRequestAudioPermission)
                    SettingsCategory.AUTOMATION -> ProfilesAndAutomationPane(
                        context = context,
                        controller = controller,
                        settings = settings,
                        floatingHudRunning = floatingHudRunning,
                        alertLog = alertLog,
                        updateState = updateState,
                        onToggleFloatingHud = onToggleFloatingHud,
                        onLaunchWaze = onLaunchWaze,
                        onEnterPip = onEnterPip,
                    )
                }
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(Obsidian.Bg)) {
        val wideLayout = maxWidth >= 680.dp
        if (wideLayout) {
            Row(modifier = Modifier.fillMaxSize()) {
                Box(modifier = Modifier.width(228.dp).fillMaxHeight()) {
                    sidebarContent { activeCategory = it }
                }
                Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(Obsidian.Border))
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    detailPane(false)
                }
            }
        } else {
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = {
                    ModalDrawerSheet(
                        modifier = Modifier.width(280.dp),
                        drawerContainerColor = Obsidian.Sidebar,
                    ) {
                        sidebarContent { cat ->
                            activeCategory = cat
                            scope.launch { drawerState.close() }
                        }
                    }
                },
            ) {
                detailPane(true)
            }
        }
    }
}

@Composable
private fun DisplayAndThemePane(
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
) {
    val d = settings.display
    val gMapsCap = controller.googleMapsCapability
    val engineLabel = if (controller.isGoogleMapsEngineActive(settings)) "Google Maps + Traffic" else "MapLibre"
    ObsidianHeroStrip(
        title = "Display, Theme & Layout",
        subtitle = "$engineLabel · ${d.themeMode.name.replace('_', ' ')} · ${d.unitSystem.name} · Tilt ${d.mapTiltDeg.roundToInt()}°",
        accent = Obsidian.Cyan,
    )

    ObsidianSectionCard(accentBarColor = Obsidian.Cyan) {
        ObsidianChipSelector(
            label = "Map & Traffic Engine",
            options = listOf(
                MapEngineMode.MAPLIBRE to "MapLibre (Offline / OSRM)",
                MapEngineMode.GOOGLE_MAPS to "Google Maps (Live Traffic)",
            ),
            selected = d.mapEngine,
            accent = if (d.mapEngine == MapEngineMode.GOOGLE_MAPS) Obsidian.Emerald else Obsidian.Cyan,
        ) { engine ->
            controller.updateSettings { it.copy(display = it.display.copy(mapEngine = engine)) }
        }
        Text(
            text = gMapsCap.statusSummary,
            color = if (gMapsCap.isReady) Obsidian.Emerald else Obsidian.Amber,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Medium,
        )
        if (d.mapEngine == MapEngineMode.GOOGLE_MAPS) {
            ObsidianToggleRow(
                title = "Live Google Road Traffic Layer",
                subtitle = "Colors highways and surface streets live by Google traffic flow speed",
                checked = d.trafficOverlayEnabled,
                accent = Obsidian.Emerald,
            ) { on ->
                controller.updateSettings { it.copy(display = it.display.copy(trafficOverlayEnabled = on)) }
            }
        }
        HorizontalDivider(color = Obsidian.Border)
        ObsidianChipSelector(
            label = "Map Color Theme",
            options = listOf(
                ThemeMode.AUTO_SUN to "Auto Sunrise/Sunset",
                ThemeMode.NIGHT to "Tactical Night",
                ThemeMode.DAY to "High-Vis Day",
            ),
            selected = d.themeMode,
            accent = Obsidian.Cyan,
        ) { mode ->
            controller.updateSettings { it.copy(display = it.display.copy(themeMode = mode)) }
        }
        HorizontalDivider(color = Obsidian.Border)
        ObsidianChipSelector(
            label = "Speed & Distance Units",
            options = listOf(
                UnitSystem.IMPERIAL to "Imperial (MPH / mi)",
                UnitSystem.METRIC to "Metric (KM/H / km)",
            ),
            selected = d.unitSystem,
            accent = Obsidian.Cyan,
        ) { u ->
            controller.updateSettings { it.copy(display = it.display.copy(unitSystem = u)) }
        }
    }

    ObsidianCollapsibleCard("Camera & Tactical HUD Geometry", "3D tilt, zoom offset, range rings & StingerLauncher pill clearance", Obsidian.Cyan) {
        ObsidianSliderRow(
            title = "3D Perspective Tilt",
            valueLabel = "${d.mapTiltDeg.roundToInt()}°",
            value = d.mapTiltDeg,
            range = 0f..75f,
            accent = Obsidian.Cyan,
        ) { v -> controller.updateSettings { it.copy(display = it.display.copy(mapTiltDeg = v)) } }

        ObsidianChipSelector(
            label = "Quick Tilt Presets",
            options = listOf(
                0f to "2D (0°)",
                45f to "Standard (45°)",
                60f to "Cockpit (60°)",
                72f to "Deep 3D (72°)",
            ),
            selected = when {
                d.mapTiltDeg < 5f -> 0f
                d.mapTiltDeg in 42f..48f -> 45f
                d.mapTiltDeg in 57f..63f -> 60f
                d.mapTiltDeg >= 69f -> 72f
                else -> -1f
            },
            accent = Obsidian.Cyan,
        ) { preset ->
            controller.updateSettings { it.copy(display = it.display.copy(mapTiltDeg = preset)) }
        }

        ObsidianSliderRow(
            title = "Default Zoom Bias",
            valueLabel = String.format(Locale.US, "%+.1f", d.zoomBias),
            value = d.zoomBias,
            range = -2.5f..2.5f,
            accent = Obsidian.Cyan,
        ) { v -> controller.updateSettings { it.copy(display = it.display.copy(zoomBias = v)) } }

        ObsidianSliderRow(
            title = "Top-Left Overlay Clearance",
            subtitle = "Pushes left HUD status below StingerLauncher's clock pill on 800×480",
            valueLabel = "${d.topLeftOverlayClearanceDp} dp",
            value = d.topLeftOverlayClearanceDp.toFloat(),
            range = 0f..80f,
            accent = Obsidian.Cyan,
        ) { v -> controller.updateSettings { it.copy(display = it.display.copy(topLeftOverlayClearanceDp = v.roundToInt())) } }

        val speedUnit = if (d.unitSystem == UnitSystem.METRIC) "km/h" else "mph"
        ObsidianChipSelector(
            label = "Left Panel Speed Limit Placement",
            options = listOf(
                SpeedLimitPosition.BELOW to "Below Speed",
                SpeedLimitPosition.ABOVE to "Above Speed",
            ),
            selected = d.speedLimitPosition,
            accent = Obsidian.Cyan,
        ) { pos ->
            controller.updateSettings { it.copy(display = it.display.copy(speedLimitPosition = pos)) }
        }

        ObsidianSliderRow(
            title = "Yellow Caution Speeding Border",
            subtitle = "Pulses the left panel border yellow when exceeding speed limit by this amount",
            valueLabel = "+${d.speedingCautionOffsetMph} $speedUnit",
            value = d.speedingCautionOffsetMph.toFloat(),
            range = 1f..25f,
            accent = Obsidian.Yellow,
        ) { v ->
            val nextCaution = v.roundToInt().coerceAtLeast(1)
            controller.updateSettings {
                val nextSevere = it.display.speedingAlertOffsetMph.coerceAtLeast(nextCaution)
                it.copy(
                    display = it.display.copy(
                        speedingCautionOffsetMph = nextCaution,
                        speedingAlertOffsetMph = nextSevere,
                    ),
                )
            }
        }

        ObsidianSliderRow(
            title = "Red Severe Speeding Border",
            subtitle = "Pulses faster crimson red & highlights digits when exceeding limit by this amount",
            valueLabel = "+${d.speedingAlertOffsetMph} $speedUnit",
            value = d.speedingAlertOffsetMph.toFloat(),
            range = 1f..30f,
            accent = Obsidian.Crimson,
        ) { v ->
            val nextSevere = v.roundToInt().coerceAtLeast(1)
            controller.updateSettings {
                val nextCaution = it.display.speedingCautionOffsetMph.coerceAtMost(nextSevere)
                it.copy(
                    display = it.display.copy(
                        speedingCautionOffsetMph = nextCaution,
                        speedingAlertOffsetMph = nextSevere,
                    ),
                )
            }
        }

        ObsidianToggleRow("Show Concentric Range Rings", "0.5 / 1.0 / 2.0 mi GPU radar rings", d.showRangeRings, Obsidian.Cyan) { on ->
            controller.updateSettings { it.copy(display = it.display.copy(showRangeRings = on)) }
        }
        ObsidianToggleRow("Show Current Street Name", "Display OSM road name on HUD", d.showStreetName, Obsidian.Cyan) { on ->
            controller.updateSettings { it.copy(display = it.display.copy(showStreetName = on)) }
        }
        ObsidianToggleRow("Keep Screen Awake", "Prevent display sleep while OpenRadar is visible", d.keepScreenOn, Obsidian.Emerald) { on ->
            controller.updateSettings { it.copy(display = it.display.copy(keepScreenOn = on)) }
        }
    }

    ObsidianSectionCard {
        ObsidianChipSelector(
            label = "Back Button Behavior",
            options = listOf(
                BackButtonAction.ASK to "Ask",
                BackButtonAction.BACKGROUND to "Background",
                BackButtonAction.PIP to "Picture-in-Picture",
                BackButtonAction.SHUTDOWN to "Shutdown",
            ),
            selected = d.backButtonAction,
            accent = Obsidian.Cyan,
        ) { act ->
            controller.updateSettings { it.copy(display = it.display.copy(backButtonAction = act)) }
        }
    }
}

@Composable
private fun OverlaysAndRiskPane(
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
    engineState: com.openradar.core.engine.model.EngineState,
    historicalCount: Int,
    weatherResolution: ResolvedWeatherTiles,
    weatherRefreshing: Boolean,
) {
    val d = settings.display
    val w = settings.weather
    val riskColor = when {
        engineState.riskScore >= 7.0 -> Obsidian.Crimson
        engineState.riskScore >= 4.0 -> Obsidian.Amber
        else -> Obsidian.Emerald
    }
    ObsidianHeroStrip(
        title = "Map Overlays & Predictive Risk",
        subtitle = "Current Risk Score: ${String.format(Locale.US, "%.1f", engineState.riskScore)} / 10 (${engineState.riskLabel})",
        accent = Obsidian.Teal,
        trailing = { ObsidianStatusPill(engineState.riskLabel, riskColor) },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ObsidianMetricTile("Risk Index", String.format(Locale.US, "%.1f / 10", engineState.riskScore), Modifier.weight(1f), riskColor)
            ObsidianMetricTile("Local 365d Sightings", "$historicalCount", Modifier.weight(1f), Obsidian.Teal)
        }
    }

    ObsidianSectionCard(accentBarColor = Obsidian.Teal) {
        ObsidianToggleRow("3D Extruded Buildings", "OpenFreeMap architectural fill-extrusion with directional lighting", d.buildings3dEnabled, Obsidian.Cyan) {
            controller.toggleBuildings3d()
        }
        ObsidianToggleRow("3D Terrain Relief", "3D shaded mountain relief on MapLibre & Google Maps", d.terrainOverlayEnabled, Obsidian.Emerald) {
            controller.toggleTerrainOverlay()
        }
        ObsidianToggleRow(
            title = "Live Weather Radar",
            subtitle = "Active source: ${weatherResolution.providerLabel} (z${weatherResolution.maxZoom})",
            checked = d.weatherOverlayEnabled,
            accent = Obsidian.Cyan,
        ) {
            controller.toggleWeatherOverlay()
        }
        ObsidianToggleRow("Enforcement Heatmap Overlay", "Render manifest heatmap XYZ tiles when configured", d.heatmapOverlayEnabled, Obsidian.Orange) {
            controller.toggleHeatmapOverlay()
        }
        ObsidianToggleRow("Show Predictive Risk Score Gauge", "Display 0–10 patrol risk badge on the HUD", d.showRiskScoreGauge, Obsidian.Teal) { on ->
            controller.updateSettings { it.copy(display = it.display.copy(showRiskScoreGauge = on)) }
        }
    }

    // Weather Radar Studio Card — IEM Mesonet NEXRAD Level II / MRMS
    var siteCodeDraft by remember(w.nexradSiteCode) { mutableStateOf(w.nexradSiteCode) }

    val wxStatusLabel: String
    val wxStatusColor: Color
    val snapEpochSec = weatherResolution.snapshotEpochSec
    when {
        weatherRefreshing -> {
            wxStatusLabel = "SYNCING..."
            wxStatusColor = Obsidian.Amber
        }
        weatherResolution.errorMessage != null -> {
            wxStatusLabel = "OFFLINE"
            wxStatusColor = Obsidian.Crimson
        }
        snapEpochSec != null -> {
            val fmt = remember {
                SimpleDateFormat("HH:mm 'UTC'", Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }
            }
            wxStatusLabel = "LIVE · ${fmt.format(Date(snapEpochSec * 1000L))}"
            wxStatusColor = Obsidian.Emerald
        }
        weatherResolution.isReady -> {
            wxStatusLabel = "READY · z${weatherResolution.maxZoom}"
            wxStatusColor = Obsidian.Emerald
        }
        else -> {
            wxStatusLabel = "IDLE"
            wxStatusColor = Obsidian.TextSecondary
        }
    }

    ObsidianSectionCard(accentBarColor = Obsidian.Cyan) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Weather Radar — IEM Mesonet NEXRAD (L2)", color = Obsidian.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                Text(
                    weatherResolution.errorMessage ?: "${weatherResolution.providerLabel} · Native max zoom z${weatherResolution.maxZoom}",
                    color = if (weatherResolution.errorMessage != null) Obsidian.Amber else Obsidian.TextSecondary,
                    fontSize = 11.sp,
                )
            }
            ObsidianStatusPill(wxStatusLabel, wxStatusColor)
        }

        ObsidianChipSelector(
            label = "Weather Provider",
            options = listOf(
                WeatherProviderMode.IEM_NEXRAD to "IEM Mesonet NEXRAD",
                WeatherProviderMode.RAINVIEWER to "RainViewer (Global z7)",
                WeatherProviderMode.MANIFEST to "Manifest Custom",
            ),
            selected = w.provider,
            accent = Obsidian.Cyan,
        ) { provider ->
            controller.updateSettings { it.copy(weather = it.weather.copy(provider = provider)) }
        }

        if (w.provider == WeatherProviderMode.IEM_NEXRAD) {
            ObsidianChipSelector(
                label = "Mesonet NEXRAD Level II / MRMS Layer",
                options = MesonetNexradLayer.entries.map { it to it.displayName },
                selected = w.nexradLayer,
                accent = Obsidian.Teal,
            ) { layer ->
                controller.updateSettings {
                    it.copy(
                        display = it.display.copy(weatherOverlayEnabled = true),
                        weather = it.weather.copy(nexradLayer = layer, nexradSiteCode = ""),
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = siteCodeDraft,
                    onValueChange = { siteCodeDraft = it.uppercase(Locale.US).take(4) },
                    label = { Text("Optional Single-Site WSR-88D N0B (e.g. ILN)", fontSize = 11.sp) },
                    placeholder = { Text("Blank = Seamless CONUS Mosaic", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        val normalized = WeatherTileResolver.normalizeNexradSiteCode(siteCodeDraft).orEmpty()
                        siteCodeDraft = normalized
                        controller.updateSettings {
                            it.copy(
                                display = it.display.copy(weatherOverlayEnabled = true),
                                weather = it.weather.copy(
                                    provider = WeatherProviderMode.IEM_NEXRAD,
                                    nexradSiteCode = normalized,
                                ),
                            )
                        }
                        controller.refreshWeatherNow()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color(0xFF03131D)),
                ) {
                    Text(if (siteCodeDraft.isBlank()) "CONUS" else "Set", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }

        ObsidianChipSelector(
            label = "Radar Smoothing (Premultiplied Gaussian + GPU Filter)",
            options = RadarSmoothingMode.entries.map { it to it.displayName },
            selected = w.smoothingMode,
            accent = Obsidian.Cyan,
        ) { mode ->
            controller.updateSettings {
                it.copy(
                    display = it.display.copy(weatherOverlayEnabled = true),
                    weather = it.weather.copy(smoothingMode = mode),
                )
            }
        }

        ObsidianSliderRow(
            title = "Weather Overlay Opacity",
            valueLabel = "${(w.overlayOpacity * 100f).roundToInt()}%",
            value = w.overlayOpacity,
            range = 0.15f..0.95f,
            accent = Obsidian.Cyan,
        ) { opacity ->
            controller.updateSettings { it.copy(weather = it.weather.copy(overlayOpacity = opacity)) }
        }

        OutlinedButton(
            onClick = { controller.refreshWeatherNow() },
            enabled = !weatherRefreshing,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Default.Refresh, null, tint = Obsidian.Cyan, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
            Text("Refresh Radar Now", color = Obsidian.TextPrimary, fontSize = 12.sp)
        }

        Text(
            "Free NOAA WSR-88D Level II / MRMS radar tiles via Iowa Environmental Mesonet (zero API key, zero quota limits, native z12). Leave site blank for seamless US-wide coverage, or enter a 3-letter radar ID (e.g. ILN, CLE, DTX) for 0.25 km single-site Super-Res N0B.",
            color = Obsidian.TextSecondary,
            fontSize = 10.5.sp,
        )
    }
}

@Composable
private fun AlertsAndFiltersPane(
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
) {
    val a = settings.alerts
    ObsidianHeroStrip(
        title = "Spatial Alert Filters & Ranges",
        subtitle = "Activation ${a.activationSpeedMph} mph · Police ${a.policeRangeMiles.roundToInt()} mi · Aircraft ${a.aircraftRangeMiles.roundToInt()} mi",
        accent = Obsidian.Orange,
    )

    ObsidianCollapsibleCard("Speed Gate & Detection Geometry", "Activation speed (never blocks Laser or strong Ka) and warning distances", Obsidian.Orange) {
        ObsidianSliderRow(
            title = "Activation Speed Threshold",
            subtitle = "Mutes non-critical road/camera/aircraft alerts below this speed (0 = always alert)",
            valueLabel = if (a.activationSpeedMph == 0) "Always" else "${a.activationSpeedMph} mph",
            value = a.activationSpeedMph.toFloat(),
            range = 0f..65f,
            accent = Obsidian.Orange,
        ) { v -> controller.updateSettings { it.copy(alerts = it.alerts.copy(activationSpeedMph = v.roundToInt())) } }

        ObsidianSliderRow("Police Warning Range", "${String.format(Locale.US, "%.1f", a.policeRangeMiles)} mi", a.policeRangeMiles.toFloat(), 1f..12f, accent = Obsidian.Orange) { v ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(policeRangeMiles = v.toDouble())) }
        }
        ObsidianSliderRow("Fixed Camera Warning Range", "${String.format(Locale.US, "%.1f", a.cameraRangeMiles)} mi", a.cameraRangeMiles.toFloat(), 0.5f..5f, accent = Obsidian.Amber) { v ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(cameraRangeMiles = v.toDouble())) }
        }
        ObsidianSliderRow("Aircraft Warning Range", "${String.format(Locale.US, "%.1f", a.aircraftRangeMiles)} mi", a.aircraftRangeMiles.toFloat(), 2f..20f, accent = Obsidian.Cyan) { v ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(aircraftRangeMiles = v.toDouble())) }
        }
        ObsidianSliderRow("Forward Cone Angle", "±${a.aheadConeDegrees.roundToInt()}°", a.aheadConeDegrees.toFloat(), 30f..120f, accent = Obsidian.Orange) { v ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(aheadConeDegrees = v.toDouble())) }
        }
        ObsidianSliderRow("Max Crowdsourced Report Age", "${a.maxReportAgeMinutes} min", a.maxReportAgeMinutes.toFloat(), 10f..120f, accent = Obsidian.Orange) { v ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(maxReportAgeMinutes = v.roundToInt())) }
        }
    }

    ObsidianCollapsibleCard("Threat Categories", "Enable or suppress individual enforcement & hazard alert types", Obsidian.Orange) {
        ObsidianToggleRow("Police Reports", "Visible and hidden speed traps", a.alertPolice, Obsidian.Orange) { on ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(alertPolice = on)) }
        }
        ObsidianToggleRow("Police (Opposite Side)", "Alert for officers reported on opposing lanes", a.alertPoliceOpposite, Obsidian.Orange) { on ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(alertPoliceOpposite = on)) }
        }
        ObsidianToggleRow("Speed, Red-Light & Section Cameras", "PMTiles & custom ExCam databases", a.alertCameras, Obsidian.Amber) { on ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(alertCameras = on)) }
        }
        ObsidianToggleRow("ALPR / Flock Plate Readers", "License plate recognition camera warnings", a.alertAlprCameras, Obsidian.Amber) { on ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(alertAlprCameras = on)) }
        }
        ObsidianToggleRow("Patrol Aircraft (ADS-B)", "Orbiting & law-enforcement aviation alerts", a.alertAircraft, Obsidian.Cyan) { on ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(alertAircraft = on)) }
        }
        ObsidianToggleRow("Patrol Aircraft Filter Only", "Hide non-patrol low GA planes", a.patrolAircraftOnly, Obsidian.Cyan) { on ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(patrolAircraftOnly = on)) }
        }
        ObsidianSliderRow("Max Aircraft Altitude", "${a.maxAircraftAltitudeFt} ft", a.maxAircraftAltitudeFt.toFloat(), 2000f..10000f, accent = Obsidian.Cyan) { v ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(maxAircraftAltitudeFt = v.roundToInt())) }
        }
        HorizontalDivider(color = Obsidian.Border)
        ObsidianToggleRow("Accidents", "Major and minor crashes ahead", a.alertAccidents, Obsidian.Crimson) { on ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(alertAccidents = on)) }
        }
        ObsidianToggleRow("Road Hazards & Stopped Cars", "Vehicles on shoulder/road and debris", a.alertHazards, Obsidian.Yellow) { on ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(alertHazards = on)) }
        }
        ObsidianToggleRow("Animals / Roadkill", "Wildlife warnings on roadway", a.alertAnimals, Obsidian.Yellow) { on ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(alertAnimals = on)) }
        }
        ObsidianToggleRow("Potholes", "Crowdsourced Waze surface pothole reports", a.alertPotholes, Obsidian.Yellow) { on ->
            controller.updateSettings { it.copy(alerts = it.alerts.copy(alertPotholes = on)) }
        }
    }

    val ph = settings.potholeAutoMap
    val phTelemetry by controller.potholeTelemetry.collectAsState()
    val imuLive = phTelemetry.imuSource != "STANDBY"
    ObsidianCollapsibleCard(
        title = "Pothole Auto-Mapping (IMU Memory)",
        subtitle = "${phTelemetry.imuSource} · ${phTelemetry.activeCount} active · ${phTelemetry.repairedCount} fixed · ${phTelemetry.relearnedTotal} relearned",
        accent = Obsidian.Amber,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ObsidianMetricTile(
                label = "IMU Feed",
                value = phTelemetry.imuSource,
                modifier = Modifier.weight(1.3f),
                valueColor = if (imuLive) Obsidian.Emerald else Obsidian.TextMuted,
            )
            ObsidianMetricTile(
                label = "Live Vert G",
                value = String.format(Locale.US, "%+.2fG", phTelemetry.liveVertG),
                modifier = Modifier.weight(1f),
                valueColor = if (kotlin.math.abs(phTelemetry.liveVertG) >= ph.sensitivity.triggerVertG) Obsidian.Crimson else Obsidian.Cyan,
            )
            ObsidianMetricTile(
                label = "Active / Fixed",
                value = "${phTelemetry.activeCount} / ${phTelemetry.repairedCount}",
                modifier = Modifier.weight(1f),
                valueColor = Obsidian.Amber,
            )
        }
        if (phTelemetry.lastEventLabel.isNotBlank()) {
            Text(
                text = "Last event: ${phTelemetry.lastEventLabel}",
                color = Obsidian.TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        ObsidianToggleRow(
            title = "Auto-Map Potholes (Permanent Memory)",
            subtitle = "Detects sharp wheel impacts via 25 Hz RaceBox or device IMU and saves them permanently",
            checked = ph.enabled,
            accent = Obsidian.Amber,
        ) { on ->
            controller.updateSettings { it.copy(potholeAutoMap = it.potholeAutoMap.copy(enabled = on)) }
        }
        ObsidianChipSelector(
            label = "Impact Sensitivity",
            options = listOf(
                PotholeSensitivity.HIGH to "High (0.42G)",
                PotholeSensitivity.NORMAL to "Normal (0.56G)",
                PotholeSensitivity.LOW to "Low (0.74G)",
            ),
            selected = ph.sensitivity,
            accent = Obsidian.Amber,
        ) { sens ->
            controller.updateSettings { it.copy(potholeAutoMap = it.potholeAutoMap.copy(sensitivity = sens)) }
        }
        ObsidianToggleRow(
            title = "Self-Healing & Relearning",
            subtitle = "Archives pothole after smooth direct wheel-track passes; instantly relearns if hit again after repair",
            checked = ph.autoRepairEnabled,
            accent = Obsidian.Emerald,
        ) { on ->
            controller.updateSettings { it.copy(potholeAutoMap = it.potholeAutoMap.copy(autoRepairEnabled = on)) }
        }
        ObsidianSliderRow(
            title = "Smooth Direct Passes to Mark Fixed",
            subtitle = "Lane-change swerves around a pothole never clear it; relearned potholes require extra passes",
            valueLabel = "${ph.clearPassesToRepair} passes",
            value = ph.clearPassesToRepair.toFloat(),
            range = 2f..6f,
            accent = Obsidian.Emerald,
        ) { v ->
            controller.updateSettings { it.copy(potholeAutoMap = it.potholeAutoMap.copy(clearPassesToRepair = v.roundToInt())) }
        }
        ObsidianSliderRow(
            title = "Minimum Speed Gate",
            subtitle = "Ignores parked door slams and slow driveway bumps below this speed",
            valueLabel = "${ph.minSpeedMph} mph",
            value = ph.minSpeedMph.toFloat(),
            range = 8f..25f,
            accent = Obsidian.Amber,
        ) { v ->
            controller.updateSettings { it.copy(potholeAutoMap = it.potholeAutoMap.copy(minSpeedMph = v.roundToInt())) }
        }
        ObsidianToggleRow(
            title = "Audio Warnings for Learned Potholes",
            subtitle = "Speak/chime ahead of your mapped potholes (map & 3D AR pins remain visible when off)",
            checked = ph.audioAlertsEnabled,
            accent = Obsidian.Yellow,
        ) { on ->
            controller.updateSettings { it.copy(potholeAutoMap = it.potholeAutoMap.copy(audioAlertsEnabled = on)) }
        }
        if (phTelemetry.activeCount + phTelemetry.repairedCount > 0) {
            OutlinedButton(
                onClick = { controller.clearLearnedPotholes() },
                border = BorderStroke(1.dp, Obsidian.Crimson.copy(alpha = 0.7f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Clear Saved Pothole Memory (${phTelemetry.activeCount + phTelemetry.repairedCount})",
                    color = Obsidian.Crimson,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun RadarDetectorsPane(
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
    status: com.openradar.core.radar.DetectorStatus,
    hwSettings: com.openradar.core.radar.UnidenHardwareSettingsState,
    tempLockouts: List<com.openradar.core.radar.TemporaryRadarLockout>,
    lockoutEntries: List<com.openradar.core.radar.LockoutEntry>,
    safetyOverride: Boolean,
) {
    val det = settings.detector
    val connColor = when (status.connectionState) {
        DetectorConnectionState.CONNECTED -> Obsidian.Emerald
        DetectorConnectionState.SCANNING, DetectorConnectionState.CONNECTING -> Obsidian.Amber
        DetectorConnectionState.DISCONNECTED -> Obsidian.TextSecondary
    }
    val trafficSensorLockCount = lockoutEntries.count {
        it.category == com.openradar.core.radar.LockoutCategory.TRAFFIC_SENSOR && it.isLockedActive
    }

    ObsidianHeroStrip(
        title = status.displayName,
        subtitle = "State: ${status.connectionState.name} · FW ${status.firmwareVersion ?: "—"}",
        accent = Obsidian.Crimson,
        trailing = { ObsidianStatusPill(status.connectionState.name, connColor) },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ObsidianMetricTile("Model", status.modelName ?: "None", Modifier.weight(1f), Obsidian.Cyan)
            ObsidianMetricTile("Battery", status.voltageVolts?.let { String.format(Locale.US, "%.1f V", it) } ?: "—", Modifier.weight(1f), Obsidian.Emerald)
            ObsidianMetricTile("Temp Locks", "${tempLockouts.size}", Modifier.weight(1f), if (tempLockouts.isNotEmpty()) Obsidian.Amber else Obsidian.TextPrimary)
            ObsidianMetricTile("Signal K", "$trafficSensorLockCount", Modifier.weight(1f), if (trafficSensorLockCount > 0) Obsidian.Cyan else Obsidian.TextPrimary)
        }
    }

    ObsidianSectionCard(accentBarColor = Obsidian.Crimson) {
        ObsidianChipSelector(
            label = "Hardware Detector Driver",
            options = listOf(
                DetectorDriverMode.UNIDEN_BLE to "Uniden R8 / R4 / R9 BLE",
                DetectorDriverMode.VALENTINE_V1G2_BLE to "Valentine V1 Gen 2 BLE",
                DetectorDriverMode.STANDALONE to "Standalone (No RD)",
            ),
            selected = det.driverMode,
            accent = Obsidian.Crimson,
        ) { mode ->
            controller.updateSettings { it.copy(detector = it.detector.copy(driverMode = mode)) }
        }

        ObsidianSliderRow(
            title = "Quiet Ride Auto-Mute Speed",
            subtitle = "Software-mutes low-speed X/K/weak Ka bogeys (never mutes Laser or strong Ka)",
            valueLabel = if (det.quietRideSpeedMph == 0) "Off" else "< ${det.quietRideSpeedMph} mph",
            value = det.quietRideSpeedMph.toFloat(),
            range = 0f..55f,
            accent = Obsidian.Crimson,
        ) { v -> controller.updateSettings { it.copy(detector = it.detector.copy(quietRideSpeedMph = v.roundToInt())) } }

        if (det.driverMode == DetectorDriverMode.VALENTINE_V1G2_BLE) {
            ObsidianToggleRow(
                title = "V1G2 Dark Mode on Connect",
                subtitle = "Turns off physical V1G2 front display while OpenRadar HUD is active",
                checked = det.v1DarkModeOnConnect,
                accent = Obsidian.Violet,
            ) { on -> controller.setDetectorDarkMode(on) }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = controller::muteDetector, modifier = Modifier.weight(1f)) {
                Text("Mute Detector", color = Obsidian.TextPrimary, fontSize = 12.sp)
            }
            OutlinedButton(onClick = { controller.lockoutPrimaryBogey() }, modifier = Modifier.weight(1f)) {
                Text("Lockout Active Bogey", color = Obsidian.Amber, fontSize = 12.sp)
            }
        }
    }

    // Complete Uniden R/Tach BLE Hardware Settings Control Parity
    if (det.driverMode == DetectorDriverMode.UNIDEN_BLE) {
        UnidenHardwareSettingsPanel(
            controller = controller,
            connectionState = status.connectionState,
            hw = hwSettings,
        )
    }

    // Advanced Smart Noise Controls: Auto-Mute / Duck, BSD Auto-Lockout, Vision Correlation, K-Band Traffic Signal Filter
    ObsidianSectionCard(accentBarColor = Obsidian.Amber) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Smart Auto-Mute, Auto-Duck & Speaker Sync",
                    color = Obsidian.TextPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Plays full initial alert, then ducks or mutes after delay (never locks out Laser or Ka)",
                    color = Obsidian.TextSecondary,
                    fontSize = 11.sp,
                )
            }
            if (safetyOverride) {
                ObsidianStatusPill("SAFETY BYPASS", Obsidian.Crimson)
            }
        }

        ObsidianToggleRow(
            title = "Software Auto-Mute / Auto-Duck",
            subtitle = "Plays full alert initially, then ducks or mutes after delay (Ka, K, X, MRCD)",
            checked = det.softwareAutoMuteEnabled,
            accent = Obsidian.Amber,
        ) { on -> controller.updateSettings { it.copy(detector = it.detector.copy(softwareAutoMuteEnabled = on)) } }

        if (det.softwareAutoMuteEnabled) {
            ObsidianToggleRow(
                title = "Apply Auto-Mute / Auto-Duck to Ka Band",
                subtitle = "Always plays full initial Ka alert first; never locks out or hides Ka",
                checked = det.softwareAutoMuteKaEnabled,
                accent = Obsidian.Crimson,
            ) { on -> controller.updateSettings { it.copy(detector = it.detector.copy(softwareAutoMuteKaEnabled = on)) } }

            ObsidianChipSelector(
                label = "After Delay Behavior",
                options = listOf(
                    com.openradar.core.engine.settings.SoftwareAutoMuteMode.DUCK to "Auto-Duck Vol",
                    com.openradar.core.engine.settings.SoftwareAutoMuteMode.FULL_MUTE to "Full Auto-Mute",
                    com.openradar.core.engine.settings.SoftwareAutoMuteMode.OFF to "Off",
                ),
                selected = det.softwareAutoMuteMode,
                accent = Obsidian.Amber,
            ) { mode ->
                controller.updateSettings { it.copy(detector = it.detector.copy(softwareAutoMuteMode = mode)) }
            }

            ObsidianSliderRow(
                title = "Initial Alert Before Duck / Mute",
                valueLabel = "${det.softwareAutoMuteDelaySec} sec",
                value = det.softwareAutoMuteDelaySec.toFloat(),
                range = 2f..15f,
                steps = 12,
                accent = Obsidian.Amber,
            ) { v -> controller.updateSettings { it.copy(detector = it.detector.copy(softwareAutoMuteDelaySec = v.roundToInt())) } }

            if (det.softwareAutoMuteMode == com.openradar.core.engine.settings.SoftwareAutoMuteMode.DUCK) {
                ObsidianSliderRow(
                    title = "Auto-Duck Audio Level",
                    valueLabel = "${(det.softwareAutoDuckGain * 100f).roundToInt()}%",
                    value = det.softwareAutoDuckGain * 100f,
                    range = 15f..75f,
                    accent = Obsidian.Amber,
                ) { v -> controller.updateSettings { it.copy(detector = it.detector.copy(softwareAutoDuckGain = (v / 100f).coerceIn(0.15f, 0.75f))) } }
            }

            ObsidianSliderRow(
                title = "Break-Out Strength (Always Unmute Above)",
                subtitle = "Returns to full alert if signal exceeds this level (Level 8 = always auto-mute)",
                valueLabel = if (det.softwareAutoMuteMaxStrength >= 8) "Never (All Levels)" else "Level ${det.softwareAutoMuteMaxStrength} / 8",
                value = det.softwareAutoMuteMaxStrength.coerceIn(2, 8).toFloat(),
                range = 2f..8f,
                steps = 5,
                accent = Obsidian.Crimson,
            ) { v -> controller.updateSettings { it.copy(detector = it.detector.copy(softwareAutoMuteMaxStrength = v.roundToInt().coerceIn(2, 8))) } }
        }

        ObsidianToggleRow(
            title = "Software Rear K-Band Mute",
            subtitle = "Silences low/moderate K-band alerts arriving from rear horn",
            checked = det.rearKMuteEnabled,
            accent = Obsidian.Amber,
        ) { on -> controller.updateSettings { it.copy(detector = it.detector.copy(rearKMuteEnabled = on)) } }

        ObsidianToggleRow(
            title = "Sync Mute to Physical Detector Speaker",
            subtitle = "Sends BLE mute to Uniden speaker when Auto-Mute/Auto-Duck, BSD, Vision, Signal K, or GPS filters silence alerts",
            checked = det.syncHardwareMuteOnFilter,
            accent = Obsidian.Cyan,
        ) { on -> controller.updateSettings { it.copy(detector = it.detector.copy(syncHardwareMuteOnFilter = on)) } }
    }

    // BSD Auto-Lockout + Vision Correlation + K-Band Traffic Signal Sensor Auto-Filter
    ObsidianSectionCard(accentBarColor = Obsidian.Emerald) {
        Text(
            text = "BSD Auto-Lockout, Vision Correlation & Traffic Signal K Filter",
            color = Obsidian.TextPrimary,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Safety invariant: Ka band & Laser are never suppressed; visual emergency lightbars or nearby Police alerts immediately suspend temporary K-band filters.",
            color = Obsidian.TextSecondary,
            fontSize = 10.5.sp,
        )

        ObsidianToggleRow(
            title = "Auto-Lockout BSD / BSM Channels (K-Band)",
            subtitle = "Detects Honda/Mazda/GM BSM notches & moving-with-ego K-band cars (>320 m) and creates temporary channel lockouts",
            checked = det.bsdAutoLockoutEnabled,
            accent = Obsidian.Emerald,
        ) { on -> controller.updateSettings { it.copy(detector = it.detector.copy(bsdAutoLockoutEnabled = on)) } }

        if (det.bsdAutoLockoutEnabled) {
            ObsidianSliderRow(
                title = "Temporary BSD Lockout TTL",
                subtitle = "Refreshes while vehicle stays nearby, auto-expires after car clears",
                valueLabel = "${det.bsdTempLockoutSeconds} sec",
                value = det.bsdTempLockoutSeconds.toFloat(),
                range = 30f..300f,
                accent = Obsidian.Emerald,
            ) { v -> controller.updateSettings { it.copy(detector = it.detector.copy(bsdTempLockoutSeconds = v.roundToInt())) } }

            if (det.driverMode == DetectorDriverMode.UNIDEN_BLE) {
                ObsidianToggleRow(
                    title = "Auto-Program Uniden User K Block (Opt-In)",
                    subtitle = "After 3 separate encounters on the same BSD frequency, writes an unused User K Block 1–5 slot in Mute mode",
                    checked = det.bsdPromoteToHardwareBlock,
                    accent = Obsidian.Violet,
                ) { on -> controller.updateSettings { it.copy(detector = it.detector.copy(bsdPromoteToHardwareBlock = on)) } }
            }
        }

        HorizontalDivider(color = Obsidian.Border)

        ObsidianToggleRow(
            title = "Vision + Radar Temporary Auto-Lockouts",
            subtitle = "Correlates Comma lead radar & Tbox NPU vehicle detections with K-band alerts to silence pacing-vehicle noise temporarily",
            checked = det.visionRadarCorrelationEnabled,
            accent = Obsidian.Cyan,
        ) { on -> controller.updateSettings { it.copy(detector = it.detector.copy(visionRadarCorrelationEnabled = on)) } }

        if (det.visionRadarCorrelationEnabled) {
            ObsidianSliderRow(
                title = "Vision Temporary Lockout TTL",
                valueLabel = "${det.visionTempLockoutSeconds} sec",
                value = det.visionTempLockoutSeconds.toFloat(),
                range = 30f..240f,
                accent = Obsidian.Cyan,
            ) { v -> controller.updateSettings { it.copy(detector = it.detector.copy(visionTempLockoutSeconds = v.roundToInt())) } }
        }

        HorizontalDivider(color = Obsidian.Border)

        ObsidianToggleRow(
            title = "Auto-Filter K-Band Traffic Signal Sensors",
            subtitle = "Detects K-band radar sensors (Wavetronix/SmartSensor) at visually seen or OSM traffic lights and keeps them silenced",
            checked = det.trafficSignalKFilterEnabled,
            accent = Obsidian.Cyan,
        ) { on -> controller.updateSettings { it.copy(detector = it.detector.copy(trafficSignalKFilterEnabled = on)) } }

        if (det.trafficSignalKFilterEnabled) {
            ObsidianToggleRow(
                title = "1-Pass Instant Permanent Signal Lockout",
                subtitle = "Permanently saves confirmed intersection K-band sensors on the first pass (otherwise uses standard pass count)",
                checked = det.trafficSignalFastLearnEnabled,
                accent = Obsidian.Cyan,
            ) { on -> controller.updateSettings { it.copy(detector = it.detector.copy(trafficSignalFastLearnEnabled = on)) } }
        }

        if (tempLockouts.isNotEmpty() || trafficSensorLockCount > 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (tempLockouts.isNotEmpty()) {
                    OutlinedButton(
                        onClick = controller::clearTemporaryLockouts,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Clear ${tempLockouts.size} Temp Locks", color = Obsidian.Amber, fontSize = 11.5.sp)
                    }
                }
                if (trafficSensorLockCount > 0) {
                    OutlinedButton(
                        onClick = controller::clearTrafficSensorLockouts,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Clear $trafficSensorLockCount Signal K", color = Obsidian.Cyan, fontSize = 11.5.sp)
                    }
                }
            }
        }
    }

    // Custom Frequency Rules Editor
    var newBand by remember { mutableStateOf("K") }
    var newMinStr by remember { mutableStateOf("24190") }
    var newMaxStr by remember { mutableStateOf("24210") }
    var newAction by remember { mutableStateOf(FrequencyRuleAction.MUTE) }

    ObsidianCollapsibleCard(
        title = "Custom Frequency Rules (${det.frequencyRules.size})",
        subtitle = "Mute BSM ranges or prioritize known police radar frequencies",
        accent = Obsidian.Amber,
        initiallyExpanded = false,
    ) {
        det.frequencyRules.forEach { rule ->
            Surface(
                color = Obsidian.Tile,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, Obsidian.Border),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(rule.label, color = Obsidian.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "${rule.bandName} · ${String.format(Locale.US, "%.3f–%.3f GHz", rule.minFreqMhz / 1000.0, rule.maxFreqMhz / 1000.0)} · ${rule.action.name}",
                            color = Obsidian.TextSecondary,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                        )
                    }
                    androidx.compose.material3.Switch(
                        checked = rule.enabled,
                        onCheckedChange = { controller.toggleFrequencyRule(rule.id, it) },
                    )
                    IconButton(onClick = { controller.removeFrequencyRule(rule.id) }, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Default.Delete, "Delete rule", tint = Obsidian.Crimson, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        HorizontalDivider(color = Obsidian.Border)
        ObsidianChipSelector("Band", listOf("K" to "K", "X" to "X", "KA" to "Ka", "MRCD" to "MRCD"), newBand, Obsidian.Amber) { newBand = it }
        ObsidianChipSelector("Action", listOf(FrequencyRuleAction.MUTE to "Mute", FrequencyRuleAction.LOCKOUT to "Lockout", FrequencyRuleAction.PRIORITIZE to "Prioritize"), newAction, Obsidian.Amber) { newAction = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = newMinStr, onValueChange = { newMinStr = it }, label = { Text("Min MHz", fontSize = 11.sp) }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = newMaxStr, onValueChange = { newMaxStr = it }, label = { Text("Max MHz", fontSize = 11.sp) }, singleLine = true, modifier = Modifier.weight(1f))
        }
        Button(
            onClick = {
                val lo = newMinStr.toDoubleOrNull() ?: return@Button
                val hi = newMaxStr.toDoubleOrNull() ?: return@Button
                if (hi >= lo) {
                    controller.addFrequencyRule(
                        FrequencyRule(
                            id = "rule_${UUID.randomUUID().toString().take(6)}",
                            label = "$newBand ${newAction.name} (${lo.toInt()}–${hi.toInt()} MHz)",
                            bandName = newBand,
                            minFreqMhz = lo,
                            maxFreqMhz = hi,
                            action = newAction,
                            enabled = true,
                        ),
                    )
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Amber, contentColor = Color.Black),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Add Frequency Rule", fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun GpsLockoutsPane(
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
    entries: List<com.openradar.core.radar.LockoutEntry>,
    tempLockouts: List<com.openradar.core.radar.TemporaryRadarLockout>,
) {
    val det = settings.detector
    val active = entries.filter { it.isLockedActive }
    val signalKCount = active.count { it.category == com.openradar.core.radar.LockoutCategory.TRAFFIC_SENSOR }
    val nowMs = System.currentTimeMillis()
    ObsidianHeroStrip(
        title = "GPS & Smart Lockout Engine",
        subtitle = "${active.size} permanent (${signalKCount} Traffic Signal K) · ${tempLockouts.size} temporary BSD/Vision (Ka & Laser never locked)",
        accent = Obsidian.Amber,
    )

    if (tempLockouts.isNotEmpty()) {
        ObsidianCollapsibleCard(
            title = "Active Temporary BSD / Vision Lockouts (${tempLockouts.size})",
            subtitle = "Auto-expire once the vehicle or intersection clears",
            accent = Obsidian.Emerald,
            initiallyExpanded = true,
        ) {
            tempLockouts.forEach { tl ->
                Surface(
                    color = Obsidian.Tile,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Obsidian.Emerald.copy(alpha = 0.45f)),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${tl.kind.shortLabel} · ${tl.band.name} ${String.format(Locale.US, "%.3f GHz", tl.centerFreqMhz / 1000.0)}",
                                color = Obsidian.Emerald,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                "${tl.reasonLabel} · ${tl.remainingSeconds(nowMs)}s left · ±${tl.toleranceMhz.roundToInt()} MHz",
                                color = Obsidian.TextSecondary,
                                fontSize = 10.sp,
                            )
                        }
                        IconButton(onClick = { controller.removeTemporaryLockout(tl.id) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Default.Delete, "Remove temp lockout", tint = Obsidian.Crimson, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
            OutlinedButton(onClick = controller::clearTemporaryLockouts, modifier = Modifier.fillMaxWidth()) {
                Text("Clear All Temporary Lockouts", color = Obsidian.Amber, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
        }
    }

    ObsidianSectionCard(accentBarColor = Obsidian.Amber) {
        ObsidianToggleRow("Enable GPS Auto-Lockouts", "Learn repeating stationary X / K / MRCD / MRCT false alerts", det.autoLockoutEnabled, Obsidian.Amber) { on ->
            controller.updateSettings { it.copy(detector = it.detector.copy(autoLockoutEnabled = on)) }
        }
        ObsidianSliderRow("Lockout Zone Radius", "${det.autoLockoutRadiusMeters.roundToInt()} m", det.autoLockoutRadiusMeters.toFloat(), 100f..600f, accent = Obsidian.Amber) { v ->
            controller.updateSettings { it.copy(detector = it.detector.copy(autoLockoutRadiusMeters = v.toDouble())) }
        }
        ObsidianSliderRow("Passes Before Auto-Lock", "${det.autoLockoutPasses} passes", det.autoLockoutPasses.toFloat(), 2f..6f, steps = 3, accent = Obsidian.Amber) { v ->
            controller.updateSettings { it.copy(detector = it.detector.copy(autoLockoutPasses = v.roundToInt())) }
        }
        if (signalKCount > 0) {
            OutlinedButton(onClick = controller::clearTrafficSensorLockouts, modifier = Modifier.fillMaxWidth()) {
                Text("Clear $signalKCount Traffic Signal Sensor Lockouts", color = Obsidian.Cyan, fontWeight = FontWeight.Bold)
            }
        }
        if (entries.isNotEmpty()) {
            OutlinedButton(onClick = controller::clearAllLockouts, modifier = Modifier.fillMaxWidth()) {
                Text("Clear All ${entries.size} Permanent Lockouts", color = Obsidian.Crimson, fontWeight = FontWeight.Bold)
            }
        }
    }

    ObsidianCollapsibleCard("Stored Permanent Lockouts (${entries.size})", "Tap trash icon to delete an individual lockout", Obsidian.Amber, initiallyExpanded = true) {
        if (entries.isEmpty()) {
            Text("No GPS lockouts stored yet. Drive past repeating false alerts, K-band traffic signal sensors, or tap LOCK on the HUD.", color = Obsidian.TextSecondary, fontSize = 11.5.sp)
        } else {
            entries.forEach { e ->
                val catColor = when (e.category) {
                    com.openradar.core.radar.LockoutCategory.TRAFFIC_SENSOR -> Obsidian.Cyan
                    com.openradar.core.radar.LockoutCategory.MANUAL -> Obsidian.Violet
                    com.openradar.core.radar.LockoutCategory.STATIONARY -> Obsidian.Amber
                }
                val catTag = when (e.category) {
                    com.openradar.core.radar.LockoutCategory.TRAFFIC_SENSOR -> "SIGNAL K"
                    com.openradar.core.radar.LockoutCategory.MANUAL -> "MANUAL"
                    com.openradar.core.radar.LockoutCategory.STATIONARY -> if (e.isLockedActive) "LOCKED" else "LEARNING (${e.hitCount})"
                }
                Surface(
                    color = Obsidian.Tile,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (e.isLockedActive) catColor.copy(alpha = 0.45f) else Obsidian.Border),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${e.band.name} ${String.format(Locale.US, "%.3f GHz", e.frequencyMhz / 1000.0)} · $catTag",
                                color = if (e.isLockedActive) catColor else Obsidian.TextPrimary,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                buildString {
                                    if (e.label.isNotBlank()) {
                                        append(e.label)
                                        append(" · ")
                                    }
                                    append(String.format(Locale.US, "%.4f, %.4f · r=%.0fm", e.lat, e.lon, e.radiusMeters))
                                },
                                color = Obsidian.TextSecondary,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(onClick = { controller.removeLockout(e.id) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Default.Delete, "Remove lockout", tint = Obsidian.Crimson, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ManifestAndCamerasPane(
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
    manifestState: com.openradar.core.data.ManifestLoadState,
    exCamCount: Int,
    sabreState: SabrePluginState,
) {
    var urlInput by remember(manifestState.sourceUrl) { mutableStateOf(manifestState.sourceUrl ?: "") }
    var exCamInput by remember(settings.automation.customExCamPath) { mutableStateOf(settings.automation.customExCamPath) }
    val sabre = settings.sabre
    val plugin = sabreState.activePlugin
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    // 1. Two-Way WzSabre (SABRE v1.2) Crowdsourced Plugin + Auto Police Reporting
    ObsidianHeroStrip(
        title = "WzSabre · Two-Way SABRE v1.2",
        subtitle = when {
            plugin != null && plugin.handshakeComplete ->
                "${plugin.displayName}${plugin.version.takeIf { it.isNotBlank() }?.let { " v$it" }.orEmpty()} · ${plugin.supportedSources.joinToString(", ") { it.name.ifBlank { it.id } }.ifBlank { "Waze" }}"
            plugin != null ->
                "${plugin.packageName} installed — tap Handshake to connect"
            else ->
                "Install WzSabre from wzsabre.rocks for live Waze alerts & 2-way reporting"
        },
        accent = Obsidian.Orange,
        trailing = {
            ObsidianStatusPill(
                label = when {
                    !sabre.enabled -> "OFF"
                    sabreState.isConnected -> "LINKED"
                    sabreState.isInstalled -> "INSTALLED"
                    else -> "MISSING"
                },
                color = when {
                    !sabre.enabled -> Obsidian.TextSecondary
                    sabreState.isConnected -> Obsidian.Emerald
                    sabreState.isInstalled -> Obsidian.Amber
                    else -> Obsidian.Crimson
                },
            )
        },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ObsidianMetricTile("Live Alerts", "${sabreState.liveAlertCount}", Modifier.weight(1f), Obsidian.Orange)
            ObsidianMetricTile("Reports Sent", "${sabreState.totalReportsSent}", Modifier.weight(1f), Obsidian.Cyan)
            ObsidianMetricTile("Votes Sent", "${sabreState.totalVotesSent}", Modifier.weight(1f), Obsidian.Emerald)
        }
        sabreState.lastError?.let { err ->
            Text(err, color = Obsidian.Amber, fontSize = 10.5.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = controller::rediscoverSabrePlugins,
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Orange, contentColor = Color(0xFF1A0900)),
                modifier = Modifier.weight(1f),
            ) { Text("Handshake / Poll", fontWeight = FontWeight.Bold, fontSize = 11.5.sp) }
            OutlinedButton(
                onClick = { controller.triggerSabreAltStartup() },
                enabled = sabreState.isInstalled,
                modifier = Modifier.weight(1f),
            ) { Text("Wake Service", color = Obsidian.TextPrimary, fontSize = 11.5.sp) }
        }
    }

    ObsidianSectionCard(accentBarColor = Obsidian.Orange) {
        ObsidianToggleRow(
            title = "Enable WzSabre Two-Way Integration",
            subtitle = "Receive live Waze police/hazards and submit reports & thumbs-up/down votes",
            checked = sabre.enabled,
            accent = Obsidian.Orange,
        ) { on ->
            controller.updateSettings { it.copy(sabre = it.sabre.copy(enabled = on)) }
        }
        HorizontalDivider(color = Obsidian.Border)
        ObsidianToggleRow(
            title = "Auto-Report Police (Strong Ka & Any Laser)",
            subtitle = "Automatically submits or confirms Police via WzSabre when your radar detector fires",
            checked = sabre.autoReportEnabled,
            accent = Obsidian.Crimson,
        ) { on ->
            controller.updateSettings { it.copy(sabre = it.sabre.copy(autoReportEnabled = on)) }
        }
        if (sabre.autoReportEnabled) {
            ObsidianToggleRow(
                title = "Trigger on Any Laser Detection",
                subtitle = "Reports immediately on any unmuted Laser/Lidar alert",
                checked = sabre.autoReportLaser,
                accent = Obsidian.Crimson,
            ) { on ->
                controller.updateSettings { it.copy(sabre = it.sabre.copy(autoReportLaser = on)) }
            }
            ObsidianToggleRow(
                title = "Trigger on Strong Ka-Band",
                subtitle = "Fires immediately on 8/8 peak or after 1.2 s sustained Ka above threshold",
                checked = sabre.autoReportKa,
                accent = Obsidian.Orange,
            ) { on ->
                controller.updateSettings { it.copy(sabre = it.sabre.copy(autoReportKa = on)) }
            }
            if (sabre.autoReportKa) {
                ObsidianSliderRow(
                    title = "Minimum Ka Strength for Auto-Report",
                    valueLabel = "${sabre.autoReportKaMinStrength} / 8",
                    value = sabre.autoReportKaMinStrength.toFloat(),
                    range = 4f..8f,
                    accent = Obsidian.Orange,
                ) { v ->
                    controller.updateSettings { it.copy(sabre = it.sabre.copy(autoReportKaMinStrength = v.roundToInt())) }
                }
            }
            ObsidianChipSelector(
                label = "Auto-Reported Police Type",
                options = listOf(false to "Police (Visible)", true to "Police (Hidden)"),
                selected = sabre.autoReportPoliceHidden,
                accent = Obsidian.Orange,
            ) { hidden ->
                controller.updateSettings { it.copy(sabre = it.sabre.copy(autoReportPoliceHidden = hidden)) }
            }
            ObsidianToggleRow(
                title = "Confirm Nearby Existing Police (≤400 m)",
                subtitle = "Sends Thumbs-Up instead of a duplicate pin if WzSabre already lists a cop nearby",
                checked = sabre.autoConfirmNearbyPolice,
                accent = Obsidian.Emerald,
            ) { on ->
                controller.updateSettings { it.copy(sabre = it.sabre.copy(autoConfirmNearbyPolice = on)) }
            }
            ObsidianSliderRow(
                title = "Auto-Report Cooldown (600 m dedup)",
                valueLabel = "${sabre.autoReportCooldownSeconds} s",
                value = sabre.autoReportCooldownSeconds.toFloat(),
                range = 60f..600f,
                accent = Obsidian.Cyan,
            ) { v ->
                controller.updateSettings { it.copy(sabre = it.sabre.copy(autoReportCooldownSeconds = v.roundToInt())) }
            }
            ObsidianToggleRow(
                title = "Voice Confirmation (\"Police Reported\")",
                subtitle = "Spoken confirmation when automatic Ka/Laser report is dispatched",
                checked = sabre.announceAutoReportsTts,
                accent = Obsidian.Cyan,
            ) { on ->
                controller.updateSettings { it.copy(sabre = it.sabre.copy(announceAutoReportsTts = on)) }
            }
        }
    }

    ObsidianCollapsibleCard("WzSabre Polling, Wake-Up & Outbound Log", "Radius ${sabre.fetchRadiusMiles.roundToInt()} mi · Poll ${sabre.pollIntervalSeconds}s · ${sabreState.recentOutboundLog.size} recent events", Obsidian.Orange) {
        ObsidianSliderRow(
            title = "WzSabre Fetch Radius",
            valueLabel = "${sabre.fetchRadiusMiles.roundToInt()} mi",
            value = sabre.fetchRadiusMiles.toFloat(),
            range = 5f..25f,
            accent = Obsidian.Orange,
        ) { v ->
            controller.updateSettings { it.copy(sabre = it.sabre.copy(fetchRadiusMiles = v.roundToInt().toDouble())) }
        }
        ObsidianSliderRow(
            title = "WzSabre Poll Interval",
            valueLabel = "${sabre.pollIntervalSeconds} s",
            value = sabre.pollIntervalSeconds.toFloat(),
            range = 20f..120f,
            accent = Obsidian.Cyan,
        ) { v ->
            controller.updateSettings { it.copy(sabre = it.sabre.copy(pollIntervalSeconds = v.roundToInt())) }
        }
        ObsidianToggleRow(
            title = "Alternative Startup on Launch (Android 15/16)",
            subtitle = "Briefly invokes WzSabre AltStartupActivity if firmware blocks background service start",
            checked = sabre.alternativeStartupEnabled,
            accent = Obsidian.Amber,
        ) { on ->
            controller.updateSettings { it.copy(sabre = it.sabre.copy(alternativeStartupEnabled = on)) }
        }
        ObsidianToggleRow(
            title = "Dry-Run Test Mode (SABRE v1.2)",
            subtitle = "Simulates reports and votes without posting live pins to Waze",
            checked = sabre.dryRunTestMode,
            accent = Obsidian.Amber,
        ) { on ->
            controller.updateSettings { it.copy(sabre = it.sabre.copy(dryRunTestMode = on)) }
        }
        if (sabreState.recentOutboundLog.isNotEmpty()) {
            HorizontalDivider(color = Obsidian.Border)
            Text("RECENT OUTBOUND REPORTS & VOTES", color = Obsidian.Orange, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
            sabreState.recentOutboundLog.forEach { entry ->
                val tag = if (entry.dryRun) "[TEST] ${entry.actionLabel}" else entry.actionLabel
                Text(
                    text = "${timeFmt.format(Date(entry.epochMs))} · $tag · ${entry.detail}",
                    color = Obsidian.TextSecondary,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }

    // 2. Drop-In Manifest & Custom ExCam Camera Database
    ObsidianHeroStrip(
        title = manifestState.manifest.name,
        subtitle = manifestState.statusMessage,
        accent = Obsidian.Blue,
    ) {
        if (manifestState.lastError != null) {
            Text(manifestState.lastError!!, color = Obsidian.Crimson, fontSize = 11.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ObsidianMetricTile("Roads/PSL", manifestState.manifest.roadsPsl?.type ?: "None", Modifier.weight(1f), Obsidian.Cyan)
            ObsidianMetricTile("ADS-B", manifestState.manifest.aircraft.type, Modifier.weight(1f), Obsidian.Emerald)
            ObsidianMetricTile("ExCam DB", "$exCamCount cams", Modifier.weight(1f), Obsidian.Amber)
        }
    }

    ObsidianSectionCard(accentBarColor = Obsidian.Blue) {
        OutlinedTextField(
            value = urlInput,
            onValueChange = { urlInput = it },
            label = { Text("Drop-In Manifest URL (HTTPS or file://)", fontSize = 11.5.sp) },
            placeholder = { Text("https://data.yourdomain.com/manifest.json", fontSize = 11.5.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { controller.loadManifestUrl(urlInput) },
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color.Black),
                modifier = Modifier.weight(1f),
            ) { Text("Load Manifest", fontWeight = FontWeight.Bold) }
            OutlinedButton(onClick = {
                urlInput = ""
                controller.resetManifestToDefaults()
            }) { Text("Open Defaults", color = Obsidian.TextPrimary) }
        }
    }

    ObsidianCollapsibleCard("Custom ExCam Camera Database", "Import CSV / iGO SpeedCam / GeoJSON (all 13 camera & ALPR types)", Obsidian.Amber) {
        OutlinedTextField(
            value = exCamInput,
            onValueChange = { exCamInput = it },
            label = { Text("Local ExCam File Path", fontSize = 11.5.sp) },
            placeholder = { Text("/sdcard/Android/data/com.openradar.app/files/cameras.csv", fontSize = 11.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { controller.reloadExCamDatabase(exCamInput) },
            colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Amber, contentColor = Color.Black),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Load ExCam Database ($exCamCount active)", fontWeight = FontWeight.Bold) }
    }
}

@Composable
private fun GpsAndSensorsPane(
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
    engineState: com.openradar.core.engine.model.EngineState,
    externalBridgeDetected: Boolean,
    simulationEnabled: Boolean,
) {
    val pose = engineState.pose
    ObsidianHeroStrip(
        title = "Hybrid 25 Hz GPS & Kinematics",
        subtitle = if (externalBridgeDetected) "StingerLauncher High-Rate GPS Bridge Active" else "Source: ${engineState.activeSource.name}",
        accent = Obsidian.Emerald,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ObsidianMetricTile("Rate", String.format(Locale.US, "%.1f Hz", engineState.gpsRateHz), Modifier.weight(1f), Obsidian.Cyan)
            ObsidianMetricTile("Accuracy", pose?.let { String.format(Locale.US, "±%.1f m", it.accuracyM) } ?: "—", Modifier.weight(1f), Obsidian.Emerald)
            ObsidianMetricTile("Heading", pose?.let { "${it.bearingDeg.roundToInt()}°" } ?: "—", Modifier.weight(1f), Obsidian.TextPrimary)
        }
    }

    ObsidianSectionCard(accentBarColor = Obsidian.Emerald) {
        ObsidianToggleRow(
            title = "Direct RaceBox 25 Hz BLE",
            subtitle = if (externalBridgeDetected) "Auto-yielded to StingerLauncher high-rate system bridge" else "Scan and connect directly to RaceBox Mini over BLE",
            checked = settings.automation.directRaceBoxBleEnabled,
            accent = Obsidian.Emerald,
        ) { on ->
            controller.updateSettings { it.copy(automation = it.automation.copy(directRaceBoxBleEnabled = on)) }
        }
        HorizontalDivider(color = Obsidian.Border)
        ObsidianToggleRow(
            title = "Simulate 70 mph Highway Drive (25 Hz)",
            subtitle = "Verify 60 FPS lockstep, Uniden Ka bogey, orbiting patrol aircraft & Risk Score indoors",
            checked = simulationEnabled,
            accent = Obsidian.Cyan,
        ) { controller.setSimulationEnabled(it) }
    }
}

@Composable
private fun AudioAndHapticsPane(
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
    voiceState: VoiceListenerState,
    ttsState: TtsEngineState,
    onRequestAudioPermission: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val au = settings.audio
    val vc = settings.voice
    var customWakeInput by remember(vc.wakePhrase) { mutableStateOf(vc.wakePhrase) }
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val holdsAssistantRole = remember(resumeTick, voiceState.mode, vc.carAssistButtonEnabled) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val rm = context.getSystemService(RoleManager::class.java)
                rm?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
            }.getOrDefault(false)
        } else {
            false
        }
    }

    val voiceModeSummary = when {
        vc.handsFreeWakeWordEnabled -> "Continuous Wake (\"${vc.wakePhrase}\")"
        vc.carAssistButtonEnabled -> "Car Assistant Button (1-Shot)"
        else -> "Tap HUD Mic (1-Shot)"
    }

    ObsidianHeroStrip(
        title = "Priority Audio, Voice & Haptics",
        subtitle = "${au.streamMode.name} stream · ${au.toneProfile.name.replace('_', ' ')} · Voice: $voiceModeSummary",
        accent = Obsidian.Violet,
    )

    ObsidianSectionCard(accentBarColor = Obsidian.Cyan) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Car Steering-Wheel Voice / Assistant Button", color = Obsidian.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
            ObsidianStatusPill(
                label = when {
                    voiceState.mode == VoiceListenMode.AWAITING_COMMAND -> "LISTENING"
                    voiceState.mode == VoiceListenMode.UNAVAILABLE -> "NO ASR"
                    voiceState.mode == VoiceListenMode.WAKE_STANDBY -> "WAKE ON"
                    holdsAssistantRole && vc.carAssistButtonEnabled -> "DEFAULT BTN"
                    vc.carAssistButtonEnabled -> "CAR BTN"
                    else -> "TAP MIC"
                },
                color = when {
                    voiceState.mode == VoiceListenMode.AWAITING_COMMAND -> Obsidian.Cyan
                    voiceState.mode == VoiceListenMode.UNAVAILABLE -> Obsidian.Crimson
                    voiceState.mode == VoiceListenMode.WAKE_STANDBY -> Obsidian.Amber
                    vc.carAssistButtonEnabled -> Obsidian.Emerald
                    else -> Obsidian.TextSecondary
                },
            )
        }
        Text(
            "Recommended for vehicles: press your car's steering-wheel Voice / Assistant button (or tap the HUD Mic pill) to open the mic for one command only. The microphone is immediately released after each command so car stereo & Bluetooth audio stay untouched.",
            color = Obsidian.TextSecondary,
            fontSize = 11.sp,
        )
        ObsidianToggleRow(
            title = "Bind Car Voice / Assistant Button",
            subtitle = "Handles Android Assist, Voice Command intents & steering-wheel voice keys (zero continuous mic hold)",
            checked = vc.carAssistButtonEnabled,
            accent = Obsidian.Emerald,
        ) { on ->
            controller.updateSettings { it.copy(voice = it.voice.copy(carAssistButtonEnabled = on)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = {
                    val candidates = listOf(
                        Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
                        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                        Intent(Settings.ACTION_SETTINGS),
                    )
                    val launched = candidates.any { intent ->
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(intent); true }.getOrDefault(false)
                    }
                    if (!launched) {
                        Toast.makeText(context, "Open Android Settings -> Default Apps -> Digital Assistant", Toast.LENGTH_LONG).show()
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (holdsAssistantRole) Obsidian.Emerald else Obsidian.Cyan,
                    contentColor = Color.Black,
                ),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = if (holdsAssistantRole) "Car Assistant: OpenRadar (Change)" else "Set OpenRadar as Car Assistant App",
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(
                onClick = {
                    if (!controller.startManualVoiceCommand(playReadyChime = true)) {
                        onRequestAudioPermission()
                    }
                },
                border = BorderStroke(1.dp, Obsidian.Cyan.copy(alpha = 0.65f)),
            ) {
                Text("Test Mic", color = Obsidian.Cyan, fontWeight = FontWeight.Bold, fontSize = 11.5.sp)
            }
        }
        ObsidianToggleRow(
            title = "Prefer On-Device Offline Speech Recognition",
            subtitle = "Lower latency & works in zero-signal mountain/canyon areas when supported",
            checked = vc.preferOfflineRecognition,
            accent = Obsidian.Emerald,
        ) { on ->
            controller.updateSettings { it.copy(voice = it.voice.copy(preferOfflineRecognition = on)) }
        }
        voiceState.statusNote?.let { note ->
            Text(note, color = Obsidian.Amber, fontSize = 10.5.sp)
        }
        voiceState.lastHeardText?.let { heard ->
            Text("Last heard: \"$heard\"", color = Obsidian.TextSecondary, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
        }
        Text(
            "Commands: \"report police / hidden police / opposite side / accident / pothole / debris\", \"still there / confirm\", \"not there / gone\", \"navigate to <place>\", \"cancel navigation\", \"rally on/off\", \"mute\", \"lockout\", \"weather on/off\".",
            color = Obsidian.TextSecondary,
            fontSize = 10.5.sp,
        )
    }

    ObsidianCollapsibleCard(
        title = "Optional: Continuous Wake Word",
        subtitle = "Keeps microphone continuously active (not recommended in cars)",
        accent = Obsidian.Amber,
        initiallyExpanded = vc.handsFreeWakeWordEnabled,
        badge = {
            ObsidianStatusPill(
                label = if (vc.handsFreeWakeWordEnabled) "MIC ALWAYS ON" else "OFF",
                color = if (vc.handsFreeWakeWordEnabled) Obsidian.Amber else Obsidian.TextSecondary,
            )
        },
    ) {
        Text(
            "Note: Continuous wake-word listening keeps the microphone bound nonstop, which can hold Bluetooth HFP or lower car stereo audio quality. Keep this OFF to use your car's steering-wheel Assistant button instead.",
            color = Obsidian.Amber,
            fontSize = 10.5.sp,
        )
        ObsidianToggleRow(
            title = "Continuous Wake Word Listening",
            subtitle = "Say \"${vc.wakePhrase}, report hidden police\" without pressing any button",
            checked = vc.handsFreeWakeWordEnabled,
            accent = Obsidian.Amber,
        ) { on ->
            controller.updateSettings { it.copy(voice = it.voice.copy(handsFreeWakeWordEnabled = on)) }
            if (on) onRequestAudioPermission()
        }
        ObsidianChipSelector(
            label = "Wake Phrase Preset",
            options = listOf(
                "Hey Radar" to "Hey Radar",
                "Co-Pilot" to "Co-Pilot",
                "Open Radar" to "Open Radar",
                "Scout" to "Scout",
            ),
            selected = vc.wakePhrase,
            accent = Obsidian.Cyan,
        ) { preset ->
            customWakeInput = preset
            controller.updateSettings { it.copy(voice = it.voice.copy(wakePhrase = preset)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = customWakeInput,
                onValueChange = { customWakeInput = it },
                label = { Text("Custom Wake Phrase", fontSize = 11.sp) },
                placeholder = { Text("Hey Radar", fontSize = 11.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    val clean = customWakeInput.trim().ifBlank { "Hey Radar" }
                    controller.updateSettings { it.copy(voice = it.voice.copy(wakePhrase = clean)) }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color.Black),
            ) { Text("Set", fontWeight = FontWeight.Bold) }
        }
    }

    ObsidianSectionCard(accentBarColor = Obsidian.Violet) {
        ObsidianToggleRow("Master Audio Mute", "Silence all alert tones, beeper, and voice callouts", au.masterMuted, Obsidian.Amber) { on ->
            controller.updateSettings { it.copy(audio = it.audio.copy(masterMuted = on)) }
        }
        val gainPct = (au.volumeGain * 100).roundToInt()
        ObsidianSliderRow(
            title = "Alert & Co-Pilot Gain",
            valueLabel = if (gainPct > 105) "$gainPct% (Boost)" else "$gainPct%",
            value = au.volumeGain.coerceIn(0.25f, 2.0f),
            range = 0.25f..2.0f,
            accent = Obsidian.Violet,
        ) { v ->
            controller.updateSettings { it.copy(audio = it.audio.copy(volumeGain = v)) }
        }
        ObsidianChipSelector(
            label = "Audio Stream Routing",
            options = listOf(
                AudioStreamMode.NAVIGATION to "Navigation",
                AudioStreamMode.MEDIA to "Media",
                AudioStreamMode.ALARM to "Alarm",
                AudioStreamMode.NOTIFICATION to "Notification",
            ),
            selected = au.streamMode,
            accent = Obsidian.Violet,
        ) { m -> controller.updateSettings { it.copy(audio = it.audio.copy(streamMode = m)) } }
        Text(
            "Navigation requests transient Navigation Guidance focus for Android Auto & AAOS Navigation channels. On single-loopback CarPlay AI boxes (e.g. Carlinkit Tbox), concurrent media + alerts share CarPlay Media, so OpenRadar normalizes speech to broadcast loudness and supports up to 200% Boost above ducked music.",
            color = Obsidian.TextSecondary,
            fontSize = 10.5.sp,
        )

        ObsidianChipSelector(
            label = "Alert Tone Pack",
            options = listOf(
                ToneProfile.TACTICAL to "Tactical",
                ToneProfile.UNIDEN_CLASSIC to "Uniden Classic",
                ToneProfile.MINIMAL_CHIME to "Minimal Chime",
            ),
            selected = au.toneProfile,
            accent = Obsidian.Violet,
        ) { p -> controller.updateSettings { it.copy(audio = it.audio.copy(toneProfile = p)) } }
    }

    ObsidianCollapsibleCard("Voice TTS, Dynamic Beeper & Visual Flash", "Fine-tune speech announcements, continuous signal cadence & critical screen flash", Obsidian.Violet) {
        ObsidianToggleRow("Dynamic Proximity / Signal Beeper", "Continuous pulsing tone accelerating with RD signal strength 1–8", au.dynamicBeeperEnabled, Obsidian.Crimson) { on ->
            controller.updateSettings { it.copy(audio = it.audio.copy(dynamicBeeperEnabled = on)) }
        }
        ObsidianToggleRow(
            "Duck Music via Android AudioFocus",
            "Lower Spotify/media during alerts & Co-Pilot (turn OFF if using CarPlay AltAudio hardware ducking)",
            au.duckMusicOnCritical,
            Obsidian.Violet,
        ) { on ->
            controller.updateSettings { it.copy(audio = it.audio.copy(duckMusicOnCritical = on)) }
        }
        ObsidianToggleRow("Voice Announcements (TTS)", "Spoken threat alerts via Android Text-to-Speech", au.ttsEnabled, Obsidian.Violet) { on ->
            controller.updateSettings { it.copy(audio = it.audio.copy(ttsEnabled = on)) }
        }
        ObsidianToggleRow("Speak Radar Frequency", "Announce e.g. '34.712 GHz' for hardware bogeys", au.ttsSpeakFrequency, Obsidian.Violet) { on ->
            controller.updateSettings { it.copy(audio = it.audio.copy(ttsSpeakFrequency = on)) }
        }
        ObsidianToggleRow("Speak Threat Distance", "Announce distance ahead for police/cameras/aircraft", au.ttsSpeakDistance, Obsidian.Violet) { on ->
            controller.updateSettings { it.copy(audio = it.audio.copy(ttsSpeakDistance = on)) }
        }
        ObsidianToggleRow("Critical Screen-Edge Flash", "Red cockpit frame pulse during Laser or strong Ka", au.visualScreenFlashOnCritical, Obsidian.Crimson) { on ->
            controller.updateSettings { it.copy(audio = it.audio.copy(visualScreenFlashOnCritical = on)) }
        }
        ObsidianToggleRow("Haptic Vibration on Critical", "Short vibration pulse on phones/tablets", au.vibrateOnCritical, Obsidian.Amber) { on ->
            controller.updateSettings { it.copy(audio = it.audio.copy(vibrateOnCritical = on)) }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Speech Engine: ${ttsState.statusLabel}",
                color = if (ttsState.ready) Obsidian.Emerald else Obsidian.Amber,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (!ttsState.ready) {
                OutlinedButton(onClick = { controller.retryTtsEngine() }) {
                    Text("Retry TTS", color = Obsidian.Cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        ttsState.lastError?.let { err ->
            Text(err, color = Obsidian.Amber, fontSize = 10.5.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { controller.testAudioAlert(critical = true) },
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Crimson, contentColor = Color.White),
                modifier = Modifier.weight(1f),
            ) { Text("Test Critical", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
            OutlinedButton(
                onClick = { controller.testAudioAlert(critical = false) },
                modifier = Modifier.weight(1f),
            ) { Text("Test Advisory", color = Obsidian.TextPrimary, fontSize = 11.5.sp, maxLines = 1) }
            Button(
                onClick = { controller.testCopilotVoice() },
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Amber, contentColor = Color.Black),
                modifier = Modifier.weight(1f),
            ) { Text("Test Co-Pilot", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
        }
    }

    ObsidianCollapsibleCard(
        "Alert Priority & Unique Tone Audition",
        "Strict single-tone priority — only the highest-priority alert plays; tap any alert to preview its tone",
        Obsidian.Cyan,
    ) {
        Text(
            "Priority order (highest preempts lower): Collision → Cut-In → Laser → Emergency → Ka Radar → Ped/Animal → Incident → Police → Aircraft → K/X Radar → Pothole → Camera → Hazard → Nav → Green Light",
            color = Obsidian.TextMuted,
            fontSize = 10.5.sp,
            lineHeight = 14.sp,
        )
        val auditionRows = listOf(
            listOf(
                AlertSoundCategory.COLLISION_CRITICAL to "Collision",
                AlertSoundCategory.CUT_IN_CRITICAL to "Cut-In",
                AlertSoundCategory.LASER to "Laser",
            ),
            listOf(
                AlertSoundCategory.EMERGENCY_VEHICLE to "Emergency",
                AlertSoundCategory.RADAR_KA to "Ka Radar",
                AlertSoundCategory.VISION_HAZARD to "Ped/Animal",
            ),
            listOf(
                AlertSoundCategory.ROAD_INCIDENT to "Accident",
                AlertSoundCategory.POLICE to "Police",
                AlertSoundCategory.AIRCRAFT to "Aircraft",
            ),
            listOf(
                AlertSoundCategory.RADAR_KX to "K/X Radar",
                AlertSoundCategory.POTHOLE to "Pothole",
                AlertSoundCategory.CAMERA_ALPR to "Camera",
            ),
            listOf(
                AlertSoundCategory.WORK_ZONE_HAZARD to "Hazard",
                AlertSoundCategory.GREEN_LIGHT to "Green Go",
                AlertSoundCategory.UI_FEEDBACK to "Voice Pip",
            ),
        )
        auditionRows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                rowItems.forEach { (cat, label) ->
                    OutlinedButton(
                        onClick = { controller.previewAlertTone(cat) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            label,
                            color = Obsidian.TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfilesAndAutomationPane(
    context: Context,
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
    floatingHudRunning: Boolean,
    alertLog: List<com.openradar.core.engine.settings.AlertHistoryEntry>,
    updateState: UpdateState,
    onToggleFloatingHud: () -> Unit,
    onLaunchWaze: () -> Unit,
    onEnterPip: () -> Unit,
) {
    var newProfName by remember { mutableStateOf("") }
    var newProfBt by remember { mutableStateOf("") }
    var btTarget by remember(settings.automation.autoStartBluetoothDeviceName) {
        mutableStateOf(settings.automation.autoStartBluetoothDeviceName)
    }
    var importJsonText by remember { mutableStateOf("") }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    ObsidianHeroStrip(
        title = "Updates, Settings Packs & Automation",
        subtitle = "Installed v${BuildConfig.VERSION_NAME} · ${settings.profiles.size} packs · ${alertLog.size} logged alerts",
        accent = Obsidian.Rose,
    )

    // GitHub Releases Auto-Updater
    ObsidianSectionCard(accentBarColor = Obsidian.Cyan) {
        val statusText = when (updateState) {
            UpdateState.Idle -> "Installed v${BuildConfig.VERSION_NAME} · GitHub repo: ${settings.automation.updateRepoSlug}"
            UpdateState.Checking -> "Checking GitHub Releases..."
            is UpdateState.UpToDate -> "Up to date (v${updateState.currentVersion})"
            is UpdateState.Available -> "New release ${updateState.release.tagName} available (${updateState.release.apkSizeBytes / (1024 * 1024)} MB)"
            is UpdateState.Downloading -> {
                val pct = (updateState.progressFraction * 100f).roundToInt()
                "Grabbing ${updateState.release.tagName}… $pct%"
            }
            is UpdateState.ReadyToInstall -> "${updateState.release.tagName} ready" + if (updateState.sha256Verified) " · SHA-256 Verified" else ""
            is UpdateState.Failed -> "Update error: ${updateState.message}"
        }
        val statusColor = when (updateState) {
            is UpdateState.ReadyToInstall, is UpdateState.UpToDate -> Obsidian.Emerald
            is UpdateState.Available, is UpdateState.Downloading -> Obsidian.Cyan
            is UpdateState.Failed -> Obsidian.Crimson
            else -> Obsidian.TextSecondary
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("GitHub Auto-Updater", color = Obsidian.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text(statusText, color = statusColor, fontSize = 11.sp)
            }
            if (updateState is UpdateState.ReadyToInstall) {
                ObsidianStatusPill("READY", Obsidian.Emerald)
            }
        }

        if (updateState is UpdateState.Downloading) {
            LinearProgressIndicator(
                progress = { updateState.progressFraction },
                color = Obsidian.Cyan,
                trackColor = Obsidian.Elevated,
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    controller.checkForUpdates(
                        autoDownload = true,
                        triggerInstallWhenReady = true,
                    )
                },
                enabled = updateState !is UpdateState.Checking && updateState !is UpdateState.Downloading,
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color.Black),
                modifier = Modifier.weight(1f),
            ) {
                Text("Check & Grab Update", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            if (updateState is UpdateState.ReadyToInstall) {
                Button(
                    onClick = controller::installReadyUpdate,
                    colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Emerald, contentColor = Color.Black),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Install ${updateState.release.tagName}", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            } else if (updateState is UpdateState.Available) {
                OutlinedButton(
                    onClick = { controller.downloadAvailableUpdate(triggerInstallWhenReady = true) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Download ${updateState.release.tagName}", color = Obsidian.Cyan, fontSize = 12.sp)
                }
            }
        }

        ObsidianToggleRow(
            title = "Auto-Check GitHub Releases on Launch",
            subtitle = "Checks for newer OpenRadar releases when the app starts",
            checked = settings.automation.autoCheckUpdatesOnLaunch,
            accent = Obsidian.Cyan,
        ) { on ->
            controller.updateSettings { it.copy(automation = it.automation.copy(autoCheckUpdatesOnLaunch = on)) }
        }
        ObsidianToggleRow(
            title = "Grab APK Immediately When Found",
            subtitle = "Downloads and SHA-256 verifies new releases automatically as soon as checked",
            checked = settings.automation.autoDownloadUpdates,
            accent = Obsidian.Emerald,
        ) { on ->
            controller.updateSettings { it.copy(automation = it.automation.copy(autoDownloadUpdates = on)) }
        }
    }

    // Settings Packs (HR Profiles parity)
    ObsidianCollapsibleCard("Settings Packs (Profiles)", "Switch entire driving configurations in 1 tap or auto-trigger via Bluetooth", Obsidian.Rose) {
        settings.profiles.forEach { prof ->
            val active = prof.id == settings.activeProfileId
            Surface(
                color = if (active) Obsidian.Rose.copy(alpha = 0.14f) else Obsidian.Tile,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (active) Obsidian.Rose else Obsidian.Border),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(prof.name, color = Obsidian.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 12.5.sp)
                        Text(
                            "Act ${prof.alerts.activationSpeedMph} mph · QR ${prof.detector.quietRideSpeedMph} mph" +
                                (prof.triggerBluetoothName?.let { " · BT: $it" } ?: ""),
                            color = Obsidian.TextSecondary,
                            fontSize = 10.sp,
                        )
                    }
                    OutlinedButton(onClick = { controller.applyProfile(prof.id) }) {
                        Text(if (active) "Active" else "Apply", color = if (active) Obsidian.Rose else Obsidian.Cyan, fontSize = 11.sp)
                    }
                    IconButton(onClick = { controller.deleteProfile(prof.id) }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Delete, "Delete pack", tint = Obsidian.Crimson, modifier = Modifier.size(15.dp))
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = newProfName, onValueChange = { newProfName = it }, label = { Text("New Pack Name", fontSize = 11.sp) }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(value = newProfBt, onValueChange = { newProfBt = it }, label = { Text("BT Trigger (opt)", fontSize = 11.sp) }, singleLine = true, modifier = Modifier.weight(1f))
        }
        Button(
            onClick = {
                if (newProfName.isNotBlank()) {
                    controller.saveCurrentAsProfile(newProfName, newProfBt)
                    newProfName = ""
                    newProfBt = ""
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Rose, contentColor = Color.Black),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Save Current Settings as Pack", fontWeight = FontWeight.Bold) }
    }

    // Quick Actions & Bluetooth Auto-Start
    ObsidianSectionCard(accentBarColor = Obsidian.Cyan) {
        ObsidianToggleRow(
            title = "Bluetooth Auto-Start",
            subtitle = "Start OpenRadar engine when vehicle Bluetooth connects",
            checked = settings.automation.autoStartOnBluetooth,
            accent = Obsidian.Cyan,
        ) { on -> controller.updateSettings { it.copy(automation = it.automation.copy(autoStartOnBluetooth = on)) } }

        OutlinedTextField(
            value = btTarget,
            onValueChange = {
                btTarget = it
                controller.updateSettings { s -> s.copy(automation = s.automation.copy(autoStartBluetoothDeviceName = it)) }
            },
            label = { Text("Auto-Start BT Name Filter (blank = any)", fontSize = 11.sp) },
            placeholder = { Text("Kia Stinger / CarPlay / Uniden", fontSize = 11.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        ObsidianToggleRow(
            title = "Floating HUD Overlay (Maps / Waze)",
            subtitle = if (floatingHudRunning) "Overlay active — tap × on pill to close" else "Draggable speed/RD pill over navigation apps",
            checked = floatingHudRunning,
            accent = Obsidian.Amber,
        ) { onToggleFloatingHud() }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onLaunchWaze,
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color.Black),
                modifier = Modifier.weight(1f),
            ) { Text("Launch Waze", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
            OutlinedButton(onClick = onEnterPip, modifier = Modifier.weight(1f)) {
                Text("Enter PiP Mode", color = Obsidian.TextPrimary, fontSize = 12.sp)
            }
        }
    }

    // Backup / Restore Settings JSON
    ObsidianCollapsibleCard("Backup & Restore Settings JSON", "Copy or import full OpenRadar settings configuration", Obsidian.Blue, initiallyExpanded = false) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("OpenRadar Settings", controller.exportSettingsJson()))
                    Toast.makeText(context, "Settings JSON copied to clipboard", Toast.LENGTH_SHORT).show()
                },
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Blue, contentColor = Color.White),
                modifier = Modifier.weight(1f),
            ) { Text("Copy JSON", fontSize = 12.sp) }
            OutlinedButton(onClick = { controller.resetAllSettings() }, modifier = Modifier.weight(1f)) {
                Text("Reset Defaults", color = Obsidian.Crimson, fontSize = 12.sp)
            }
        }
        OutlinedTextField(
            value = importJsonText,
            onValueChange = { importJsonText = it },
            label = { Text("Paste Settings JSON to Import", fontSize = 11.sp) },
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                controller.importSettingsJson(importJsonText)
                    .onSuccess { Toast.makeText(context, "Imported settings", Toast.LENGTH_SHORT).show() }
                    .onFailure { Toast.makeText(context, "Invalid JSON: ${it.message}", Toast.LENGTH_SHORT).show() }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Import Settings JSON") }
    }

    // Session Alert Log Viewer
    ObsidianCollapsibleCard("Alert Session Log (${alertLog.size})", "Recent high/critical radar, police & patrol aircraft events", Obsidian.Amber, initiallyExpanded = false) {
        if (alertLog.isEmpty()) {
            Text("No alerts logged in this session yet.", color = Obsidian.TextSecondary, fontSize = 11.5.sp)
        } else {
            OutlinedButton(onClick = controller::clearAlertLog, modifier = Modifier.fillMaxWidth()) {
                Text("Clear Alert Log", color = Obsidian.Crimson, fontSize = 11.5.sp)
            }
            alertLog.asReversed().take(25).forEach { entry ->
                Surface(color = Obsidian.Tile, shape = RoundedCornerShape(8.dp), border = BorderStroke(1.dp, Obsidian.Border)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(entry.title, color = Obsidian.TextPrimary, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                            Text("${entry.subtitle} · ${entry.speedMph} mph", color = Obsidian.TextSecondary, fontSize = 10.sp)
                        }
                        Text(timeFmt.format(Date(entry.timestampMs)), color = Obsidian.TextMuted, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun NavigationAndRallyPane(
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
    navState: ActiveNavigationState,
    rallyState: RallyCopilotState,
    ttsState: TtsEngineState,
) {
    val nav = settings.navigation
    val rally = settings.rally
    val metric = settings.display.unitSystem == UnitSystem.METRIC

    val modeLabel = when (nav.drivingMode) {
        DrivingMode.RADAR_ONLY -> "Radar Only"
        DrivingMode.NAVIGATION -> "Turn-by-Turn"
        DrivingMode.RALLY_COPILOT -> "Rally Co-Pilot"
        DrivingMode.NAV_AND_RALLY -> "Nav + Rally"
    }

    ObsidianHeroStrip(
        title = "Navigation & Rally Co-Pilot",
        subtitle = "Active Mode: $modeLabel · Rally Source: ${rallyState.dataSourceLabel}",
        accent = Obsidian.Cyan,
        trailing = {
            ObsidianStatusPill(
                label = if (navState.isActive) "NAV ACTIVE" else if (rallyState.active) "RALLY ON" else "STANDBY",
                color = if (navState.isActive) Obsidian.Cyan else if (rallyState.active) Obsidian.Amber else Obsidian.TextSecondary,
            )
        },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ObsidianMetricTile(
                label = "Active Route",
                value = navState.route?.destinationName?.take(18) ?: "None",
                modifier = Modifier.weight(1f),
                valueColor = if (navState.isActive) Obsidian.Cyan else Obsidian.TextMuted,
            )
            ObsidianMetricTile(
                label = "CarPlay HUD Hook",
                value = if (nav.carPlayHudBridgeEnabled) "Armed" else "Off",
                modifier = Modifier.weight(1f),
                valueColor = if (nav.carPlayHudBridgeEnabled) Obsidian.Emerald else Obsidian.TextMuted,
            )
            ObsidianMetricTile(
                label = "Upcoming Notes",
                value = "${rallyState.upcomingCallouts.size}",
                modifier = Modifier.weight(1f),
                valueColor = if (rallyState.upcomingCallouts.isNotEmpty()) Obsidian.Amber else Obsidian.TextPrimary,
            )
        }
    }

    ObsidianSectionCard(accentBarColor = Obsidian.Cyan) {
        ObsidianChipSelector(
            label = "Driving Mode",
            options = listOf(
                DrivingMode.RADAR_ONLY to "Radar Only",
                DrivingMode.NAVIGATION to "Turn-by-Turn",
                DrivingMode.RALLY_COPILOT to "Rally Co-Pilot",
                DrivingMode.NAV_AND_RALLY to "Nav + Rally",
            ),
            selected = nav.drivingMode,
            accent = Obsidian.Cyan,
        ) { mode ->
            controller.setDrivingMode(mode)
        }

        val activeRoute = navState.route
        if (navState.isActive && activeRoute != null) {
            HorizontalDivider(color = Obsidian.Border)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(activeRoute.destinationName, color = Obsidian.TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "${NavigationGuidanceEngine.formatDisplayDistance(navState.remainingRouteMeters, metric)} · ${NavigationGuidanceEngine.formatDurationShort(navState.remainingDurationSeconds)}",
                        color = Obsidian.Emerald,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                OutlinedButton(onClick = controller::cancelNavigation) {
                    Text("End Route", color = Obsidian.Crimson, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    var osrmDraft by remember(nav.osrmBaseUrl) { mutableStateOf(nav.osrmBaseUrl) }
    ObsidianCollapsibleCard(
        title = "Turn-by-Turn & CarPlay HUD Bridge",
        subtitle = "Emits CATEGORY_NAVIGATION HUD notification, Tbox TBT broadcast & Android Auto Trip",
        accent = Obsidian.Cyan,
    ) {
        ObsidianToggleRow(
            title = "Voice Turn-by-Turn Guidance",
            subtitle = "Spoken distance milestones & turn calls (yields to critical Ka/Laser alerts)",
            checked = nav.voiceGuidanceEnabled,
            accent = Obsidian.Cyan,
        ) { on -> controller.updateSettings { it.copy(navigation = it.navigation.copy(voiceGuidanceEnabled = on)) } }

        ObsidianToggleRow(
            title = "CarPlay / Cluster HUD Bridge",
            subtitle = "Mirrors live turn arrows, distances & ETA to CarPlay HUD notification listeners & Android Auto clusters",
            checked = nav.carPlayHudBridgeEnabled,
            accent = Obsidian.Emerald,
        ) { on -> controller.updateSettings { it.copy(navigation = it.navigation.copy(carPlayHudBridgeEnabled = on)) } }

        ObsidianToggleRow(
            title = "Tbox Automotive TBT Broadcast",
            subtitle = "Sends AUTONAVI_STANDARD_BROADCAST_SEND (KEY_TYPE=10001) for Carlinkit/Lito CarPlay HUD daemons",
            checked = nav.autoNaviBroadcastEnabled,
            accent = Obsidian.Emerald,
        ) { on -> controller.updateSettings { it.copy(navigation = it.navigation.copy(autoNaviBroadcastEnabled = on)) } }

        ObsidianToggleRow(
            title = "Automatic Off-Route Recalculation",
            subtitle = if (controller.isGoogleMapsEngineActive(settings)) {
                "Recalculates via Google Routes (Traffic-Aware) if > 65 m off route for 4 seconds"
            } else {
                "Recalculates via OSRM if > 65 m off route for 4 seconds"
            },
            checked = nav.autoRerouteEnabled,
            accent = Obsidian.Cyan,
        ) { on -> controller.updateSettings { it.copy(navigation = it.navigation.copy(autoRerouteEnabled = on)) } }

        HorizontalDivider(color = Obsidian.Border)
        ObsidianChipSelector(
            label = "Google Routes Live Traffic Refresh",
            options = listOf(
                60 to "1 min",
                180 to "3 min",
                300 to "5 min",
                0 to "Off",
            ),
            selected = nav.googleRoutesTrafficRefreshSec,
            accent = Obsidian.Emerald,
        ) { sec ->
            controller.updateSettings {
                it.copy(navigation = it.navigation.copy(googleRoutesTrafficRefreshSec = sec))
            }
        }
        Text(
            text = "When Google Maps engine is active, destination search uses Google Places and routing uses Google Routes v2 (TRAFFIC_AWARE_OPTIMAL + traffic-colored polylines).",
            color = Obsidian.TextSecondary,
            fontSize = 10.5.sp,
        )

        HorizontalDivider(color = Obsidian.Border)
        OutlinedTextField(
            value = osrmDraft,
            onValueChange = { osrmDraft = it },
            label = { Text("OSRM Router Base URL", fontSize = 11.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            onClick = {
                val cleaned = osrmDraft.trim().ifBlank { "https://router.project-osrm.org" }
                controller.updateSettings { it.copy(navigation = it.navigation.copy(osrmBaseUrl = cleaned)) }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Save Router URL", color = Obsidian.Cyan, fontSize = 12.sp) }
    }

    ObsidianCollapsibleCard(
        title = "Rally Co-Pilot Pacenotes",
        subtitle = "WRC 1–6 curve grading, live turn rate (°/s), stop signs & intersections",
        accent = Obsidian.Amber,
    ) {
        ObsidianToggleRow(
            title = "Enable Rally Co-Pilot",
            subtitle = "Analyzes road curvature ahead from offline packs, live OSM corridors, or active route",
            checked = rally.enabled,
            accent = Obsidian.Amber,
        ) { on ->
            val hasNav = navState.isActive
            val nextMode = when {
                on && hasNav -> DrivingMode.NAV_AND_RALLY
                on -> DrivingMode.RALLY_COPILOT
                hasNav -> DrivingMode.NAVIGATION
                else -> DrivingMode.RADAR_ONLY
            }
            controller.setDrivingMode(nextMode)
        }

        ObsidianToggleRow(
            title = "Spoken WRC Co-Driver Callouts",
            subtitle = "Calls curves, modifiers (Tightens/Opens/Long), and chained 'into' corners",
            checked = rally.voiceCalloutsEnabled,
            accent = Obsidian.Amber,
        ) { on -> controller.updateSettings { it.copy(rally = it.rally.copy(voiceCalloutsEnabled = on)) } }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = { controller.testCopilotVoice() },
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Amber, contentColor = Color.Black),
                modifier = Modifier.weight(1f),
            ) {
                Text("Test Co-Pilot Voice", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
            }
            if (!ttsState.ready) {
                OutlinedButton(onClick = { controller.retryTtsEngine() }) {
                    Text("Retry TTS", color = Obsidian.Cyan, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                ObsidianStatusPill(
                    label = ttsState.statusLabel.uppercase(Locale.US),
                    color = Obsidian.Emerald,
                )
            }
        }
        if (settings.audio.streamMode == AudioStreamMode.NAVIGATION) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Silent on CarPlay Tbox? Route TTS over Media stream.",
                    color = Obsidian.TextSecondary,
                    fontSize = 10.5.sp,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = {
                        controller.updateSettings { it.copy(audio = it.audio.copy(streamMode = AudioStreamMode.MEDIA)) }
                        controller.testCopilotVoice()
                    },
                ) {
                    Text("Use Media", color = Obsidian.Cyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        ttsState.lastError?.let { err ->
            Text("TTS: $err", color = Obsidian.Amber, fontSize = 10.5.sp)
        }

        ObsidianChipSelector(
            label = "Co-Pilot Voice Accent",
            options = listOf(
                TtsVoiceAccent.BRITISH_WRC to "British (WRC)",
                TtsVoiceAccent.AUSTRALIAN to "Australian",
                TtsVoiceAccent.US_ENGLISH to "US English",
                TtsVoiceAccent.SYSTEM_DEFAULT to "System",
            ),
            selected = settings.audio.ttsVoiceAccent,
            accent = Obsidian.Amber,
        ) { accent ->
            controller.updateSettings { it.copy(audio = it.audio.copy(ttsVoiceAccent = accent)) }
        }

        val rallyCtx = LocalContext.current
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = {
                    val intents = listOf(
                        Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
                        Intent("com.android.settings.TTS_SETTINGS"),
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                        Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.tts")),
                    )
                    val ok = intents.any { i ->
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { rallyCtx.startActivity(i); true }.getOrDefault(false)
                    }
                    if (!ok) {
                        Toast.makeText(rallyCtx, "No TTS voice pack manager found on this device", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            ) {
                Text("Install Voices", color = Obsidian.Cyan, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            OutlinedButton(
                onClick = {
                    val intents = listOf(
                        Intent("com.android.settings.TTS_SETTINGS"),
                        Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
                        Intent(Settings.ACTION_SETTINGS),
                    )
                    val ok = intents.any { i ->
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { rallyCtx.startActivity(i); true }.getOrDefault(false)
                    }
                    if (!ok) {
                        Toast.makeText(rallyCtx, "Unable to open Android TTS settings", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            ) {
                Text("TTS Settings", color = Obsidian.Cyan, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            OutlinedButton(
                onClick = { controller.retryTtsEngine() },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text("Reload", color = Obsidian.Amber, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }

        val clampedRate = settings.audio.ttsSpeechRate.coerceIn(0.95f, 1.35f)
        ObsidianSliderRow(
            title = "Co-Pilot Voice Cadence",
            subtitle = "Crisper, faster delivery cuts down drawn-out speech (1.12x recommended)",
            valueLabel = String.format(Locale.US, "%.2fx", clampedRate),
            value = clampedRate,
            range = 0.95f..1.35f,
            accent = Obsidian.Amber,
        ) { r ->
            controller.updateSettings { it.copy(audio = it.audio.copy(ttsSpeechRate = r.coerceIn(0.95f, 1.35f))) }
        }

        ObsidianToggleRow(
            title = "Overspeed Corner Warning",
            subtitle = "Speaks corner target speed only when approaching too fast for your max lateral G",
            checked = rally.speakAdvisorySpeed,
            accent = Obsidian.Cyan,
        ) { on -> controller.updateSettings { it.copy(rally = it.rally.copy(speakAdvisorySpeed = on)) } }

        ObsidianToggleRow(
            title = "Call Stop Signs Ahead",
            subtitle = "High-priority caution callout + closer reminder for upcoming stop signs",
            checked = rally.callStopSigns,
            accent = Obsidian.Crimson,
        ) { on -> controller.updateSettings { it.copy(rally = it.rally.copy(callStopSigns = on)) } }

        ObsidianToggleRow(
            title = "Call Yield Signs, Signals & Rail Crossings",
            subtitle = "Announces yield signs, traffic lights, and railroad crossings ahead",
            checked = rally.callYieldAndSignals,
            accent = Obsidian.Orange,
        ) { on -> controller.updateSettings { it.copy(rally = it.rally.copy(callYieldAndSignals = on)) } }

        ObsidianToggleRow(
            title = "Call Intersections, T-Junctions & Roundabouts",
            subtitle = "Detects crossing roads & junctions along your road ahead",
            checked = rally.callIntersections,
            accent = Obsidian.Amber,
        ) { on -> controller.updateSettings { it.copy(rally = it.rally.copy(callIntersections = on)) } }

        val clampedLookahead = rally.lookaheadSeconds.coerceIn(2.5f, 7.0f)
        ObsidianSliderRow(
            title = "Speed-Adaptive Lead Time",
            subtitle = "How many seconds ahead the co-driver calls upcoming corners & signs (tighter for gentle bends)",
            valueLabel = String.format(Locale.US, "%.1f s", clampedLookahead),
            value = clampedLookahead,
            range = 2.5f..7.0f,
            accent = Obsidian.Amber,
        ) { v -> controller.updateSettings { it.copy(rally = it.rally.copy(lookaheadSeconds = v)) } }

        ObsidianSliderRow(
            title = "Curve Sensitivity (Max WRC Grade)",
            subtitle = "1 = Hairpins/Acute only · 5 = Fast sweepers · 6 = All gentle bends",
            valueLabel = "Grade 1–${rally.maxCalloutGrade}",
            value = rally.maxCalloutGrade.toFloat(),
            range = 1f..6f,
            steps = 4,
            accent = Obsidian.Amber,
        ) { v -> controller.updateSettings { it.copy(rally = it.rally.copy(maxCalloutGrade = v.roundToInt().coerceIn(1, 6))) } }

        val clampedLatG = rally.targetLateralG.coerceIn(0.30f, 1.10f)
        ObsidianSliderRow(
            title = "Max Cornering Lateral G",
            subtitle = "Calibrates overspeed corner warnings (0.30g Touring ↔ 1.10g Track)",
            valueLabel = String.format(Locale.US, "%.2fg", clampedLatG),
            value = clampedLatG,
            range = 0.30f..1.10f,
            accent = Obsidian.Cyan,
        ) { v -> controller.updateSettings { it.copy(rally = it.rally.copy(targetLateralG = v.coerceIn(0.30f, 1.10f))) } }
    }
}

@Composable
private fun OfflineRegionsPane(
    controller: RadarEngineController,
    engineState: com.openradar.core.engine.model.EngineState,
    navState: ActiveNavigationState,
    regions: List<OfflineRegionPackMeta>,
    progress: OfflineDownloadProgress,
) {
    val totalBytes = regions.sumOf { it.totalSizeBytes }
    val totalRoads = regions.sumOf { it.roadCount }

    ObsidianHeroStrip(
        title = "Offline Regions & Map Preloader",
        subtitle = "Preload MapLibre vector tiles, 3D buildings, Posted Speed Limits & Rally road/sign packs for zero-signal areas",
        accent = Obsidian.Emerald,
        trailing = {
            ObsidianStatusPill(
                label = if (progress.active) "DOWNLOADING" else "${regions.size} PACKS",
                color = if (progress.active) Obsidian.Amber else Obsidian.Emerald,
            )
        },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ObsidianMetricTile("Saved Regions", "${regions.size}", Modifier.weight(1f), Obsidian.Emerald)
            ObsidianMetricTile("Storage Used", OfflineMapRegionManager.formatBytes(totalBytes), Modifier.weight(1f), Obsidian.Cyan)
            ObsidianMetricTile("Offline Roads", "$totalRoads", Modifier.weight(1f), Obsidian.Amber)
        }
    }

    var regionName by remember { mutableStateOf("Local Area") }
    var centerMode by remember { mutableStateOf("GPS") } // GPS, DEST, CUSTOM
    var customLat by remember { mutableStateOf("39.4614") } // Default Hocking Hills OH example
    var customLon by remember { mutableStateOf("-82.5356") }
    var radiusMiles by remember { mutableStateOf(20.0) }
    var maxZoom by remember { mutableStateOf(14) }
    var includeRallyPack by remember { mutableStateOf(true) }

    val resolvedCenter: GeoPoint? = when (centerMode) {
        "GPS" -> engineState.pose?.position?.takeIf { it.isValid() }
        "DEST" -> navState.route?.destination?.takeIf { it.isValid() }
        else -> {
            val la = customLat.trim().toDoubleOrNull()
            val lo = customLon.trim().toDoubleOrNull()
            if (la != null && lo != null) GeoPoint(la, lo).takeIf { it.isValid() } else null
        }
    }

    ObsidianSectionCard(accentBarColor = Obsidian.Emerald) {
        Text("Preload New Offline Region", color = Obsidian.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 13.5.sp)

        OutlinedTextField(
            value = regionName,
            onValueChange = { regionName = it },
            label = { Text("Region Name (e.g. Hocking Hills, Tail of the Dragon)", fontSize = 11.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        ObsidianChipSelector(
            label = "Region Center",
            options = listOf(
                "GPS" to "Current GPS",
                "DEST" to "Active Destination",
                "CUSTOM" to "Custom Lat/Lon",
            ),
            selected = centerMode,
            accent = Obsidian.Emerald,
        ) { centerMode = it }

        if (centerMode == "CUSTOM") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = customLat,
                    onValueChange = { customLat = it },
                    label = { Text("Latitude", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = customLon,
                    onValueChange = { customLon = it },
                    label = { Text("Longitude", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            val coordNote = resolvedCenter?.let {
                String.format(Locale.US, "Center: %.4f, %.4f", it.lat, it.lon)
            } ?: if (centerMode == "DEST") "No active navigation destination — switch to Current GPS or Custom." else "Waiting for GPS lock — switch to Custom Lat/Lon or enable Demo Mode."
            Text(coordNote, color = if (resolvedCenter != null) Obsidian.Emerald else Obsidian.Amber, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        }

        ObsidianChipSelector(
            label = "Coverage Radius",
            options = listOf(10.0 to "10 mi", 20.0 to "20 mi", 35.0 to "35 mi", 50.0 to "50 mi"),
            selected = radiusMiles,
            accent = Obsidian.Cyan,
        ) { radiusMiles = it }

        ObsidianChipSelector(
            label = "Vector Map Detail",
            options = listOf(13 to "z8–z13 (Fast / Wide)", 14 to "z8–z14 (Full + 3D Buildings)"),
            selected = maxZoom,
            accent = Obsidian.Cyan,
        ) { maxZoom = it }

        resolvedCenter?.let { ctr ->
            val safeZ = OfflineMapRegionManager.clampSafeMaxZoom(ctr, radiusMiles, maxZoom)
            val estTiles = OfflineMapRegionManager.estimateTileCount(ctr, radiusMiles, 8, safeZ)
            val note = if (safeZ < maxZoom) {
                "Estimated: ~$estTiles tiles (auto-capped to z8–z$safeZ for ${radiusMiles.roundToInt()} mi radius)"
            } else {
                "Estimated: ~$estTiles vector tiles (z8–z$safeZ, covers both Day & Night modes)"
            }
            Text(note, color = Obsidian.Cyan, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
        }

        ObsidianToggleRow(
            title = "Include Offline Roads, Speed Limits & Stop Signs Pack",
            subtitle = "Caches OSM road polylines, maxspeed signs, stop/yield signs & intersections for zero-signal Rally Co-Pilot",
            checked = includeRallyPack,
            accent = Obsidian.Emerald,
        ) { includeRallyPack = it }

        if (progress.active) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(progress.stageLabel, color = Obsidian.Cyan, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                LinearProgressIndicator(
                    progress = { progress.fraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = Obsidian.Emerald,
                )
                OutlinedButton(onClick = controller::cancelOfflineDownload, modifier = Modifier.fillMaxWidth()) {
                    Text("Cancel Download", color = Obsidian.Crimson, fontSize = 11.5.sp)
                }
            }
        } else {
            progress.errorMessage?.let { err ->
                Text(err, color = Obsidian.Crimson, fontSize = 11.5.sp)
            }
            progress.finishedMessage?.let { ok ->
                Text(ok, color = Obsidian.Emerald, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
            }
            Button(
                onClick = {
                    val ctr = resolvedCenter ?: return@Button
                    controller.preloadOfflineRegion(
                        name = regionName,
                        center = ctr,
                        radiusMiles = radiusMiles,
                        maxZoom = maxZoom,
                        includeRallyAndPslPack = includeRallyPack,
                    )
                },
                enabled = resolvedCenter != null,
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Emerald, contentColor = Color(0xFF031A0D)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.Download, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Preload Offline Region Now", fontWeight = FontWeight.Bold)
            }
        }

        Text(
            "Tip: You can also long-press any point on the live map and tap 'Preload Offline Map + Rally Pack'.",
            color = Obsidian.TextSecondary,
            fontSize = 10.5.sp,
        )
    }

    ObsidianCollapsibleCard(
        title = "Saved Offline Regions (${regions.size})",
        subtitle = "Cached MapLibre SQLite tiles + local road/PSL/stop-sign packs",
        accent = Obsidian.Emerald,
    ) {
        if (regions.isEmpty()) {
            Text("No offline regions downloaded yet. Preload a region above before driving into zero-signal areas.", color = Obsidian.TextSecondary, fontSize = 11.5.sp)
        } else {
            regions.forEach { reg ->
                Surface(
                    color = Obsidian.Tile,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Obsidian.Border),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(reg.name, color = Obsidian.TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "${reg.radiusMiles.roundToInt()} mi · z${reg.minZoom}–z${reg.maxZoom} · ${OfflineMapRegionManager.formatBytes(reg.totalSizeBytes)}",
                                color = Obsidian.Cyan,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                            )
                            Text(
                                "${reg.mapTileCount} map tiles · ${if (reg.hasRallyPack) "${reg.roadCount} roads, ${reg.signCount} signs/stops" else "map tiles only"}",
                                color = Obsidian.TextSecondary,
                                fontSize = 10.sp,
                            )
                        }
                        if (!reg.hasRallyPack) {
                            IconButton(
                                onClick = { controller.retryOfflineRoadPack(reg.id) },
                                enabled = !progress.active,
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(Icons.Default.Download, "Download road & sign pack", tint = Obsidian.Emerald, modifier = Modifier.size(18.dp))
                            }
                        }
                        IconButton(onClick = { controller.deleteOfflineRegion(reg.id) }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.Delete, "Delete region", tint = Obsidian.Crimson, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CommaArLinkPane(
    controller: RadarEngineController,
    settings: com.openradar.core.engine.settings.OpenRadarSettings,
    arState: CommaArLinkState,
    leadAssistState: CommaLeadAssistState,
    visionState: TboxVisionSnapshot,
    bridgeStatus: TboxBridgeLinkStatus,
    healthBusy: Boolean,
    healthResult: String?,
) {
    val ar = settings.commaAr
    var hostInput by remember(ar.manualHost) { mutableStateOf(ar.manualHost) }
    var portInput by remember(ar.wsPort) { mutableStateOf(ar.wsPort.toString()) }

    val (statusLabel, statusColor) = when (arState.status) {
        CommaArConnectionStatus.STREAMING -> "STREAMING" to Obsidian.Emerald
        CommaArConnectionStatus.CONNECTED_IDLE -> "PARKED IDLE" to Obsidian.Cyan
        CommaArConnectionStatus.DISCOVERING -> "SCANNING LAN" to Obsidian.Amber
        CommaArConnectionStatus.CONNECTING -> "CONNECTING" to Obsidian.Amber
        CommaArConnectionStatus.RECONNECTING -> "RECONNECTING" to Obsidian.Amber
        CommaArConnectionStatus.ERROR -> "ERROR" to Obsidian.Crimson
        CommaArConnectionStatus.DISABLED -> "DISABLED" to Obsidian.TextMuted
    }

    ObsidianHeroStrip(
        title = "Comma Four AR Link v1",
        subtitle = buildString {
            append(arState.carFingerprint?.takeIf { it.isNotBlank() } ?: "Zero-overhead HEVC/H.264 + 20 Hz 3D telemetry")
            arState.dongleId?.takeIf { it.isNotBlank() }?.let { append(" · ${it.take(8)}") }
        },
        accent = statusColor,
        trailing = {
            ObsidianStatusPill(label = statusLabel, color = statusColor)
        },
        bottomContent = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ObsidianMetricTile(
                    label = "Host",
                    value = arState.host ?: (ar.manualHost.ifBlank { "Auto" }),
                    valueColor = Obsidian.Cyan,
                    modifier = Modifier.weight(1f),
                )
                ObsidianMetricTile(
                    label = "Lens / Codec",
                    value = "${arState.activeCamera.uppercase(Locale.US)} ${arState.codecName.ifBlank { "—" }}",
                    valueColor = Obsidian.Emerald,
                    modifier = Modifier.weight(1f),
                )
                ObsidianMetricTile(
                    label = "Stream",
                    value = if (arState.videoWidth > 0) {
                        "${arState.videoFps.roundToInt()} fps"
                    } else "—",
                    secondary = if (arState.videoWidth > 0) "${arState.videoWidth}x${arState.videoHeight}" else null,
                    modifier = Modifier.weight(1f),
                )
                ObsidianMetricTile(
                    label = "LAN RTT",
                    value = if (arState.latencyMs > 0) "${arState.latencyMs} ms" else "—",
                    valueColor = if (arState.latencyMs in 1..25) Obsidian.Emerald else Obsidian.Amber,
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )

    ObsidianCollapsibleCard(
        title = "Connection & LAN Discovery",
        subtitle = "Auto-discovers Comma Four on Starlink 5 GHz Wi-Fi or local hotspot (UDP ${ar.discoveryPort})",
        accent = Obsidian.Cyan,
    ) {
        ObsidianToggleRow(
            title = "Enable Comma AR Link",
            subtitle = "Connect to Comma Four ar_streamd for live AR video & 3D telemetry",
            checked = ar.enabled,
            accent = Obsidian.Emerald,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(enabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Zero-Config LAN Auto-Discovery",
            subtitle = "Listens & probes UDP ${ar.discoveryPort} across Starlink 5 GHz / Wi-Fi subnet",
            checked = ar.autoDiscover,
            accent = Obsidian.Cyan,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(autoDiscover = on)) }
            },
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = hostInput,
                onValueChange = { hostInput = it },
                label = { Text("Manual C4 IP (optional)", fontSize = 11.sp) },
                placeholder = { Text("Auto or 192.168.4.2", fontSize = 11.sp) },
                singleLine = true,
                modifier = Modifier.weight(1.6f),
            )
            OutlinedTextField(
                value = portInput,
                onValueChange = { portInput = it.filter { ch -> ch.isDigit() }.take(5) },
                label = { Text("WS Port", fontSize = 11.sp) },
                singleLine = true,
                modifier = Modifier.weight(0.75f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    val parsedPort = portInput.toIntOrNull()?.coerceIn(1, 65535) ?: 8091
                    controller.updateSettings {
                        it.copy(
                            commaAr = it.commaAr.copy(
                                manualHost = hostInput.trim(),
                                wsPort = parsedPort,
                            ),
                        )
                    }
                    controller.reconnectCommaAr()
                },
                colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color(0xFF03131D)),
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Default.Refresh, null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text("Save & Connect", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = { controller.testCommaArConnection() },
                enabled = !healthBusy,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    if (healthBusy) "Testing…" else "Test /health",
                    color = Obsidian.Emerald,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        if (!healthResult.isNullOrBlank()) {
            val ok = healthResult.startsWith("OK")
            Text(
                text = healthResult,
                color = if (ok) Obsidian.Emerald else Obsidian.Amber,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
        if (!arState.lastError.isNullOrBlank()) {
            Text(
                text = "Link status: ${arState.lastError}",
                color = Obsidian.Amber,
                fontSize = 10.5.sp,
            )
        }
    }

    ObsidianCollapsibleCard(
        title = "Display Mode & Smart Lens Switching",
        subtitle = "MBUX-style Auto-AR on turns, Split AR + Map, or Fullscreen AR Cockpit",
        accent = Obsidian.Emerald,
    ) {
        ObsidianChipSelector(
            label = "AR Display Mode",
            options = listOf(
                ArDisplayMode.OFF to "Off",
                ArDisplayMode.AUTO_TURN to "Auto Turn",
                ArDisplayMode.SPLIT to "Split AR+Map",
                ArDisplayMode.FULLSCREEN to "Fullscreen AR",
            ),
            selected = ar.displayMode,
            accent = Obsidian.Emerald,
            onSelect = { controller.setArDisplayModeSetting(it) },
        )
        val dashcamState by controller.dashcamState.collectAsState()
        ObsidianChipSelector(
            label = "Comma Camera Lens",
            options = buildList {
                add(ArCameraLens.AUTO to "Auto")
                add(ArCameraLens.WIDE to "Wide 120°")
                add(ArCameraLens.NARROW to "Narrow")
                add(ArCameraLens.ATLAS_HQ to "4K Atlas WDR")
                add(ArCameraLens.WIDE_HQ to "4MP Wide")
                add(ArCameraLens.NARROW_HQ to "4MP Narrow")
                add(ArCameraLens.QCAM to "Qcam H.264")
            },
            selected = ar.cameraLens,
            accent = Obsidian.Cyan,
            onSelect = { controller.setArCameraLens(it) },
        )
        HorizontalDivider(color = Obsidian.Border)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("4K WDR Atlas & 4MP HQ Vision / Dashcam", color = Obsidian.TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                Text(
                    text = when {
                        arState.atlasActive -> "Streaming 4K Atlas WDR (${arState.hqVideoWidth.takeIf { it > 0 } ?: 2688}×${arState.hqVideoHeight.takeIf { it > 0 } ?: 2160} · ${arState.hqBitrateBps / 1_000_000} Mbps @ ${arState.hqTargetFps} fps)"
                        arState.hqStreamActive -> "Streaming ${arState.hqStreamName ?: "4MP"} (${arState.hqVideoWidth}×${arState.hqVideoHeight} · ${arState.hqBitrateBps / 1_000_000} Mbps @ ${arState.hqTargetFps} fps)"
                        arState.atlasReady -> "Comma Four 4K WDR Atlas encoder ready (${arState.capabilities.maxHqWidth}×${arState.capabilities.maxHqHeight})"
                        arState.hqReady -> "Comma Four 4MP HQ encoder ready (${arState.capabilities.maxHqWidth}×${arState.capabilities.maxHqHeight})"
                        else -> "Auto-activates on Comma 4 Linux 7 / 4K Atlas & 4MP bridges (falls back to 1344×760 on older bridges)"
                    },
                    color = Obsidian.TextSecondary,
                    fontSize = 10.5.sp,
                )
            }
            ObsidianStatusPill(
                label = when {
                    arState.atlasActive -> "4K LIVE"
                    arState.hqStreamActive -> "4MP LIVE"
                    arState.atlasReady -> "4K READY"
                    arState.hqReady -> "4MP READY"
                    else -> "STD"
                },
                color = when {
                    arState.atlasActive || arState.hqStreamActive -> Obsidian.Emerald
                    arState.atlasReady || arState.hqReady -> Obsidian.Cyan
                    else -> Obsidian.TextMuted
                },
            )
        }
        ObsidianToggleRow(
            title = "4K WDR Atlas Mode (2688×2160)",
            subtitle = "Uses 12-bit WDR + noise-cored sharpened dual-panel atlas_hq for anti-glare night Sign OCR and dual-camera MP4 archiving",
            checked = ar.atlas4kEnabled,
            accent = Obsidian.Emerald,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(atlas4kEnabled = on)) } },
        )
        ObsidianToggleRow(
            title = "Dual-Stream Telephoto Sign OCR",
            subtitle = "Streams 4K Atlas / 4MP narrow telephoto alongside wide AR on local Wi-Fi (~29× more pixels on speed signs)",
            checked = ar.hqDualStreamVisionEnabled,
            accent = Obsidian.Cyan,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(hqDualStreamVisionEnabled = on)) } },
        )
        LaunchedEffect(Unit) {
            controller.refreshDashcamStorageStatus()
        }
        ObsidianToggleRow(
            title = "Zero-Reencode 4K/4MP Ring Dashcam",
            subtitle = if (dashcamState.recording) {
                "Recording ${dashcamState.sourceCamera} -> ${dashcamState.storageTargetLabel} (${dashcamState.activeClipSeconds}s · ${dashcamState.savedClipsCount} loop / ${dashcamState.lockedClipsCount} locked · ${dashcamState.usedStorageMb} MB)"
            } else {
                "Writes raw 4K/4MP HEVC CARV packets directly to rolling MP4 clips (0% re-encode CPU)"
            },
            checked = ar.hqDashcamEnabled,
            accent = Obsidian.Crimson,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(hqDashcamEnabled = on)) } },
        )
        ObsidianChipSelector(
            label = "Dashcam Storage Target",
            options = listOf(
                DashcamStorageMode.AUTO_SD to "SD Card (Auto)",
                DashcamStorageMode.SD_ONLY to "SD Only",
                DashcamStorageMode.INTERNAL to "Internal",
            ),
            selected = ar.hqDashcamStorageMode,
            accent = if (dashcamState.usingRemovableSd) Obsidian.Emerald else Obsidian.Amber,
            onSelect = { mode ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(hqDashcamStorageMode = mode)) }
            },
        )
        val freeGbText = if (dashcamState.availableStorageMb >= 1024L) {
            String.format(Locale.US, "%.1f GB free", dashcamState.availableStorageMb / 1024.0)
        } else if (dashcamState.availableStorageMb > 0L) {
            "${dashcamState.availableStorageMb} MB free"
        } else {
            "unavailable"
        }
        Text(
            text = when {
                dashcamState.lastError != null -> "Storage warning: ${dashcamState.lastError}"
                dashcamState.usingRemovableSd -> "Active volume: microSD Card ($freeGbText · ${dashcamState.usedStorageMb} MB used) — spares internal eMMC/UFS"
                dashcamState.removableSdAvailable -> "Active volume: Internal ($freeGbText · microSD also detected)"
                else -> "Active volume: Internal ($freeGbText · no removable microSD detected; will auto-switch when inserted)"
            },
            color = when {
                dashcamState.lastError != null -> Obsidian.Crimson
                dashcamState.usingRemovableSd -> Obsidian.Emerald
                else -> Obsidian.TextSecondary
            },
            fontSize = 10.5.sp,
        )
        ObsidianSliderRow(
            title = "Dashcam Storage Cap",
            subtitle = "Applies to both continuous loop and manual recordings (keeps ≥512 MB free headroom)",
            valueLabel = "${ar.hqDashcamMaxStorageGb} GB",
            value = ar.hqDashcamMaxStorageGb.toFloat().coerceIn(2f, 256f),
            range = 2f..256f,
            accent = Obsidian.Crimson,
            onValueChange = { v ->
                val snapped = ((v / 2f).roundToInt() * 2).coerceIn(2, 256)
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(hqDashcamMaxStorageGb = snapped)) }
            },
        )
        if (ar.hqDashcamEnabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { controller.lockDashcamEventClip("MANUAL") },
                    enabled = dashcamState.recording,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = if (dashcamState.recording) "Save / Lock Clip Now" else "Waiting for Stream…",
                        color = if (dashcamState.recording) Obsidian.Emerald else Obsidian.TextMuted,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            ObsidianToggleRow(
                title = "Auto-Lock Clips on Critical Events",
                subtitle = "Protects current + prior clip on Critical FCW / Cut-In warnings",
                checked = ar.hqDashcamAutoLockEvents,
                accent = Obsidian.Amber,
                onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(hqDashcamAutoLockEvents = on)) } },
            )
        }
        val tuningAtlas = ar.atlas4kEnabled && (arState.atlasReady || arState.atlasActive)
        ObsidianSliderRow(
            title = if (tuningAtlas) "4K Atlas Stream Bitrate" else "4MP HQ Stream Bitrate",
            subtitle = "Live-adjusted via set_hq_config (4–30 Mbps; auto-scales down when warm/throttled)",
            valueLabel = "${if (tuningAtlas) ar.atlasBitrateMbps else ar.hqBitrateMbps} Mbps",
            value = (if (tuningAtlas) ar.atlasBitrateMbps else ar.hqBitrateMbps).toFloat(),
            range = 4f..30f,
            accent = if (tuningAtlas) Obsidian.Emerald else Obsidian.Cyan,
            onValueChange = { v ->
                val clamped = v.roundToInt().coerceIn(4, 30)
                controller.updateSettings {
                    it.copy(
                        commaAr = if (tuningAtlas) {
                            it.commaAr.copy(atlasBitrateMbps = clamped)
                        } else {
                            it.commaAr.copy(hqBitrateMbps = clamped)
                        },
                    )
                }
            },
        )
        ObsidianSliderRow(
            title = if (tuningAtlas) "4K Atlas Target FPS" else "4MP HQ Target FPS",
            subtitle = if (tuningAtlas) "15 fps recommended (21–25% Comma Four Silver headroom)" else null,
            valueLabel = "${if (tuningAtlas) ar.atlasFps else ar.hqFps} fps",
            value = (if (tuningAtlas) ar.atlasFps else ar.hqFps).toFloat(),
            range = 5f..20f,
            accent = if (tuningAtlas) Obsidian.Emerald else Obsidian.Cyan,
            onValueChange = { v ->
                val clamped = v.roundToInt().coerceIn(5, 20)
                controller.updateSettings {
                    it.copy(
                        commaAr = if (tuningAtlas) {
                            it.commaAr.copy(atlasFps = clamped)
                        } else {
                            it.commaAr.copy(hqFps = clamped)
                        },
                    )
                }
            },
        )
        ObsidianToggleRow(
            title = "Allow 4MP Over Non-LAN Links",
            subtitle = "Keep off for LTE/WireGuard remote connections (local 5 GHz Wi-Fi always allowed)",
            checked = ar.allowHqOverNonLan,
            accent = Obsidian.Amber,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(allowHqOverNonLan = on)) } },
        )
        HorizontalDivider(color = Obsidian.Border)
        val visualNavState by controller.visualNavState.collectAsState()
        val engState by controller.engineState.collectAsState()
        val usingCommaGnss = engState.activeSource == com.openradar.core.engine.model.GpsSourceKind.COMMA_GNSS
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("GPS-Denied Visual Navigation", color = Obsidian.TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                Text(
                    text = when {
                        visualNavState.active ->
                            "Active · ±${visualNavState.estimatedAccuracyM.roundToInt()}m · ${visualNavState.distanceWithoutGnssM.roundToInt()}m w/o GPS · " +
                                "${visualNavState.totalVisualAnchors} visual snaps (${visualNavState.lastAnchorKind.shortLabel})"
                        usingCommaGnss ->
                            "Comma Four windshield GNSS active (bypassing jammed Tbox GPS)"
                        visualNavState.seeded ->
                            "Armed · Odo cal ${String.format(Locale.US, "%.3f", visualNavState.odoScaleFactor)}× · Auto-engages if USB 3.0 jams GPS"
                        else ->
                            "Auto-engages on GPS blackout using Comma GNSS, CAN odometry, curve matching & camera landmarks"
                    },
                    color = Obsidian.TextSecondary,
                    fontSize = 10.5.sp,
                )
            }
            ObsidianStatusPill(
                label = when {
                    visualNavState.active -> "VIS DR"
                    usingCommaGnss -> "C4 GNSS"
                    visualNavState.seeded -> "ARMED"
                    else -> "IDLE"
                },
                color = when {
                    visualNavState.active -> Obsidian.Violet
                    usingCommaGnss -> Obsidian.Emerald
                    visualNavState.seeded -> Obsidian.Cyan
                    else -> Obsidian.TextMuted
                },
            )
        }
        ObsidianToggleRow(
            title = "Comma Four GNSS Failover",
            subtitle = "Automatically switches to Comma Four windshield GPS whenever Tbox GPS is lost or degraded (>35 m)",
            checked = ar.commaGnssFailoverEnabled,
            accent = Obsidian.Emerald,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(commaGnssFailoverEnabled = on)) } },
        )
        ObsidianToggleRow(
            title = "Visual-Inertial Road Navigation",
            subtitle = "Navigates through total GPS blackouts using roadway curve matching, traffic lights, stop signs, speed signs & exit gores",
            checked = ar.visualRoadNavigationEnabled,
            accent = Obsidian.Violet,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(visualRoadNavigationEnabled = on)) } },
        )
        HorizontalDivider(color = Obsidian.Border)
        ObsidianSliderRow(
            title = "Auto-AR Turn Trigger Distance",
            subtitle = "Expands wide AR camera automatically before upcoming maneuvers",
            valueLabel = "${ar.autoArTriggerDistanceMeters.roundToInt()} m",
            value = ar.autoArTriggerDistanceMeters.toFloat(),
            range = 80f..600f,
            accent = Obsidian.Emerald,
            onValueChange = { v ->
                controller.updateSettings {
                    it.copy(commaAr = it.commaAr.copy(autoArTriggerDistanceMeters = (v / 10f).roundToInt() * 10.0))
                }
            },
        )
        ObsidianSliderRow(
            title = "Post-Turn Hold Duration",
            valueLabel = "${ar.autoArHoldAfterTurnSeconds.roundToInt()} s",
            value = ar.autoArHoldAfterTurnSeconds.toFloat(),
            range = 0f..12f,
            steps = 11,
            accent = Obsidian.Cyan,
            onValueChange = { v ->
                controller.updateSettings {
                    it.copy(commaAr = it.commaAr.copy(autoArHoldAfterTurnSeconds = v.roundToInt().toDouble()))
                }
            },
        )
        ObsidianSliderRow(
            title = "Auto Wide Lens Below Speed",
            subtitle = "Switches Auto lens to Wide 120° in city driving and Narrow on highway",
            valueLabel = "${ar.wideLensBelowMph.roundToInt()} mph",
            value = ar.wideLensBelowMph.toFloat(),
            range = 10f..55f,
            accent = Obsidian.Cyan,
            onValueChange = { v ->
                controller.updateSettings {
                    it.copy(commaAr = it.commaAr.copy(wideLensBelowMph = v.roundToInt().toDouble()))
                }
            },
        )
        ObsidianSliderRow(
            title = "Split Mode Map Width Share",
            subtitle = "Balance between Live AR Camera (left) and Tactical Map (right)",
            valueLabel = "${(ar.splitMapFraction * 100f).roundToInt()}% Map",
            value = ar.splitMapFraction,
            range = 0.30f..0.60f,
            accent = Obsidian.Teal,
            onValueChange = { v ->
                controller.updateSettings {
                    it.copy(commaAr = it.commaAr.copy(splitMapFraction = (v * 100f).roundToInt() / 100f))
                }
            },
        )
    }

    ObsidianCollapsibleCard(
        title = "Driver Assistance (Comma Lead Alerts)",
        subtitle = "Uses Comma radar/vision lead tracking to warn on rapid closing speed (FCW) and close vehicle cut-ins",
        accent = Obsidian.Crimson,
    ) {
        val unitMetric = settings.display.unitSystem == UnitSystem.METRIC
        val assistStatusText = when {
            !ar.leadAssistEnabled -> "OFF"
            leadAssistState.active && leadAssistState.hasLead -> {
                val d = leadAssistState.leadDistanceMeters ?: 0.0
                val distTxt = if (unitMetric) "${d.roundToInt()} m" else "${(d * 3.28084).roundToInt()} ft"
                val gapTxt = leadAssistState.leadTimeHeadwaySec?.let { String.format(Locale.US, " · %.1fs gap", it) }.orEmpty()
                "TRACKING LEAD · $distTxt$gapTxt"
            }
            leadAssistState.active -> "ACTIVE · CLEAR ROAD"
            leadAssistState.commaPaired -> "PAIRED · PARKED"
            else -> "STANDBY (PAIR COMMA)"
        }
        val assistColor = when {
            !ar.leadAssistEnabled -> Obsidian.TextMuted
            leadAssistState.activeAlert != null -> Obsidian.Crimson
            leadAssistState.active -> Obsidian.Emerald
            leadAssistState.commaPaired -> Obsidian.Cyan
            else -> Obsidian.Amber
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Live ADAS Status",
                color = Obsidian.TextSecondary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            ObsidianStatusPill(label = assistStatusText, color = assistColor)
        }
        ObsidianToggleRow(
            title = "Enable Comma Lead Driver Assistance",
            subtitle = "Runs continuously whenever Comma Four is paired & onroad (even in map-only view)",
            checked = ar.leadAssistEnabled,
            accent = Obsidian.Crimson,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(leadAssistEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "High Closing Speed Warning (FCW)",
            subtitle = "Warns when Time-To-Collision or required braking deceleration becomes unsafe",
            checked = ar.closingSpeedWarningEnabled,
            accent = Obsidian.Crimson,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(closingSpeedWarningEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Vehicle Cut-In Detection",
            subtitle = "Alerts when a vehicle abruptly enters your path at a close gap (suppressed during your own lane change)",
            checked = ar.cutInWarningEnabled,
            accent = Obsidian.Orange,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(cutInWarningEnabled = on)) }
            },
        )
        ObsidianChipSelector(
            label = "Warning Sensitivity",
            options = listOf(
                LeadAssistSensitivity.EARLY to "Early",
                LeadAssistSensitivity.NORMAL to "Normal",
                LeadAssistSensitivity.LATE to "Late",
            ),
            selected = ar.leadAssistSensitivity,
            accent = Obsidian.Crimson,
            onSelect = { sens ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(leadAssistSensitivity = sens)) }
            },
        )
        ObsidianSliderRow(
            title = "Minimum Activation Speed",
            subtitle = "Suppresses FCW & cut-in alerts below this speed to avoid parking-lot chatter",
            valueLabel = "${ar.leadAssistMinSpeedMph} mph",
            value = ar.leadAssistMinSpeedMph.toFloat(),
            range = 5f..45f,
            accent = Obsidian.Amber,
            onValueChange = { v ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(leadAssistMinSpeedMph = v.roundToInt().coerceIn(5, 45))) }
            },
        )
        ObsidianToggleRow(
            title = "Audible ADAS Chimes",
            subtitle = "Distinct automotive FCW & Cut-In chimes over your configured alert channel",
            checked = ar.leadAssistAudioAlerts,
            accent = Obsidian.Emerald,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(leadAssistAudioAlerts = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Spoken Voice Callouts",
            subtitle = "Also speaks \"Brake! Closing fast\" / \"Vehicle cut in\" via TTS",
            checked = ar.leadAssistVoiceWarnings,
            accent = Obsidian.Cyan,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(leadAssistVoiceWarnings = on)) }
            },
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { controller.triggerTestLeadAssistAlert(LeadAssistAlertKind.CLOSING_FAST) },
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    "Test Closing",
                    color = Obsidian.Crimson,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            OutlinedButton(
                onClick = { controller.triggerTestLeadAssistAlert(LeadAssistAlertKind.CUT_IN) },
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    "Test Cut-In",
                    color = Obsidian.Orange,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }

    ObsidianCollapsibleCard(
        title = "Tbox NPU Vision, Multi-Entity Tracking & Thermal Governor",
        subtitle = "Accuracy-first all-vehicle 3D Kalman tracking, path plotting, path-intersect alerts & SoC thermal throttling",
        accent = Obsidian.Cyan,
    ) {
        val multiEntityState by controller.multiEntityState.collectAsState()
        val thermalState by controller.thermalState.collectAsState()
        val thermalAccent = when (thermalState.tier) {
            com.openradar.core.engine.ar.ThermalThrottleTier.NOMINAL -> Obsidian.Emerald
            com.openradar.core.engine.ar.ThermalThrottleTier.WARM -> Obsidian.Amber
            com.openradar.core.engine.ar.ThermalThrottleTier.THROTTLED -> Obsidian.Orange
            com.openradar.core.engine.ar.ThermalThrottleTier.CRITICAL -> Obsidian.Crimson
        }
        val socLabel = thermalState.socTempC.takeIf { it.isFinite() }?.let { String.format(Locale.US, "%.0f°C", it) } ?: "—"
        val npuLabel = thermalState.npuTempC.takeIf { it.isFinite() }?.let { String.format(Locale.US, "NPU %.0f°C", it) }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ObsidianMetricTile(
                label = "Accelerator",
                value = visionState.delegate.ifBlank { "IDLE" },
                valueColor = if (visionState.delegate == "NNAPI_NPU") Obsidian.Emerald else Obsidian.Cyan,
                secondary = if (visionState.inferenceMs > 0) "${visionState.inferenceMs} ms" else null,
                modifier = Modifier.weight(1f),
            )
            ObsidianMetricTile(
                label = "Vision / Cap",
                value = if (visionState.fps > 0.1f) String.format(Locale.US, "%.1f fps", visionState.fps) else "—",
                secondary = String.format(Locale.US, "cap %.1f", thermalState.targetFps),
                modifier = Modifier.weight(1f),
            )
            ObsidianMetricTile(
                label = "Thermal",
                value = "${thermalState.tier.shortLabel} $socLabel",
                valueColor = thermalAccent,
                secondary = npuLabel,
                modifier = Modifier.weight(1f),
            )
            ObsidianMetricTile(
                label = "Tracked",
                value = "${multiEntityState.confirmedCount}",
                valueColor = if (multiEntityState.activeAlert != null) Obsidian.Crimson else Obsidian.Cyan,
                secondary = if (bridgeStatus.sunnypilotAcked) "C4 LINK" else "max ${thermalState.maxTrackedEntities}",
                modifier = Modifier.weight(1f),
            )
        }
        ObsidianToggleRow(
            title = "Tbox NPU Vision Co-Processor",
            subtitle = "Runs EfficientDet-Lite0 INT8 + strobe/OCR detectors headless or alongside AR view",
            checked = ar.tboxVisionEnabled,
            accent = Obsidian.Cyan,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(tboxVisionEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "All-Vehicle 3D Kalman Entity Tracking",
            subtitle = "Tracks every visible car, truck, motorcycle, cyclist & pedestrian with radar-anchored depth",
            checked = ar.visionMultiEntityTrackingEnabled,
            accent = Obsidian.Cyan,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(visionMultiEntityTrackingEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Per-Entity Predicted Path Plotting (2.5 s)",
            subtitle = "Projects color-coded future asphalt trajectories for every tracked entity on the AR view",
            checked = ar.visionEntityPathPlotEnabled,
            accent = Obsidian.Emerald,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(visionEntityPathPlotEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Path-Intersect Driver Intelligence Alerts",
            subtitle = "Warns on adjacent-lane cut-ins, lane drifters, cross-traffic & pedestrians entering your ego path",
            checked = ar.visionPathIntersectAlertsEnabled,
            accent = Obsidian.Crimson,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(visionPathIntersectAlertsEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Thermal Throttling Governor (Accuracy-First)",
            subtitle = "Monitors Qualcomm SoC/NPU/skin sensors and scales cadence (5→3.3→2→1 FPS) with 6°C hysteresis",
            checked = ar.visionThermalThrottleEnabled,
            accent = Obsidian.Amber,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(visionThermalThrottleEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Traffic Light State & Green-Light Chime",
            subtitle = "Classifies RED / YELLOW / GREEN signals and chimes when a stopped red light turns green",
            checked = ar.visionTrafficLightsEnabled,
            accent = Obsidian.Emerald,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(visionTrafficLightsEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Emergency Lightbars & Work Zones",
            subtitle = "Detects alternating red/blue police/EMS strobes and orange construction work zones",
            checked = ar.visionEmergencyLightsEnabled,
            accent = Obsidian.Crimson,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(visionEmergencyLightsEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Dynamic Speed-Limit Sign OCR",
            subtitle = "Reads temporary construction & highway speed-limit signs offline via ML Kit",
            checked = ar.visionSpeedSignOcrEnabled,
            accent = Obsidian.Amber,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(visionSpeedSignOcrEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Stop Signs & Road Corridor Hazards",
            subtitle = "Detects STOP signs, pedestrians, cyclists, and animals near your driving corridor",
            checked = ar.visionHazardsEnabled,
            accent = Obsidian.Orange,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(visionHazardsEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Bidirectional Sunnypilot Telemetry Bridge",
            subtitle = "Streams tactical & vision advisories back to Comma Four over ws://:8091 (fail-safe 2 s timeout)",
            checked = ar.tboxTelemetryBridgeEnabled,
            accent = Obsidian.Teal,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(tboxTelemetryBridgeEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Ease to Speed Limit on Police / Radar",
            subtitle = "Advises sunnypilot to smoothly ease toward posted speed limit when police/cameras/Ka radar are ahead",
            checked = ar.bridgeEnforcementSlowdownEnabled,
            accent = Obsidian.Amber,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(bridgeEnforcementSlowdownEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Pre-Slowdown for Google Traffic Jams",
            subtitle = "Early gentle speed cap ahead of confirmed red Traffic Jam segments on your route",
            checked = ar.bridgeTrafficSlowdownEnabled,
            accent = Obsidian.Orange,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(bridgeTrafficSlowdownEnabled = on)) }
            },
        )
        ObsidianToggleRow(
            title = "Wet-Weather Following Headway Boost",
            subtitle = "Advises +0.3 s extra following gap when heavy rain is active",
            checked = ar.bridgeRainHeadwayEnabled,
            accent = Obsidian.Cyan,
            onCheckedChange = { on ->
                controller.updateSettings { it.copy(commaAr = it.commaAr.copy(bridgeRainHeadwayEnabled = on)) }
            },
        )
    }

    ObsidianCollapsibleCard(
        title = "3D Augmented Reality Tactical Layers",
        subtitle = "Choose which Comma Chronos and OpenRadar 3D overlays project onto the road & sky",
        accent = Obsidian.Violet,
    ) {
        ObsidianToggleRow(
            title = "Chronos 3D Driving Path Ribbon",
            subtitle = "Live openpilot planned path with engagement & blinker accents",
            checked = ar.showChronosPath,
            accent = Obsidian.Emerald,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(showChronosPath = on)) } },
        )
        ObsidianToggleRow(
            title = "Lane Lines & Road Edges",
            subtitle = "Calibrated modelV2 lane markers and amber road boundaries",
            checked = ar.showLaneLines,
            accent = Obsidian.Cyan,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(showLaneLines = on)) } },
        )
        ObsidianToggleRow(
            title = "Lead Vehicle Target Brackets",
            subtitle = "Radar/vision distance & closing speed tactical brackets",
            checked = ar.showLeadBrackets,
            accent = Obsidian.Amber,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(showLeadBrackets = on)) } },
        )
        ObsidianToggleRow(
            title = "3D Navigation Route Carpet",
            subtitle = "Projects OpenRadar turn-by-turn route along the asphalt ahead",
            checked = ar.showNavRouteCarpet,
            accent = Obsidian.Cyan,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(showNavRouteCarpet = on)) } },
        )
        ObsidianToggleRow(
            title = "Floating 3D Turn Arrows",
            subtitle = "Mercedes MBUX-style floating maneuver chevron + street name",
            checked = ar.showNavTurnArrows,
            accent = Obsidian.Emerald,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(showNavTurnArrows = on)) } },
        )
        ObsidianToggleRow(
            title = "3D Road Threats (Police / Cameras / ALPR)",
            subtitle = "Geo-anchored distance pins for enforcement & road hazards ahead",
            checked = ar.showRoadThreats,
            accent = Obsidian.Crimson,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(showRoadThreats = on)) } },
        )
        ObsidianToggleRow(
            title = "3D Sky ADS-B Patrol Aircraft",
            subtitle = "True-altitude sky markers + top-edge compass pips for orbiting aircraft",
            checked = ar.showSkyAircraft,
            accent = Obsidian.Orange,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(showSkyAircraft = on)) } },
        )
        ObsidianToggleRow(
            title = "Comma Status Pill (PIDD / HBA / Lens / FPS)",
            subtitle = "Compact top telemetry bar & quick Split/Fullscreen/Lens controls",
            checked = ar.showCommaStatusPills,
            accent = Obsidian.Teal,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(showCommaStatusPills = on)) } },
        )
        ObsidianToggleRow(
            title = "Blind-Spot & Cross-Traffic Edge Alerts (BSM / RCTA)",
            subtitle = "LCA11 peripheral amber/crimson edge glow + Stage 2 & backup cross-traffic alerts",
            checked = ar.showBlindSpotIndicators,
            accent = Obsidian.Amber,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(showBlindSpotIndicators = on)) } },
        )
        ObsidianToggleRow(
            title = "Auto-Appearing Parking Sensors (PAS11)",
            subtitle = "Top-down ultrasonic front/rear proximity arcs at low speed & reverse only",
            checked = ar.showParkingOverlay,
            accent = Obsidian.Emerald,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(showParkingOverlay = on)) } },
        )
        ObsidianToggleRow(
            title = "OEM Front Camera & AEB Fusion (MFC)",
            subtitle = "Fuses factory Mobileye MFC collision warnings, LDWS, TSR signs, and vision tracks",
            checked = ar.mfcFusionEnabled,
            accent = Obsidian.Cyan,
            onCheckedChange = { on -> controller.updateSettings { it.copy(commaAr = it.commaAr.copy(mfcFusionEnabled = on)) } },
        )
    }
}

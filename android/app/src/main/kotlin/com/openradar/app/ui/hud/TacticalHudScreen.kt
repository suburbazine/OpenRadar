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
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.CarCrash
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.ForkLeft
import androidx.compose.material.icons.filled.ForkRight
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.LocalPolice
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Merge
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Pets
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.RampLeft
import androidx.compose.material.icons.filled.RampRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.RoundaboutLeft
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Straight
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Terrain
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Traffic
import androidx.compose.material.icons.filled.TurnLeft
import androidx.compose.material.icons.filled.TurnRight
import androidx.compose.material.icons.filled.TurnSharpLeft
import androidx.compose.material.icons.filled.TurnSharpRight
import androidx.compose.material.icons.filled.TurnSlightLeft
import androidx.compose.material.icons.filled.TurnSlightRight
import androidx.compose.material.icons.filled.UTurnLeft
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.openradar.app.engine.RadarEngineController
import com.openradar.app.overlay.FloatingHudService
import com.openradar.app.ui.ar.CommaArCameraSurface
import com.openradar.app.ui.map.GoogleMapsSurface
import com.openradar.app.ui.map.LockstepMapSurface
import com.openradar.app.ui.map.RallyTurnArrowRenderer
import com.openradar.app.ui.obsidian.Obsidian
import com.openradar.app.ui.settings.ObsidianSettingsStudio
import com.openradar.app.voice.VoiceListenMode
import com.openradar.app.voice.VoiceListenerState
import com.openradar.core.data.sabre.SabrePluginState
import com.openradar.core.data.sabre.SabreReportType
import com.openradar.core.data.update.UpdateState
import com.openradar.core.engine.ar.ArDisplayMode
import com.openradar.core.engine.ar.CommaArConnectionStatus
import com.openradar.core.engine.ar.CommaLeadAssistState
import com.openradar.core.engine.ar.LeadAssistAlert
import com.openradar.core.engine.ar.LeadAssistAlertKind
import com.openradar.core.engine.ar.LeadAssistSeverity
import com.openradar.core.engine.ar.TboxVisionSnapshot
import com.openradar.core.engine.ar.TrafficLightState
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.MPS_TO_KPH
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.SpeedLimitSource
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import com.openradar.core.engine.navigation.SearchPlaceResult
import com.openradar.core.engine.rally.RallyCalloutCategory
import com.openradar.core.engine.rally.RallyCopilotState
import com.openradar.core.engine.rally.RallyPacenoteEngine
import com.openradar.core.engine.settings.BackButtonAction
import com.openradar.core.engine.settings.MapEngineMode
import com.openradar.core.engine.settings.SavedDestination
import com.openradar.core.engine.settings.SpeedLimitPosition
import com.openradar.core.engine.settings.SpeedingEvaluator
import com.openradar.core.engine.settings.SpeedingTier
import java.text.SimpleDateFormat
import java.util.Date
import com.openradar.core.engine.viewport.HudLayoutMode
import com.openradar.core.engine.viewport.ViewportCenteringSolver
import com.openradar.core.radar.DetectorConnectionState
import com.openradar.core.radar.DetectorStatus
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
    onTriggerVoiceCommand: () -> Unit = {},
    onRequestAudioPermission: () -> Unit = {},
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
    val navigationState by controller.navigationState.collectAsState()
    val rallyState by controller.rallyState.collectAsState()
    val searchResults by controller.searchResults.collectAsState()
    val searchBusy by controller.searchBusy.collectAsState()
    val searchError by controller.searchError.collectAsState()
    val sabreState by controller.sabreState.collectAsState()
    val sabreFeedback by controller.sabreFeedback.collectAsState()
    val voiceState by controller.voiceState.collectAsState()
    val commaArState by controller.commaArState.collectAsState()
    val leadAssistState by controller.leadAssistState.collectAsState()
    val visionState by controller.visionState.collectAsState()
    val multiEntityState by controller.multiEntityState.collectAsState()
    val thermalState by controller.thermalState.collectAsState()
    val effectiveArMode by controller.effectiveArDisplayMode.collectAsState()
    val liveAircraftTracks by controller.liveAircraftTracks.collectAsState()

    var manualZoomDelta by remember { mutableFloatStateOf(0f) }
    var recenterNonce by remember { mutableIntStateOf(0) }
    var freePanMode by remember { mutableStateOf(false) }
    var showSettingsStudio by remember { mutableStateOf(false) }
    var showNavSearchDialog by remember { mutableStateOf(false) }
    var showSabreReportDialog by remember { mutableStateOf(false) }
    var activeSabreToast by remember { mutableStateOf<String?>(null) }
    var droppedPin by remember { mutableStateOf<GeoPoint?>(null) }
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

    // Auto-fading feedback pill for manual & automatic WzSabre reports / votes
    LaunchedEffect(sabreFeedback) {
        val fb = sabreFeedback ?: return@LaunchedEffect
        activeSabreToast = fb.second
        delay(4_200L)
        if (activeSabreToast == fb.second) {
            activeSabreToast = null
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
        val arSplitWidthDp = remember(maxWidth, layoutSpec, settings.commaAr.splitMapFraction) {
            val usable = (maxWidth.value - layoutSpec.railWidthDp - 12f).coerceAtLeast(160f)
            (usable * (1f - settings.commaAr.splitMapFraction.coerceIn(0.30f, 0.62f))).coerceAtLeast(140f)
        }
        val arSplitHeightDp = remember(maxHeight, layoutSpec) {
            ((maxHeight.value - layoutSpec.bottomCardHeightDp - 72f) * 0.46f).coerceIn(140f, 340f)
        }
        val mapLayoutSpec = remember(layoutSpec, effectiveArMode, arSplitWidthDp, arSplitHeightDp) {
            if (effectiveArMode == ArDisplayMode.SPLIT) {
                when (layoutSpec.mode) {
                    HudLayoutMode.SIDE_RAIL_LEFT -> layoutSpec.copy(
                        leftInsetDp = layoutSpec.leftInsetDp + arSplitWidthDp + 6f,
                    )
                    HudLayoutMode.BOTTOM_CARD -> layoutSpec.copy(
                        topInsetDp = layoutSpec.topInsetDp + arSplitHeightDp + 6f,
                    )
                    HudLayoutMode.COMPACT_OVERLAY -> layoutSpec
                }
            } else {
                layoutSpec
            }
        }

        // 1. Full-bleed 60 FPS Lockstep Map Surface (Dual Engine: Google Maps + Live Traffic OR Offline MapLibre)
        // Pause live map GL rendering & 60 FPS Choreographer updates whenever full-screen AR Camera
        // completely occludes the map, keeping MapView warm in memory for instant resume on mode switch.
        val mapRenderPaused = effectiveArMode == ArDisplayMode.FULLSCREEN ||
            (effectiveArMode == ArDisplayMode.SPLIT && layoutSpec.mode == HudLayoutMode.COMPACT_OVERLAY)
        val useGoogleMaps = controller.isGoogleMapsEngineActive(settings)
        if (useGoogleMaps) {
            GoogleMapsSurface(
                controller = controller,
                engineState = engineState,
                layoutSpec = mapLayoutSpec,
                weatherTileUrl = resolvedWeatherUrl,
                weatherMaxZoom = weatherResolution.maxZoom,
                weatherOpacity = settings.weather.overlayOpacity,
                heatmapUrl = manifestState.manifest.heatmap?.urlTemplate,
                heatmapOpacity = manifestState.manifest.heatmap?.opacity ?: 0.55f,
                mapTiltDeg = settings.display.mapTiltDeg,
                zoomBias = settings.display.zoomBias,
                navRoutePoints = navigationState.route?.geometry.orEmpty(),
                navTrafficIntervals = navigationState.route?.trafficIntervals.orEmpty(),
                navDestination = navigationState.route?.destination,
                navDestinationName = navigationState.route?.destinationName.orEmpty(),
                rallyPathPoints = rallyState.forwardPath,
                rallyCallouts = rallyState.upcomingCallouts,
                manualZoomDelta = manualZoomDelta,
                recenterNonce = recenterNonce,
                renderPaused = mapRenderPaused,
                onFreePanChanged = { freePanMode = it },
                onMapLongPress = { pt -> droppedPin = pt },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            LockstepMapSurface(
                controller = controller,
                engineState = engineState,
                layoutSpec = mapLayoutSpec,
                styleUri = activeStyleUri,
                terrainUrl = manifestState.manifest.terrainHillshade?.urlTemplate,
                weatherTileUrl = resolvedWeatherUrl,
                weatherMaxZoom = weatherResolution.maxZoom,
                weatherOpacity = settings.weather.overlayOpacity,
                heatmapUrl = manifestState.manifest.heatmap?.urlTemplate,
                heatmapOpacity = manifestState.manifest.heatmap?.opacity ?: 0.55f,
                mapTiltDeg = settings.display.mapTiltDeg,
                zoomBias = settings.display.zoomBias,
                navRoutePoints = navigationState.route?.geometry.orEmpty(),
                navDestination = navigationState.route?.destination,
                navDestinationName = navigationState.route?.destinationName.orEmpty(),
                rallyPathPoints = rallyState.forwardPath,
                rallyCallouts = rallyState.upcomingCallouts,
                manualZoomDelta = manualZoomDelta,
                recenterNonce = recenterNonce,
                renderPaused = mapRenderPaused,
                onFreePanChanged = { freePanMode = it },
                onMapLongPress = { pt -> droppedPin = pt },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 1b. Comma Four Live AR Cockpit Layer (SPLIT or FULLSCREEN, cleanly beneath tactical rails)
        if (effectiveArMode == ArDisplayMode.FULLSCREEN) {
            CommaArCameraSurface(
                arState = commaArState,
                engineState = engineState,
                navigationState = navigationState,
                aircraftTracks = liveAircraftTracks,
                arSettings = settings.commaAr,
                alertFilters = settings.alerts,
                effectiveMode = effectiveArMode,
                isFullscreen = true,
                leadAssistAlert = leadAssistState.activeAlert,
                visionSnapshot = visionState,
                multiEntityState = multiEntityState,
                thermalState = thermalState,
                onVisionBitmapSample = controller::submitArVisionBitmap,
                onVisionSignOcrBitmap = controller::submitArSignOcrBitmap,
                syncedTelemetryProvider = controller::syncedArTelemetry,
                onAttachSurface = controller::attachArSurface,
                onCycleLens = controller::cycleArCameraLens,
                onToggleFullscreenSplit = controller::toggleArSplitFullscreen,
                onCloseToMap = controller::closeArToMap,
                onReconnect = controller::reconnectCommaAr,
                topBarStartPadding = if (layoutSpec.mode == HudLayoutMode.SIDE_RAIL_LEFT) {
                    (layoutSpec.railWidthDp + 10f).dp
                } else 8.dp,
                topBarTopPadding = if (layoutSpec.mode == HudLayoutMode.BOTTOM_CARD) 54.dp else 6.dp,
                topBarEndPadding = if (layoutSpec.mode == HudLayoutMode.COMPACT_OVERLAY) 8.dp else 50.dp,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (effectiveArMode == ArDisplayMode.SPLIT) {
            val splitModifier = when (layoutSpec.mode) {
                HudLayoutMode.SIDE_RAIL_LEFT -> Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = (layoutSpec.railWidthDp + 8f).dp, top = 4.dp, bottom = 4.dp)
                    .width(arSplitWidthDp.dp)
                    .fillMaxHeight()
                HudLayoutMode.BOTTOM_CARD -> Modifier
                    .align(Alignment.TopCenter)
                    .padding(start = 8.dp, top = 54.dp, end = 54.dp)
                    .fillMaxWidth()
                    .height(arSplitHeightDp.dp)
                HudLayoutMode.COMPACT_OVERLAY -> Modifier.fillMaxSize()
            }
            Surface(
                modifier = splitModifier,
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF04070D),
                border = BorderStroke(
                    width = 1.5.dp,
                    color = if (commaArState.status == CommaArConnectionStatus.STREAMING) {
                        AccentCyan.copy(alpha = 0.85f)
                    } else {
                        PanelBorder
                    },
                ),
            ) {
                CommaArCameraSurface(
                    arState = commaArState,
                    engineState = engineState,
                    navigationState = navigationState,
                    aircraftTracks = liveAircraftTracks,
                    arSettings = settings.commaAr,
                    alertFilters = settings.alerts,
                    effectiveMode = effectiveArMode,
                    isFullscreen = false,
                    leadAssistAlert = leadAssistState.activeAlert,
                    visionSnapshot = visionState,
                    multiEntityState = multiEntityState,
                    thermalState = thermalState,
                    onVisionBitmapSample = controller::submitArVisionBitmap,
                    onVisionSignOcrBitmap = controller::submitArSignOcrBitmap,
                    syncedTelemetryProvider = controller::syncedArTelemetry,
                    onAttachSurface = controller::attachArSurface,
                    onCycleLens = controller::cycleArCameraLens,
                    onToggleFullscreenSplit = controller::toggleArSplitFullscreen,
                    onCloseToMap = controller::closeArToMap,
                    onReconnect = controller::reconnectCommaAr,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Active spatial threats (strictly in-path — never notify behind or off-path!)
        val maxThreatBadges = if (navigationState.isActive) 2 else 3
        val spatialThreats = engineState.activeThreats
            .filter { it.kind != ThreatKind.RADAR && it.kind != ThreatKind.LASER && !it.acknowledged && it.inPathOfTravel }
            .take(maxThreatBadges)

        // 2. Adaptive Tactical HUD Chrome
        when (layoutSpec.mode) {
            HudLayoutMode.SIDE_RAIL_LEFT -> {
                LeftTacticalSideRail(
                    state = engineState,
                    detectorStatus = detectorStatus,
                    leadAssistState = leadAssistState,
                    visionState = visionState,
                    navigationState = navigationState,
                    spatialThreats = spatialThreats,
                    rallyState = rallyState,
                    rallyEnabled = settings.rally.enabled,
                    sabreEnabled = settings.sabre.enabled,
                    sabreState = sabreState,
                    voiceState = voiceState,
                    activeSabreToast = activeSabreToast,
                    updateState = updateState,
                    railWidthDp = layoutSpec.railWidthDp,
                    dense = layoutSpec.denseTypography,
                    topClearanceDp = settings.display.topLeftOverlayClearanceDp,
                    cautionOffset = settings.display.speedingCautionOffsetMph,
                    severeOffset = settings.display.speedingAlertOffsetMph,
                    speedLimitPosition = settings.display.speedLimitPosition,
                    showStreet = settings.display.showStreetName,
                    onMuteDetector = controller::muteDetector,
                    onLockoutBogey = { controller.lockoutPrimaryBogey() },
                    onCancelNav = controller::cancelNavigation,
                    onAcknowledgeThreat = controller::acknowledgeThreat,
                    onConfirmThreat = controller::confirmSabreAlert,
                    onDiscardThreat = controller::discardSabreAlert,
                    onOpenReport = { showSabreReportDialog = true },
                    onTriggerVoice = onTriggerVoiceCommand,
                    onInstallUpdate = controller::installReadyUpdate,
                    onToggleMute = controller::toggleMute,
                    onToggleRally = controller::toggleRallyCopilot,
                    onToggleTheme = controller::toggleDarkTheme,
                    onOpenSettings = { showSettingsStudio = true },
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxHeight()
                        .padding(start = 4.dp, top = 4.dp, bottom = 4.dp),
                )
                RightMapControlStrip(
                    freePanMode = freePanMode,
                    googleMapsActive = useGoogleMaps,
                    trafficEnabled = engineState.trafficOverlayEnabled,
                    terrainEnabled = engineState.terrainOverlayEnabled,
                    weatherEnabled = engineState.weatherOverlayEnabled,
                    floatingHudRunning = floatingHudRunning,
                    navActive = navigationState.isActive,
                    arActive = effectiveArMode != ArDisplayMode.OFF,
                    arConnected = commaArState.status == CommaArConnectionStatus.STREAMING ||
                        commaArState.status == CommaArConnectionStatus.CONNECTED_IDLE,
                    compact = layoutSpec.denseTypography,
                    onZoomIn = { manualZoomDelta = (manualZoomDelta + 0.7f).coerceAtMost(3.5f) },
                    onZoomOut = { manualZoomDelta = (manualZoomDelta - 0.7f).coerceAtLeast(-3.0f) },
                    onRecenter = {
                        manualZoomDelta = 0f
                        recenterNonce++
                    },
                    onToggleTraffic = controller::toggleTrafficOverlay,
                    onToggleTerrain = controller::toggleTerrainOverlay,
                    onToggleWeather = controller::toggleWeatherOverlay,
                    onToggleFloatingHud = toggleFloatingHud,
                    onOpenNavSearch = { showNavSearchDialog = true },
                    onCycleArMode = controller::cycleArDisplayMode,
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
                    googleMapsActive = useGoogleMaps,
                    trafficEnabled = engineState.trafficOverlayEnabled,
                    terrainEnabled = engineState.terrainOverlayEnabled,
                    weatherEnabled = engineState.weatherOverlayEnabled,
                    floatingHudRunning = floatingHudRunning,
                    navActive = navigationState.isActive,
                    arActive = effectiveArMode != ArDisplayMode.OFF,
                    arConnected = commaArState.status == CommaArConnectionStatus.STREAMING ||
                        commaArState.status == CommaArConnectionStatus.CONNECTED_IDLE,
                    compact = false,
                    onZoomIn = { manualZoomDelta = (manualZoomDelta + 0.7f).coerceAtMost(3.5f) },
                    onZoomOut = { manualZoomDelta = (manualZoomDelta - 0.7f).coerceAtLeast(-3.0f) },
                    onRecenter = {
                        manualZoomDelta = 0f
                        recenterNonce++
                    },
                    onToggleTraffic = controller::toggleTrafficOverlay,
                    onToggleTerrain = controller::toggleTerrainOverlay,
                    onToggleWeather = controller::toggleWeatherOverlay,
                    onToggleFloatingHud = toggleFloatingHud,
                    onOpenNavSearch = { showNavSearchDialog = true },
                    onCycleArMode = controller::cycleArDisplayMode,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 8.dp),
                )
                BottomTacticalCard(
                    state = engineState,
                    rallyState = rallyState,
                    rallyEnabled = settings.rally.enabled,
                    cardHeightDp = layoutSpec.bottomCardHeightDp,
                    cautionOffset = settings.display.speedingCautionOffsetMph,
                    severeOffset = settings.display.speedingAlertOffsetMph,
                    onToggleMute = controller::toggleMute,
                    onToggleRally = controller::toggleRallyCopilot,
                    onToggleTheme = controller::toggleDarkTheme,
                    onOpenSettings = { showSettingsStudio = true },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }

        // 3. Map-Floating Bogey / Nav / Alert Stack (portrait & ultra-compact modes ONLY; SIDE_RAIL_LEFT hosts all cards inside the rail)
        if (layoutSpec.mode != HudLayoutMode.SIDE_RAIL_LEFT) {
            val leftPad = 10.dp
            val topPad = if (layoutSpec.mode == HudLayoutMode.BOTTOM_CARD) 56.dp else 44.dp

            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = leftPad, top = topPad, end = 52.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                leadAssistState.activeAlert?.let { leadAlert ->
                    RailLeadAssistAlertCard(
                        alert = leadAlert,
                        unitMetric = engineState.unitMetric,
                    )
                }

                val primaryBogey = detectorStatus.activeBogeys.firstOrNull()
                if (primaryBogey != null) {
                    RadarBogeyBanner(
                        bogey = primaryBogey,
                        extraCount = (detectorStatus.activeBogeys.size - 1).coerceAtLeast(0),
                        onMuteRd = controller::muteDetector,
                        onLockoutRd = { controller.lockoutPrimaryBogey() },
                    )
                }

                if (navigationState.isActive || navigationState.isRouting || navigationState.errorMessage != null) {
                    TurnByTurnBanner(
                        nav = navigationState,
                        unitMetric = engineState.unitMetric,
                        onCancel = controller::cancelNavigation,
                    )
                }

                spatialThreats.forEach { threat ->
                    TacticalAlertBadge(
                        threat = threat,
                        onAcknowledge = { controller.acknowledgeThreat(threat.id) },
                        onConfirm = threat.sabreAlertId?.takeIf { threat.canVote }?.let { alertId ->
                            { controller.confirmSabreAlert(threat.id, alertId) }
                        },
                        onDiscard = threat.sabreAlertId?.takeIf { threat.canVote }?.let { alertId ->
                            { controller.discardSabreAlert(threat.id, alertId) }
                        },
                    )
                }
            }
        }

        // 4. Map-Floating Risk / Report / Voice / Toast Strip (portrait BOTTOM_CARD mode ONLY; SIDE_RAIL_LEFT hosts all of these inside the rail)
        if (layoutSpec.mode == HudLayoutMode.BOTTOM_CARD) {
            val leftPad = 10.dp
            val bottomPad = (layoutSpec.bottomCardHeightDp + 14f).dp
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
                if (settings.sabre.enabled) {
                    val reportBorder = if (sabreState.isConnected) Color(0xFFF97316) else PanelBorder
                    Surface(
                        onClick = { showSabreReportDialog = true },
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xEE18120B),
                        border = BorderStroke(1.1.dp, reportBorder.copy(alpha = 0.85f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                Icons.Default.Campaign,
                                contentDescription = "Report via WzSabre",
                                tint = if (sabreState.isInstalled) Color(0xFFF97316) else TextMuted,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = "REPORT",
                                color = if (sabreState.isInstalled) TextPrimary else TextMuted,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Black,
                                letterSpacing = 0.6.sp,
                            )
                            if (sabreState.isConnected) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(AccentGreen),
                                )
                            }
                        }
                    }
                }
                // Voice Command / Custom Wake Word Mic Pill
                val voiceAwaiting = voiceState.mode == VoiceListenMode.AWAITING_COMMAND
                val voiceStandby = voiceState.mode == VoiceListenMode.WAKE_STANDBY
                val micAccent = when {
                    voiceAwaiting -> AccentCyan
                    voiceStandby -> AccentGreen
                    else -> TextMuted
                }
                Surface(
                    onClick = onTriggerVoiceCommand,
                    shape = RoundedCornerShape(10.dp),
                    color = if (voiceAwaiting) Color(0xEE072433) else PanelBg,
                    border = BorderStroke(1.1.dp, if (voiceAwaiting) AccentCyan else if (voiceStandby) AccentGreen.copy(alpha = 0.75f) else PanelBorder),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Default.Mic,
                            contentDescription = "Voice Command",
                            tint = micAccent,
                            modifier = Modifier.size(14.dp),
                        )
                        if (voiceAwaiting) {
                            Text(
                                text = "LISTENING...",
                                color = AccentCyan,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Black,
                                letterSpacing = 0.5.sp,
                            )
                        } else if (voiceStandby) {
                            Text(
                                text = voiceState.wakePhrase.uppercase(Locale.US),
                                color = AccentGreen,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                        }
                    }
                }
                activeSabreToast?.let { msg ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xEE0B1D16),
                        border = BorderStroke(1.dp, AccentGreen.copy(alpha = 0.85f)),
                    ) {
                        Text(
                            text = msg,
                            color = AccentGreen,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
                val readyUpd = updateState as? UpdateState.ReadyToInstall
                if (readyUpd != null && activeSabreToast == null) {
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
                onRequestAudioPermission = onRequestAudioPermission,
                onEnterPip = {
                    showSettingsStudio = false
                    onEnterPip()
                },
                onClose = { showSettingsStudio = false },
            )
        }

        // 7b. Quick Report to WzSabre (Two-Way SABRE v1.2 Reporting Dialog)
        if (showSabreReportDialog) {
            SabreQuickReportDialog(
                sabreState = sabreState,
                dryRun = settings.sabre.dryRunTestMode,
                onSubmit = { type, isOpposite ->
                    controller.submitSabreReport(type, isOpposite)
                    showSabreReportDialog = false
                },
                onRediscover = controller::rediscoverSabrePlugins,
                onDismiss = { showSabreReportDialog = false },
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

        // 7b. Destination Search & Saved Places Dialog
        if (showNavSearchDialog) {
            NavigationSearchDialog(
                results = searchResults,
                savedDestinations = settings.navigation.savedDestinations,
                busy = searchBusy,
                error = searchError,
                unitMetric = engineState.unitMetric,
                navActive = navigationState.isActive,
                onSearch = controller::searchDestinations,
                onSelectDestination = { pt, name, sub, placeId ->
                    showNavSearchDialog = false
                    controller.clearDestinationSearch()
                    controller.startNavigationTo(pt, name, sub, placeId = placeId)
                },
                onCancelRoute = {
                    controller.cancelNavigation()
                    showNavSearchDialog = false
                },
                onDismiss = {
                    showNavSearchDialog = false
                    controller.clearDestinationSearch()
                },
            )
        }

        // 7c. Long-Press Map Pin Quick Action (Navigate Here OR Preload Offline Region Here)
        val pin = droppedPin
        if (pin != null) {
            Dialog(onDismissRequest = { droppedPin = null }) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Obsidian.Card,
                    border = BorderStroke(1.dp, Obsidian.BorderHi),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Default.Place, null, tint = Obsidian.Cyan, modifier = Modifier.size(20.dp))
                            Column {
                                Text("Map Pin Dropped", color = Obsidian.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    String.format(Locale.US, "%.5f, %.5f", pin.lat, pin.lon),
                                    color = Obsidian.TextSecondary,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                        Button(
                            onClick = {
                                droppedPin = null
                                controller.startNavigationTo(
                                    pin,
                                    "Pinned Location",
                                    String.format(Locale.US, "%.4f, %.4f", pin.lat, pin.lon),
                                )
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color.Black),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.Navigation, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Navigate Here (Turn-by-Turn)", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                droppedPin = null
                                controller.preloadOfflineRegion(
                                    name = String.format(Locale.US, "Region %.2f, %.2f", pin.lat, pin.lon),
                                    center = pin,
                                    radiusMiles = 20.0,
                                    maxZoom = 14,
                                    includeRallyAndPslPack = true,
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.Download, null, tint = Obsidian.Emerald, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Preload Offline Map + Rally Pack (20 mi)", color = Obsidian.Emerald, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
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
    onConfirm: (() -> Unit)? = null,
    onDiscard: (() -> Unit)? = null,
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
                        text = threat.subtitle + if (onConfirm == null) " · Tap to mute" else "",
                        color = TextMuted,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                    )
                }
            }
            if (onConfirm != null && onDiscard != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Surface(
                        onClick = onConfirm,
                        shape = RoundedCornerShape(7.dp),
                        color = AccentGreen.copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, AccentGreen.copy(alpha = 0.75f)),
                    ) {
                        Box(modifier = Modifier.size(26.dp), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.ThumbUp, "Still there", tint = AccentGreen, modifier = Modifier.size(14.dp))
                        }
                    }
                    Surface(
                        onClick = onDiscard,
                        shape = RoundedCornerShape(7.dp),
                        color = AccentRed.copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, AccentRed.copy(alpha = 0.75f)),
                    ) {
                        Box(modifier = Modifier.size(26.dp), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.ThumbDown, "Not there", tint = AccentRed, modifier = Modifier.size(14.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SabreQuickReportDialog(
    sabreState: SabrePluginState,
    dryRun: Boolean,
    onSubmit: (SabreReportType, Boolean) -> Unit,
    onRediscover: () -> Unit,
    onDismiss: () -> Unit,
) {
    var oppositeSide by remember { mutableStateOf(false) }
    val plugin = sabreState.activePlugin
    val statusText = when {
        plugin != null && plugin.handshakeComplete ->
            "${plugin.displayName}${plugin.version.takeIf { it.isNotBlank() }?.let { " v$it" }.orEmpty()} · Connected"
        plugin != null ->
            "${plugin.displayName} · Ready (awaiting handshake)"
        else ->
            "WzSabre not installed — get APK at wzsabre.rocks"
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Obsidian.Card,
            border = BorderStroke(1.2.dp, Color(0xFFF97316).copy(alpha = 0.75f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .padding(14.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (dryRun) "Report via WzSabre [TEST MODE]" else "Report via WzSabre",
                            color = Obsidian.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                        Text(
                            text = statusText,
                            color = if (sabreState.isConnected) AccentGreen else AccentAmber,
                            fontSize = 10.5.sp,
                        )
                    }
                    IconButton(onClick = onDismiss, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Default.Close, "Close", tint = Obsidian.TextSecondary, modifier = Modifier.size(18.dp))
                    }
                }

                // Side of road selector
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Surface(
                        onClick = { oppositeSide = false },
                        shape = RoundedCornerShape(9.dp),
                        color = if (!oppositeSide) AccentCyan.copy(alpha = 0.22f) else Obsidian.Tile,
                        border = BorderStroke(1.dp, if (!oppositeSide) AccentCyan else Obsidian.Border),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            "My Side",
                            color = if (!oppositeSide) AccentCyan else Obsidian.TextSecondary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(vertical = 7.dp),
                        )
                    }
                    Surface(
                        onClick = { oppositeSide = true },
                        shape = RoundedCornerShape(9.dp),
                        color = if (oppositeSide) AccentAmber.copy(alpha = 0.22f) else Obsidian.Tile,
                        border = BorderStroke(1.dp, if (oppositeSide) AccentAmber else Obsidian.Border),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            "Opposite Side",
                            color = if (oppositeSide) AccentAmber else Obsidian.TextSecondary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(vertical = 7.dp),
                        )
                    }
                }

                // 2-column driving-friendly report grid
                val rows = SabreReportType.entries.chunked(2)
                rows.forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        pair.forEach { rType ->
                            val tileAccent = when (rType) {
                                SabreReportType.POLICE_VISIBLE -> Color(0xFFF97316)
                                SabreReportType.POLICE_HIDING -> AccentRed
                                SabreReportType.ACCIDENT_MAJOR -> AccentRed
                                SabreReportType.WEATHER_HAZARD -> AccentCyan
                                else -> AccentAmber
                            }
                            Surface(
                                onClick = { onSubmit(rType, oppositeSide) },
                                enabled = sabreState.isInstalled,
                                shape = RoundedCornerShape(10.dp),
                                color = tileAccent.copy(alpha = if (sabreState.isInstalled) 0.16f else 0.06f),
                                border = BorderStroke(1.dp, tileAccent.copy(alpha = if (sabreState.isInstalled) 0.8f else 0.3f)),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = rType.label,
                                    color = if (sabreState.isInstalled) Obsidian.TextPrimary else Obsidian.TextSecondary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 12.dp),
                                )
                            }
                        }
                    }
                }

                if (!sabreState.isConnected) {
                    OutlinedButton(onClick = onRediscover, modifier = Modifier.fillMaxWidth()) {
                        Text("Scan & Handshake WzSabre", color = AccentCyan, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                    }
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
                    bogey.muteBadgeLabel?.let { badge ->
                        Text(
                            text = badge,
                            color = if (bogey.muted) TextMuted else AccentCyan,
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
    detectorStatus: DetectorStatus,
    leadAssistState: CommaLeadAssistState,
    visionState: TboxVisionSnapshot,
    navigationState: ActiveNavigationState,
    spatialThreats: List<MapThreat>,
    rallyState: RallyCopilotState,
    rallyEnabled: Boolean,
    sabreEnabled: Boolean,
    sabreState: SabrePluginState,
    voiceState: VoiceListenerState,
    activeSabreToast: String?,
    updateState: UpdateState,
    railWidthDp: Float,
    dense: Boolean,
    topClearanceDp: Int,
    cautionOffset: Int,
    severeOffset: Int,
    speedLimitPosition: SpeedLimitPosition,
    showStreet: Boolean,
    onMuteDetector: () -> Unit,
    onLockoutBogey: () -> Unit,
    onCancelNav: () -> Unit,
    onAcknowledgeThreat: (String) -> Unit,
    onConfirmThreat: (String, String) -> Unit,
    onDiscardThreat: (String, String) -> Unit,
    onOpenReport: () -> Unit,
    onTriggerVoice: () -> Unit,
    onInstallUpdate: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleRally: () -> Unit,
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
                .padding(
                    start = 6.dp,
                    end = 6.dp,
                    top = (2 + topClearanceDp.coerceIn(0, 80)).dp,
                    bottom = 5.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Zone 1: Ultra-Clean Icon-First Status Bar (GPS · Radar/Volts · Risk)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        GpsHealthDot(state.health, sizeDp = 7.dp)
                        Text(
                            text = TacticalRailFormatter.formatCompactGps(state.health, state.gpsRateHz),
                            color = TextPrimary,
                            fontSize = if (dense) 9.5.sp else 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }

                    val detectorTint = when (detectorStatus.connectionState) {
                        DetectorConnectionState.CONNECTED -> AccentCyan
                        DetectorConnectionState.SCANNING, DetectorConnectionState.CONNECTING -> AccentAmber
                        DetectorConnectionState.DISCONNECTED -> TextMuted.copy(alpha = 0.55f)
                    }
                    val voltageText = TacticalRailFormatter.formatCompactVoltage(detectorStatus)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Sensors,
                            contentDescription = detectorStatus.displayName,
                            tint = detectorTint,
                            modifier = Modifier.size(13.dp),
                        )
                        if (voltageText != null) {
                            Text(
                                text = voltageText,
                                color = detectorTint,
                                fontSize = if (dense) 9.5.sp else 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                            )
                        }
                    }

                    if (state.showRiskScoreGauge) {
                        val riskColor = when {
                            state.riskScore >= 7.0 -> AccentRed
                            state.riskScore >= 4.0 -> AccentAmber
                            else -> AccentGreen
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Shield,
                                contentDescription = "Risk ${state.riskLabel}",
                                tint = riskColor,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = TacticalRailFormatter.formatCompactRisk(state.riskScore),
                                color = riskColor,
                                fontSize = if (dense) 9.5.sp else 10.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                            )
                        }
                    }
                }
                HorizontalDivider(color = PanelBorder.copy(alpha = 0.7f))
            }

            // Zone 2: Fixed Compact Horizontal Speed + Limit Pod
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = pulseStyle.podBg,
                    border = pulseStyle.podBorder,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = if (dense) 5.dp else 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val speedBlock: @Composable () -> Unit = {
                            Column(
                                horizontalAlignment = if (speedLimitPosition == SpeedLimitPosition.ABOVE) {
                                    Alignment.End
                                } else {
                                    Alignment.Start
                                },
                            ) {
                                Text(
                                    text = "$speed",
                                    color = pulseStyle.speedColor,
                                    fontSize = if (dense) 32.sp else 38.sp,
                                    fontWeight = FontWeight.Black,
                                    fontFamily = FontFamily.Monospace,
                                    lineHeight = if (dense) 32.sp else 38.sp,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Text(
                                        text = if (state.unitMetric) "KM/H" else "MPH",
                                        color = pulseStyle.accentColor ?: TextMuted,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.6.sp,
                                    )
                                    if (speedingTier != SpeedingTier.NONE && overDelta > 0) {
                                        val deltaAccent = pulseStyle.accentColor ?: AccentRed
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(deltaAccent.copy(alpha = 0.22f))
                                                .border(1.dp, deltaAccent.copy(alpha = 0.85f), RoundedCornerShape(4.dp))
                                                .padding(horizontal = 4.dp, vertical = 0.5.dp),
                                        ) {
                                            Text(
                                                text = "+$overDelta",
                                                color = deltaAccent,
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Black,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        val limitBlock: @Composable () -> Unit = {
                            CompactPslSign(
                                limitValue = psl,
                                dense = dense,
                                speedLimitSource = state.speedLimitSource,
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

                // Only show road subtitle when Navigation isn't already displaying the active road
                val compactStreet = remember(state.currentStreetName) {
                    state.currentStreetName?.let { TacticalRailFormatter.formatCompactRoad(it) }.orEmpty()
                }
                if (showStreet && compactStreet.isNotBlank() && !navigationState.isActive) {
                    Text(
                        text = compactStreet,
                        color = TextMuted,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                    )
                }
            }

            // Zone 3: In-Rail Tactical Card Stack (ADAS Lead · Bogey · Turn-by-Turn · Alerts · Rally · Voice/Toast/Update)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                leadAssistState.activeAlert?.let { leadAlert ->
                    RailLeadAssistAlertCard(
                        alert = leadAlert,
                        unitMetric = state.unitMetric,
                    )
                }

                RailVisionAssistPill(
                    vision = visionState,
                    speedMph = state.pose?.speedMph ?: 0.0,
                )

                val primaryBogey = detectorStatus.activeBogeys.firstOrNull()
                if (primaryBogey != null) {
                    RailBogeyCard(
                        bogey = primaryBogey,
                        extraCount = (detectorStatus.activeBogeys.size - 1).coerceAtLeast(0),
                        onMuteRd = onMuteDetector,
                        onLockoutRd = onLockoutBogey,
                    )
                }

                if (navigationState.isActive || navigationState.isRouting || navigationState.errorMessage != null) {
                    RailNavCard(
                        nav = navigationState,
                        unitMetric = state.unitMetric,
                        onCancel = onCancelNav,
                    )
                }

                spatialThreats.forEach { threat ->
                    RailThreatCard(
                        threat = threat,
                        unitMetric = state.unitMetric,
                        onAcknowledge = { onAcknowledgeThreat(threat.id) },
                        onConfirm = threat.sabreAlertId?.takeIf { threat.canVote }?.let { alertId ->
                            { onConfirmThreat(threat.id, alertId) }
                        },
                        onDiscard = threat.sabreAlertId?.takeIf { threat.canVote }?.let { alertId ->
                            { onDiscardThreat(threat.id, alertId) }
                        },
                    )
                }

                if (rallyState.active) {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        RallyTurnArrowStrip(
                            rally = rallyState,
                            currentSpeedMph = state.pose?.speedMph ?: 0.0,
                            compact = true,
                        )
                    }
                }

                if (voiceState.mode == VoiceListenMode.AWAITING_COMMAND) {
                    Surface(
                        onClick = onTriggerVoice,
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xEE072433),
                        border = BorderStroke(1.dp, AccentCyan),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(Icons.Default.Mic, null, tint = AccentCyan, modifier = Modifier.size(13.dp))
                            Text(
                                text = "Listening...",
                                color = AccentCyan,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                        }
                    }
                }

                activeSabreToast?.let { msg ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xEE0B1D16),
                        border = BorderStroke(1.dp, AccentGreen.copy(alpha = 0.8f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(Icons.Default.CheckCircle, null, tint = AccentGreen, modifier = Modifier.size(12.dp))
                            Text(
                                text = msg,
                                color = AccentGreen,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                val readyUpd = updateState as? UpdateState.ReadyToInstall
                if (readyUpd != null && activeSabreToast == null) {
                    Surface(
                        onClick = onInstallUpdate,
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xEE071E26),
                        border = BorderStroke(1.1.dp, AccentCyan),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(Icons.Default.SystemUpdate, null, tint = AccentCyan, modifier = Modifier.size(13.dp))
                            Text(
                                text = readyUpd.release.tagName,
                                color = AccentCyan,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Zone 4: Icon-Only 2x3 Tactical Control Dock (zero text labels, generous touch targets)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider(color = PanelBorder.copy(alpha = 0.7f))
                val btnH = if (dense) 27.dp else 30.dp
                val iconSz = if (dense) 15.dp else 17.dp
                val voiceAwaiting = voiceState.mode == VoiceListenMode.AWAITING_COMMAND
                val voiceStandby = voiceState.mode == VoiceListenMode.WAKE_STANDBY

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (sabreEnabled) {
                        RailDockIconTile(
                            onClick = onOpenReport,
                            heightDp = btnH,
                            active = sabreState.isConnected && sabreState.lastError == null,
                            accent = Color(0xFFF97316),
                            badgeDotColor = when {
                                sabreState.lastError != null -> AccentAmber
                                sabreState.isConnected -> AccentGreen
                                else -> null
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Campaign,
                                contentDescription = "Report via WzSabre",
                                tint = if (sabreState.isInstalled) Color(0xFFF97316) else TextMuted,
                                modifier = Modifier.size(iconSz),
                            )
                        }
                    }
                    RailDockIconTile(
                        onClick = onTriggerVoice,
                        heightDp = btnH,
                        active = voiceAwaiting || voiceStandby,
                        accent = if (voiceAwaiting) AccentCyan else AccentGreen,
                        badgeDotColor = if (voiceStandby && !voiceAwaiting) AccentGreen else null,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = "Voice Command",
                            tint = when {
                                voiceAwaiting -> AccentCyan
                                voiceStandby -> AccentGreen
                                else -> TextPrimary
                            },
                            modifier = Modifier.size(iconSz),
                        )
                    }
                    RailDockIconTile(
                        onClick = onToggleMute,
                        heightDp = btnH,
                        active = state.audioMuted,
                        accent = AccentAmber,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = if (state.audioMuted) {
                                Icons.AutoMirrored.Filled.VolumeOff
                            } else {
                                Icons.AutoMirrored.Filled.VolumeUp
                            },
                            contentDescription = "Mute",
                            tint = if (state.audioMuted) AccentAmber else TextPrimary,
                            modifier = Modifier.size(iconSz),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    RailDockIconTile(
                        onClick = onToggleRally,
                        heightDp = btnH,
                        active = rallyEnabled,
                        accent = AccentAmber,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Route,
                            contentDescription = "Rally Co-Pilot",
                            tint = if (rallyEnabled) AccentAmber else TextMuted,
                            modifier = Modifier.size(iconSz),
                        )
                    }
                    RailDockIconTile(
                        onClick = onToggleTheme,
                        heightDp = btnH,
                        active = false,
                        accent = AccentCyan,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = if (state.darkTheme) Icons.Default.LightMode else Icons.Default.DarkMode,
                            contentDescription = "Theme",
                            tint = TextPrimary,
                            modifier = Modifier.size(iconSz),
                        )
                    }
                    RailDockIconTile(
                        onClick = onOpenSettings,
                        heightDp = btnH,
                        active = false,
                        accent = AccentCyan,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Settings Studio",
                            tint = AccentCyan,
                            modifier = Modifier.size(iconSz),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RailDockIconTile(
    onClick: () -> Unit,
    heightDp: Dp,
    active: Boolean,
    accent: Color,
    badgeDotColor: Color? = null,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = if (active) accent.copy(alpha = 0.16f) else Color(0x990E1726),
        border = BorderStroke(
            width = if (active) 1.dp else 0.8.dp,
            color = if (active) accent.copy(alpha = 0.8f) else PanelBorder.copy(alpha = 0.85f),
        ),
        modifier = modifier.height(heightDp),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            content()
            if (badgeDotColor != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 3.dp, end = 4.dp)
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(badgeDotColor),
                )
            }
        }
    }
}

@Composable
private fun CompactPslSign(
    limitValue: Int?,
    dense: Boolean,
    speedLimitSource: SpeedLimitSource = SpeedLimitSource.NONE,
) {
    val boxW = if (dense) 44.dp else 50.dp
    val boxH = if (dense) 38.dp else 44.dp
    if (limitValue == null) {
        Box(
            modifier = Modifier
                .width(boxW)
                .height(boxH)
                .clip(RoundedCornerShape(7.dp))
                .background(Color(0xFF0A101C))
                .border(1.dp, PanelBorder, RoundedCornerShape(7.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "--",
                color = TextMuted.copy(alpha = 0.65f),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        }
        return
    }

    val (outerRingColor, sourceTag, sourceTagColor) = when (speedLimitSource) {
        SpeedLimitSource.OCR_FRESH -> Triple(AccentGreen, "OCR", Color(0xFF15803D))
        SpeedLimitSource.MAP_FRESH -> Triple(AccentYellow, "MAP", Color(0xFFA16207))
        SpeedLimitSource.STALE -> Triple(AccentRed, "OLD", Color(0xFFB91C1C))
        SpeedLimitSource.NONE -> Triple(Color(0xFF334155), null, Color(0xFF0F172A))
    }
    Box(
        modifier = Modifier
            .width(boxW)
            .height(boxH)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFFF8FAFC))
            .border(
                width = if (speedLimitSource == SpeedLimitSource.NONE) 1.5.dp else 2.5.dp,
                color = outerRingColor,
                shape = RoundedCornerShape(8.dp),
            )
            .padding(2.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(5.dp))
                .border(1.2.dp, Color(0xFF0F172A), RoundedCornerShape(5.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (sourceTag != null) {
                    Text(
                        text = sourceTag,
                        color = sourceTagColor,
                        fontSize = 6.5.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.5.sp,
                        lineHeight = 7.sp,
                    )
                }
                Text(
                    text = "$limitValue",
                    color = Color(0xFF020617),
                    fontSize = if (sourceTag != null) (if (dense) 15.sp else 18.sp) else (if (dense) 18.sp else 21.sp),
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = if (sourceTag != null) (if (dense) 16.sp else 19.sp) else (if (dense) 19.sp else 22.sp),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun RailVisionAssistPill(
    vision: TboxVisionSnapshot,
    speedMph: Double,
) {
    val badge: Triple<String, Color, androidx.compose.ui.graphics.vector.ImageVector>? = when {
        vision.emergencyVehicle -> Triple("EMERGENCY", AccentRed, Icons.Default.WarningAmber)
        vision.roadHazard -> Triple(vision.hazardLabel.ifBlank { "HAZARD" }, Color(0xFFF97316), Icons.Default.WarningAmber)
        vision.workZone -> Triple(
            if (vision.signSpeedLimitMph > 0) "WORK ZONE · ${vision.signSpeedLimitMph}" else "WORK ZONE",
            Color(0xFFF97316),
            Icons.Default.WarningAmber,
        )
        vision.stopSign && speedMph < 45.0 -> Triple("STOP SIGN", AccentRed, Icons.Default.Traffic)
        vision.trafficLight != TrafficLightState.NONE && speedMph < 55.0 -> when (vision.trafficLight) {
            TrafficLightState.RED -> Triple("RED LIGHT", AccentRed, Icons.Default.Traffic)
            TrafficLightState.YELLOW -> Triple("YELLOW", Color(0xFFFACC15), Icons.Default.Traffic)
            TrafficLightState.GREEN -> Triple("GREEN", AccentGreen, Icons.Default.Traffic)
            TrafficLightState.NONE -> null
        }
        vision.signSpeedLimitMph > 0 -> Triple("SIGN ${vision.signSpeedLimitMph} MPH", AccentCyan, Icons.Default.Sensors)
        else -> null
    }
    if (badge == null) return
    val (label, accent, icon) = badge

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = accent.copy(alpha = 0.16f),
        border = BorderStroke(1.2.dp, accent.copy(alpha = 0.85f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 7.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = accent,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = label,
                color = accent,
                fontSize = 10.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 0.4.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "NPU",
                color = TextMuted,
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun RailLeadAssistAlertCard(
    alert: LeadAssistAlert,
    unitMetric: Boolean,
) {
    val isCrit = alert.severity == LeadAssistSeverity.CRITICAL
    val accent = if (isCrit) AccentRed else Color(0xFFF97316)
    val bg = if (isCrit) Color(0xF22D0A0E) else Color(0xEE261507)
    val icon = when (alert.kind) {
        LeadAssistAlertKind.CLOSING_FAST -> Icons.Default.CarCrash
        LeadAssistAlertKind.CUT_IN -> Icons.Default.Merge
    }

    Surface(
        shape = RoundedCornerShape(9.dp),
        color = bg,
        border = BorderStroke(if (isCrit) 1.8.dp else 1.3.dp, accent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 7.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = alert.title(),
                tint = accent,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = alert.title(),
                        color = if (isCrit) Color(0xFFFFD6D9) else Color(0xFFFFE4C4),
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.4.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (alert.radarConfirmed) {
                        Box(
                            modifier = Modifier
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(AccentCyan),
                        )
                    }
                }
                Text(
                    text = alert.compactMetricLine(unitMetric),
                    color = accent,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun RailBogeyCard(
    bogey: RadarBogey,
    extraCount: Int,
    onMuteRd: () -> Unit,
    onLockoutRd: () -> Unit,
) {
    val accent = when {
        bogey.muted -> TextMuted
        bogey.band == RadarBand.LASER || bogey.band == RadarBand.KA || bogey.band == RadarBand.KA_POP -> AccentRed
        bogey.band == RadarBand.K || bogey.band == RadarBand.MRCD || bogey.band == RadarBand.MRCT -> AccentAmber
        else -> AccentCyan
    }
    val dirIcon = when (bogey.direction) {
        RadarDirection.FRONT -> Icons.Default.ArrowUpward
        RadarDirection.SIDE -> Icons.Default.SwapHoriz
        RadarDirection.REAR -> Icons.Default.ArrowDownward
        RadarDirection.UNKNOWN -> Icons.Default.Radar
    }

    Surface(
        shape = RoundedCornerShape(9.dp),
        color = Color(0xEE111827),
        border = BorderStroke(1.3.dp, accent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = dirIcon,
                        contentDescription = bogey.direction.name,
                        tint = accent,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = TacticalRailFormatter.formatCompactBogey(bogey),
                        color = accent,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (extraCount > 0) {
                        Text(
                            text = "+$extraCount",
                            color = AccentAmber,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Box(
                        modifier = Modifier
                            .size(width = 24.dp, height = 22.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (bogey.muted) AccentAmber.copy(alpha = 0.22f) else Color(0x991E293B))
                            .border(0.8.dp, if (bogey.muted) AccentAmber else PanelBorder, RoundedCornerShape(6.dp))
                            .clickable(onClick = onMuteRd),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.VolumeOff,
                            contentDescription = "Mute Detector",
                            tint = if (bogey.muted) AccentAmber else TextPrimary,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                    if (bogey.band != RadarBand.LASER) {
                        Box(
                            modifier = Modifier
                                .size(width = 24.dp, height = 22.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (bogey.lockedOut) AccentAmber.copy(alpha = 0.28f) else Color(0x991E293B))
                                .border(0.8.dp, AccentAmber.copy(alpha = 0.75f), RoundedCornerShape(6.dp))
                                .clickable(onClick = onLockoutRd),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.Lock,
                                contentDescription = "Lockout Signal",
                                tint = AccentAmber,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                    }
                }
            }

            // Subtle filter/mute badge on Tactical Rail card so driver always sees BSD / Signal K / Auto-Mute reason
            bogey.muteBadgeLabel?.let { badge ->
                Text(
                    text = bogey.muteDetail?.take(26) ?: badge,
                    color = if (bogey.muted) AccentCyan else AccentAmber,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Full-width 8-segment hardware signal bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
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
                            .weight(1f)
                            .height(5.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(segColor),
                    )
                }
            }
        }
    }
}

@Composable
private fun RailNavCard(
    nav: ActiveNavigationState,
    unitMetric: Boolean,
    onCancel: () -> Unit,
) {
    if (nav.isRouting) {
        Surface(
            shape = RoundedCornerShape(9.dp),
            color = Color(0xEE071A26),
            border = BorderStroke(1.1.dp, AccentCyan),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Default.Navigation, null, tint = AccentCyan, modifier = Modifier.size(15.dp))
                Text(
                    text = "Routing...",
                    color = TextPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
        }
        return
    }

    val errMsg = nav.errorMessage
    if (errMsg != null && !nav.isActive) {
        Surface(
            shape = RoundedCornerShape(9.dp),
            color = Color(0xEE220C0E),
            border = BorderStroke(1.dp, AccentRed),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(Icons.Default.WarningAmber, null, tint = AccentRed, modifier = Modifier.size(14.dp))
                Text(
                    text = errMsg,
                    color = AccentRed,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onCancel, modifier = Modifier.size(20.dp)) {
                    Icon(Icons.Default.Close, "Dismiss", tint = TextMuted, modifier = Modifier.size(13.dp))
                }
            }
        }
        return
    }

    val step = nav.currentStep ?: return
    val distText = NavigationGuidanceEngine.formatDisplayDistance(nav.distanceToManeuverMeters, unitMetric)
    val remDistText = NavigationGuidanceEngine.formatDisplayDistance(nav.remainingRouteMeters, unitMetric)
    val remTimeText = TacticalRailFormatter.formatCompactDuration(nav.remainingDurationSeconds)
    val etaText = TacticalRailFormatter.formatCompactEta(nav.etaEpochMs)
    val roadLabel = TacticalRailFormatter.formatCompactRoad(step.roadName, step.instruction)

    Surface(
        shape = RoundedCornerShape(9.dp),
        color = Color(0xEE081523),
        border = BorderStroke(1.2.dp, if (nav.offRoute) AccentAmber else AccentCyan),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(AccentCyan.copy(alpha = 0.18f))
                        .border(1.dp, AccentCyan.copy(alpha = 0.65f), RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = maneuverIconFor(step.maneuver),
                        contentDescription = step.instruction,
                        tint = AccentCyan,
                        modifier = Modifier.size(18.dp),
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = distText,
                        color = AccentCyan,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Black,
                        maxLines = 1,
                    )
                    if (nav.offRoute) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Rerouting",
                            tint = AccentAmber,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }

                IconButton(onClick = onCancel, modifier = Modifier.size(22.dp)) {
                    Icon(Icons.Default.Close, "End Navigation", tint = TextMuted, modifier = Modifier.size(14.dp))
                }
            }

            if (roadLabel.isNotBlank()) {
                Text(
                    text = roadLabel,
                    color = TextPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Compact trip footer: remaining time (+live traffic delay if >=2m) / distance + [Flag] ETA
            val delayMin = (nav.trafficDelaySeconds / 60.0).roundToInt()
            val tripColor = when {
                delayMin >= 10 -> AccentRed
                delayMin >= 3 -> AccentAmber
                else -> AccentGreen
            }
            val delaySuffix = if (delayMin >= 2) " +${delayMin}m" else ""
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "$remTimeText$delaySuffix · $remDistText",
                    color = tripColor,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (etaText.isNotBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Flag,
                            contentDescription = "ETA",
                            tint = TextMuted,
                            modifier = Modifier.size(10.dp),
                        )
                        Text(
                            text = etaText,
                            color = TextMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                        )
                    }
                }
            }

            // Show upcoming next turn preview only when approaching the current maneuver (< 1 mile)
            val next = nav.nextStep
            if (next != null && nav.distanceToManeuverMeters < 1_600.0) {
                val nextRoad = TacticalRailFormatter.formatCompactRoad(next.roadName, next.instruction)
                if (nextRoad.isNotBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = maneuverIconFor(next.maneuver),
                            contentDescription = next.instruction,
                            tint = TextMuted,
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            text = nextRoad,
                            color = TextMuted,
                            fontSize = 9.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RailThreatCard(
    threat: MapThreat,
    unitMetric: Boolean,
    onAcknowledge: () -> Unit,
    onConfirm: (() -> Unit)? = null,
    onDiscard: (() -> Unit)? = null,
) {
    val accent = when (threat.severity) {
        ThreatSeverity.CRITICAL -> AccentRed
        ThreatSeverity.HIGH -> Color(0xFFF97316)
        ThreatSeverity.MEDIUM -> Color(0xFFFACC15)
        ThreatSeverity.ADVISORY -> AccentCyan
    }
    val distText = if (threat.distanceMeters > 0.0) {
        NavigationGuidanceEngine.formatDisplayDistance(threat.distanceMeters, unitMetric)
    } else ""
    val metaText = TacticalRailFormatter.formatCompactThreatMeta(threat)

    Surface(
        shape = RoundedCornerShape(9.dp),
        color = Color(0xE00D1422),
        border = BorderStroke(1.dp, if (threat.muted) PanelBorder else accent.copy(alpha = 0.75f)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onAcknowledge),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = threatIconFor(threat.kind),
                    contentDescription = threat.kind.name,
                    tint = if (threat.muted) TextMuted else accent,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = TacticalRailFormatter.formatCompactThreatTitle(threat),
                    color = if (threat.muted) TextMuted else TextPrimary,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (distText.isNotBlank()) {
                    Text(
                        text = distText,
                        color = if (threat.muted) TextMuted else accent,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        for (i in 1..5) {
                            Box(
                                modifier = Modifier
                                    .size(4.dp)
                                    .clip(CircleShape)
                                    .background(if (i <= threat.severityDots) accent else Color(0xFF1E293B)),
                            )
                        }
                    }
                    if (metaText.isNotBlank()) {
                        Text(
                            text = metaText,
                            color = TextMuted,
                            fontSize = 8.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (onConfirm != null && onDiscard != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(
                            modifier = Modifier
                                .size(width = 26.dp, height = 22.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(AccentGreen.copy(alpha = 0.18f))
                                .border(0.8.dp, AccentGreen.copy(alpha = 0.75f), RoundedCornerShape(5.dp))
                                .clickable(onClick = onConfirm),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.ThumbUp, "Still there", tint = AccentGreen, modifier = Modifier.size(12.dp))
                        }
                        Box(
                            modifier = Modifier
                                .size(width = 26.dp, height = 22.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(AccentRed.copy(alpha = 0.18f))
                                .border(0.8.dp, AccentRed.copy(alpha = 0.75f), RoundedCornerShape(5.dp))
                                .clickable(onClick = onDiscard),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.ThumbDown, "Not there", tint = AccentRed, modifier = Modifier.size(12.dp))
                        }
                    }
                }
            }
        }
    }
}

private fun threatIconFor(kind: ThreatKind) = when (kind) {
    ThreatKind.POLICE -> Icons.Default.LocalPolice
    ThreatKind.CAMERA, ThreatKind.ALPR -> Icons.Default.PhotoCamera
    ThreatKind.AIRCRAFT -> Icons.Default.Flight
    ThreatKind.ACCIDENT -> Icons.Default.CarCrash
    ThreatKind.STOPPED_VEHICLE -> Icons.Default.DirectionsCar
    ThreatKind.ANIMAL -> Icons.Default.Pets
    ThreatKind.POTHOLE, ThreatKind.OBJECT_ON_ROAD, ThreatKind.HAZARD -> Icons.Default.WarningAmber
    ThreatKind.RADAR, ThreatKind.LASER -> Icons.Default.Radar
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
    rallyState: RallyCopilotState,
    rallyEnabled: Boolean,
    cardHeightDp: Float,
    cautionOffset: Int,
    severeOffset: Int,
    onToggleMute: () -> Unit,
    onToggleRally: () -> Unit,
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
                    PslSignCard(limitValue = psl, dense = true, speedLimitSource = state.speedLimitSource)
                }
            }

            if (rallyState.active) {
                RallyTurnArrowStrip(
                    rally = rallyState,
                    currentSpeedMph = state.pose?.speedMph ?: 0.0,
                    compact = true,
                )
            }

            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    state.detectorLabel,
                    color = if (state.detectorConnected) AccentCyan else TextMuted,
                    fontSize = 11.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(onClick = onToggleMute, modifier = Modifier.size(36.dp)) {
                        Icon(
                            if (state.audioMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                            "Mute",
                            tint = if (state.audioMuted) AccentAmber else TextPrimary,
                        )
                    }
                    IconButton(
                        onClick = onToggleRally,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (rallyEnabled) AccentAmber.copy(alpha = 0.22f) else Color.Transparent),
                    ) {
                        Icon(
                            Icons.Default.Route,
                            "Rally Co-Pilot",
                            tint = if (rallyEnabled) AccentAmber else TextMuted,
                        )
                    }
                    IconButton(onClick = onToggleTheme, modifier = Modifier.size(36.dp)) {
                        Icon(
                            if (state.darkTheme) Icons.Default.LightMode else Icons.Default.DarkMode,
                            "Theme",
                            tint = TextPrimary,
                        )
                    }
                    IconButton(onClick = onOpenSettings, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Settings, "Settings Studio", tint = AccentCyan)
                    }
                }
            }
        }
    }
}

@Composable
private fun TurnByTurnBanner(
    nav: ActiveNavigationState,
    unitMetric: Boolean,
    onCancel: () -> Unit,
) {
    if (nav.isRouting) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = Color(0xEE071A26),
            border = BorderStroke(1.2.dp, AccentCyan),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Default.Navigation, null, tint = AccentCyan, modifier = Modifier.size(18.dp))
                Text("Calculating route...", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
        return
    }

    val errMsg = nav.errorMessage
    if (errMsg != null && !nav.isActive) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = Color(0xEE220C0E),
            border = BorderStroke(1.dp, AccentRed),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(errMsg, color = AccentRed, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = onCancel, modifier = Modifier.size(24.dp)) {
                    Icon(Icons.Default.Close, "Dismiss", tint = TextMuted, modifier = Modifier.size(14.dp))
                }
            }
        }
        return
    }

    val step = nav.currentStep ?: return
    val distText = NavigationGuidanceEngine.formatDisplayDistance(nav.distanceToManeuverMeters, unitMetric)
    val remDistText = NavigationGuidanceEngine.formatDisplayDistance(nav.remainingRouteMeters, unitMetric)
    val remTimeText = NavigationGuidanceEngine.formatDurationShort(nav.remainingDurationSeconds)
    val etaFmt = remember { SimpleDateFormat("h:mm a", Locale.US) }
    val etaText = if (nav.etaEpochMs > 0L) etaFmt.format(Date(nav.etaEpochMs)) else ""

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Color(0xEE081523),
        border = BorderStroke(1.4.dp, if (nav.offRoute) AccentAmber else AccentCyan),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(AccentCyan.copy(alpha = 0.18f))
                        .border(1.dp, AccentCyan.copy(alpha = 0.65f), RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = maneuverIconFor(step.maneuver),
                        contentDescription = step.instruction,
                        tint = AccentCyan,
                        modifier = Modifier.size(22.dp),
                    )
                }

                Column(modifier = Modifier.weight(1f, fill = false)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = distText,
                            color = AccentCyan,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Black,
                        )
                        if (nav.offRoute) {
                            Text("REROUTING", color = AccentAmber, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold)
                        }
                    }
                    Text(
                        text = step.roadName.ifBlank { step.instruction },
                        color = TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                IconButton(onClick = onCancel, modifier = Modifier.size(26.dp)) {
                    Icon(Icons.Default.Close, "End Navigation", tint = TextMuted, modifier = Modifier.size(16.dp))
                }
            }

            Row(
                modifier = Modifier.padding(top = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "$remTimeText · $remDistText${if (etaText.isNotBlank()) " · ETA $etaText" else ""}",
                    color = AccentGreen,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
                nav.nextStep?.let { next ->
                    Text(
                        text = "Then: ${next.roadName.ifBlank { next.instruction }}",
                        color = TextMuted,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Pure-arrow (zero text) Rally Co-Pilot preview strip inside the left tactical rail.
 * Draws up to 3 upcoming turns as vector turn-angle arrows colored live by
 * current vehicle speed relative to each corner's target entry speed.
 */
@Composable
private fun RallyTurnArrowStrip(
    rally: RallyCopilotState,
    currentSpeedMph: Double,
    compact: Boolean,
) {
    val upcomingTurns = rally.upcomingCallouts
        .filter { it.category == RallyCalloutCategory.CURVE }
        .take(3)
    val tileSize = if (compact) 32.dp else 36.dp

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color(0xCC0A111D),
        border = BorderStroke(1.dp, AccentAmber.copy(alpha = 0.55f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (upcomingTurns.isEmpty()) {
                Box(
                    modifier = Modifier
                        .size(tileSize)
                        .clip(RoundedCornerShape(7.dp))
                        .background(Color(0xFF0E1726)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.Straight,
                        contentDescription = "Straight ahead",
                        tint = AccentGreen.copy(alpha = 0.72f),
                        modifier = Modifier.size(if (compact) 19.dp else 21.dp),
                    )
                }
            } else {
                upcomingTurns.forEachIndexed { idx, turn ->
                    val angleBucket = RallyPacenoteEngine.classifyTurnAngleBucket(turn)
                    val speedTier = RallyPacenoteEngine.evaluateTurnSpeedTier(currentSpeedMph, turn)
                    val androidColor = RallyTurnArrowRenderer.androidColorFor(speedTier)
                    val composeColor = RallyTurnArrowRenderer.composeColorFor(speedTier)
                    Box(
                        modifier = Modifier
                            .size(tileSize)
                            .clip(RoundedCornerShape(7.dp))
                            .background(Color(0xFF0B1320))
                            .border(
                                width = if (idx == 0) 1.4.dp else 0.8.dp,
                                color = composeColor.copy(alpha = if (idx == 0) 0.92f else 0.45f),
                                shape = RoundedCornerShape(7.dp),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize().padding(3.dp)) {
                            val side = size.minDimension
                            drawIntoCanvas { canvas ->
                                RallyTurnArrowRenderer.drawArrowOnCanvas(
                                    canvas = canvas.nativeCanvas,
                                    size = side,
                                    direction = turn.direction,
                                    angleBucket = angleBucket,
                                    fillColor = androidColor,
                                    drawHalo = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NavigationSearchDialog(
    results: List<SearchPlaceResult>,
    savedDestinations: List<SavedDestination>,
    busy: Boolean,
    error: String?,
    unitMetric: Boolean,
    navActive: Boolean,
    onSearch: (String) -> Unit,
    onSelectDestination: (GeoPoint, String, String, String?) -> Unit,
    onCancelRoute: () -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Obsidian.Card,
            border = BorderStroke(1.dp, Obsidian.BorderHi),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .padding(14.dp)
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Turn-by-Turn Navigation", color = Obsidian.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (navActive) {
                            OutlinedButton(
                                onClick = onCancelRoute,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp),
                            ) {
                                Text("End Route", color = Obsidian.Crimson, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Close, "Close", tint = Obsidian.TextSecondary, modifier = Modifier.size(18.dp))
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("Search address, road, or POI...", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { onSearch(query) },
                        enabled = !busy && query.trim().length >= 2,
                        colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color.Black),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Default.Search, null, modifier = Modifier.size(18.dp))
                    }
                }

                if (busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Obsidian.Cyan)
                }
                if (!error.isNullOrBlank()) {
                    Text(error, color = Obsidian.Amber, fontSize = 11.sp)
                }

                if (results.isNotEmpty()) {
                    Text("SEARCH RESULTS", color = Obsidian.Cyan, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
                    results.forEach { place ->
                        Surface(
                            onClick = { onSelectDestination(GeoPoint(place.lat, place.lon), place.name, place.subtitle, place.googlePlaceId) },
                            shape = RoundedCornerShape(10.dp),
                            color = Obsidian.Tile,
                            border = BorderStroke(1.dp, Obsidian.Border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Icons.Default.Place, null, tint = Obsidian.Cyan, modifier = Modifier.size(18.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(place.name, color = Obsidian.TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (place.subtitle.isNotBlank()) {
                                        Text(place.subtitle, color = Obsidian.TextSecondary, fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                place.distanceMeters?.let { dm ->
                                    Text(
                                        NavigationGuidanceEngine.formatDisplayDistance(dm, unitMetric),
                                        color = Obsidian.Cyan,
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                }

                if (savedDestinations.isNotEmpty()) {
                    Text("RECENT & SAVED", color = Obsidian.TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
                    savedDestinations.take(6).forEach { saved ->
                        Surface(
                            onClick = { onSelectDestination(GeoPoint(saved.lat, saved.lon), saved.name, saved.subtitle, saved.googlePlaceId) },
                            shape = RoundedCornerShape(10.dp),
                            color = Obsidian.Tile,
                            border = BorderStroke(1.dp, Obsidian.Border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Icons.Default.Navigation, null, tint = Obsidian.Emerald, modifier = Modifier.size(16.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(saved.name, color = Obsidian.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (saved.subtitle.isNotBlank()) {
                                        Text(saved.subtitle, color = Obsidian.TextSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }

                Text(
                    "Tip: Long-press anywhere on the map to navigate directly or preload an offline region there.",
                    color = Obsidian.TextSecondary,
                    fontSize = 10.5.sp,
                )
            }
        }
    }
}

private fun maneuverIconFor(m: NavManeuverType) = when (m) {
    NavManeuverType.LEFT -> Icons.Default.TurnLeft
    NavManeuverType.SHARP_LEFT -> Icons.Default.TurnSharpLeft
    NavManeuverType.SLIGHT_LEFT -> Icons.Default.TurnSlightLeft
    NavManeuverType.RIGHT -> Icons.Default.TurnRight
    NavManeuverType.SHARP_RIGHT -> Icons.Default.TurnSharpRight
    NavManeuverType.SLIGHT_RIGHT -> Icons.Default.TurnSlightRight
    NavManeuverType.U_TURN_LEFT, NavManeuverType.U_TURN_RIGHT -> Icons.Default.UTurnLeft
    NavManeuverType.ROUNDABOUT -> Icons.Default.RoundaboutLeft
    NavManeuverType.MERGE_LEFT, NavManeuverType.MERGE_RIGHT, NavManeuverType.MERGE -> Icons.Default.Merge
    NavManeuverType.RAMP_LEFT -> Icons.Default.RampLeft
    NavManeuverType.RAMP_RIGHT -> Icons.Default.RampRight
    NavManeuverType.FORK_LEFT -> Icons.Default.ForkLeft
    NavManeuverType.FORK_RIGHT -> Icons.Default.ForkRight
    NavManeuverType.ARRIVE -> Icons.Default.Flag
    else -> Icons.Default.Straight
}

@Composable
private fun RightMapControlStrip(
    freePanMode: Boolean,
    googleMapsActive: Boolean,
    trafficEnabled: Boolean,
    terrainEnabled: Boolean,
    weatherEnabled: Boolean,
    floatingHudRunning: Boolean,
    navActive: Boolean,
    arActive: Boolean,
    arConnected: Boolean,
    compact: Boolean,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onRecenter: () -> Unit,
    onToggleTraffic: () -> Unit,
    onToggleTerrain: () -> Unit,
    onToggleWeather: () -> Unit,
    onToggleFloatingHud: () -> Unit,
    onOpenNavSearch: () -> Unit,
    onCycleArMode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val btnSize = if (compact) 33.dp else 37.dp
    val iconSize = if (compact) 17.dp else 19.dp
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)) {
        SmallMapButton(
            onClick = onCycleArMode,
            highlight = arActive || arConnected,
            accent = if (arActive) AccentCyan else AccentGreen,
            sizeDp = btnSize,
        ) {
            Icon(
                Icons.Default.Videocam,
                "Comma AR View",
                tint = when {
                    arActive -> AccentCyan
                    arConnected -> AccentGreen
                    else -> TextPrimary
                },
                modifier = Modifier.size(iconSize),
            )
        }
        SmallMapButton(onClick = onOpenNavSearch, highlight = navActive, sizeDp = btnSize) {
            Icon(
                Icons.Default.Navigation,
                "Navigation",
                tint = if (navActive) AccentCyan else TextPrimary,
                modifier = Modifier.size(iconSize),
            )
        }
        SmallMapButton(onClick = onZoomIn, sizeDp = btnSize) {
            Icon(Icons.Default.Add, "Zoom In", tint = TextPrimary, modifier = Modifier.size(iconSize))
        }
        SmallMapButton(onClick = onZoomOut, sizeDp = btnSize) {
            Icon(Icons.Default.Remove, "Zoom Out", tint = TextPrimary, modifier = Modifier.size(iconSize))
        }
        SmallMapButton(onClick = onRecenter, highlight = freePanMode, sizeDp = btnSize) {
            Icon(
                Icons.Default.MyLocation,
                "Recenter",
                tint = if (freePanMode) AccentCyan else TextPrimary,
                modifier = Modifier.size(iconSize),
            )
        }
        if (googleMapsActive) {
            SmallMapButton(onClick = onToggleTraffic, highlight = trafficEnabled, accent = AccentGreen, sizeDp = btnSize) {
                Icon(
                    Icons.Default.Traffic,
                    "Live Google Traffic",
                    tint = if (trafficEnabled) AccentGreen else TextMuted,
                    modifier = Modifier.size(iconSize),
                )
            }
        } else {
            SmallMapButton(onClick = onToggleTerrain, highlight = terrainEnabled, accent = AccentGreen, sizeDp = btnSize) {
                Icon(
                    Icons.Default.Terrain,
                    "3D Terrain",
                    tint = if (terrainEnabled) AccentGreen else TextMuted,
                    modifier = Modifier.size(iconSize),
                )
            }
        }
        SmallMapButton(onClick = onToggleWeather, highlight = weatherEnabled, sizeDp = btnSize) {
            Icon(
                Icons.Default.WaterDrop,
                "Weather Radar",
                tint = if (weatherEnabled) AccentCyan else TextMuted,
                modifier = Modifier.size(iconSize),
            )
        }
        SmallMapButton(onClick = onToggleFloatingHud, highlight = floatingHudRunning, accent = AccentAmber, sizeDp = btnSize) {
            Icon(
                Icons.Default.Layers,
                "Floating HUD",
                tint = if (floatingHudRunning) AccentAmber else TextMuted,
                modifier = Modifier.size(iconSize),
            )
        }
    }
}

@Composable
private fun SmallMapButton(
    onClick: () -> Unit,
    highlight: Boolean = false,
    accent: Color = AccentCyan,
    sizeDp: androidx.compose.ui.unit.Dp = 38.dp,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(sizeDp),
        shape = RoundedCornerShape(9.dp),
        color = PanelBg,
        border = BorderStroke(1.dp, if (highlight) accent else PanelBorder),
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}

@Composable
private fun GpsHealthDot(health: GpsHealthState, sizeDp: Dp = 10.dp) {
    val color = when (health) {
        GpsHealthState.RACEBOX_LOCK -> AccentCyan
        GpsHealthState.SYSTEM_LOCK -> AccentGreen
        GpsHealthState.ACQUIRING -> AccentAmber
        GpsHealthState.NO_FIX -> AccentRed
    }
    Box(
        modifier = Modifier
            .size(sizeDp)
            .clip(CircleShape)
            .background(color),
    )
}

@Composable
private fun PslSignCard(
    limitValue: Int?,
    dense: Boolean,
    speedLimitSource: SpeedLimitSource = SpeedLimitSource.NONE,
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

    val (outerRingColor, headerLabel, headerColor) = when (speedLimitSource) {
        SpeedLimitSource.OCR_FRESH -> Triple(AccentGreen, "OCR LIMIT", Color(0xFF15803D))
        SpeedLimitSource.MAP_FRESH -> Triple(AccentYellow, "MAP LIMIT", Color(0xFFA16207))
        SpeedLimitSource.STALE -> Triple(AccentRed, "STALE LIMIT", Color(0xFFB91C1C))
        SpeedLimitSource.NONE -> Triple(Color(0xFF334155), "SPEED LIMIT", Color(0xFF0F172A))
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFFF8FAFC))
            .border(
                width = if (speedLimitSource == SpeedLimitSource.NONE) 1.5.dp else 2.5.dp,
                color = outerRingColor,
                shape = RoundedCornerShape(8.dp),
            )
            .padding(2.5.dp),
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
                text = headerLabel,
                color = headerColor,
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

package com.openradar.app.ui.hud

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.CarCrash
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Merge
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Traffic
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.openradar.app.ui.obsidian.Obsidian
import com.openradar.app.voice.VoiceListenMode
import com.openradar.app.voice.VoiceListenerState
import com.openradar.core.data.sabre.SabrePluginState
import com.openradar.core.data.update.UpdateState
import com.openradar.core.engine.ar.ArCameraLens
import com.openradar.core.engine.ar.CommaLeadAssistState
import com.openradar.core.engine.ar.DashcamStatusState
import com.openradar.core.engine.ar.LeadAssistAlert
import com.openradar.core.engine.ar.LeadAssistAlertKind
import com.openradar.core.engine.ar.LeadAssistSeverity
import com.openradar.core.engine.ar.TboxThermalState
import com.openradar.core.engine.ar.TboxVisionSnapshot
import com.openradar.core.engine.ar.ThermalThrottleTier
import com.openradar.core.engine.ar.TrafficLightState
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.MPS_TO_KPH
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.SpeedLimitSource
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import com.openradar.core.engine.rally.RallyCopilotState
import com.openradar.core.engine.settings.AlertFilterSettings
import com.openradar.core.engine.settings.SpeedLimitPosition
import com.openradar.core.engine.settings.SpeedingEvaluator
import com.openradar.core.engine.settings.ThemeMode
import com.openradar.core.radar.DetectorConnectionState
import com.openradar.core.radar.DetectorStatus
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarBogey
import com.openradar.core.radar.RadarDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Symmetric Left Control Ribbon matching [RightMapControlStrip] in exact button geometry,
 * spacing, and Obsidian glass styling. Replaces the old wide opaque tactical rail so the
 * full-bleed map / AR camera fills the entire screen cleanly.
 */
@Composable
internal fun LeftControlRibbon(
    state: EngineState,
    themeMode: ThemeMode = ThemeMode.AUTO_SUN,
    rallyEnabled: Boolean,
    sabreEnabled: Boolean,
    sabreState: SabrePluginState,
    voiceState: VoiceListenerState,
    compact: Boolean,
    showArControls: Boolean = false,
    arViewActive: Boolean = false,
    configuredLens: ArCameraLens = ArCameraLens.AUTO,
    activeCameraName: String = "wide",
    dashcamState: DashcamStatusState = DashcamStatusState(),
    onCycleArLens: (() -> Unit)? = null,
    onToggleRecord: (() -> Unit)? = null,
    onOpenReport: () -> Unit,
    onTriggerVoice: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleRally: () -> Unit,
    onToggleTheme: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val btnSize = if (compact) 33.dp else 36.dp
    val iconSize = if (compact) 17.dp else 18.dp
    val voiceAwaiting = voiceState.mode == VoiceListenMode.AWAITING_COMMAND
    val voiceStandby = voiceState.mode == VoiceListenMode.WAKE_STANDBY
    val isRecording = dashcamState.recording || dashcamState.manualRecording

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 5.dp),
    ) {
        if (showArControls && onCycleArLens != null) {
            val (lensLine1, lensLine2) = when (configuredLens) {
                ArCameraLens.AUTO -> "AUTO" to activeCameraName.take(1).uppercase(Locale.US)
                ArCameraLens.WIDE -> "CAM" to "WIDE"
                ArCameraLens.NARROW -> "CAM" to "NARR"
                ArCameraLens.ATLAS_HQ -> "4K" to "ATL"
                ArCameraLens.WIDE_HQ -> "4MP" to "W"
                ArCameraLens.NARROW_HQ -> "4MP" to "N"
                ArCameraLens.QCAM -> "CAM" to "QCAM"
            }
            SmallMapButton(
                onClick = onCycleArLens,
                highlight = arViewActive,
                accent = AccentCyan,
                sizeDp = btnSize,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = lensLine1,
                        color = if (arViewActive) AccentCyan.copy(alpha = 0.80f) else TextMuted,
                        fontSize = if (compact) 6.5.sp else 7.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 7.sp,
                        maxLines = 1,
                    )
                    Text(
                        text = lensLine2,
                        color = if (arViewActive) AccentCyan else TextPrimary,
                        fontSize = if (compact) 9.sp else 9.5.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 10.sp,
                        maxLines = 1,
                    )
                }
            }
        }
        if (showArControls && onToggleRecord != null) {
            SmallMapButton(
                onClick = onToggleRecord,
                highlight = isRecording,
                accent = AccentRed,
                sizeDp = btnSize,
                badgeDotColor = if (isRecording) AccentRed else null,
            ) {
                if (isRecording) {
                    Icon(
                        imageVector = Icons.Default.Stop,
                        contentDescription = "Stop Recording",
                        tint = AccentRed,
                        modifier = Modifier.size(iconSize),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.FiberManualRecord,
                        contentDescription = "Start Recording",
                        tint = AccentRed.copy(alpha = 0.90f),
                        modifier = Modifier.size(if (compact) 15.dp else 16.dp),
                    )
                }
            }
        }
        if (sabreEnabled) {
            SmallMapButton(
                onClick = onOpenReport,
                highlight = sabreState.isConnected && sabreState.lastError == null,
                accent = Color(0xFFF97316),
                sizeDp = btnSize,
                badgeDotColor = when {
                    sabreState.lastError != null -> AccentAmber
                    sabreState.isConnected -> AccentGreen
                    else -> null
                },
            ) {
                Icon(
                    imageVector = Icons.Default.Campaign,
                    contentDescription = "Report via WzSabre",
                    tint = if (sabreState.isInstalled) Color(0xFFF97316) else TextMuted,
                    modifier = Modifier.size(iconSize),
                )
            }
        }
        SmallMapButton(
            onClick = onTriggerVoice,
            highlight = voiceAwaiting || voiceStandby,
            accent = if (voiceAwaiting) AccentCyan else AccentGreen,
            sizeDp = btnSize,
            badgeDotColor = if (voiceStandby && !voiceAwaiting) AccentGreen else null,
        ) {
            Icon(
                imageVector = Icons.Default.Mic,
                contentDescription = "Voice Command",
                tint = when {
                    voiceAwaiting -> AccentCyan
                    voiceStandby -> AccentGreen
                    else -> TextPrimary
                },
                modifier = Modifier.size(iconSize),
            )
        }
        SmallMapButton(
            onClick = onToggleMute,
            highlight = state.audioMuted,
            accent = AccentAmber,
            sizeDp = btnSize,
        ) {
            Icon(
                imageVector = if (state.audioMuted) {
                    Icons.AutoMirrored.Filled.VolumeOff
                } else {
                    Icons.AutoMirrored.Filled.VolumeUp
                },
                contentDescription = "Mute",
                tint = if (state.audioMuted) AccentAmber else TextPrimary,
                modifier = Modifier.size(iconSize),
            )
        }
        SmallMapButton(
            onClick = onToggleRally,
            highlight = rallyEnabled,
            accent = AccentAmber,
            sizeDp = btnSize,
        ) {
            Icon(
                imageVector = Icons.Default.Route,
                contentDescription = "Rally Co-Pilot",
                tint = if (rallyEnabled) AccentAmber else TextMuted,
                modifier = Modifier.size(iconSize),
            )
        }
        val themeIcon = when (themeMode) {
            ThemeMode.DAY -> Icons.Default.LightMode
            ThemeMode.AUTO_SUN -> Icons.Default.BrightnessAuto
            ThemeMode.NIGHT -> Icons.Default.DarkMode
        }
        val themeTint = when (themeMode) {
            ThemeMode.DAY -> AccentAmber
            ThemeMode.AUTO_SUN -> AccentCyan
            ThemeMode.NIGHT -> TextPrimary
        }
        val themeDesc = when (themeMode) {
            ThemeMode.DAY -> "Theme: Day (tap for Night)"
            ThemeMode.AUTO_SUN -> "Theme: Auto Sun (tap for Day)"
            ThemeMode.NIGHT -> "Theme: Night (tap for Auto)"
        }
        SmallMapButton(
            onClick = onToggleTheme,
            highlight = themeMode == ThemeMode.AUTO_SUN || themeMode == ThemeMode.DAY,
            accent = themeTint,
            sizeDp = btnSize,
        ) {
            Icon(
                imageVector = themeIcon,
                contentDescription = themeDesc,
                tint = themeTint,
                modifier = Modifier.size(iconSize),
            )
        }
        SmallMapButton(
            onClick = onOpenSettings,
            sizeDp = btnSize,
        ) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = "Settings Studio",
                tint = AccentCyan,
                modifier = Modifier.size(iconSize),
            )
        }
    }
}

/**
 * Wide, fully readable, untruncated Turn-by-Turn Navigation box positioned directly above the
 * bottom HUD dock between the left and right control ribbons, featuring large direction control
 * arrows for both the active maneuver and upcoming turn.
 */
@Composable
internal fun BottomNavigationBanner(
    nav: ActiveNavigationState,
    unitMetric: Boolean,
    dense: Boolean,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (nav.isRouting) {
        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(12.dp),
            color = Color(0xEC071A26),
            border = BorderStroke(1.3.dp, AccentCyan),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Default.Navigation, null, tint = AccentCyan, modifier = Modifier.size(22.dp))
                Text(
                    text = "Calculating route...",
                    color = TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onCancel, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Close, "Cancel", tint = TextMuted, modifier = Modifier.size(16.dp))
                }
            }
        }
        return
    }

    val errMsg = nav.errorMessage
    if (errMsg != null && !nav.isActive) {
        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(12.dp),
            color = Color(0xEC220C0E),
            border = BorderStroke(1.2.dp, AccentRed),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Default.WarningAmber, null, tint = AccentRed, modifier = Modifier.size(18.dp))
                Text(
                    text = errMsg,
                    color = AccentRed,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onCancel, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Close, "Dismiss", tint = TextMuted, modifier = Modifier.size(16.dp))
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
    val fullPrimaryText = step.instruction.trim().ifBlank { step.roadName.trim() }

    val delayMin = (nav.trafficDelaySeconds / 60.0).roundToInt()
    val tripColor = when {
        delayMin >= 10 -> AccentRed
        delayMin >= 3 -> AccentAmber
        else -> AccentGreen
    }
    val delaySuffix = if (delayMin >= 2) " +${delayMin}m" else ""
    val arrowBoxSize = if (dense) 34.dp else 38.dp
    val arrowIconSize = if (dense) 22.dp else 26.dp

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(11.dp),
        color = Color(0xEB071422),
        border = BorderStroke(1.3.dp, if (nav.offRoute) AccentAmber else AccentCyan),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Crisp primary Direction Control Arrow tile
            Box(
                modifier = Modifier
                    .size(arrowBoxSize)
                    .clip(RoundedCornerShape(8.dp))
                    .background((if (nav.offRoute) AccentAmber else AccentCyan).copy(alpha = 0.20f))
                    .border(
                        width = 1.2.dp,
                        color = (if (nav.offRoute) AccentAmber else AccentCyan).copy(alpha = 0.80f),
                        shape = RoundedCornerShape(8.dp),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = maneuverIconFor(step.maneuver),
                    contentDescription = fullPrimaryText,
                    tint = if (nav.offRoute) AccentAmber else AccentCyan,
                    modifier = Modifier.size(arrowIconSize),
                )
            }

            // Compact, cleanly wrapped 2-line navigation text + next-turn direction arrow
            Column(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = buildAnnotatedString {
                        withStyle(
                            SpanStyle(
                                color = if (nav.offRoute) AccentAmber else AccentCyan,
                                fontFamily = FontFamily.Monospace,
                                fontSize = if (dense) 14.5.sp else 16.sp,
                                fontWeight = FontWeight.Black,
                            ),
                        ) {
                            append(distText)
                        }
                        if (nav.offRoute) {
                            withStyle(
                                SpanStyle(
                                    color = AccentAmber,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                ),
                            ) {
                                append("  REROUTE")
                            }
                        }
                        if (fullPrimaryText.isNotBlank()) {
                            append("  ")
                            withStyle(
                                SpanStyle(
                                    color = TextPrimary,
                                    fontSize = if (dense) 12.5.sp else 13.5.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                            ) {
                                append(fullPrimaryText)
                            }
                        }
                    },
                    lineHeight = if (dense) 15.5.sp else 16.5.sp,
                    maxLines = 2,
                    softWrap = true,
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "$remTimeText$delaySuffix · $remDistText",
                            color = tripColor,
                            fontSize = if (dense) 10.sp else 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                        )
                        if (etaText.isNotBlank()) {
                            Icon(
                                imageVector = Icons.Default.Flag,
                                contentDescription = "ETA",
                                tint = TextMuted,
                                modifier = Modifier.size(11.dp),
                            )
                            Text(
                                text = etaText,
                                color = TextMuted,
                                fontSize = if (dense) 10.sp else 11.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }

                    val next = nav.nextStep
                    if (next != null) {
                        val nextLabel = next.roadName.trim().ifBlank { next.instruction.trim() }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(Color(0x99102036))
                                .border(0.8.dp, PanelBorder, RoundedCornerShape(5.dp))
                                .padding(horizontal = 5.dp, vertical = 1.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = maneuverIconFor(next.maneuver),
                                contentDescription = nextLabel,
                                tint = AccentCyan,
                                modifier = Modifier.size(13.dp),
                            )
                            if (nextLabel.isNotBlank()) {
                                Text(
                                    text = nextLabel,
                                    color = TextPrimary.copy(alpha = 0.92f),
                                    fontSize = if (dense) 10.sp else 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            IconButton(
                onClick = onCancel,
                modifier = Modifier.size(24.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "End Navigation",
                    tint = TextMuted,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

/**
 * Sleek, icon-only Bottom HUD Dock carrying Speed + Speed Limit sign (zero text labels),
 * tap-to-inspect Telemetry Status icon (replacing the old GPS/voltage/risk info line),
 * active Radar/Laser Bogey readout, icon-only WzSabre/Vision/Lead alert badges, and Rally arrows.
 */
@Composable
internal fun BottomHudDock(
    state: EngineState,
    detectorStatus: DetectorStatus,
    leadAssistState: CommaLeadAssistState,
    visionState: TboxVisionSnapshot,
    spatialThreats: List<MapThreat>,
    rallyState: RallyCopilotState,
    voiceState: VoiceListenerState,
    updateState: UpdateState,
    dense: Boolean,
    alertFilters: AlertFilterSettings,
    cautionOffset: Int,
    severeOffset: Int,
    speedLimitPosition: SpeedLimitPosition,
    onOpenTelemetry: () -> Unit,
    onMuteDetector: () -> Unit,
    onLockoutBogey: () -> Unit,
    onAcknowledgeThreat: (String) -> Unit,
    onConfirmThreat: (String, String) -> Unit,
    onDiscardThreat: (String, String) -> Unit,
    onTriggerVoice: () -> Unit,
    onInstallUpdate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dockH = if (dense) 44.dp else 48.dp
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
    val pulseStyle = rememberSpeedingBorderStyle(speedingTier)

    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 1. Speed + Icon-Only Speed Limit Sign Pod (zero text labels)
        Surface(
            shape = RoundedCornerShape(11.dp),
            color = pulseStyle.podBg,
            border = pulseStyle.podBorder,
            modifier = Modifier.height(dockH),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val speedText: @Composable () -> Unit = {
                    Text(
                        text = "$speed",
                        color = pulseStyle.speedColor,
                        fontSize = if (dense) 26.sp else 30.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = if (dense) 28.sp else 32.sp,
                        maxLines = 1,
                    )
                }
                val limitBadge: @Composable () -> Unit = {
                    BottomSpeedLimitBadge(
                        limitValue = psl,
                        dense = dense,
                        speedLimitSource = state.speedLimitSource,
                    )
                }
                if (speedLimitPosition == SpeedLimitPosition.ABOVE) {
                    limitBadge()
                    speedText()
                } else {
                    speedText()
                    limitBadge()
                }
            }
        }

        // 2. Icon-Only Telemetry Status Pill (replaces GPS Hz / Voltage / Risk text line; tap for details)
        BottomTelemetryIconTile(
            state = state,
            detectorStatus = detectorStatus,
            dockH = dockH,
            onClick = onOpenTelemetry,
        )

        // 3. Lead Assist Alert Icon (only when active — icon-only, zero text)
        leadAssistState.activeAlert?.let { leadAlert ->
            BottomLeadAssistIconTile(alert = leadAlert, dockH = dockH)
        }

        // 4. Vision Assist Alert Icon (only when active — icon-only, zero text)
        BottomVisionIconTile(
            vision = visionState,
            speedMph = state.pose?.speedMph ?: 0.0,
            dockH = dockH,
        )

        // 5. Active Hardware Radar / Laser Bogey Icon Tile (perimeter wrap = signal strength 1..8)
        val primaryBogey = detectorStatus.activeBogeys.firstOrNull()
        if (primaryBogey != null) {
            BottomBogeyIconTile(
                bogey = primaryBogey,
                extraCount = (detectorStatus.activeBogeys.size - 1).coerceAtLeast(0),
                dockH = dockH,
                onMuteRd = onMuteDetector,
                onLockoutRd = onLockoutBogey,
            )
        }

        // 6. Active In-Path Threats / Reports (pure icon tiles with clockwise proximity wrap border)
        spatialThreats.forEach { threat ->
            BottomThreatIconPill(
                threat = threat,
                alertFilters = alertFilters,
                dockH = dockH,
                onAcknowledge = { onAcknowledgeThreat(threat.id) },
                onConfirm = threat.sabreAlertId?.takeIf { threat.canVote }?.let { alertId ->
                    { onConfirmThreat(threat.id, alertId) }
                },
                onDiscard = threat.sabreAlertId?.takeIf { threat.canVote }?.let { alertId ->
                    { onDiscardThreat(threat.id, alertId) }
                },
            )
        }

        // 7. Rally Co-Pilot Pure-Arrow Preview Strip (zero text)
        if (rallyState.active) {
            RallyTurnArrowStrip(
                rally = rallyState,
                currentSpeedMph = state.pose?.speedMph ?: 0.0,
                compact = true,
            )
        }

        // 8. Voice Listening Active Icon
        if (voiceState.mode == VoiceListenMode.AWAITING_COMMAND) {
            Surface(
                onClick = onTriggerVoice,
                shape = RoundedCornerShape(11.dp),
                color = Color(0xEE072433),
                border = BorderStroke(1.5.dp, AccentCyan),
                modifier = Modifier.size(dockH),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Mic, "Listening", tint = AccentCyan, modifier = Modifier.size(22.dp))
                }
            }
        }

        // 9. App Update Ready Icon
        if (updateState is UpdateState.ReadyToInstall) {
            Surface(
                onClick = onInstallUpdate,
                shape = RoundedCornerShape(11.dp),
                color = Color(0xEE071E26),
                border = BorderStroke(1.3.dp, AccentCyan),
                modifier = Modifier.size(dockH),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.SystemUpdate, "Install Update", tint = AccentCyan, modifier = Modifier.size(22.dp))
                }
            }
        }
    }
}

/**
 * Clean icon-only Speed Limit sign badge: pure limit number framed with Green (OCR), Yellow (Map),
 * or Red (Stale) source ring and zero text labels.
 */
@Composable
private fun BottomSpeedLimitBadge(
    limitValue: Int?,
    dense: Boolean,
    speedLimitSource: SpeedLimitSource,
) {
    val boxSize = if (dense) 34.dp else 38.dp
    if (limitValue == null) {
        Box(
            modifier = Modifier
                .size(boxSize)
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

    val outerRingColor = when (speedLimitSource) {
        SpeedLimitSource.OCR_FRESH -> AccentGreen
        SpeedLimitSource.MAP_FRESH -> AccentYellow
        SpeedLimitSource.STALE -> AccentRed
        SpeedLimitSource.NONE -> Color(0xFF334155)
    }
    Box(
        modifier = Modifier
            .size(boxSize)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFFF8FAFC))
            .border(
                width = if (speedLimitSource == SpeedLimitSource.NONE) 1.5.dp else 2.6.dp,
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
            Text(
                text = "$limitValue",
                color = Color(0xFF020617),
                fontSize = if (dense) 17.sp else 19.sp,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun BottomTelemetryIconTile(
    state: EngineState,
    detectorStatus: DetectorStatus,
    dockH: Dp,
    onClick: () -> Unit,
) {
    val detectorTint = when (detectorStatus.connectionState) {
        DetectorConnectionState.CONNECTED -> AccentCyan
        DetectorConnectionState.SCANNING, DetectorConnectionState.CONNECTING -> AccentAmber
        DetectorConnectionState.DISCONNECTED -> TextMuted.copy(alpha = 0.55f)
    }
    val riskColor = when {
        state.riskScore >= 7.0 -> AccentRed
        state.riskScore >= 4.0 -> AccentAmber
        else -> AccentGreen
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(11.dp),
        color = PanelBg,
        border = BorderStroke(1.dp, PanelBorder),
        modifier = Modifier.height(dockH),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            GpsHealthDot(state.health, sizeDp = 8.dp)
            Icon(
                imageVector = Icons.Default.Sensors,
                contentDescription = "Radar Detector Status",
                tint = detectorTint,
                modifier = Modifier.size(17.dp),
            )
            if (state.showRiskScoreGauge) {
                Icon(
                    imageVector = Icons.Default.Shield,
                    contentDescription = "Enforcement Risk",
                    tint = riskColor,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun BottomLeadAssistIconTile(
    alert: LeadAssistAlert,
    dockH: Dp,
) {
    val isCrit = alert.severity == LeadAssistSeverity.CRITICAL
    val accent = if (isCrit) AccentRed else Color(0xFFF97316)
    val bg = if (isCrit) Color(0xF22D0A0E) else Color(0xEE261507)
    val icon = when (alert.kind) {
        LeadAssistAlertKind.CLOSING_FAST -> Icons.Default.CarCrash
        LeadAssistAlertKind.CUT_IN -> Icons.Default.Merge
    }
    Surface(
        shape = RoundedCornerShape(11.dp),
        color = bg,
        border = BorderStroke(if (isCrit) 2.dp else 1.4.dp, accent),
        modifier = Modifier.size(dockH),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = alert.title(),
                tint = accent,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

@Composable
private fun BottomVisionIconTile(
    vision: TboxVisionSnapshot,
    speedMph: Double,
    dockH: Dp,
) {
    val badge = when {
        vision.emergencyVehicle -> AccentRed to Icons.Default.WarningAmber
        vision.roadHazard -> Color(0xFFF97316) to Icons.Default.WarningAmber
        vision.workZone -> Color(0xFFF97316) to Icons.Default.WarningAmber
        vision.stopSign && speedMph < 45.0 -> AccentRed to Icons.Default.Traffic
        vision.trafficLight != TrafficLightState.NONE && speedMph < 55.0 -> when (vision.trafficLight) {
            TrafficLightState.RED -> AccentRed to Icons.Default.Traffic
            TrafficLightState.YELLOW -> AccentYellow to Icons.Default.Traffic
            TrafficLightState.GREEN -> AccentGreen to Icons.Default.Traffic
            TrafficLightState.NONE -> null
        }
        else -> null
    } ?: return

    val (accent, icon) = badge
    Surface(
        shape = RoundedCornerShape(11.dp),
        color = accent.copy(alpha = 0.22f),
        border = BorderStroke(1.5.dp, accent),
        modifier = Modifier.size(dockH),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = "Vision Alert",
                tint = accent,
                modifier = Modifier.size(23.dp),
            )
        }
    }
}

/**
 * Square rounded-rect icon tile with a clockwise perimeter wrap progress border starting at
 * 12 o'clock. Used uniformly across both spatial hazard proximity alerts and radar signal strength.
 */
@Composable
private fun ProgressBorderIconTile(
    progress: Float,
    accentColor: Color,
    trackColor: Color = Color(0xFF1E2D45),
    backgroundColor: Color = Color(0xEA0D1422),
    holdFillProgress: Float = 0f,
    holdFillColor: Color = AccentRed,
    sizeDp: Dp,
    cornerRadiusDp: Dp = 11.dp,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val animatedProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 220),
        label = "perimeter_wrap",
    )
    val trackPath = remember { android.graphics.Path() }
    val segmentPath = remember { android.graphics.Path() }
    val pathMeasure = remember { android.graphics.PathMeasure() }
    val rectF = remember { android.graphics.RectF() }
    val trackPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
        }
    }
    val glowPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
    }
    val progressPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
    }

    Box(
        modifier = modifier
            .size(sizeDp)
            .clip(RoundedCornerShape(cornerRadiusDp))
            .background(backgroundColor),
        contentAlignment = Alignment.Center,
    ) {
        if (holdFillProgress > 0.01f) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .fillMaxHeight(holdFillProgress.coerceIn(0f, 1f))
                    .background(holdFillColor.copy(alpha = 0.42f)),
            )
        }

        content()

        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            if (w <= 4f || h <= 4f) return@Canvas

            val coreStrokePx = 2.8.dp.toPx()
            val trackStrokePx = 2.2.dp.toPx()
            val glowStrokePx = 4.6.dp.toPx()
            val inset = coreStrokePx / 2f + 0.6.dp.toPx()
            val l = inset
            val t = inset
            val r = w - inset
            val b = h - inset
            val cr = (cornerRadiusDp.toPx() - inset * 0.5f).coerceIn(2f, minOf(r - l, b - t) / 2f)
            val midX = (l + r) / 2f

            // Build rounded-rect perimeter starting at 12 o'clock (top center) clockwise
            trackPath.reset()
            trackPath.moveTo(midX, t)
            trackPath.lineTo(r - cr, t)
            rectF.set(r - 2f * cr, t, r, t + 2f * cr)
            trackPath.arcTo(rectF, -90f, 90f, false)
            trackPath.lineTo(r, b - cr)
            rectF.set(r - 2f * cr, b - 2f * cr, r, b)
            trackPath.arcTo(rectF, 0f, 90f, false)
            trackPath.lineTo(l + cr, b)
            rectF.set(l, b - 2f * cr, l + 2f * cr, b)
            trackPath.arcTo(rectF, 90f, 90f, false)
            trackPath.lineTo(l, t + cr)
            rectF.set(l, t, l + 2f * cr, t + 2f * cr)
            trackPath.arcTo(rectF, 180f, 90f, false)
            trackPath.lineTo(midX, t)
            trackPath.close()

            val activeColor = if (holdFillProgress > 0.05f) holdFillColor else accentColor
            val activeFrac = if (holdFillProgress > 0.05f) holdFillProgress.coerceIn(0.05f, 1f) else animatedProgress

            drawIntoCanvas { canvas ->
                val nc = canvas.nativeCanvas
                trackPaint.color = trackColor.toArgb()
                trackPaint.strokeWidth = trackStrokePx
                nc.drawPath(trackPath, trackPaint)

                if (activeFrac > 0.005f) {
                    pathMeasure.setPath(trackPath, false)
                    val totalLen = pathMeasure.length
                    if (totalLen > 1f) {
                        segmentPath.reset()
                        pathMeasure.getSegment(0f, totalLen * activeFrac, segmentPath, true)

                        glowPaint.color = activeColor.copy(alpha = 0.28f).toArgb()
                        glowPaint.strokeWidth = glowStrokePx
                        nc.drawPath(segmentPath, glowPaint)

                        progressPaint.color = activeColor.toArgb()
                        progressPaint.strokeWidth = coreStrokePx
                        nc.drawPath(segmentPath, progressPaint)
                    }
                }
            }
        }
    }
}

/**
 * Pure square Radar / Laser target icon tile for the bottom dock:
 * - Perimeter border wraps clockwise in 12.5% steps (`signalStrength / 8`, 100% for Laser) in band color.
 * - Quick tap (<= 500 ms): Mute / unmute hardware radar detector.
 * - Press & hold (~750 ms with rising amber fill): Lockout current radar signal (non-Laser).
 */
@Composable
private fun BottomBogeyIconTile(
    bogey: RadarBogey,
    extraCount: Int,
    dockH: Dp,
    onMuteRd: () -> Unit,
    onLockoutRd: () -> Unit,
) {
    val accent = when {
        bogey.muted -> TextMuted
        bogey.band == RadarBand.LASER || bogey.band == RadarBand.KA || bogey.band == RadarBand.KA_POP -> AccentRed
        bogey.band == RadarBand.K || bogey.band == RadarBand.MRCD || bogey.band == RadarBand.MRCT -> AccentAmber
        else -> AccentCyan
    }
    val wrapFraction = TacticalRailFormatter.radarStrengthWrapFraction(bogey)
    val latestMute by rememberUpdatedState(onMuteRd)
    val latestLockout by rememberUpdatedState(onLockoutRd)
    val isLaser = bogey.band == RadarBand.LASER
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val holdProgress = remember(bogey.id) { Animatable(0f) }

    ProgressBorderIconTile(
        progress = wrapFraction,
        accentColor = accent,
        trackColor = accent.copy(alpha = 0.20f),
        backgroundColor = Color(0xEE111827),
        holdFillProgress = holdProgress.value,
        holdFillColor = if (isLaser) AccentRed else AccentAmber,
        sizeDp = dockH,
        modifier = Modifier.pointerInput(bogey.id, isLaser) {
            val holdLockoutMs = 750L
            val quickTapMaxMs = 500L
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                val downTimeMs = System.currentTimeMillis()
                val animJob = scope.launch {
                    holdProgress.snapTo(0f)
                    holdProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = holdLockoutMs.toInt(), easing = LinearEasing),
                    )
                }
                var releasedOrCancelled = false
                val upEvent = withTimeoutOrNull(holdLockoutMs) {
                    val ev = waitForUpOrCancellation()
                    releasedOrCancelled = true
                    ev
                }
                animJob.cancel()

                if (!releasedOrCancelled) {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (!isLaser) {
                        latestLockout()
                    } else {
                        latestMute()
                    }
                    waitForUpOrCancellation()
                } else if (upEvent != null) {
                    val elapsedMs = System.currentTimeMillis() - downTimeMs
                    if (elapsedMs <= quickTapMaxMs) {
                        latestMute()
                    }
                }
                scope.launch {
                    try {
                        holdProgress.snapTo(0f)
                    } catch (_: CancellationException) {
                    }
                }
            }
        },
    ) {
        val dirIcon = when (bogey.direction) {
            RadarDirection.FRONT -> Icons.Default.ArrowUpward
            RadarDirection.SIDE -> Icons.Default.SwapHoriz
            RadarDirection.REAR -> Icons.Default.ArrowDownward
            RadarDirection.UNKNOWN -> null
        }

        if (isLaser) {
            Icon(
                imageVector = Icons.Default.FlashOn,
                contentDescription = "Laser Alert",
                tint = accent,
                modifier = Modifier.size(26.dp),
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                if (dirIcon != null && bogey.direction == RadarDirection.FRONT) {
                    Icon(dirIcon, null, tint = accent, modifier = Modifier.size(11.dp))
                }
                Icon(
                    imageVector = Icons.Default.Radar,
                    contentDescription = "${bogey.band.name} Radar",
                    tint = accent,
                    modifier = Modifier.size(22.dp),
                )
                if (dirIcon != null && bogey.direction != RadarDirection.FRONT) {
                    Icon(dirIcon, null, tint = accent, modifier = Modifier.size(11.dp))
                }
            }
        }

        if (bogey.muted) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.VolumeOff,
                contentDescription = "Muted",
                tint = AccentAmber,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .size(11.dp),
            )
        } else if (extraCount > 0) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(AccentAmber),
            )
        }
    }
}

/**
 * Pure single-icon Threat / Report-Out badge for the bottom dock:
 * - Zero text and zero extra buttons.
 * - Clockwise percentage-increment perimeter wrap border grows toward 100% as you close in on the hazard.
 * - Quick tap (<= 500 ms): Confirm ("Still there" via WzSabre if votable) + Acknowledge.
 * - Press & hold (~750 ms with live rising crimson fill): Cancel / Discard ("Not there") until it vanishes.
 */
@Composable
private fun BottomThreatIconPill(
    threat: MapThreat,
    alertFilters: AlertFilterSettings,
    dockH: Dp,
    onAcknowledge: () -> Unit,
    onConfirm: (() -> Unit)? = null,
    onDiscard: (() -> Unit)? = null,
) {
    val accent = when (threat.kind) {
        ThreatKind.POLICE -> Color(0xFF3B82F6)
        ThreatKind.ACCIDENT -> AccentRed
        ThreatKind.CAMERA -> Color(0xFFA855F7)
        ThreatKind.ALPR -> AccentCyan
        ThreatKind.AIRCRAFT -> Color(0xFF38BDF8)
        else -> when (threat.severity) {
            ThreatSeverity.CRITICAL -> AccentRed
            ThreatSeverity.HIGH -> Color(0xFFF97316)
            ThreatSeverity.MEDIUM -> AccentYellow
            ThreatSeverity.ADVISORY -> AccentAmber
        }
    }
    val wrapFraction = TacticalRailFormatter.spatialProximityWrapFraction(threat, alertFilters)

    val latestAck by rememberUpdatedState(onAcknowledge)
    val latestConfirm by rememberUpdatedState(onConfirm)
    val latestDiscard by rememberUpdatedState(onDiscard)
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val holdProgress = remember(threat.id) { Animatable(0f) }

    ProgressBorderIconTile(
        progress = wrapFraction,
        accentColor = if (threat.muted) TextMuted else accent,
        trackColor = (if (threat.muted) PanelBorder else accent).copy(alpha = 0.22f),
        backgroundColor = Color(0xEA0D1422),
        holdFillProgress = holdProgress.value,
        holdFillColor = AccentRed,
        sizeDp = dockH,
        modifier = Modifier.pointerInput(threat.id) {
            val holdCancelMs = 750L
            val quickTapMaxMs = 500L
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                val downTimeMs = System.currentTimeMillis()
                val animJob = scope.launch {
                    holdProgress.snapTo(0f)
                    holdProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = holdCancelMs.toInt(), easing = LinearEasing),
                    )
                }
                var releasedOrCancelled = false
                val upEvent = withTimeoutOrNull(holdCancelMs) {
                    val ev = waitForUpOrCancellation()
                    releasedOrCancelled = true
                    ev
                }
                animJob.cancel()

                if (!releasedOrCancelled) {
                    // Finger stayed held continuously through full 750 ms -> reject / discard until gone
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    val discard = latestDiscard
                    if (discard != null) {
                        discard()
                    } else {
                        latestAck()
                    }
                    // Drain remaining pointer-up cleanly
                    waitForUpOrCancellation()
                } else if (upEvent != null) {
                    val elapsedMs = System.currentTimeMillis() - downTimeMs
                    if (elapsedMs <= quickTapMaxMs) {
                        // Quick tap -> accept / confirm ("Still there") + acknowledge
                        latestConfirm?.invoke()
                        latestAck()
                    }
                }
                scope.launch {
                    try {
                        holdProgress.snapTo(0f)
                    } catch (_: CancellationException) {
                    }
                }
            }
        },
    ) {
        Icon(
            imageVector = threatIconFor(threat.kind),
            contentDescription = threat.kind.name,
            tint = when {
                holdProgress.value > 0.35f -> AccentRed
                threat.muted -> TextMuted
                else -> accent
            },
            modifier = Modifier.size(26.dp),
        )
    }
}

/**
 * Lightweight on-demand telemetry status dialog opened by tapping the icon-only telemetry pill
 * in the bottom dock (keeps GPS Hz, Detector Voltage, Risk Score, WzSabre, and Thermal 1 tap away).
 */
@Composable
internal fun TelemetryStatusDialog(
    state: EngineState,
    detectorStatus: DetectorStatus,
    sabreState: SabrePluginState,
    thermalState: TboxThermalState,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val voltageStr = TacticalRailFormatter.formatCompactVoltage(detectorStatus)
    val detectorSummary = buildString {
        append(detectorStatus.displayName)
        append(" · ")
        append(detectorStatus.connectionState.name.lowercase(Locale.US).replaceFirstChar { it.uppercase() })
        if (voltageStr != null) append(" · $voltageStr")
    }
    val sabreSummary = when {
        sabreState.isConnected && sabreState.lastError == null ->
            "${sabreState.activePlugin?.displayName ?: "WzSabre"} · ${sabreState.liveAlertCount} live alerts"
        sabreState.lastError != null -> sabreState.lastError!!
        sabreState.isInstalled -> "WzSabre installed · awaiting handshake"
        else -> "Not installed"
    }
    val thermalSummary = if (thermalState.peakReportedTempC.isFinite()) {
        "${thermalState.peakReportedTempC.roundToInt()}°C · ${thermalState.tier.name}"
    } else {
        "Nominal"
    }
    val riskColor = when {
        state.riskScore >= 7.0 -> AccentRed
        state.riskScore >= 4.0 -> AccentAmber
        else -> AccentGreen
    }
    val thermalColor = when (thermalState.tier) {
        ThermalThrottleTier.NOMINAL -> AccentGreen
        ThermalThrottleTier.WARM -> AccentAmber
        ThermalThrottleTier.THROTTLED -> Color(0xFFF97316)
        ThermalThrottleTier.CRITICAL -> AccentRed
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Obsidian.Card,
            border = BorderStroke(1.2.dp, Obsidian.BorderHi),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "System Telemetry",
                        color = Obsidian.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Close, "Close", tint = Obsidian.TextSecondary, modifier = Modifier.size(18.dp))
                    }
                }
                HorizontalDivider(color = Obsidian.Border)

                TelemetryDetailRow(
                    label = "GPS",
                    value = formatGpsBadge(state),
                    valueColor = AccentCyan,
                )
                TelemetryDetailRow(
                    label = "Detector",
                    value = detectorSummary,
                    valueColor = if (detectorStatus.connectionState == DetectorConnectionState.CONNECTED) AccentCyan else Obsidian.TextSecondary,
                )
                TelemetryDetailRow(
                    label = "Risk",
                    value = "${TacticalRailFormatter.formatCompactRisk(state.riskScore)} · ${state.riskLabel}",
                    valueColor = riskColor,
                )
                TelemetryDetailRow(
                    label = "WzSabre",
                    value = sabreSummary,
                    valueColor = if (sabreState.isConnected && sabreState.lastError == null) AccentGreen else AccentAmber,
                )
                TelemetryDetailRow(
                    label = "Thermal",
                    value = thermalSummary,
                    valueColor = thermalColor,
                )
                state.currentStreetName?.takeIf { it.isNotBlank() }?.let { road ->
                    TelemetryDetailRow(
                        label = "Road",
                        value = road,
                        valueColor = Obsidian.TextPrimary,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = onOpenSettings, modifier = Modifier.weight(1f)) {
                        Text("Settings", color = AccentCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                        Text("Close", color = Obsidian.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun TelemetryDetailRow(
    label: String,
    value: String,
    valueColor: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = Obsidian.TextSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = value,
            color = valueColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )
    }
}

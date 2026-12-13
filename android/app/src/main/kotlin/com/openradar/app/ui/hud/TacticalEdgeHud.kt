package com.openradar.app.ui.hud

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.CarCrash
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Merge
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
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
import com.openradar.core.engine.ar.CommaLeadAssistState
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
import com.openradar.core.engine.settings.SpeedLimitPosition
import com.openradar.core.engine.settings.SpeedingEvaluator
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
    rallyEnabled: Boolean,
    sabreEnabled: Boolean,
    sabreState: SabrePluginState,
    voiceState: VoiceListenerState,
    compact: Boolean,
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

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 5.dp),
    ) {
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
        SmallMapButton(
            onClick = onToggleTheme,
            sizeDp = btnSize,
        ) {
            Icon(
                imageVector = if (state.darkTheme) Icons.Default.LightMode else Icons.Default.DarkMode,
                contentDescription = "Theme",
                tint = TextPrimary,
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
    val arrowBoxSize = if (dense) 42.dp else 48.dp
    val arrowIconSize = if (dense) 28.dp else 34.dp

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(13.dp),
        color = Color(0xEB071422),
        border = BorderStroke(1.5.dp, if (nav.offRoute) AccentAmber else AccentCyan),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Large, unmistakable primary Direction Control Arrow tile
            Box(
                modifier = Modifier
                    .size(arrowBoxSize)
                    .clip(RoundedCornerShape(10.dp))
                    .background((if (nav.offRoute) AccentAmber else AccentCyan).copy(alpha = 0.20f))
                    .border(
                        width = 1.4.dp,
                        color = (if (nav.offRoute) AccentAmber else AccentCyan).copy(alpha = 0.80f),
                        shape = RoundedCornerShape(10.dp),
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

            // Full-width, completely readable, untruncated navigation text + next-turn direction arrow
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = buildAnnotatedString {
                        withStyle(
                            SpanStyle(
                                color = if (nav.offRoute) AccentAmber else AccentCyan,
                                fontFamily = FontFamily.Monospace,
                                fontSize = if (dense) 16.sp else 18.sp,
                                fontWeight = FontWeight.Black,
                            ),
                        ) {
                            append(distText)
                        }
                        if (nav.offRoute) {
                            withStyle(
                                SpanStyle(
                                    color = AccentAmber,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                ),
                            ) {
                                append("  REROUTING")
                            }
                        }
                        if (fullPrimaryText.isNotBlank()) {
                            append("   ")
                            withStyle(
                                SpanStyle(
                                    color = TextPrimary,
                                    fontSize = if (dense) 13.5.sp else 15.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                            ) {
                                append(fullPrimaryText)
                            }
                        }
                    },
                    lineHeight = if (dense) 17.sp else 19.sp,
                    maxLines = 3,
                    softWrap = true,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            text = "$remTimeText$delaySuffix · $remDistText",
                            color = tripColor,
                            fontSize = if (dense) 11.sp else 12.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                        )
                        if (etaText.isNotBlank()) {
                            Icon(
                                imageVector = Icons.Default.Flag,
                                contentDescription = "ETA",
                                tint = TextMuted,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = etaText,
                                color = TextMuted,
                                fontSize = if (dense) 11.sp else 12.sp,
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
                                .weight(1f, fill = false)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0x99102036))
                                .border(0.8.dp, PanelBorder, RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = maneuverIconFor(next.maneuver),
                                contentDescription = nextLabel,
                                tint = AccentCyan,
                                modifier = Modifier.size(15.dp),
                            )
                            if (nextLabel.isNotBlank()) {
                                Text(
                                    text = nextLabel,
                                    color = TextPrimary.copy(alpha = 0.92f),
                                    fontSize = if (dense) 10.5.sp else 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    softWrap = true,
                                )
                            }
                        }
                    }
                }
            }

            IconButton(
                onClick = onCancel,
                modifier = Modifier.size(30.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "End Navigation",
                    tint = TextMuted,
                    modifier = Modifier.size(18.dp),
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

        // 5. Active Hardware Radar / Laser Bogey Readout (only when active)
        val primaryBogey = detectorStatus.activeBogeys.firstOrNull()
        if (primaryBogey != null) {
            BottomBogeyPill(
                bogey = primaryBogey,
                extraCount = (detectorStatus.activeBogeys.size - 1).coerceAtLeast(0),
                dockH = dockH,
                onMuteRd = onMuteDetector,
                onLockoutRd = onLockoutBogey,
            )
        }

        // 6. Active In-Path Threats / Reports (icon-only badges with type icon + severity dots + vote icons)
        spatialThreats.forEach { threat ->
            BottomThreatIconPill(
                threat = threat,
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

@Composable
private fun BottomBogeyPill(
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
    val dirIcon = when (bogey.direction) {
        RadarDirection.FRONT -> Icons.Default.ArrowUpward
        RadarDirection.SIDE -> Icons.Default.SwapHoriz
        RadarDirection.REAR -> Icons.Default.ArrowDownward
        RadarDirection.UNKNOWN -> Icons.Default.Radar
    }

    Surface(
        shape = RoundedCornerShape(11.dp),
        color = Color(0xEE111827),
        border = BorderStroke(1.5.dp, accent),
        modifier = Modifier.height(dockH),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = dirIcon,
                contentDescription = bogey.direction.name,
                tint = accent,
                modifier = Modifier.size(18.dp),
            )
            Column(
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = TacticalRailFormatter.formatCompactBogey(bogey),
                        color = accent,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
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
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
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
                                .width(8.dp)
                                .height(5.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(segColor),
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (bogey.muted) AccentAmber.copy(alpha = 0.22f) else Color(0x991E293B))
                    .border(0.8.dp, if (bogey.muted) AccentAmber else PanelBorder, RoundedCornerShape(7.dp))
                    .clickable(onClick = onMuteRd),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.VolumeOff,
                    contentDescription = "Mute Detector",
                    tint = if (bogey.muted) AccentAmber else TextPrimary,
                    modifier = Modifier.size(15.dp),
                )
            }
            if (bogey.band != RadarBand.LASER) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(if (bogey.lockedOut) AccentAmber.copy(alpha = 0.28f) else Color(0x991E293B))
                        .border(0.8.dp, AccentAmber.copy(alpha = 0.75f), RoundedCornerShape(7.dp))
                        .clickable(onClick = onLockoutRd),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.Lock,
                        contentDescription = "Lockout Signal",
                        tint = AccentAmber,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

/**
 * Pure single-icon Threat / Report-Out badge for the bottom dock:
 * - Zero text and zero extra vote buttons.
 * - Quick tap (< 500 ms): Confirm ("Still there" via WzSabre if votable) + Acknowledge.
 * - Press & hold (~750 ms with live rising crimson fill): Cancel / Discard ("Not there") until it vanishes.
 */
@Composable
private fun BottomThreatIconPill(
    threat: MapThreat,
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

    val latestAck by rememberUpdatedState(onAcknowledge)
    val latestConfirm by rememberUpdatedState(onConfirm)
    val latestDiscard by rememberUpdatedState(onDiscard)
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val holdProgress = remember(threat.id) { Animatable(0f) }

    val borderColor = if (holdProgress.value > 0.05f) {
        AccentRed
    } else if (threat.muted) {
        PanelBorder
    } else {
        accent.copy(alpha = 0.92f)
    }

    Surface(
        shape = RoundedCornerShape(11.dp),
        color = Color(0xEA0D1422),
        border = BorderStroke(if (holdProgress.value > 0.05f) 1.8.dp else 1.3.dp, borderColor),
        modifier = Modifier
            .size(dockH)
            .pointerInput(threat.id) {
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
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            // Visual rising crimson cancel fill while holding down
            if (holdProgress.value > 0.01f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .fillMaxHeight(holdProgress.value.coerceIn(0f, 1f))
                        .background(AccentRed.copy(alpha = 0.42f)),
                )
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    imageVector = threatIconFor(threat.kind),
                    contentDescription = threat.kind.name,
                    tint = when {
                        holdProgress.value > 0.35f -> AccentRed
                        threat.muted -> TextMuted
                        else -> accent
                    },
                    modifier = Modifier.size(23.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (i in 1..5) {
                        Box(
                            modifier = Modifier
                                .size(3.5.dp)
                                .clip(CircleShape)
                                .background(if (i <= threat.severityDots) accent else Color(0xFF1E293B)),
                        )
                    }
                }
            }
        }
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

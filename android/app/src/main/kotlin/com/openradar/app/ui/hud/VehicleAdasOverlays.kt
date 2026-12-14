package com.openradar.app.ui.hud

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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openradar.app.ui.obsidian.Obsidian
import com.openradar.core.engine.ar.CommaArParkingState
import com.openradar.core.engine.ar.CommaLeadAssistState
import java.util.Locale

/**
 * Root-level non-touch-blocking vehicle ADAS overlays driven by Comma AR Link v1 CAN telemetry:
 * 1. **Left / Right Blind-Spot (`LCA11`) & Lane Departure (`LKAS11` MFC) Edge Vignettes:**
 *    - Stage 1 (`ind == 1`, no blinker): steady peripheral Amber vertical edge glow
 *    - Stage 2 (`ind == 2` or turn-signal conflict): pulsing Crimson glow + directional warning pill
 *    - OEM MFC LDWS (when BSM clear): crisp thin Cyan/Amber lane-edge flash
 * 2. **Rear Cross-Traffic Alert (`RCTA`) & Rear Collision Warning (`RCW`) Top Banner**
 * 3. **Auto-Appearing Ultrasonic Parking Sensor (`PAS11`) Top-Down Car Overlay** (low-speed / Reverse only)
 */
@Composable
fun VehicleAdasHudOverlays(
    leadAssistState: CommaLeadAssistState,
    showBlindSpotIndicators: Boolean,
    showParkingOverlay: Boolean,
    leftInsetDp: Dp,
    rightInsetDp: Dp,
    modifier: Modifier = Modifier,
) {
    val hasLeftBsm = showBlindSpotIndicators && leadAssistState.bsmLeftLevel > 0
    val hasRightBsm = showBlindSpotIndicators && leadAssistState.bsmRightLevel > 0
    val leftCritical = hasLeftBsm && (leadAssistState.bsmLeftLevel >= 2 || leadAssistState.bsmLeftBlinkerConflict)
    val rightCritical = hasRightBsm && (leadAssistState.bsmRightLevel >= 2 || leadAssistState.bsmRightBlinkerConflict)
    val hasLeftLdws = showBlindSpotIndicators && !hasLeftBsm && leadAssistState.mfcLdwsLeft
    val hasRightLdws = showBlindSpotIndicators && !hasRightBsm && leadAssistState.mfcLdwsRight
    val hasRcta = showBlindSpotIndicators && (leadAssistState.bsmRctaLeft > 0 || leadAssistState.bsmRctaRight > 0)
    val hasRcw = showBlindSpotIndicators && leadAssistState.bsmRcwWarning > 0
    val hasBsmFault = showBlindSpotIndicators && leadAssistState.bsmFault
    val parking = leadAssistState.parking
    val showParking = showParkingOverlay && leadAssistState.showParkingOverlay && parking != null

    val anyVisual = hasLeftBsm || hasRightBsm || hasLeftLdws || hasRightLdws || hasRcta || hasRcw || hasBsmFault || showParking
    if (!anyVisual) return

    // Only run infinite pulse animation when an urgent/close state actually needs flashing
    val needsPulse = leftCritical || rightCritical || hasRcta || hasRcw || (showParking && (parking?.maxZoneLevel ?: 0) >= 3)
    val pulseAlpha: Float = if (needsPulse) {
        val transition = rememberInfiniteTransition(label = "VehicleAdasPulse")
        val anim by transition.animateFloat(
            initialValue = 0.42f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 360, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "VehicleAdasPulseAlpha",
        )
        anim
    } else {
        0.85f
    }

    Box(modifier = modifier.fillMaxSize()) {
        // 1. Peripheral Left & Right Screen-Edge Vignette Canvas (never intercepts touch!)
        if (hasLeftBsm || hasRightBsm || hasLeftLdws || hasRightLdws) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (hasLeftBsm) {
                    val baseColor = if (leftCritical) Obsidian.Crimson else Obsidian.Amber
                    val alpha = if (leftCritical) 0.78f * pulseAlpha else 0.56f
                    val glowWidth = if (leftCritical) 52.dp.toPx() else 34.dp.toPx()
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(baseColor.copy(alpha = alpha), Color.Transparent),
                            startX = 0f,
                            endX = glowWidth,
                        ),
                        topLeft = Offset.Zero,
                        size = Size(glowWidth, size.height),
                    )
                    // Solid inner edge bar for unmistakable peripheral pickup
                    drawRect(
                        color = baseColor.copy(alpha = if (leftCritical) pulseAlpha else 0.92f),
                        topLeft = Offset.Zero,
                        size = Size(if (leftCritical) 6.dp.toPx() else 4.dp.toPx(), size.height),
                    )
                } else if (hasLeftLdws) {
                    val glowWidth = 22.dp.toPx()
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Obsidian.Cyan.copy(alpha = 0.48f), Color.Transparent),
                            startX = 0f,
                            endX = glowWidth,
                        ),
                        topLeft = Offset.Zero,
                        size = Size(glowWidth, size.height),
                    )
                    drawRect(
                        color = Obsidian.Cyan.copy(alpha = 0.85f),
                        topLeft = Offset.Zero,
                        size = Size(3.dp.toPx(), size.height),
                    )
                }

                if (hasRightBsm) {
                    val baseColor = if (rightCritical) Obsidian.Crimson else Obsidian.Amber
                    val alpha = if (rightCritical) 0.78f * pulseAlpha else 0.56f
                    val glowWidth = if (rightCritical) 52.dp.toPx() else 34.dp.toPx()
                    val startX = (size.width - glowWidth).coerceAtLeast(0f)
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, baseColor.copy(alpha = alpha)),
                            startX = startX,
                            endX = size.width,
                        ),
                        topLeft = Offset(startX, 0f),
                        size = Size(glowWidth, size.height),
                    )
                    val barW = if (rightCritical) 6.dp.toPx() else 4.dp.toPx()
                    drawRect(
                        color = baseColor.copy(alpha = if (rightCritical) pulseAlpha else 0.92f),
                        topLeft = Offset((size.width - barW).coerceAtLeast(0f), 0f),
                        size = Size(barW, size.height),
                    )
                } else if (hasRightLdws) {
                    val glowWidth = 22.dp.toPx()
                    val startX = (size.width - glowWidth).coerceAtLeast(0f)
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, Obsidian.Cyan.copy(alpha = 0.48f)),
                            startX = startX,
                            endX = size.width,
                        ),
                        topLeft = Offset(startX, 0f),
                        size = Size(glowWidth, size.height),
                    )
                    val barW = 3.dp.toPx()
                    drawRect(
                        color = Obsidian.Cyan.copy(alpha = 0.85f),
                        topLeft = Offset((size.width - barW).coerceAtLeast(0f), 0f),
                        size = Size(barW, size.height),
                    )
                }
            }
        }

        // 2. Stage-2 Critical Blind-Spot Directional Pills (only shown on Stage 2 / Blinker Conflict)
        if (leftCritical) {
            BsmCriticalSidePill(
                label = "◄ BLIND SPOT",
                pulseAlpha = pulseAlpha,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = leftInsetDp + 8.dp),
            )
        }
        if (rightCritical) {
            BsmCriticalSidePill(
                label = "BLIND SPOT ►",
                pulseAlpha = pulseAlpha,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = rightInsetDp + 8.dp),
            )
        }

        // 3. Top RCTA / RCW / BSM-Blinded Tactical Banner
        if (hasRcta || hasRcw || hasBsmFault) {
            val (bannerText, accentColor) = when {
                leadAssistState.bsmRctaLeft > 0 && leadAssistState.bsmRctaRight > 0 ->
                    "◄ CROSS TRAFFIC BOTH ►" to Obsidian.Crimson
                leadAssistState.bsmRctaLeft > 0 ->
                    "◄ CROSS TRAFFIC LEFT" to Obsidian.Crimson
                leadAssistState.bsmRctaRight > 0 ->
                    "CROSS TRAFFIC RIGHT ►" to Obsidian.Crimson
                leadAssistState.bsmRcwWarning >= 2 ->
                    "REAR COLLISION WARNING" to Obsidian.Crimson
                leadAssistState.bsmRcwWarning == 1 ->
                    "FAST APPROACH REAR" to Obsidian.Amber
                else ->
                    "BSM RADAR OBSTRUCTED" to Obsidian.Amber
            }
            val bannerAlpha = if (accentColor == Obsidian.Crimson) (0.70f + 0.30f * pulseAlpha) else 0.94f
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color(0xEE18080A),
                border = BorderStroke(1.6.dp, accentColor.copy(alpha = bannerAlpha)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 42.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = null,
                        tint = accentColor.copy(alpha = bannerAlpha),
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = bannerText,
                        color = Obsidian.TextPrimary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.7.sp,
                        maxLines = 1,
                    )
                }
            }
        }

        // 4. Auto-Appearing Low-Speed Ultrasonic Parking Sensor (PAS11) Overlay
        AnimatedVisibility(
            visible = showParking,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = rightInsetDp + 8.dp),
        ) {
            if (parking != null) {
                ParkingSensorCard(
                    parking = parking,
                    gear = leadAssistState.gear,
                    pulseAlpha = pulseAlpha,
                )
            }
        }
    }
}

@Composable
private fun BsmCriticalSidePill(
    label: String,
    pulseAlpha: Float,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Color(0xEE22070B),
        border = BorderStroke(1.5.dp, Obsidian.Crimson.copy(alpha = pulseAlpha)),
        modifier = modifier,
    ) {
        Text(
            text = label,
            color = Color(0xFFFFD6DC),
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace,
            letterSpacing = 0.6.sp,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun ParkingSensorCard(
    parking: CommaArParkingState,
    gear: String,
    pulseAlpha: Float,
    modifier: Modifier = Modifier,
) {
    val gearBadge = when (gear.trim().lowercase(Locale.US)) {
        "reverse" -> "R" to Obsidian.Crimson
        "drive" -> "D" to Obsidian.Emerald
        "sport" -> "S" to Obsidian.Orange
        "neutral" -> "N" to Obsidian.Amber
        "park" -> "P" to Obsidian.Cyan
        else -> "PAS" to Obsidian.Cyan
    }
    val borderAccent = when (parking.maxZoneLevel) {
        3 -> Obsidian.Crimson.copy(alpha = pulseAlpha)
        2 -> Obsidian.Amber.copy(alpha = 0.90f)
        1 -> Obsidian.Emerald.copy(alpha = 0.85f)
        else -> Obsidian.BorderHi
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xEC090D14),
        border = BorderStroke(1.4.dp, borderAccent),
        modifier = modifier.width(114.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Compact Header: Gear badge + PAS + optional AVM/Fault dot
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(gearBadge.second.copy(alpha = 0.22f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = gearBadge.first,
                            color = gearBadge.second,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Text(
                        text = "PAS",
                        color = Obsidian.TextSecondary,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    if (parking.avmActive) {
                        Text(
                            text = "360",
                            color = Obsidian.Cyan,
                            fontSize = 8.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    if (parking.hasSensorFault) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(Obsidian.Amber),
                        )
                    }
                }
            }

            // Top-Down Car Silhouette + 6 Ultrasonic Proximity Arcs (FL/FC/FR + RL/RC/RR)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(132.dp),
            ) {
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f
                val carW = size.width * 0.36f
                val carH = size.height * 0.44f
                val carLeft = cx - carW * 0.5f
                val carTop = cy - carH * 0.5f

                // Front ultrasonic arcs (FL, FC, FR) — centered near front axle/bumper
                if (parking.hasFrontSensors) {
                    val frontOrigin = Offset(cx, carTop + carH * 0.16f)
                    val baseR = carW * 0.55f
                    drawUltrasonicSector(frontOrigin, baseR, startDeg = 205f, sweepDeg = 40f, rawLevel = parking.fl, pulseAlpha = pulseAlpha)
                    drawUltrasonicSector(frontOrigin, baseR, startDeg = 250f, sweepDeg = 40f, rawLevel = parking.fc, pulseAlpha = pulseAlpha)
                    drawUltrasonicSector(frontOrigin, baseR, startDeg = 295f, sweepDeg = 40f, rawLevel = parking.fr, pulseAlpha = pulseAlpha)
                }

                // Rear ultrasonic arcs (RL, RC, RR) — centered near rear axle/bumper
                val rearOrigin = Offset(cx, carTop + carH * 0.84f)
                val baseR = carW * 0.55f
                drawUltrasonicSector(rearOrigin, baseR, startDeg = 115f, sweepDeg = 40f, rawLevel = parking.rl, pulseAlpha = pulseAlpha)
                drawUltrasonicSector(rearOrigin, baseR, startDeg = 70f, sweepDeg = 40f, rawLevel = parking.rc, pulseAlpha = pulseAlpha)
                drawUltrasonicSector(rearOrigin, baseR, startDeg = 25f, sweepDeg = 40f, rawLevel = parking.rr, pulseAlpha = pulseAlpha)

                // Sleek top-down vehicle body
                drawRoundRect(
                    color = Color(0xFF1A2332),
                    topLeft = Offset(carLeft, carTop),
                    size = Size(carW, carH),
                    cornerRadius = CornerRadius(carW * 0.34f, carW * 0.34f),
                )
                drawRoundRect(
                    color = Obsidian.TextSecondary.copy(alpha = 0.65f),
                    topLeft = Offset(carLeft, carTop),
                    size = Size(carW, carH),
                    cornerRadius = CornerRadius(carW * 0.34f, carW * 0.34f),
                    style = Stroke(width = 1.4.dp.toPx()),
                )

                // Windshield & rear fastback glass
                val wsPath = Path().apply {
                    moveTo(carLeft + carW * 0.20f, carTop + carH * 0.24f)
                    lineTo(carLeft + carW * 0.80f, carTop + carH * 0.24f)
                    lineTo(carLeft + carW * 0.74f, carTop + carH * 0.40f)
                    lineTo(carLeft + carW * 0.26f, carTop + carH * 0.40f)
                    close()
                }
                drawPath(wsPath, color = Obsidian.Cyan.copy(alpha = 0.35f))

                val rwPath = Path().apply {
                    moveTo(carLeft + carW * 0.24f, carTop + carH * 0.66f)
                    lineTo(carLeft + carW * 0.76f, carTop + carH * 0.66f)
                    lineTo(carLeft + carW * 0.70f, carTop + carH * 0.82f)
                    lineTo(carLeft + carW * 0.30f, carTop + carH * 0.82f)
                    close()
                }
                drawPath(rwPath, color = Obsidian.Cyan.copy(alpha = 0.24f))
            }

            // Compact Footer: Active ultrasonic status / tone cadence
            val statusTxt = when (parking.maxZoneLevel) {
                3 -> "STOP · CLOSE"
                2 -> "CAUTION"
                1 -> "OBJECT NEAR"
                else -> if (parking.hasSensorFault) "SENSOR FAULT" else "CLEAR"
            }
            val statusColor = when (parking.maxZoneLevel) {
                3 -> Obsidian.Crimson
                2 -> Obsidian.Amber
                1 -> Obsidian.Emerald
                else -> if (parking.hasSensorFault) Obsidian.Amber else Obsidian.TextMuted
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Sensors,
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(11.dp),
                )
                Text(
                    text = statusTxt,
                    color = statusColor,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Draws 3 stepped concentric ultrasonic proximity arcs for one PAS11 zone (`FL/FC/FR/RL/RC/RR`):
 * - `rawLevel == 0`: faint dark standby guide arcs
 * - `rawLevel == 1`: outer arc lit Emerald (far)
 * - `rawLevel == 2`: outer + middle arcs lit Amber (mid)
 * - `rawLevel == 3`: all 3 arcs lit pulsing Crimson (close/stop)
 * - `rawLevel == 7`: dashed gray fault arc
 */
private fun DrawScope.drawUltrasonicSector(
    origin: Offset,
    baseRadiusPx: Float,
    startDeg: Float,
    sweepDeg: Float,
    rawLevel: Int,
    pulseAlpha: Float,
) {
    val ringStep = 7.dp.toPx()
    val strokePx = 3.6.dp.toPx()

    if (rawLevel == 7) {
        val r = baseRadiusPx + ringStep
        drawArc(
            color = Obsidian.TextMuted.copy(alpha = 0.65f),
            startAngle = startDeg,
            sweepAngle = sweepDeg,
            useCenter = false,
            topLeft = Offset(origin.x - r, origin.y - r),
            size = Size(r * 2f, r * 2f),
            style = Stroke(
                width = 2.dp.toPx(),
                cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)),
            ),
        )
        return
    }

    // Ring 0 = inner (closest, level 3), Ring 1 = mid (level 2), Ring 2 = outer (far, level 1)
    for (ring in 0..2) {
        val r = baseRadiusPx + ring * ringStep
        val activeForLevel = when (rawLevel) {
            3 -> true // all 3 rings lit
            2 -> ring >= 1 // mid + outer lit
            1 -> ring == 2 // outer lit
            else -> false
        }
        val color = when {
            !activeForLevel -> Color(0xFF283344).copy(alpha = 0.45f)
            rawLevel == 3 -> Obsidian.Crimson.copy(alpha = pulseAlpha)
            rawLevel == 2 -> Obsidian.Amber.copy(alpha = 0.92f)
            else -> Obsidian.Emerald.copy(alpha = 0.88f)
        }
        drawArc(
            color = color,
            startAngle = startDeg,
            sweepAngle = sweepDeg,
            useCenter = false,
            topLeft = Offset(origin.x - r, origin.y - r),
            size = Size(r * 2f, r * 2f),
            style = Stroke(width = if (activeForLevel) strokePx else 2.2.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

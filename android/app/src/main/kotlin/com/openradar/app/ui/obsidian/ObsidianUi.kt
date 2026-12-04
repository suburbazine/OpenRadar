package com.openradar.app.ui.obsidian

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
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
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Motorsport Obsidian Design System — visual parity with Module Master V2.
 * High-contrast dark cockpit surfaces, tinted category icon badges, monospace telemetry tiles,
 * collapsible accent cards, and viewport-anchored scrolling.
 */
object Obsidian {
    val Bg = Color(0xFF070B12)
    val Sidebar = Color(0xFF0A101B)
    val Card = Color(0xFF0E1522)
    val Tile = Color(0xFF141E30)
    val Elevated = Color(0xFF19253A)
    val Border = Color(0xFF1E2D45)
    val BorderHi = Color(0xFF2B4266)

    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)

    val Cyan = Color(0xFF38BDF8)
    val Blue = Color(0xFF3B82F6)
    val Emerald = Color(0xFF34D399)
    val Amber = Color(0xFFF59E0B)
    val Yellow = Color(0xFFFACC15)
    val Orange = Color(0xFFF97316)
    val Crimson = Color(0xFFEF4444)
    val Violet = Color(0xFFA78BFA)
    val Teal = Color(0xFF2DD4BF)
    val Rose = Color(0xFFFB7185)
}

@Composable
fun ObsidianSectionCard(
    modifier: Modifier = Modifier,
    borderColor: Color = Obsidian.Border,
    accentBarColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = Obsidian.Card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (accentBarColor != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(accentBarColor.copy(alpha = 0.65f)),
                )
            }
            content()
        }
    }
}

@Composable
fun ObsidianCollapsibleCard(
    title: String,
    subtitle: String? = null,
    accent: Color = Obsidian.Cyan,
    initiallyExpanded: Boolean = true,
    badge: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable(title) { mutableStateOf(initiallyExpanded) }
    Surface(
        color = Obsidian.Card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, if (expanded) accent.copy(alpha = 0.42f) else Obsidian.Border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(22.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(accent),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = Obsidian.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            fontSize = 11.sp,
                            color = Obsidian.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (badge != null) badge()
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    tint = if (expanded) accent else Obsidian.TextSecondary,
                    modifier = Modifier.size(20.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = content,
                )
            }
        }
    }
}

@Composable
fun ObsidianHeroStrip(
    title: String,
    subtitle: String,
    accent: Color,
    trailing: (@Composable () -> Unit)? = null,
    bottomContent: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Surface(
        color = Obsidian.Card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.42f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height(28.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(accent),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = Obsidian.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (trailing != null) trailing()
            }
            if (bottomContent != null) bottomContent()
        }
    }
}

@Composable
fun ObsidianMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = Obsidian.TextPrimary,
    secondary: String? = null,
) {
    Surface(
        color = Obsidian.Tile,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Obsidian.Border),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label.uppercase(),
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.4.sp,
                color = Obsidian.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                color = valueColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!secondary.isNullOrBlank()) {
                Text(
                    text = secondary,
                    fontSize = 10.sp,
                    color = Obsidian.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun ObsidianStatusPill(
    label: String,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    Surface(
        color = color.copy(alpha = 0.14f),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, color.copy(alpha = 0.52f)),
        modifier = if (onClick != null) modifier.clickable(onClick = onClick) else modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Text(
                text = label,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
                color = color,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
fun ObsidianDrawerSectionLabel(text: String) {
    Text(
        text = text.uppercase(),
        fontSize = 10.sp,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = 0.8.sp,
        color = Obsidian.TextMuted,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 3.dp),
    )
}

@Composable
fun ObsidianDrawerNavRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    accent: Color,
    selected: Boolean,
    badge: String? = null,
    onClick: () -> Unit,
) {
    Surface(
        color = if (selected) accent.copy(alpha = 0.16f) else Color.Transparent,
        shape = RoundedCornerShape(10.dp),
        border = if (selected) BorderStroke(1.dp, accent.copy(alpha = 0.45f)) else null,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(accent.copy(alpha = if (selected) 0.25f else 0.13f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(16.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    color = if (selected) Color.White else Obsidian.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    fontSize = 10.sp,
                    color = if (selected) Obsidian.TextSecondary else Obsidian.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (badge != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .background(accent.copy(alpha = 0.2f))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = badge,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = accent,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
fun ObsidianToggleRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    accent: Color = Obsidian.Cyan,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, color = Obsidian.TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, color = Obsidian.TextSecondary, fontSize = 10.5.sp)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF06131F),
                checkedTrackColor = accent,
                uncheckedThumbColor = Obsidian.TextSecondary,
                uncheckedTrackColor = Obsidian.Elevated,
                uncheckedBorderColor = Obsidian.BorderHi,
            ),
        )
    }
}

@Composable
fun ObsidianSliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    accent: Color = Obsidian.Cyan,
    subtitle: String? = null,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, color = Obsidian.TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, color = Obsidian.TextSecondary, fontSize = 10.5.sp)
                }
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Obsidian.Tile)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = valueLabel,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = accent,
                )
            }
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            steps = steps,
            colors = SliderDefaults.colors(
                thumbColor = accent,
                activeTrackColor = accent,
                inactiveTrackColor = Obsidian.Elevated,
            ),
            modifier = Modifier.height(32.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> ObsidianChipSelector(
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    accent: Color = Obsidian.Cyan,
    onSelect: (T) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label.uppercase(),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.5.sp,
            color = Obsidian.TextSecondary,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { (value, title) ->
                val isSelected = value == selected
                FilterChip(
                    selected = isSelected,
                    onClick = { onSelect(value) },
                    label = {
                        Text(
                            text = title,
                            fontSize = 11.5.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = accent.copy(alpha = 0.22f),
                        selectedLabelColor = accent,
                        containerColor = Obsidian.Tile,
                        labelColor = Obsidian.TextSecondary,
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = isSelected,
                        borderColor = Obsidian.Border,
                        selectedBorderColor = accent.copy(alpha = 0.65f),
                    ),
                )
            }
        }
    }
}

private class ScrollAnchorTracker {
    var viewportHeightPx: Int = 0
    var prevTops: IntArray = IntArray(0)
    var prevHeights: IntArray = IntArray(0)
    var targetScroll: Int = 0
    var hasPendingTarget: Boolean = false
}

/**
 * Viewport-anchored scroll column ported from Module Master so live telemetry updates
 * inside Settings never jump the user's scroll position.
 */
@Composable
fun AnchoredVerticalScrollColumn(
    modifier: Modifier = Modifier,
    spacing: Dp = 8.dp,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val tracker = remember(scrollState) { ScrollAnchorTracker() }

    LaunchedEffect(scrollState.isScrollInProgress) {
        if (scrollState.isScrollInProgress) focusManager.clearFocus()
    }

    Layout(
        content = content,
        modifier = modifier
            .layout { measurable, constraints ->
                if (constraints.hasBoundedHeight) tracker.viewportHeightPx = constraints.maxHeight
                val p = measurable.measure(constraints)
                layout(p.width, p.height) { p.placeRelative(0, 0) }
            }
            .verticalScroll(scrollState),
    ) { measurables, constraints ->
        val spacingPx = spacing.roundToPx()
        val startPadPx = contentPadding.calculateStartPadding(layoutDirection).roundToPx()
        val endPadPx = contentPadding.calculateEndPadding(layoutDirection).roundToPx()
        val topPadPx = contentPadding.calculateTopPadding().roundToPx()
        val bottomPadPx = contentPadding.calculateBottomPadding().roundToPx()
        val horizPadPx = startPadPx + endPadPx

        val innerMaxWidth = if (constraints.hasBoundedWidth) {
            (constraints.maxWidth - horizPadPx).coerceAtLeast(0)
        } else constraints.maxWidth
        val innerMinWidth = (constraints.minWidth - horizPadPx).coerceIn(0, innerMaxWidth)
        val childConstraints = Constraints(innerMinWidth, innerMaxWidth, 0, Constraints.Infinity)

        val count = measurables.size
        val placeables = ArrayList<Placeable>(count)
        val currTops = IntArray(count)
        val currHeights = IntArray(count)

        var y = topPadPx
        for (i in 0 until count) {
            val p = measurables[i].measure(childConstraints)
            placeables.add(p)
            currTops[i] = y
            currHeights[i] = p.height
            y += p.height
            if (i < count - 1) y += spacingPx
        }
        y += bottomPadPx
        val totalHeight = y.coerceAtLeast(constraints.minHeight)
        val viewportH = tracker.viewportHeightPx
        val newMaxScroll = if (viewportH > 0) (totalHeight - viewportH).coerceAtLeast(0) else Int.MAX_VALUE

        val currentScroll = scrollState.value
        val prevTops = tracker.prevTops
        val prevHeights = tracker.prevHeights

        if (prevHeights.isNotEmpty() && count > 0 && !scrollState.isScrollInProgress && currentScroll > 0) {
            val baseScroll = if (tracker.hasPendingTarget) tracker.targetScroll else currentScroll
            var prevAnchorIdx = -1
            for (i in prevHeights.indices) {
                if (prevTops[i] + (prevHeights[i] / 2) > baseScroll) {
                    prevAnchorIdx = i
                    break
                }
            }
            if (prevAnchorIdx == -1) prevAnchorIdx = prevHeights.size - 1

            val deltaY = if (prevHeights.size == count) {
                val changed = (0 until count).any { currHeights[it] != prevHeights[it] }
                if (changed) currTops[prevAnchorIdx] - prevTops[prevAnchorIdx] else 0
            } else {
                val tailOffset = (prevHeights.size - 1) - prevAnchorIdx
                val currAnchorIdx = (count - 1) - tailOffset
                if (currAnchorIdx in 0 until count && currHeights[currAnchorIdx] == prevHeights[prevAnchorIdx]) {
                    currTops[currAnchorIdx] - prevTops[prevAnchorIdx]
                } else 0
            }
            if (deltaY != 0) {
                tracker.targetScroll = (baseScroll + deltaY).coerceIn(0, newMaxScroll)
                tracker.hasPendingTarget = true
            }
        }

        tracker.prevTops = currTops
        tracker.prevHeights = currHeights

        val layoutWidth = if (constraints.hasBoundedWidth) constraints.maxWidth
        else ((placeables.maxOfOrNull { it.width } ?: 0) + horizPadPx).coerceAtLeast(constraints.minWidth)

        layout(layoutWidth, totalHeight) {
            val usedScroll = scrollState.value
            val shiftY = if (tracker.hasPendingTarget && !scrollState.isScrollInProgress) {
                val clamped = tracker.targetScroll.coerceIn(0, newMaxScroll)
                val diff = clamped - usedScroll
                if (diff != 0) scrollState.dispatchRawDelta(diff.toFloat())
                if (scrollState.value == clamped) tracker.hasPendingTarget = false
                -diff
            } else {
                tracker.hasPendingTarget = false
                0
            }
            for (i in 0 until count) {
                placeables[i].placeRelative(startPadPx, currTops[i] + shiftY)
            }
        }
    }
}

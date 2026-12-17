package com.openradar.app.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openradar.app.engine.RadarEngineController
import com.openradar.app.ui.obsidian.Obsidian
import com.openradar.app.ui.obsidian.ObsidianChipSelector
import com.openradar.app.ui.obsidian.ObsidianCollapsibleCard
import com.openradar.app.ui.obsidian.ObsidianSectionCard
import com.openradar.app.ui.obsidian.ObsidianStatusPill
import com.openradar.app.ui.obsidian.ObsidianToggleRow
import com.openradar.core.radar.DetectorConnectionState
import com.openradar.core.radar.UnidenHardwareSettingsState
import com.openradar.core.radar.UnidenSettingCategory
import com.openradar.core.radar.UnidenSettingDef
import com.openradar.core.radar.UnidenSettingIdx
import com.openradar.core.radar.UnidenSettingKind
import com.openradar.core.radar.UnidenSettingsCodec
import com.openradar.core.radar.UnidenSettingsSchema
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Complete Uniden R8 / R8w / R4 / R4w / R9 hardware control studio with full R/Tach BLE parity.
 * Dynamically shows only the settings reported as supported (non-0xFF) by the connected detector.
 */
@Composable
fun UnidenHardwareSettingsPanel(
    controller: RadarEngineController,
    connectionState: DetectorConnectionState,
    hw: UnidenHardwareSettingsState,
) {
    val isConnected = connectionState == DetectorConnectionState.CONNECTED
    val metric = hw.isMetricUnits()
    val isR4 = hw.isR4Family()

    ObsidianSectionCard(accentBarColor = Obsidian.Cyan) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Uniden Hardware Control (R/Tach BLE Parity)",
                    color = Obsidian.TextPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = when {
                        !isConnected -> "Connect Uniden R8/R4/R9 BLE to read & program hardware settings live"
                        !hw.loaded -> "Connected — reading Settings 1 characteristic..."
                        else -> buildString {
                            append("${hw.valuesByWriteIndex.size} live controls")
                            if (hw.softwareTag.isNotBlank()) append(" · ${hw.softwareTag.take(24)}")
                            else if (hw.rawBytesLength > 0) append(" · ${hw.rawBytesLength}B")
                        }
                    },
                    color = Obsidian.TextSecondary,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                ObsidianStatusPill(
                    label = when {
                        !isConnected -> "OFFLINE"
                        hw.loaded -> "SYNCED"
                        else -> "READING"
                    },
                    color = when {
                        !isConnected -> Obsidian.TextSecondary
                        hw.loaded -> Obsidian.Emerald
                        else -> Obsidian.Amber
                    },
                )
                OutlinedButton(
                    onClick = controller::refreshDetectorHardwareSettings,
                    enabled = isConnected,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp),
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh settings", tint = Obsidian.Cyan, modifier = Modifier.size(15.dp))
                }
            }
        }

        if (hw.lastCommandAck != null) {
            Text(
                text = "Last BLE ACK: ${hw.lastCommandAck}",
                color = Obsidian.TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
        }

        if (isConnected && hw.loaded) {
            HorizontalDivider(color = Obsidian.Border)

            // Quick Controls Strip (most-used live hardware toggles right up top)
            hw.valueOf(UnidenSettingIdx.CITY_MODE)?.let { cityVal ->
                val def = UnidenSettingsSchema.BY_WRITE_INDEX[UnidenSettingIdx.CITY_MODE]!!
                ObsidianChipSelector(
                    label = "Hardware Mode",
                    options = UnidenSettingsCodec.optionsFor(def, metric, isR4),
                    selected = cityVal,
                    accent = Obsidian.Cyan,
                ) { v -> controller.writeDetectorHardwareSetting(UnidenSettingIdx.CITY_MODE, v) }
            }

            hw.valueOf(UnidenSettingIdx.MASTER_VOLUME)?.let { volVal ->
                val def = UnidenSettingsSchema.BY_WRITE_INDEX[UnidenSettingIdx.MASTER_VOLUME]!!
                UnidenStepperRow(
                    def = def,
                    currentValue = volVal,
                    metric = metric,
                    isR4 = isR4,
                    accent = Obsidian.Cyan,
                    onWrite = { v -> controller.writeDetectorHardwareSetting(def.writeIndex, v) },
                )
            }

            hw.valueOf(UnidenSettingIdx.DIM_LEVEL)?.let { dimVal ->
                val def = UnidenSettingsSchema.BY_WRITE_INDEX[UnidenSettingIdx.DIM_LEVEL]!!
                ObsidianChipSelector(
                    label = "Display Brightness / Dark",
                    options = UnidenSettingsCodec.optionsFor(def, metric, isR4),
                    selected = dimVal,
                    accent = Obsidian.Violet,
                ) { v -> controller.writeDetectorHardwareSetting(UnidenSettingIdx.DIM_LEVEL, v) }
            }

            hw.valueOf(UnidenSettingIdx.TSF)?.let { tsfVal ->
                ObsidianToggleRow(
                    title = "Hardware TSF (Traffic Sensor Filter)",
                    subtitle = "Uniden built-in K-band traffic-sensor rejection",
                    checked = tsfVal != 0,
                    accent = Obsidian.Cyan,
                ) { on -> controller.writeDetectorHardwareSetting(UnidenSettingIdx.TSF, if (on) 1 else 0) }
            }

            val legacyAutoMute = hw.valueOf(UnidenSettingIdx.AUTO_MUTE)
            if (legacyAutoMute != null) {
                ObsidianToggleRow(
                    title = "Hardware Auto-Mute",
                    subtitle = "Uniden automatic volume reduction after 3 s",
                    checked = legacyAutoMute != 0,
                    accent = Obsidian.Amber,
                ) { on -> controller.writeDetectorHardwareSetting(UnidenSettingIdx.AUTO_MUTE, if (on) 1 else 0) }
            } else {
                hw.valueOf(UnidenSettingIdx.AUTO_MUTE_ALERT_LEVEL)?.let { levelVal ->
                    val def = UnidenSettingsSchema.BY_WRITE_INDEX[UnidenSettingIdx.AUTO_MUTE_ALERT_LEVEL]!!
                    UnidenStepperRow(
                        def = def,
                        currentValue = levelVal,
                        metric = metric,
                        isR4 = isR4,
                        accent = Obsidian.Amber,
                        onWrite = { v -> controller.writeDetectorHardwareSetting(def.writeIndex, v) },
                    )
                }
            }

            hw.valueOf(UnidenSettingIdx.AUTO_MUTE_VOL)?.let { amVolVal ->
                val def = UnidenSettingsSchema.BY_WRITE_INDEX[UnidenSettingIdx.AUTO_MUTE_VOL]!!
                UnidenStepperRow(
                    def = def,
                    currentValue = amVolVal,
                    metric = metric,
                    isR4 = isR4,
                    accent = Obsidian.Amber,
                    onWrite = { v -> controller.writeDetectorHardwareSetting(def.writeIndex, v) },
                )
            }

            hw.valueOf(UnidenSettingIdx.REAR_K_MUTE)?.let { rkVal ->
                ObsidianToggleRow(
                    title = "Hardware Rear K Mute",
                    subtitle = "Mutes K-band alerts arriving from rear horn on R8",
                    checked = rkVal != 0,
                    accent = Obsidian.Amber,
                ) { on -> controller.writeDetectorHardwareSetting(UnidenSettingIdx.REAR_K_MUTE, if (on) 1 else 0) }
            }
        }
    }

    if (!isConnected || !hw.loaded) return

    // All 9 R/Tach categories — dynamically populated with only available (non-0xFF) controls
    UnidenSettingCategory.entries.forEach { category ->
        val defsInCat = UnidenSettingsSchema.byCategory(category)
        val availableDefs = defsInCat.filter { def ->
            def.kind == UnidenSettingKind.ACTION_DANGER || hw.isAvailable(def.writeIndex)
        }
        if (availableDefs.isEmpty()) return@forEach

        val catAccent = when (category) {
            UnidenSettingCategory.MODE_SENSITIVITY -> Obsidian.Crimson
            UnidenSettingCategory.BANDS_SCAN -> Obsidian.Orange
            UnidenSettingCategory.FILTERS_BLOCKS -> Obsidian.Cyan
            UnidenSettingCategory.AUDIO_MUTING -> Obsidian.Amber
            UnidenSettingCategory.DISPLAY_COLORS -> Obsidian.Violet
            UnidenSettingCategory.GPS_CAMERAS -> Obsidian.Emerald
            UnidenSettingCategory.TONES_VOICE -> Obsidian.Cyan
            UnidenSettingCategory.LASER_TP -> Obsidian.Crimson
            UnidenSettingCategory.SYSTEM_MAINT -> Obsidian.TextSecondary
        }

        val shownCount = if (category == UnidenSettingCategory.FILTERS_BLOCKS) {
            availableDefs.count { it.writeIndex < 141 } + countAvailableBlockSlots(hw)
        } else {
            availableDefs.size
        }

        ObsidianCollapsibleCard(
            title = "${category.title} ($shownCount)",
            subtitle = category.subtitle,
            accent = catAccent,
            initiallyExpanded = false,
        ) {
            if (category == UnidenSettingCategory.FILTERS_BLOCKS) {
                // Core filter toggles & legacy K blocks (W=32..36)
                availableDefs.filter { it.writeIndex < 141 }.forEach { def ->
                    val v = hw.valueOf(def.writeIndex) ?: return@forEach
                    UnidenSettingControlRow(
                        def = def,
                        currentValue = v,
                        metric = metric,
                        isR4 = isR4,
                        accent = catAccent,
                        onWrite = { next -> controller.writeDetectorHardwareSetting(def.writeIndex, next) },
                    )
                }

                // Grouped Hardware K Block 1..3, User K Block 1..5, Ka Block 1..2 editors
                val blockSpecs = listOf(
                    BlockSlotSpec("K Block 1", 141, false, 23_900, 24_250),
                    BlockSlotSpec("K Block 2", 145, false, 23_900, 24_250),
                    BlockSlotSpec("K Block 3", 149, false, 23_900, 24_250),
                    BlockSlotSpec("User K Block 1", 153, true, 23_900, 24_250),
                    BlockSlotSpec("User K Block 2", 157, true, 23_900, 24_250),
                    BlockSlotSpec("User K Block 3", 161, true, 23_900, 24_250),
                    BlockSlotSpec("User K Block 4", 165, true, 23_900, 24_250),
                    BlockSlotSpec("User K Block 5", 169, true, 23_900, 24_250),
                    BlockSlotSpec("Ka Block 1", 200, false, 33_399, 35_701),
                    BlockSlotSpec("Ka Block 2", 204, false, 33_399, 35_701),
                    BlockSlotSpec("Ka Block 1 (Alt)", 208, false, 33_399, 35_701),
                    BlockSlotSpec("Ka Block 2 (Alt)", 212, false, 33_399, 35_701),
                )
                val activeSpecs = blockSpecs.filter { hw.isAvailable(it.modeWriteIdx) }
                if (activeSpecs.isNotEmpty()) {
                    HorizontalDivider(color = Obsidian.Border)
                    Text(
                        text = "Hardware Frequency Block Slots (${activeSpecs.size})",
                        color = Obsidian.Cyan,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    activeSpecs.forEach { spec ->
                        UnidenHardwareBlockEditorCard(
                            spec = spec,
                            hw = hw,
                            isR4 = isR4,
                            onApplyBatch = { slotIdx, minMhz, maxMhz, dir, mode ->
                                if (slotIdx != null) {
                                    controller.writeUnidenUserKBlock(slotIdx, minMhz, maxMhz, dir, mode)
                                } else {
                                    controller.writeDetectorHardwareSetting(spec.modeWriteIdx + 2, minMhz)
                                    controller.writeDetectorHardwareSetting(spec.modeWriteIdx + 3, maxMhz)
                                    controller.writeDetectorHardwareSetting(spec.modeWriteIdx + 1, dir)
                                    controller.writeDetectorHardwareSetting(spec.modeWriteIdx, mode)
                                }
                            },
                        )
                    }
                }
            } else {
                availableDefs.forEach { def ->
                    val v = hw.valueOf(def.writeIndex) ?: 0
                    UnidenSettingControlRow(
                        def = def,
                        currentValue = v,
                        metric = metric,
                        isR4 = isR4,
                        accent = catAccent,
                        onWrite = { next -> controller.writeDetectorHardwareSetting(def.writeIndex, next) },
                    )
                }
            }
        }
    }
}

private data class BlockSlotSpec(
    val title: String,
    val modeWriteIdx: Int,
    val isUserKBlock: Boolean,
    val minRangeMhz: Int,
    val maxRangeMhz: Int,
)

private fun countAvailableBlockSlots(hw: UnidenHardwareSettingsState): Int {
    val starts = intArrayOf(141, 145, 149, 153, 157, 161, 165, 169, 200, 204, 208, 212)
    return starts.count { hw.isAvailable(it) }
}

@Composable
private fun UnidenSettingControlRow(
    def: UnidenSettingDef,
    currentValue: Int,
    metric: Boolean,
    isR4: Boolean,
    accent: Color,
    onWrite: (Int) -> Unit,
) {
    when (def.kind) {
        UnidenSettingKind.TOGGLE -> {
            ObsidianToggleRow(
                title = def.title,
                subtitle = def.subtitle.ifBlank { null },
                checked = currentValue != 0,
                accent = accent,
                onCheckedChange = { on -> onWrite(if (on) 1 else 0) },
            )
        }
        UnidenSettingKind.ENUM -> {
            val opts = UnidenSettingsCodec.optionsFor(def, metric, isR4)
            if (opts.size in 2..4) {
                ObsidianChipSelector(
                    label = def.title,
                    options = opts,
                    selected = currentValue,
                    accent = accent,
                    onSelect = onWrite,
                )
            } else {
                UnidenStepperRow(def, currentValue, metric, isR4, accent, onWrite)
            }
        }
        UnidenSettingKind.SPEED_MPH_KMH -> {
            UnidenStepperRow(def, currentValue, metric, isR4, accent, onWrite)
        }
        UnidenSettingKind.FREQUENCY_MHZ -> {
            UnidenFrequencyRow(def, currentValue, accent, onWrite)
        }
        UnidenSettingKind.ACTION_DANGER -> {
            UnidenDangerActionRow(def, onWrite)
        }
    }
}

@Composable
private fun UnidenStepperRow(
    def: UnidenSettingDef,
    currentValue: Int,
    metric: Boolean,
    isR4: Boolean,
    accent: Color,
    onWrite: (Int) -> Unit,
) {
    val opts = remember(def.writeIndex, metric, isR4) {
        UnidenSettingsCodec.optionsFor(def, metric, isR4)
    }
    val curIdx = opts.indexOfFirst { it.first == currentValue }
    val displayLabel = UnidenSettingsCodec.formatValue(def, currentValue, metric, isR4)

    Surface(
        color = Obsidian.Tile,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Obsidian.Border),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(def.title, color = Obsidian.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                if (def.subtitle.isNotBlank()) {
                    Text(def.subtitle, color = Obsidian.TextSecondary, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            OutlinedButton(
                onClick = {
                    if (opts.isNotEmpty()) {
                        val nextIdx = if (curIdx <= 0) opts.lastIndex else curIdx - 1
                        onWrite(opts[nextIdx].first)
                    }
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.height(30.dp),
            ) {
                Text("−", color = Obsidian.TextPrimary, fontWeight = FontWeight.Black, fontSize = 14.sp)
            }
            Text(
                text = displayLabel,
                color = accent,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
            )
            OutlinedButton(
                onClick = {
                    if (opts.isNotEmpty()) {
                        val nextIdx = if (curIdx < 0 || curIdx >= opts.lastIndex) 0 else curIdx + 1
                        onWrite(opts[nextIdx].first)
                    }
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.height(30.dp),
            ) {
                Text("+", color = Obsidian.TextPrimary, fontWeight = FontWeight.Black, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun UnidenFrequencyRow(
    def: UnidenSettingDef,
    currentValue: Int,
    accent: Color,
    onWrite: (Int) -> Unit,
) {
    Surface(
        color = Obsidian.Tile,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Obsidian.Border),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(def.title, color = Obsidian.TextPrimary, fontSize = 12.sp, modifier = Modifier.weight(1f))
            OutlinedButton(
                onClick = { onWrite((currentValue - 5).coerceIn(def.minVal, def.maxVal)) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp),
            ) { Text("-5", fontSize = 10.5.sp, color = Obsidian.TextPrimary) }
            Text(
                text = String.format(Locale.US, "%.3f", currentValue / 1000.0),
                color = accent,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
            )
            OutlinedButton(
                onClick = { onWrite((currentValue + 5).coerceIn(def.minVal, def.maxVal)) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp),
            ) { Text("+5", fontSize = 10.5.sp, color = Obsidian.TextPrimary) }
        }
    }
}

@Composable
private fun UnidenDangerActionRow(
    def: UnidenSettingDef,
    onWrite: (Int) -> Unit,
) {
    var armed by remember(def.writeIndex) { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(5_000L)
            armed = false
        }
    }
    OutlinedButton(
        onClick = {
            if (!armed) {
                armed = true
            } else {
                armed = false
                onWrite(1)
            }
        },
        border = BorderStroke(1.dp, if (armed) Obsidian.Crimson else Obsidian.Crimson.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = if (armed) "TAP AGAIN TO CONFIRM: ${def.title.uppercase(Locale.US)}" else def.title,
            color = if (armed) Color.White else Obsidian.Crimson,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun UnidenHardwareBlockEditorCard(
    spec: BlockSlotSpec,
    hw: UnidenHardwareSettingsState,
    isR4: Boolean,
    onApplyBatch: (userSlot1To5: Int?, minMhz: Int, maxMhz: Int, dir: Int, mode: Int) -> Unit,
) {
    val modeDef = UnidenSettingsSchema.BY_WRITE_INDEX[spec.modeWriteIdx] ?: return
    val dirDef = UnidenSettingsSchema.BY_WRITE_INDEX[spec.modeWriteIdx + 1] ?: return
    val hwMode = hw.valueOf(spec.modeWriteIdx) ?: 0
    val hwDir = hw.valueOf(spec.modeWriteIdx + 1) ?: 0
    val hwMin = (hw.valueOf(spec.modeWriteIdx + 2) ?: spec.minRangeMhz).coerceIn(spec.minRangeMhz, spec.maxRangeMhz)
    val hwMax = (hw.valueOf(spec.modeWriteIdx + 3) ?: spec.maxRangeMhz).coerceIn(hwMin, spec.maxRangeMhz)

    var expanded by remember(spec.modeWriteIdx) { mutableStateOf(false) }
    var editMode by remember(hwMode) { mutableIntStateOf(hwMode) }
    var editDir by remember(hwDir) { mutableIntStateOf(hwDir) }
    var editMin by remember(hwMin) { mutableIntStateOf(hwMin) }
    var editMax by remember(hwMax) { mutableIntStateOf(hwMax) }

    val userSlot = if (spec.isUserKBlock) ((spec.modeWriteIdx - 153) / 4) + 1 else null
    val modeLabel = UnidenSettingsCodec.formatValue(modeDef, hwMode, false, isR4)
    val dirLabel = UnidenSettingsCodec.formatValue(dirDef, hwDir, false, isR4)
    val active = hwMode != 0

    Surface(
        color = Obsidian.Tile,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (active) Obsidian.Cyan.copy(alpha = 0.55f) else Obsidian.Border),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${spec.title} · $modeLabel",
                        color = if (active) Obsidian.Cyan else Obsidian.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = String.format(Locale.US, "%.3f–%.3f GHz · %s", hwMin / 1000.0, hwMax / 1000.0, dirLabel),
                        color = Obsidian.TextSecondary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                    )
                }
                OutlinedButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(28.dp),
                ) {
                    Text(if (expanded) "Hide" else "Edit", fontSize = 11.sp, color = Obsidian.Cyan)
                }
            }

            if (expanded) {
                val modeOpts = UnidenSettingsCodec.optionsFor(modeDef, false, isR4)
                val dirOpts = UnidenSettingsCodec.optionsFor(dirDef, false, isR4)

                // Quick mode selector: Off / Weak / Max / Mute / Stepper
                ObsidianChipSelector(
                    label = "Mode",
                    options = modeOpts.take(4),
                    selected = editMode.coerceAtMost(3),
                    accent = Obsidian.Cyan,
                ) { editMode = it }

                ObsidianChipSelector(
                    label = "Direction",
                    options = dirOpts,
                    selected = editDir,
                    accent = Obsidian.Amber,
                ) { editDir = it }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Min:", color = Obsidian.TextSecondary, fontSize = 11.sp)
                    OutlinedButton(onClick = { editMin = (editMin - 5).coerceIn(spec.minRangeMhz, editMax) }, contentPadding = PaddingValues(6.dp, 0.dp), modifier = Modifier.height(28.dp)) { Text("-5", fontSize = 10.sp) }
                    OutlinedButton(onClick = { editMin = (editMin - 1).coerceIn(spec.minRangeMhz, editMax) }, contentPadding = PaddingValues(6.dp, 0.dp), modifier = Modifier.height(28.dp)) { Text("-1", fontSize = 10.sp) }
                    Text(String.format(Locale.US, "%.3f", editMin / 1000.0), color = Obsidian.Cyan, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    OutlinedButton(onClick = { editMin = (editMin + 1).coerceIn(spec.minRangeMhz, editMax) }, contentPadding = PaddingValues(6.dp, 0.dp), modifier = Modifier.height(28.dp)) { Text("+1", fontSize = 10.sp) }
                    OutlinedButton(onClick = { editMin = (editMin + 5).coerceIn(spec.minRangeMhz, editMax) }, contentPadding = PaddingValues(6.dp, 0.dp), modifier = Modifier.height(28.dp)) { Text("+5", fontSize = 10.sp) }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Max:", color = Obsidian.TextSecondary, fontSize = 11.sp)
                    OutlinedButton(onClick = { editMax = (editMax - 5).coerceIn(editMin, spec.maxRangeMhz) }, contentPadding = PaddingValues(6.dp, 0.dp), modifier = Modifier.height(28.dp)) { Text("-5", fontSize = 10.sp) }
                    OutlinedButton(onClick = { editMax = (editMax - 1).coerceIn(editMin, spec.maxRangeMhz) }, contentPadding = PaddingValues(6.dp, 0.dp), modifier = Modifier.height(28.dp)) { Text("-1", fontSize = 10.sp) }
                    Text(String.format(Locale.US, "%.3f", editMax / 1000.0), color = Obsidian.Cyan, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    OutlinedButton(onClick = { editMax = (editMax + 1).coerceIn(editMin, spec.maxRangeMhz) }, contentPadding = PaddingValues(6.dp, 0.dp), modifier = Modifier.height(28.dp)) { Text("+1", fontSize = 10.sp) }
                    OutlinedButton(onClick = { editMax = (editMax + 5).coerceIn(editMin, spec.maxRangeMhz) }, contentPadding = PaddingValues(6.dp, 0.dp), modifier = Modifier.height(28.dp)) { Text("+5", fontSize = 10.sp) }
                }

                if (spec.isUserKBlock) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { editMin = 24_194; editMax = 24_204; editMode = 3 },
                            contentPadding = PaddingValues(8.dp, 2.dp),
                            modifier = Modifier.weight(1f).height(28.dp),
                        ) { Text("Honda BSM", fontSize = 10.sp, color = Obsidian.Amber) }
                        OutlinedButton(
                            onClick = { editMin = 24_165; editMax = 24_172; editMode = 3 },
                            contentPadding = PaddingValues(8.dp, 2.dp),
                            modifier = Modifier.weight(1f).height(28.dp),
                        ) { Text("Mazda BSM", fontSize = 10.sp, color = Obsidian.Amber) }
                        OutlinedButton(
                            onClick = { editMin = 24_120; editMax = 24_130; editMode = 3 },
                            contentPadding = PaddingValues(8.dp, 2.dp),
                            modifier = Modifier.weight(1f).height(28.dp),
                        ) { Text("GM BSM", fontSize = 10.sp, color = Obsidian.Amber) }
                    }
                }

                Button(
                    onClick = {
                        onApplyBatch(userSlot, editMin, editMax, editDir, editMode)
                        expanded = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Obsidian.Cyan, contentColor = Color.Black),
                    modifier = Modifier.fillMaxWidth().height(34.dp),
                ) {
                    Text("Write ${spec.title} to Detector", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

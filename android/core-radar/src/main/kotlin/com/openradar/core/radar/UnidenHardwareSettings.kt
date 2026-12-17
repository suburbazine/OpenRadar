package com.openradar.core.radar

import java.util.Locale

enum class UnidenSettingCategory(val title: String, val subtitle: String) {
    MODE_SENSITIVITY("Mode & Sensitivity", "Highway/City/Auto mode, front & rear band sensitivities"),
    BANDS_SCAN("Bands & Ka Segments", "Band toggles, POP/MRCD/Gatso, scan width & Ka Seg 1–9"),
    FILTERS_BLOCKS("Filters & K/Ka Block Slots", "K/Ka filters, TSF traffic sensor filter, K Blocks 1–3, User K Blocks 1–5 & Ka Blocks"),
    AUDIO_MUTING("Audio, Auto-Mute & Quiet Ride", "Master volume, Auto-Mute, Auto-Mute alert level, Rear K mute & Quiet Ride"),
    DISPLAY_COLORS("Display, Colors & Dim", "Dark mode, auto-dim schedule, backlight & arrow/band colors"),
    GPS_CAMERAS("GPS, Cameras & POI", "GPS, speed/red-light cameras, mute memory & memory quota"),
    TONES_VOICE("Band Tones & Voice", "Voice alerts, Ka freq voice & per-band tones"),
    LASER_TP("Laser Gun ID & TP", "Laser gun identification & transponder head configuration"),
    SYSTEM_MAINT("System & Maintenance", "Timezone, battery saver, self-test & hardware memory resets"),
}

enum class UnidenSettingKind {
    TOGGLE,
    ENUM,
    SPEED_MPH_KMH,
    FREQUENCY_MHZ,
    ACTION_DANGER,
}

data class UnidenSettingDef(
    val writeIndex: Int,
    val readIndex: Int,
    val byteSize: Int,
    val title: String,
    val category: UnidenSettingCategory,
    val kind: UnidenSettingKind,
    val options: List<String> = emptyList(),
    val r4Options: List<String>? = null,
    val minVal: Int = 0,
    val maxVal: Int = 1,
    val step: Int = 1,
    val kmhMinVal: Int = 0,
    val kmhMaxVal: Int = 0,
    val kmhStep: Int = 5,
    val allowOffZero: Boolean = false,
    val subtitle: String = "",
)

data class UnidenHardwareSettingsState(
    val loaded: Boolean = false,
    val modelTag: String = "",
    val firmwareTag: String = "",
    val softwareTag: String = "",
    val rawBytesLength: Int = 0,
    val valuesByWriteIndex: Map<Int, Int> = emptyMap(),
    val lastCommandAck: String? = null,
    val lastUpdatedEpochMs: Long = 0L,
) {
    fun valueOf(writeIndex: Int): Int? = valuesByWriteIndex[writeIndex]

    fun isAvailable(writeIndex: Int): Boolean = valuesByWriteIndex.containsKey(writeIndex)

    fun isMetricUnits(): Boolean = valuesByWriteIndex[UnidenSettingIdx.SPEED_UNIT] == 1

    fun isR4Family(): Boolean {
        val tag = "$modelTag $softwareTag $firmwareTag".uppercase(Locale.US)
        return tag.contains("R4")
    }

    fun isR9Family(): Boolean {
        val tag = "$modelTag $softwareTag $firmwareTag".uppercase(Locale.US)
        return tag.contains("R9")
    }

    /**
     * Finds the first available hardware `User K Block 1..5` slot whose Operate Mode is currently `0` (Off).
     * Returns `1..5` or `null` if hardware settings aren't loaded or all 5 slots are in use.
     */
    fun findFreeUserKBlockSlot(): Int? {
        if (!loaded) return null
        for (slot in 1..5) {
            val modeIdx = UnidenSettingIdx.userKBlockModeIndex(slot)
            val currentMode = valuesByWriteIndex[modeIdx]
            if (currentMode == 0) return slot
        }
        return null
    }

    /**
     * Checks whether any active hardware K Block (`K Block 1..3` or `User K Block 1..5`) already covers [freqMhz].
     */
    fun hasActiveHardwareKBlockCovering(freqMhz: Int): Boolean {
        if (!loaded) return false
        val allStarts = intArrayOf(141, 145, 149, 153, 157, 161, 165, 169)
        for (modeIdx in allStarts) {
            val mode = valuesByWriteIndex[modeIdx] ?: continue
            if (mode == 0) continue
            val minF = valuesByWriteIndex[modeIdx + 2] ?: continue
            val maxF = valuesByWriteIndex[modeIdx + 3] ?: continue
            if (freqMhz in minF..maxF) return true
        }
        return false
    }
}

/**
 * Exact Uniden R/Tach BLE Settings 1 (`2d86686a-...`) write indices (`W=0..215`).
 * Shared across R8 / R8w / R4 / R4w / R9 / R9w via R/Tach's unified `R.json` table;
 * unsupported settings on a given model/firmware report `0xFF` and are automatically masked.
 */
object UnidenSettingIdx {
    const val BASIC_EXPERT = 0
    const val CITY_MODE = 1
    const val X_SENS = 2
    const val K_SENS = 3
    const val KA_SENS = 4
    const val AUTO_CITY_SPEED = 5
    const val REAR_BALANCE = 6
    const val GPS = 7
    const val SPEED_CAM = 8
    const val SPEED_CAM_RANGE = 9
    const val RED_LIGHT_CAM = 10
    const val RLC_QUIET_RIDE = 11
    const val POI_PASSCHIME = 12
    const val VOICE = 13
    const val KA_FREQ_VOICE = 14
    const val X_BAND = 15
    const val K_BAND = 16
    const val KA_BAND = 17
    const val LASER = 18
    const val LASER_GUN_ID = 19
    const val K_POP = 28
    const val MRCD = 29
    const val GATSO = 30
    const val KA_POP = 31
    const val K_FILTER = 32
    const val KA_FILTER = 33
    const val TSF = 34
    const val K_BLOCK_24199 = 35
    const val K_BLOCK_24168 = 36
    const val K_SCAN_RANGE = 37
    const val KA_SCAN_RANGE = 38
    const val KA_SEG_1 = 39
    const val PRIORITY = 48
    const val MUTE_MEM_OPT = 49
    const val AUTO_MUTE_MEM = 50
    const val AUTO_MUTE_MEM_OPT = 51
    const val ALL_THREAT_DISP = 52
    const val BG_COLOR = 53
    const val SPEED_UNIT = 68
    const val AUTO_MUTE = 77
    const val AUTO_MUTE_VOL = 78
    const val REAR_K_MUTE = 79
    const val DARK_MODE = 80
    const val AUTO_DIM_MODE = 81
    const val BACKLIGHT = 86
    const val QUIET_RIDE_SPEED = 87
    const val QUIET_RIDE_MRCD = 88
    const val QUIET_RIDE_BEEP_VOL = 89
    const val LIMIT_SPEED = 90
    const val GMT = 91
    const val DST = 92
    const val LOW_BATT_WARN = 93
    const val BATT_SAVER = 94
    const val SELF_TEST = 95
    const val FACTORY_RESET = 96
    const val DELETE_ALL_MUTE_MEM = 97
    const val DELETE_ALL_AUTO_MUTE_MEM = 98
    const val DELETE_ALL_USER_MARK = 99
    const val MEMORY_QUOTA = 100
    const val MASTER_VOLUME = 101
    const val DIM_LEVEL = 102
    const val K_BOGEY_LEVEL = 103
    const val AUTO_MUTE_ALERT_LEVEL = 180
    const val ALERT_TEMP_VOL = 181

    fun userKBlockModeIndex(slot1To5: Int): Int {
        require(slot1To5 in 1..5) { "User K Block slot must be 1..5" }
        return 153 + (slot1To5 - 1) * 4
    }
}

object UnidenSettingsSchema {
    private val SENS_OPTS = listOf("30%", "40%", "50%", "60%", "70%", "80%", "90%", "100%")
    private val ON_OFF = listOf("Off", "On")
    private val BG_COLORS = listOf("Blue", "Amber", "Green", "Pink", "Gray", "Red", "White", "Violet")
    private val ARROW_COLORS = listOf("Red", "Blue", "Green", "Orange", "Yellow", "White", "Violet")
    private val FRONT_BAND_COLORS_R8 = listOf("Signal", "Red", "Blue", "Green", "Orange", "Yellow", "White", "Violet", "Arrow")
    private val FRONT_BAND_COLORS_R4 = listOf("Signal", "Red", "Blue", "Green", "Orange", "Yellow", "White", "Violet")
    private val REAR_BAND_COLORS = listOf("Signal", "Arrow", "Red", "Blue", "Green", "Orange", "Yellow", "White", "Violet")
    private val TONES_12 = (1..12).map { "Tone $it" }
    private val BOGEY_TONES = listOf("Tone 1", "Tone 2", "Tone 3", "Tone 4", "Tone 5", "Off")
    private val VOL_0_7 = (0..7).map { if (it == 0) "Mute (0)" else "Level $it" }
    private val VOL_0_8 = (0..8).map { if (it == 0) "Mute (0)" else "Level $it" }
    private val BLOCK_DIR = listOf("Front", "Rear", "Side")
    private val K_BLOCK_MODES_R8 = listOf(
        "Off", "Weak", "Max", "Mute",
        "Lvl 0.5", "Lvl 1.0", "Lvl 1.5", "Lvl 2.0", "Lvl 2.5", "Lvl 3.0", "Lvl 3.5", "Lvl 4.0",
        "Lvl 4.5", "Lvl 5.0", "Lvl 5.5", "Lvl 6.0", "Lvl 6.5", "Lvl 7.0", "Lvl 7.5", "Lvl 8.0",
    )
    private val K_BLOCK_MODES_R4 = K_BLOCK_MODES_R8.take(14)
    private val KA_BLOCK_MODES_R8 = listOf(
        "Off", "Weak", "Max", "Mute", "-P",
        "Lvl 0.5", "Lvl 1.0", "Lvl 1.5", "Lvl 2.0", "Lvl 2.5", "Lvl 3.0", "Lvl 3.5", "Lvl 4.0",
        "Lvl 4.5", "Lvl 5.0", "Lvl 5.5", "Lvl 6.0", "Lvl 6.5", "Lvl 7.0", "Lvl 7.5", "Lvl 8.0",
    )
    private val KA_BLOCK_MODES_R4 = KA_BLOCK_MODES_R8.take(15)
    private val KA_BLOCK_ALT_MODES = listOf(
        "Off", "Weak", "Mute", "-P",
        "Lvl 0.5", "Lvl 1.0", "Lvl 1.5", "Lvl 2.0", "Lvl 2.5", "Lvl 3.0", "Lvl 3.5",
    )
    private val LASER_TP_OPTS = listOf("Front Rx", "Front Tx", "Rear Rx", "Rear Tx", "Off")
    private val BRIGHT_TIMES = listOf("5:30 AM", "5:45 AM", "6:00 AM", "6:15 AM", "6:30 AM", "6:45 AM", "7:00 AM", "7:15 AM", "7:30 AM")
    private val DIM_TIMES = listOf(
        "5:00 PM", "5:15 PM", "5:30 PM", "5:45 PM", "6:00 PM", "6:15 PM",
        "6:30 PM", "6:45 PM", "7:00 PM", "7:15 PM", "7:30 PM", "7:45 PM", "8:00 PM",
    )
    private val GMT_LABELS = (-12..12).map { off ->
        when {
            off == 0 -> "GMT"
            off > 0 -> "GMT+$off"
            else -> "GMT$off"
        }
    }
    private val MEMORY_QUOTA_LABELS = (0..30).map { i ->
        val um = 1750 - i * 50
        val mm = 250 + i * 50
        "UM $um / MM $mm"
    }

    /**
     * Exact two-byte big-endian write indices on Uniden BLE Settings 1 (`R.json`).
     */
    val TWO_BYTE_WRITE_INDICES: Set<Int> = setOf(
        143, 144, 147, 148, 151, 152,
        155, 156, 159, 160, 163, 164, 167, 168, 171, 172,
        202, 203, 206, 207, 210, 211, 214, 215,
    )

    val ALL: List<UnidenSettingDef> = buildList {
        var rIdx = 0
        fun addDef(
            wIdx: Int,
            title: String,
            category: UnidenSettingCategory,
            kind: UnidenSettingKind,
            options: List<String> = emptyList(),
            r4Options: List<String>? = null,
            minVal: Int = 0,
            maxVal: Int = (options.size - 1).coerceAtLeast(1),
            step: Int = 1,
            kmhMinVal: Int = 0,
            kmhMaxVal: Int = 0,
            kmhStep: Int = 5,
            allowOffZero: Boolean = false,
            subtitle: String = "",
        ) {
            val byteSize = if (wIdx in TWO_BYTE_WRITE_INDICES) 2 else 1
            add(
                UnidenSettingDef(
                    writeIndex = wIdx,
                    readIndex = rIdx,
                    byteSize = byteSize,
                    title = title,
                    category = category,
                    kind = kind,
                    options = options,
                    r4Options = r4Options,
                    minVal = minVal,
                    maxVal = maxVal,
                    step = step,
                    kmhMinVal = kmhMinVal,
                    kmhMaxVal = kmhMaxVal,
                    kmhStep = kmhStep,
                    allowOffZero = allowOffZero,
                    subtitle = subtitle,
                ),
            )
            rIdx += byteSize
        }

        // W=0..6: Core Mode & Sensitivity
        addDef(0, "Menu Mode", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, listOf("Basic", "Expert"))
        addDef(1, "City / Highway Mode", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, listOf("Highway", "City", "Auto", "Advanced"))
        addDef(2, "X Band Sensitivity", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, SENS_OPTS)
        addDef(3, "K Band Sensitivity", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, SENS_OPTS)
        addDef(4, "Ka Band Sensitivity", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, SENS_OPTS)
        addDef(5, "Auto City Mode Speed", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.SPEED_MPH_KMH, minVal = 10, maxVal = 60, step = 5, kmhMinVal = 10, kmhMaxVal = 100, kmhStep = 10, allowOffZero = false)
        addDef(6, "Rear Balance", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, SENS_OPTS)

        // W=7..14: GPS, Cameras & Voice
        addDef(7, "Detector GPS", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(8, "Speed Camera Alarm", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(9, "Speed Camera Range", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.ENUM, listOf("1000 ft", "2000 ft", "2500 ft", "3000 ft", "Auto"))
        addDef(10, "Red Light Camera", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(11, "RLC Quiet Ride", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.SPEED_MPH_KMH, minVal = 50, maxVal = 85, step = 5, kmhMinVal = 80, kmhMaxVal = 140, kmhStep = 10, allowOffZero = true)
        addDef(12, "POI Passchime", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(13, "Detector Voice Alerts", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(14, "Ka Frequency Voice", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.TOGGLE, ON_OFF)

        // W=15..27: Core Bands & Laser TP
        addDef(15, "X Band", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(16, "K Band", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(17, "Ka Band", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(18, "Laser", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(19, "Laser Gun ID", UnidenSettingCategory.LASER_TP, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(20, "Laser TP", UnidenSettingCategory.LASER_TP, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(21, "Laser TP Mode", UnidenSettingCategory.LASER_TP, UnidenSettingKind.ENUM, listOf("Constant", "Pulse", "Receive"))
        for (i in 1..6) {
            addDef(21 + i, "Laser TP$i Setting", UnidenSettingCategory.LASER_TP, UnidenSettingKind.ENUM, LASER_TP_OPTS)
        }

        // W=28..38: POP, MRCD, Gatso, Filters, TSF, Legacy K Blocks & Scan Width
        addDef(28, "K POP", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(29, "MRCD / MRCT", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(30, "Gatso", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(31, "Ka POP", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(32, "K Band Filter (BSM)", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.TOGGLE, ON_OFF, subtitle = "Hardware Uniden K-band BSM filter")
        addDef(33, "Ka Band Filter", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.TOGGLE, ON_OFF, subtitle = "Hardware Uniden Ka-band false filter")
        addDef(34, "TSF (Traffic Sensor Filter)", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.TOGGLE, ON_OFF, subtitle = "Hardware Uniden K-band traffic sensor rejection")
        addDef(35, "K Block 24.199 (±0.005)", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.ENUM, listOf("Off", "On", "Weak", "Mute"), subtitle = "Honda / Acura BSM notch")
        addDef(36, "K Block 24.168 (±0.002)", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.ENUM, listOf("Off", "On", "Weak", "Mute"), subtitle = "Mazda BSM notch")
        addDef(37, "K Scan Range", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.ENUM, listOf("Wide", "Narrow", "Extended"))
        addDef(38, "Ka Scan Range", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.ENUM, listOf("Wide", "Narrow", "Segmentation"))

        // W=39..47: Ka Segments 1..9
        val kaSegRanges = listOf(
            "33.399–33.705", "33.705–33.903", "33.903–34.191",
            "34.191–34.587", "34.587–34.803", "34.803–35.163",
            "35.163–35.379", "35.379–35.613", "35.613–35.701",
        )
        kaSegRanges.forEachIndexed { idx, range ->
            addDef(39 + idx, "Ka Seg ${idx + 1} ($range)", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        }

        // W=48..52: Priority & Mute Memory
        addDef(48, "Alert Priority", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.ENUM, listOf("Signal", "Ka / MRCD", "MRCD / Ka"))
        addDef(49, "Mute Memory Bands", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.ENUM, listOf("X & K", "X & K & Ka"))
        addDef(50, "Hardware Auto-Mute Memory", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(51, "Auto-Mute Memory Bands", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.ENUM, listOf("X & K", "X & K & Ka"))
        addDef(52, "All Threat Display", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.TOGGLE, ON_OFF)

        // W=53..68: Colors & Display Modes
        addDef(53, "Background Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, BG_COLORS)
        addDef(54, "X Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(55, "K Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(56, "MRCD Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(57, "Gatso Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(58, "Ka Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(59, "X Band Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, FRONT_BAND_COLORS_R8, r4Options = FRONT_BAND_COLORS_R4)
        addDef(60, "K Band Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, FRONT_BAND_COLORS_R8, r4Options = FRONT_BAND_COLORS_R4)
        addDef(61, "MRCD Band Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, FRONT_BAND_COLORS_R8, r4Options = FRONT_BAND_COLORS_R4)
        addDef(62, "Gatso Band Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, FRONT_BAND_COLORS_R8, r4Options = FRONT_BAND_COLORS_R4)
        addDef(63, "Ka Band Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, FRONT_BAND_COLORS_R8, r4Options = FRONT_BAND_COLORS_R4)
        addDef(64, "Display Mode", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, listOf("Scan", "Mode", "Time"))
        addDef(65, "Scan Icon", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(66, "Left Display", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, listOf("Speed", "Speed + Compass", "Compass", "Voltage", "Altitude"))
        addDef(67, "Alert Display Mode", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, listOf("Display #1", "Display #2", "Display #3"), r4Options = listOf("Display #1", "Display #2"))
        addDef(68, "Speed Unit", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.ENUM, listOf("mph", "km/h"))

        // W=69..79: Tones & Auto-Mute
        addDef(69, "X Band Tone", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.ENUM, TONES_12)
        addDef(70, "K Band Tone", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.ENUM, TONES_12)
        addDef(71, "K Bogey Tone", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.ENUM, BOGEY_TONES)
        addDef(72, "MRCD Band Tone", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.ENUM, TONES_12)
        addDef(73, "Gatso Band Tone", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.ENUM, TONES_12)
        addDef(74, "Ka Band Tone", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.ENUM, TONES_12)
        addDef(75, "Ka Bogey Tone", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.ENUM, BOGEY_TONES)
        addDef(76, "Laser Tone", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.ENUM, TONES_12)
        addDef(77, "Hardware Auto-Mute", UnidenSettingCategory.AUDIO_MUTING, UnidenSettingKind.TOGGLE, ON_OFF, subtitle = "Reduces detector speaker volume after 3 s of alerting")
        addDef(78, "Hardware Auto-Mute Volume", UnidenSettingCategory.AUDIO_MUTING, UnidenSettingKind.ENUM, VOL_0_7, subtitle = "Detector speaker volume after 3 s Auto-Mute kicks in (0 = silent)")
        addDef(79, "Rear K Mute Mode", UnidenSettingCategory.AUDIO_MUTING, UnidenSettingKind.ENUM, listOf("Mute Off", "Mute On"), subtitle = "Mutes K-band alerts arriving from rear horn")

        // W=80..86: Dimming & Backlight
        addDef(80, "Dark Mode Brightness", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, listOf("Dimmer", "Dim", "Bright"))
        addDef(81, "Auto Dim Mode", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, listOf("Sensor", "Time"))
        addDef(82, "Bright Time", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, BRIGHT_TIMES)
        addDef(83, "Bright Level", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, listOf("Dimmer", "Dim", "Bright"))
        addDef(84, "Dim Time", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, DIM_TIMES)
        addDef(85, "Dim Level", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, listOf("Off", "Dark", "Dimmer", "Dim", "Bright"))
        addDef(86, "Button Backlight", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.TOGGLE, ON_OFF)

        // W=87..95: Quiet Ride, Speed Limit & System
        addDef(87, "Hardware Quiet Ride", UnidenSettingCategory.AUDIO_MUTING, UnidenSettingKind.SPEED_MPH_KMH, minVal = 5, maxVal = 90, step = 5, kmhMinVal = 10, kmhMaxVal = 140, kmhStep = 10, allowOffZero = true, subtitle = "Mutes X/K below speed on detector hardware")
        addDef(88, "Quiet Ride MRCD", UnidenSettingCategory.AUDIO_MUTING, UnidenSettingKind.TOGGLE, ON_OFF, subtitle = "Also mutes MRCD/MRCT alerts below Hardware Quiet Ride speed")
        addDef(89, "Quiet Ride Beep Volume", UnidenSettingCategory.AUDIO_MUTING, UnidenSettingKind.ENUM, VOL_0_8, subtitle = "Detector speaker volume while muted by Hardware Quiet Ride")
        addDef(90, "Detector Limit Speed", UnidenSettingCategory.AUDIO_MUTING, UnidenSettingKind.SPEED_MPH_KMH, minVal = 50, maxVal = 100, step = 5, kmhMinVal = 80, kmhMaxVal = 160, kmhStep = 10, allowOffZero = true, subtitle = "Audio overspeed warning threshold on detector hardware")
        addDef(91, "Time Zone (GMT)", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.ENUM, GMT_LABELS)
        addDef(92, "Daylight Saving Time (DST)", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(93, "Low Battery Warning", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(94, "Vehicle Battery Saver", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(95, "Startup Self Test", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.TOGGLE, ON_OFF)

        // W=96..103: Maintenance, Quota, Volume, Dim & K Bogey Level
        addDef(96, "Factory Reset Detector", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.ACTION_DANGER, listOf("Reset"), subtitle = "Resets all detector hardware settings to factory defaults")
        addDef(97, "Delete All Hardware Mute Memory", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.ACTION_DANGER, listOf("Delete All"))
        addDef(98, "Delete All Auto-Mute Memory", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.ACTION_DANGER, listOf("Delete All"))
        addDef(99, "Delete All User Mark Points", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.ACTION_DANGER, listOf("Delete All"))
        addDef(100, "Memory Quota (User / Mute)", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.ENUM, MEMORY_QUOTA_LABELS)
        addDef(101, "Detector Master Volume", UnidenSettingCategory.AUDIO_MUTING, UnidenSettingKind.ENUM, VOL_0_8, subtitle = "Physical detector speaker volume (0 = Always Muted)")
        addDef(102, "Display Dim / Dark", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, listOf("Off", "Dark", "Dimmer", "Dim", "Bright", "Auto"))
        addDef(
            103,
            "K Bogey Alert Level",
            UnidenSettingCategory.BANDS_SCAN,
            UnidenSettingKind.ENUM,
            (1..8).map { "Level $it" },
            r4Options = (1..5).map { "Level $it" },
        )

        // W=104..117: Extended Regional / Camera / Keypad Settings
        addDef(104, "External Keypad Controller", UnidenSettingCategory.SYSTEM_MAINT, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(105, "K Band 1", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(106, "K Band 2", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(107, "GPS Connected Voice", UnidenSettingCategory.TONES_VOICE, UnidenSettingKind.ENUM, listOf("Off", "Tone", "Voice"))
        addDef(108, "Speed Camera Beep", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(109, "Speed Camera Quiet Ride", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.SPEED_MPH_KMH, minVal = 20, maxVal = 50, step = 5, kmhMinVal = 30, kmhMaxVal = 80, kmhStep = 10, allowOffZero = true)
        addDef(110, "Red Light Camera Alarm", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(111, "Speed Green Camera Alarm", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(112, "Speed Green Camera Beep", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(113, "Bus Lane Camera Alarm", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(114, "Laser Location Alarm", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(115, "Laser Location Beep", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(116, "Average Speed Camera", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(117, "Average Speed Cam Beep", UnidenSettingCategory.GPS_CAMERAS, UnidenSettingKind.ENUM, listOf("Only Beep", "Lower Beep", "Only Voice", "Beep + Voice"))

        // W=118..125: Rear Antenna & Per-Band Rear Toggles (R8/R9)
        addDef(118, "Rear X Band Sensitivity", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, SENS_OPTS)
        addDef(119, "Rear K Band Sensitivity", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, SENS_OPTS)
        addDef(120, "Rear Ka Band Sensitivity", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, SENS_OPTS)
        addDef(121, "Front Radar Antenna", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(122, "Rear Radar Antenna", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(123, "Rear X Band", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(124, "Rear K Band", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(125, "Rear Ka Band", UnidenSettingCategory.BANDS_SCAN, UnidenSettingKind.TOGGLE, ON_OFF)

        // W=126..137: Rear & Laser Colors (R8/R9)
        addDef(126, "Front Laser Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(127, "Rear Laser Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(128, "Rear X Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(129, "Rear K Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(130, "Rear MRCD Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(131, "Rear Gatso Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(132, "Rear Ka Arrow Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, ARROW_COLORS)
        addDef(133, "Rear X Band Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, REAR_BAND_COLORS)
        addDef(134, "Rear K Band Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, REAR_BAND_COLORS)
        addDef(135, "Rear MRCD Band Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, REAR_BAND_COLORS)
        addDef(136, "Rear Gatso Band Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, REAR_BAND_COLORS)
        addDef(137, "Rear Ka Band Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, REAR_BAND_COLORS)

        // W=138..140: Laser Gun ID Voice & Pulse Timers
        addDef(138, "Laser Gun ID Voice", UnidenSettingCategory.LASER_TP, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(139, "Laser Pulse On Time", UnidenSettingCategory.LASER_TP, UnidenSettingKind.ENUM, (3..10).map { "$it sec" })
        addDef(140, "Laser Pulse Off Time", UnidenSettingCategory.LASER_TP, UnidenSettingKind.ENUM, listOf("30 sec", "40 sec", "50 sec", "60 sec"))

        // W=141..152: Hardware K Block 1..3 (1B Mode, 1B Dir, 2B Min MHz, 2B Max MHz)
        for (slot in 1..3) {
            val base = 141 + (slot - 1) * 4
            addDef(base, "K Block $slot Mode", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.ENUM, K_BLOCK_MODES_R8, r4Options = K_BLOCK_MODES_R4)
            addDef(base + 1, "K Block $slot Direction", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.ENUM, BLOCK_DIR)
            addDef(base + 2, "K Block $slot Min Freq", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.FREQUENCY_MHZ, minVal = 23_900, maxVal = 24_250, step = 1)
            addDef(base + 3, "K Block $slot Max Freq", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.FREQUENCY_MHZ, minVal = 23_900, maxVal = 24_250, step = 1)
        }

        // W=153..172: Programmable User K Block 1..5 (1B Mode, 1B Dir, 2B Min MHz, 2B Max MHz)
        for (slot in 1..5) {
            val base = 153 + (slot - 1) * 4
            addDef(base, "User K Block $slot Mode", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.ENUM, K_BLOCK_MODES_R8, r4Options = K_BLOCK_MODES_R4)
            addDef(base + 1, "User K Block $slot Direction", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.ENUM, BLOCK_DIR)
            addDef(base + 2, "User K Block $slot Min Freq", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.FREQUENCY_MHZ, minVal = 23_900, maxVal = 24_250, step = 1)
            addDef(base + 3, "User K Block $slot Max Freq", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.FREQUENCY_MHZ, minVal = 23_900, maxVal = 24_250, step = 1)
        }

        // W=173..185: R9 LED / Rx, Rear Per-Band Balance, Auto-Mute Alert Level, Direction Bar
        addDef(173, "LED Initial Mode", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(174, "Power Button Rx Mode", UnidenSettingCategory.LASER_TP, UnidenSettingKind.ENUM, listOf("Toggle", "10 sec", "15 sec", "20 sec", "25 sec", "30 sec"))
        addDef(175, "Any Button Rx Mode", UnidenSettingCategory.LASER_TP, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(176, "Laser Rx Mode Tone", UnidenSettingCategory.LASER_TP, UnidenSettingKind.ENUM, TONES_12)
        addDef(177, "Rear K Band Balance", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, SENS_OPTS)
        addDef(178, "Rear Ka Band Balance", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, SENS_OPTS)
        addDef(179, "Rear X Band Balance", UnidenSettingCategory.MODE_SENSITIVITY, UnidenSettingKind.ENUM, SENS_OPTS)
        addDef(
            180,
            "Hardware Auto-Mute",
            UnidenSettingCategory.AUDIO_MUTING,
            UnidenSettingKind.ENUM,
            listOf("Off") + (1..7).map { "≤ Bar $it" } + listOf("All (On)"),
            r4Options = listOf("Off") + (1..4).map { "≤ Bar $it" } + listOf("All (On)"),
            subtitle = "All (On) = auto-mute all alerts after 3 s; ≤ Bar 1–7 = break out loud above that strength",
        )
        addDef(
            181,
            "Alert Temporary Volume",
            UnidenSettingCategory.AUDIO_MUTING,
            UnidenSettingKind.TOGGLE,
            ON_OFF,
            subtitle = "When on, Vol +/- adjusts volume for the active alert only, then reverts to Master Volume",
        )
        addDef(
            182,
            "Direction Bar Mode",
            UnidenSettingCategory.DISPLAY_COLORS,
            UnidenSettingKind.TOGGLE,
            ON_OFF,
            subtitle = "Shows directional color bars on the detector OLED screen",
        )
        addDef(183, "Front Direction Bar Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, BG_COLORS)
        addDef(184, "Side Direction Bar Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, BG_COLORS)
        addDef(185, "Rear Direction Bar Color", UnidenSettingCategory.DISPLAY_COLORS, UnidenSettingKind.ENUM, BG_COLORS)

        // W=186..199: Dual-Bank Laser TP A / B (R9)
        addDef(186, "Laser TP Bank A", UnidenSettingCategory.LASER_TP, UnidenSettingKind.TOGGLE, ON_OFF)
        addDef(187, "Laser TP Bank B", UnidenSettingCategory.LASER_TP, UnidenSettingKind.TOGGLE, ON_OFF)
        for (i in 1..6) {
            addDef(187 + i, "Laser TP A$i", UnidenSettingCategory.LASER_TP, UnidenSettingKind.ENUM, LASER_TP_OPTS)
        }
        for (i in 1..6) {
            addDef(193 + i, "Laser TP B$i", UnidenSettingCategory.LASER_TP, UnidenSettingKind.ENUM, LASER_TP_OPTS)
        }

        // W=200..207: Hardware Ka Block 1..2 (Standard FW)
        for (slot in 1..2) {
            val base = 200 + (slot - 1) * 4
            addDef(base, "Ka Block $slot Mode", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.ENUM, KA_BLOCK_MODES_R8, r4Options = KA_BLOCK_MODES_R4)
            addDef(base + 1, "Ka Block $slot Direction", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.ENUM, BLOCK_DIR)
            addDef(base + 2, "Ka Block $slot Min Freq", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.FREQUENCY_MHZ, minVal = 33_399, maxVal = 35_701, step = 1)
            addDef(base + 3, "Ka Block $slot Max Freq", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.FREQUENCY_MHZ, minVal = 33_399, maxVal = 35_701, step = 1)
        }

        // W=208..215: Hardware Ka Block 1..2 (Alt FW / R4 variant)
        for (slot in 1..2) {
            val base = 208 + (slot - 1) * 4
            addDef(base, "Ka Block $slot Mode (Alt)", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.ENUM, KA_BLOCK_ALT_MODES)
            addDef(base + 1, "Ka Block $slot Dir (Alt)", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.ENUM, BLOCK_DIR)
            addDef(base + 2, "Ka Block $slot Min Freq (Alt)", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.FREQUENCY_MHZ, minVal = 33_399, maxVal = 35_701, step = 1)
            addDef(base + 3, "Ka Block $slot Max Freq (Alt)", UnidenSettingCategory.FILTERS_BLOCKS, UnidenSettingKind.FREQUENCY_MHZ, minVal = 33_399, maxVal = 35_701, step = 1)
        }
    }

    val BY_WRITE_INDEX: Map<Int, UnidenSettingDef> = ALL.associateBy { it.writeIndex }

    fun byCategory(category: UnidenSettingCategory): List<UnidenSettingDef> =
        ALL.filter { it.category == category }
}

object UnidenSettingsCodec {

    fun decodeSettingsBlob(
        blob: ByteArray,
        modelTag: String = "",
        firmwareTag: String = "",
        softwareTag: String = "",
        nowEpochMs: Long = System.currentTimeMillis(),
    ): UnidenHardwareSettingsState {
        val decoded = LinkedHashMap<Int, Int>(UnidenSettingsSchema.ALL.size)
        for (def in UnidenSettingsSchema.ALL) {
            val v = UnidenProtocolParser.readSettingUnsigned(
                blob = blob,
                rawOffset = def.readIndex,
                twoByteBigEndian = def.byteSize == 2,
            )
            if (v >= 0) {
                decoded[def.writeIndex] = v
            }
        }
        return UnidenHardwareSettingsState(
            loaded = decoded.isNotEmpty(),
            modelTag = modelTag,
            firmwareTag = firmwareTag,
            softwareTag = softwareTag,
            rawBytesLength = blob.size,
            valuesByWriteIndex = decoded,
            lastUpdatedEpochMs = nowEpochMs,
        )
    }

    fun encodeWriteCommand(writeIndex: Int, value: Int): ByteArray =
        UnidenProtocolParser.cmdSetSetting(writeIndex, value)

    /**
     * Builds the ordered 4-setting batch to program a hardware `User K Block 1..5` slot on R8/R8w/R4/R4w/R9.
     * Writes Min/Max MHz and Direction before enabling Mode (`3 = Mute` or `1 = Weak` or `2 = Max`).
     */
    fun buildUserKBlockUpdates(
        slot1To5: Int,
        minFreqMhz: Int,
        maxFreqMhz: Int,
        direction: Int = 0, // 0=Front, 1=Rear, 2=Side
        mode: Int = 3, // 3=Mute
    ): List<Pair<Int, Int>> {
        val base = UnidenSettingIdx.userKBlockModeIndex(slot1To5)
        val lo = minFreqMhz.coerceIn(23_900, 24_250)
        val hi = maxFreqMhz.coerceIn(lo, 24_250)
        val dir = direction.coerceIn(0, 2)
        val opMode = mode.coerceIn(0, 19)
        return listOf(
            (base + 2) to lo,
            (base + 3) to hi,
            (base + 1) to dir,
            base to opMode,
        )
    }

    fun optionsFor(def: UnidenSettingDef, metric: Boolean, isR4: Boolean): List<Pair<Int, String>> {
        return when (def.kind) {
            UnidenSettingKind.TOGGLE -> listOf(0 to "Off", 1 to "On")
            UnidenSettingKind.ENUM -> {
                val labels = if (isR4 && def.r4Options != null) def.r4Options else def.options
                labels.mapIndexed { idx, label -> idx to label }
            }
            UnidenSettingKind.SPEED_MPH_KMH -> {
                val lo = if (metric && def.kmhMaxVal > 0) def.kmhMinVal else def.minVal
                val hi = if (metric && def.kmhMaxVal > 0) def.kmhMaxVal else def.maxVal
                val st = if (metric && def.kmhMaxVal > 0) def.kmhStep else def.step
                val unit = if (metric) "km/h" else "mph"
                buildList {
                    if (def.allowOffZero) add(0 to "Off")
                    var cur = lo
                    while (cur <= hi) {
                        add(cur to "$cur $unit")
                        cur += st.coerceAtLeast(1)
                    }
                }
            }
            UnidenSettingKind.FREQUENCY_MHZ -> emptyList()
            UnidenSettingKind.ACTION_DANGER -> listOf(1 to (def.options.firstOrNull() ?: "Execute"))
        }
    }

    fun formatValue(def: UnidenSettingDef, value: Int, metric: Boolean, isR4: Boolean): String {
        return when (def.kind) {
            UnidenSettingKind.TOGGLE -> if (value != 0) "On" else "Off"
            UnidenSettingKind.ENUM -> {
                val labels = if (isR4 && def.r4Options != null) def.r4Options else def.options
                labels.getOrNull(value) ?: "Val $value"
            }
            UnidenSettingKind.SPEED_MPH_KMH -> {
                if (value == 0 && def.allowOffZero) "Off"
                else "$value ${if (metric) "km/h" else "mph"}"
            }
            UnidenSettingKind.FREQUENCY_MHZ -> {
                String.format(Locale.US, "%.3f GHz", value / 1000.0)
            }
            UnidenSettingKind.ACTION_DANGER -> def.options.firstOrNull() ?: "Run"
        }
    }
}

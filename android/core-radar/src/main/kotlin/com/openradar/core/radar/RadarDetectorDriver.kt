package com.openradar.core.radar

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RadarBand {
    X, K, KA, LASER, MRCD, MRCT, GATSO, K_POP, KA_POP, UNKNOWN
}

enum class RadarDirection {
    FRONT, SIDE, REAR, UNKNOWN
}

enum class MuteReason {
    NOT_MUTED,
    USER_MUTED,
    MUTE_MEMORY,
    AUTO_MUTE_MEMORY,
    BLOCKED_MUTE,
    QUIET_RIDE_MUTE,
    GPS_LOCKOUT,
    AUTO_MUTE_TIMER,
    BSD_AUTO_LOCKOUT,
    VISION_TEMP_LOCKOUT,
    TRAFFIC_SENSOR_LOCKOUT,
}

data class RadarBogey(
    val id: String,
    val band: RadarBand,
    val frequencyMhz: Double?,
    val signalStrength: Int, // 0..8 display bars
    val rawSignal: Int = 0,
    val direction: RadarDirection = RadarDirection.UNKNOWN,
    val muteReason: MuteReason = MuteReason.NOT_MUTED,
    val laserGunName: String? = null,
    val lockedOut: Boolean = false,
    val prioritized: Boolean = false,
    val muteDetail: String? = null,
    val duckGain: Float = 1.0f,
) {
    val muted: Boolean get() = muteReason != MuteReason.NOT_MUTED || lockedOut

    val frequencyLabel: String
        get() = when {
            band == RadarBand.LASER -> laserGunName ?: "LASER"
            band == RadarBand.GATSO -> "GATSO"
            frequencyMhz != null && frequencyMhz > 0.0 -> String.format(java.util.Locale.US, "%.3f GHz", frequencyMhz / 1000.0)
            else -> band.name
        }

    val muteBadgeLabel: String?
        get() = when (muteReason) {
            MuteReason.NOT_MUTED -> if (lockedOut) "LOCKED" else if (duckGain < 0.95f) "DUCKED" else null
            MuteReason.USER_MUTED -> "MUTED"
            MuteReason.MUTE_MEMORY -> "HW MUTE"
            MuteReason.AUTO_MUTE_MEMORY -> "HW AUTO"
            MuteReason.BLOCKED_MUTE -> "RULE MUTE"
            MuteReason.QUIET_RIDE_MUTE -> "QUIET RIDE"
            MuteReason.GPS_LOCKOUT -> "GPS LOCK"
            MuteReason.AUTO_MUTE_TIMER -> "AUTO MUTE"
            MuteReason.BSD_AUTO_LOCKOUT -> "BSD LOCK"
            MuteReason.VISION_TEMP_LOCKOUT -> "VISION BSD"
            MuteReason.TRAFFIC_SENSOR_LOCKOUT -> "SIGNAL K"
        }
}

enum class DetectorConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED,
}

data class DetectorStatus(
    val driverId: String = "standalone",
    val displayName: String = "Standalone",
    val modelName: String? = null,
    val firmwareVersion: String? = null,
    val voltageVolts: Double? = null,
    val connectionState: DetectorConnectionState = DetectorConnectionState.DISCONNECTED,
    val activeBogeys: List<RadarBogey> = emptyList(),
    val detectorMuted: Boolean = false,
)

/**
 * Pluggable hardware radar detector driver contract.
 * Supports Uniden R8/R8w/R4/R4w/R9 BLE GATT, Standalone mode, and future V1G2 drivers.
 */
interface RadarDetectorDriver {
    val driverId: String
    val displayName: String
    val status: StateFlow<DetectorStatus>
    val hardwareSettings: StateFlow<UnidenHardwareSettingsState>
        get() = EMPTY_HW_SETTINGS

    fun start()
    fun stop()
    fun requestMute(mute: Boolean = true)
    fun requestMuteMemory(add: Boolean = true) {}
    fun requestUserMark(add: Boolean = true) {}
    fun setDarkMode(dark: Boolean) {}
    fun refreshHardwareSettings() {}
    fun writeHardwareSetting(writeIndex: Int, value: Int): Boolean = false
    fun writeHardwareSettingsBatch(updates: List<Pair<Int, Int>>): Boolean = false

    companion object {
        private val EMPTY_HW_SETTINGS: StateFlow<UnidenHardwareSettingsState> =
            MutableStateFlow(UnidenHardwareSettingsState()).asStateFlow()
    }
}

class StandaloneDetectorDriver : RadarDetectorDriver {
    override val driverId: String = "standalone"
    override val displayName: String = "Standalone"

    private val _status = MutableStateFlow(
        DetectorStatus(
            driverId = driverId,
            displayName = displayName,
            connectionState = DetectorConnectionState.DISCONNECTED,
        ),
    )
    override val status: StateFlow<DetectorStatus> = _status.asStateFlow()

    override fun start() = Unit
    override fun stop() = Unit
    override fun requestMute(mute: Boolean) = Unit
}

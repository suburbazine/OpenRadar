package com.openradar.core.engine.settings

import com.openradar.core.engine.ar.CommaArSettings
import com.openradar.core.engine.threat.PotholeAutoMapSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class ThemeMode {
    AUTO_SUN,
    NIGHT,
    DAY;

    /** Cycles the on-screen Day/Night toggle through Night -> Auto -> Day -> Night. */
    fun nextCycle(): ThemeMode = when (this) {
        NIGHT -> AUTO_SUN
        AUTO_SUN -> DAY
        DAY -> NIGHT
    }
}

@Serializable
enum class UnitSystem {
    IMPERIAL, // MPH, miles, feet
    METRIC,   // KM/H, km, meters
}

@Serializable
enum class BackButtonAction {
    ASK,
    BACKGROUND,
    PIP,
    SHUTDOWN,
}

@Serializable
enum class SpeedLimitPosition {
    ABOVE,
    BELOW,
}

enum class SpeedingTier {
    NONE,
    CAUTION_YELLOW,
    SEVERE_RED,
}

object SpeedingEvaluator {
    /**
     * Classifies speeding severity against the posted speed limit using two configurable
     * over-limit thresholds (in active display units: MPH or KM/H).
     * Severe (red) always takes precedence when both thresholds are crossed or equal.
     */
    fun evaluate(
        currentSpeed: Int,
        speedLimit: Int?,
        cautionOffset: Int,
        severeOffset: Int,
    ): SpeedingTier {
        if (speedLimit == null || speedLimit <= 0) return SpeedingTier.NONE
        val over = currentSpeed - speedLimit
        if (over <= 0) return SpeedingTier.NONE
        val safeSevere = severeOffset.coerceAtLeast(1)
        val safeCaution = cautionOffset.coerceAtLeast(1)
        return when {
            over >= safeSevere -> SpeedingTier.SEVERE_RED
            over >= safeCaution -> SpeedingTier.CAUTION_YELLOW
            else -> SpeedingTier.NONE
        }
    }
}

@Serializable
enum class DetectorDriverMode {
    UNIDEN_BLE,
    VALENTINE_V1G2_BLE,
    STANDALONE,
}

@Serializable
enum class FrequencyRuleAction {
    MUTE,
    LOCKOUT,
    PRIORITIZE,
}

@Serializable
data class FrequencyRule(
    val id: String,
    val label: String,
    val bandName: String, // "X", "K", "KA", "MRCD", "MRCT"
    val minFreqMhz: Double,
    val maxFreqMhz: Double,
    val action: FrequencyRuleAction = FrequencyRuleAction.MUTE,
    val enabled: Boolean = true,
)

@Serializable
enum class AudioStreamMode {
    NAVIGATION,
    MEDIA,
    ALARM,
    NOTIFICATION,
}

@Serializable
enum class ToneProfile {
    TACTICAL,
    UNIDEN_CLASSIC,
    MINIMAL_CHIME,
}

@Serializable
enum class MapEngineMode {
    MAPLIBRE,
    GOOGLE_MAPS,
}

@Serializable
enum class GoogleMapLayerMode {
    TERRAIN,
    SATELLITE,
}

@Serializable
data class MapDisplaySettings(
    val mapEngine: MapEngineMode = MapEngineMode.MAPLIBRE,
    val googleMapLayerMode: GoogleMapLayerMode = GoogleMapLayerMode.TERRAIN,
    val themeMode: ThemeMode = ThemeMode.NIGHT,
    val unitSystem: UnitSystem = UnitSystem.IMPERIAL,
    val keepScreenOn: Boolean = true,
    val showRangeRings: Boolean = true,
    val rangeRingMiles: List<Double> = listOf(0.5, 1.0, 2.0),
    val mapTiltDeg: Float = 60f,
    val zoomBias: Float = 0f,
    val speedingCautionOffsetMph: Int = 5, // Pulsing yellow border threshold over PSL
    val speedingAlertOffsetMph: Int = 10,  // Pulsing red border threshold over PSL
    val speedLimitPosition: SpeedLimitPosition = SpeedLimitPosition.BELOW,
    val showRiskScoreGauge: Boolean = true,
    val showStreetName: Boolean = true,
    val topLeftOverlayClearanceDp: Int = 52, // Clears StingerLauncher 800x480 clock pill
    val backButtonAction: BackButtonAction = BackButtonAction.ASK,
    val terrainOverlayEnabled: Boolean = true,
    val buildings3dEnabled: Boolean = true,
    val weatherOverlayEnabled: Boolean = false,
    val heatmapOverlayEnabled: Boolean = true,
    val trafficOverlayEnabled: Boolean = true, // Live Google Maps traffic layer when Google Maps engine is active
)

@Serializable
data class AlertFilterSettings(
    val activationSpeedMph: Int = 0, // Suppresses non-critical alerts below this speed (0 = always alert)
    val policeRangeMiles: Double = 5.0,
    val cameraRangeMiles: Double = 2.0,
    val aircraftRangeMiles: Double = 8.0,
    val aheadConeDegrees: Double = 60.0,
    val maxReportAgeMinutes: Int = 45,
    val alertPolice: Boolean = true,
    val alertPoliceOpposite: Boolean = true,
    val alertCameras: Boolean = true,
    val alertAlprCameras: Boolean = true,
    val alertAircraft: Boolean = true,
    val patrolAircraftOnly: Boolean = true,
    val maxAircraftAltitudeFt: Int = 5_500,
    val alertHazards: Boolean = true,
    val alertAccidents: Boolean = true,
    val alertAnimals: Boolean = true,
    val alertPotholes: Boolean = false,
    val aircraftWatchlist: List<String> = emptyList(),
    val aircraftBlocklist: List<String> = emptyList(),
)

@Serializable
enum class SoftwareAutoMuteMode {
    OFF,
    DUCK,
    FULL_MUTE,
}

@Serializable
data class DetectorSettings(
    val driverMode: DetectorDriverMode = DetectorDriverMode.UNIDEN_BLE,
    val quietRideSpeedMph: Int = 25, // Software auto-mute below this speed for non-Laser bogeys
    val autoLockoutEnabled: Boolean = true,
    val autoLockoutRadiusMeters: Double = 250.0,
    val autoLockoutPasses: Int = 3,
    val v1DarkModeOnConnect: Boolean = false,
    val autoMuteKaLockoutsAllowed: Boolean = false, // Always false by default for safety
    val frequencyRules: List<FrequencyRule> = defaultFrequencyRules(),
    // Advanced Auto-Mute / Auto-Duck controls (never locks out Laser or Ka; optional post-alert auto-mute on Ka)
    val softwareAutoMuteEnabled: Boolean = true,
    val softwareAutoMuteKaEnabled: Boolean = true,
    val softwareAutoMuteMode: SoftwareAutoMuteMode = SoftwareAutoMuteMode.DUCK,
    val softwareAutoMuteDelaySec: Int = 4,
    val softwareAutoDuckGain: Float = 0.30f,
    val softwareAutoMuteMaxStrength: Int = 5,
    val rearKMuteEnabled: Boolean = false,
    val syncHardwareMuteOnFilter: Boolean = true,
    // BSD / BSM Channel Auto-Lockout controls
    val bsdAutoLockoutEnabled: Boolean = true,
    val bsdTempLockoutSeconds: Int = 120,
    val bsdPromoteToHardwareBlock: Boolean = false,
    // Vision + Radar Correlation temporary auto-lockout controls
    val visionRadarCorrelationEnabled: Boolean = true,
    val visionTempLockoutSeconds: Int = 90,
    // K-Band Traffic Signal Sensor auto-filter & permanent silencing
    val trafficSignalKFilterEnabled: Boolean = true,
    val trafficSignalFastLearnEnabled: Boolean = true,
) {
    companion object {
        fun defaultFrequencyRules(): List<FrequencyRule> = listOf(
            FrequencyRule(
                id = "bsm_k_honda",
                label = "Common K-Band BSM Filter (24.195–24.205)",
                bandName = "K",
                minFreqMhz = 24_195.0,
                maxFreqMhz = 24_205.0,
                action = FrequencyRuleAction.MUTE,
                enabled = false,
            ),
            FrequencyRule(
                id = "ka_347_priority",
                label = "Prioritize Ka 34.7 GHz (Stalker)",
                bandName = "KA",
                minFreqMhz = 34_600.0,
                maxFreqMhz = 34_800.0,
                action = FrequencyRuleAction.PRIORITIZE,
                enabled = true,
            ),
        )
    }
}

@Serializable
enum class TtsVoiceAccent(
    val displayName: String,
    val languageTag: String,
) {
    BRITISH_WRC("British (WRC)", "en-GB"),
    AUSTRALIAN("Australian", "en-AU"),
    US_ENGLISH("US English", "en-US"),
    SYSTEM_DEFAULT("System", ""),
}

@Serializable
data class AudioSettings(
    val masterMuted: Boolean = false,
    val volumeGain: Float = 1.0f,
    val streamMode: AudioStreamMode = AudioStreamMode.NAVIGATION,
    val toneProfile: ToneProfile = ToneProfile.TACTICAL,
    val duckMusicOnCritical: Boolean = true,
    val dynamicBeeperEnabled: Boolean = true,
    val ttsEnabled: Boolean = true,
    val ttsSpeakFrequency: Boolean = true,
    val ttsSpeakDistance: Boolean = true,
    val ttsVoiceAccent: TtsVoiceAccent = TtsVoiceAccent.BRITISH_WRC,
    val ttsSpeechRate: Float = 1.12f,
    val visualScreenFlashOnCritical: Boolean = true,
    val vibrateOnCritical: Boolean = true,
)

@Serializable
enum class WeatherProviderMode {
    IEM_NEXRAD,
    RAINVIEWER,
    MANIFEST,
}

@Serializable
enum class MesonetNexradLayer(
    val layerId: String,
    val displayName: String,
    val shortLabel: String,
    val refreshSeconds: Int,
) {
    MRMS_L2_HSR("q2-hsr-900913", "MRMS L2 Seamless HSR (2m)", "MRMS L2 HSR", 120),
    NEXRAD_N0Q("nexrad-n0q-900913", "NEXRAD N0Q Base Refl (5m)", "NEXRAD N0Q", 300),
    NEXRAD_EET("nexrad-eet-900913", "NEXRAD Echo Tops (5m)", "Echo Tops", 300),
    MRMS_PRECIP_1H("q2-n1p-900913", "MRMS L2 1-Hr Precip (5m)", "MRMS 1-Hr QPE", 300),
}

@Serializable
enum class RadarSmoothingMode(
    val queryTag: String,
    val displayName: String,
    val blurRadiusPx: Int,
    val optimalMaxZoom: Int,
) {
    OFF("off", "Off (Raw)", 0, 12),
    SMOOTH_4X("4x", "4x Smooth", 4, 10),
    SMOOTH_8X("8x", "8x Ultra", 8, 10),
}

@Serializable
data class WeatherSettings(
    val provider: WeatherProviderMode = WeatherProviderMode.IEM_NEXRAD,
    val nexradLayer: MesonetNexradLayer = MesonetNexradLayer.MRMS_L2_HSR,
    val nexradSiteCode: String = "", // Optional 3-letter WSR-88D site (e.g. ILN, CLE) for 0.25 km single-site N0B; blank = CONUS mosaic
    val smoothingMode: RadarSmoothingMode = RadarSmoothingMode.SMOOTH_4X,
    val overlayOpacity: Float = 0.65f,
)

@Serializable
enum class DrivingMode {
    RADAR_ONLY,
    NAVIGATION,
    RALLY_COPILOT,
    NAV_AND_RALLY,
}

@Serializable
data class SavedDestination(
    val id: String,
    val name: String,
    val subtitle: String = "",
    val lat: Double,
    val lon: Double,
    val lastUsedMs: Long = 0L,
    val googlePlaceId: String? = null,
)

@Serializable
data class NavigationSettings(
    val drivingMode: DrivingMode = DrivingMode.RADAR_ONLY,
    val voiceGuidanceEnabled: Boolean = true,
    val carPlayHudBridgeEnabled: Boolean = true,
    val autoNaviBroadcastEnabled: Boolean = true,
    val autoRerouteEnabled: Boolean = true,
    val osrmBaseUrl: String = "https://router.project-osrm.org",
    val googleRoutesTrafficRefreshSec: Int = 180, // Periodic live traffic ETA & polyline refresh while navigating in Google Maps mode (0 = off)
    val savedDestinations: List<SavedDestination> = emptyList(),
)

@Serializable
data class RallyCopilotSettings(
    val enabled: Boolean = false,
    val voiceCalloutsEnabled: Boolean = true,
    val speakTurnRateDegPerSec: Boolean = false, // Deprecated: retained for legacy JSON compatibility
    val speakAdvisorySpeed: Boolean = true, // Announces corner speed only when approaching too fast for targetLateralG
    val callStopSigns: Boolean = true,
    val callYieldAndSignals: Boolean = true,
    val callIntersections: Boolean = true,
    val lookaheadSeconds: Float = 4.5f, // Scales callout lead distance with vehicle speed (severity-capped)
    val maxCalloutGrade: Int = 5, // 1=only sharpest, 6=all gentle sweeps
    val targetLateralG: Float = 0.40f, // Max permitted cornering lateral G (0.25g..1.10g) for overspeed warnings
)

@Serializable
data class VoiceSettings(
    val carAssistButtonEnabled: Boolean = true,
    val handsFreeWakeWordEnabled: Boolean = false,
    val wakePhrase: String = "Hey Radar",
    val preferOfflineRecognition: Boolean = true,
)

@Serializable
data class SabreSettings(
    val enabled: Boolean = true,
    val selectedPackageName: String = "",
    val fetchRadiusMiles: Double = 10.0,
    val pollIntervalSeconds: Int = 45,
    val alternativeStartupEnabled: Boolean = false,
    val autoReportEnabled: Boolean = true,
    val autoReportLaser: Boolean = true,
    val autoReportKa: Boolean = true,
    val autoReportKaMinStrength: Int = 6, // 4..8 scale (default 6/8 strong Ka)
    val autoReportKaSustainMs: Long = 1_200L, // Anti-glitch sustain window for Ka (Laser & 8/8 peak fire immediately)
    val autoReportPoliceHidden: Boolean = false, // false = POLICE_VISIBLE, true = POLICE_HIDING
    val autoConfirmNearbyPolice: Boolean = true, // Confirm existing wzSabre police within 400m instead of duplicating
    val autoReportCooldownSeconds: Int = 180,
    val announceAutoReportsTts: Boolean = true,
    val dryRunTestMode: Boolean = false, // SABRE v1.2 test=true dry-run mode
)

@Serializable
data class AutomationSettings(
    val directRaceBoxBleEnabled: Boolean = true,
    val autoStartOnBluetooth: Boolean = false,
    val autoStartBluetoothDeviceName: String = "",
    val launchFloatingHudOnBackground: Boolean = false,
    val customExCamPath: String = "",
    val autoCheckUpdatesOnLaunch: Boolean = true,
    val autoDownloadUpdates: Boolean = true,
    val updateRepoSlug: String = "suburbazine/OpenRadar",
)

@Serializable
data class SettingsProfile(
    val id: String,
    val name: String,
    val triggerBluetoothName: String? = null,
    val triggerAndroidAuto: Boolean = false,
    val display: MapDisplaySettings = MapDisplaySettings(),
    val alerts: AlertFilterSettings = AlertFilterSettings(),
    val detector: DetectorSettings = DetectorSettings(),
    val audio: AudioSettings = AudioSettings(),
)

@Serializable
data class AlertHistoryEntry(
    val id: String,
    val timestampMs: Long,
    val kind: String,
    val severity: String,
    val title: String,
    val subtitle: String,
    val lat: Double,
    val lon: Double,
    val speedMph: Int,
)

@Serializable
data class LocalSightingRecord(
    val lat: Double,
    val lon: Double,
    val kind: String,
    val epochMs: Long,
    val hourOfDay: Int,
    val dayOfWeek: Int, // 1=Sun..7=Sat
)

@Serializable
data class OpenRadarSettings(
    val schemaVersion: Int = 1,
    val activeProfileId: String = "default",
    val display: MapDisplaySettings = MapDisplaySettings(),
    val alerts: AlertFilterSettings = AlertFilterSettings(),
    val detector: DetectorSettings = DetectorSettings(),
    val audio: AudioSettings = AudioSettings(),
    val weather: WeatherSettings = WeatherSettings(),
    val navigation: NavigationSettings = NavigationSettings(),
    val rally: RallyCopilotSettings = RallyCopilotSettings(),
    val sabre: SabreSettings = SabreSettings(),
    val voice: VoiceSettings = VoiceSettings(),
    val automation: AutomationSettings = AutomationSettings(),
    val commaAr: CommaArSettings = CommaArSettings(),
    val potholeAutoMap: PotholeAutoMapSettings = PotholeAutoMapSettings(),
    val profiles: List<SettingsProfile> = defaultProfiles(),
) {
    companion object {
        fun defaultProfiles(): List<SettingsProfile> = listOf(
            SettingsProfile(
                id = "highway_cruise",
                name = "Highway Cruise",
                alerts = AlertFilterSettings(
                    activationSpeedMph = 35,
                    policeRangeMiles = 6.0,
                    aircraftRangeMiles = 10.0,
                    alertPotholes = false,
                ),
                detector = DetectorSettings(quietRideSpeedMph = 35),
            ),
            SettingsProfile(
                id = "city_stealth",
                name = "City Stealth",
                alerts = AlertFilterSettings(
                    activationSpeedMph = 20,
                    policeRangeMiles = 2.0,
                    cameraRangeMiles = 1.5,
                    alertAircraft = false,
                    alertPotholes = true,
                ),
                detector = DetectorSettings(quietRideSpeedMph = 25),
                audio = AudioSettings(dynamicBeeperEnabled = false, toneProfile = ToneProfile.MINIMAL_CHIME),
            ),
            SettingsProfile(
                id = "max_awareness",
                name = "Max Awareness",
                alerts = AlertFilterSettings(
                    activationSpeedMph = 0,
                    policeRangeMiles = 8.0,
                    cameraRangeMiles = 3.0,
                    aircraftRangeMiles = 12.0,
                    patrolAircraftOnly = false,
                    alertPotholes = true,
                ),
                detector = DetectorSettings(quietRideSpeedMph = 0),
                audio = AudioSettings(volumeGain = 1.35f, dynamicBeeperEnabled = true),
            ),
        )
    }
}

object SettingsCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun stripBom(raw: String): String = raw.removePrefix("\uFEFF").trim()

    fun parse(rawJson: String): Result<OpenRadarSettings> = runCatching {
        json.decodeFromString<OpenRadarSettings>(stripBom(rawJson))
    }

    fun encode(settings: OpenRadarSettings): String = json.encodeToString(settings)
}

package com.openradar.app.engine

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.openradar.app.BuildConfig
import com.openradar.app.ar.CommaArClient
import com.openradar.app.ar.CommaDashcamRecorder
import com.openradar.app.ar.TboxThermalMonitor
import com.openradar.app.ar.TboxVisionEngine
import com.openradar.app.navigation.CarPlayHudBridge
import com.openradar.app.offline.OfflineDownloadProgress
import com.openradar.app.offline.OfflineMapRegionManager
import com.openradar.app.ui.map.GoogleMapsAvailability
import com.openradar.app.ui.map.GoogleMapsCapability
import com.openradar.app.update.ApkUpdateManager
import com.openradar.app.voice.HandsFreeVoiceListener
import com.openradar.app.voice.VoiceListenMode
import com.openradar.app.voice.VoiceListenerState
import com.openradar.core.audio.PriorityAudioRouter
import com.openradar.core.audio.TtsEngineState
import com.openradar.core.data.ManifestLoadState
import com.openradar.core.data.ManifestRepository
import com.openradar.core.data.adsb.AdsbAircraftProvider
import com.openradar.core.data.cameras.ExCamCameraLoader
import com.openradar.core.data.crowdsourced.CrowdsourcedAlertProvider
import com.openradar.core.data.navigation.NavigationDataRepository
import com.openradar.core.data.offline.OfflineRegionPackMeta
import com.openradar.core.data.offline.OfflineRegionPackStore
import com.openradar.core.data.overpass.OverpassClient
import com.openradar.core.data.rally.RallyCorridorData
import com.openradar.core.data.rally.RallyCorridorProvider
import com.openradar.core.data.roads.RoadsAndCamerasProvider
import com.openradar.core.data.sabre.SabrePluginClient
import com.openradar.core.data.sabre.SabrePluginState
import com.openradar.core.data.sabre.SabreReportType
import com.openradar.core.data.settings.SettingsRepository
import com.openradar.core.data.storage.LearnedPotholeStore
import com.openradar.core.data.update.GitHubReleaseUpdater
import com.openradar.core.data.update.UpdateState
import com.openradar.core.data.weather.ResolvedWeatherTiles
import com.openradar.core.data.weather.WeatherTileResolver
import com.openradar.core.engine.ar.ArCameraLens
import com.openradar.core.engine.ar.ArCameraModel
import com.openradar.core.engine.ar.ArDisplayMode
import com.openradar.core.engine.ar.ArModeArbiter
import com.openradar.core.engine.ar.ArViewport
import com.openradar.core.engine.ar.CommaArCodec
import com.openradar.core.engine.ar.CommaArConnectionStatus
import com.openradar.core.engine.ar.CommaArLinkState
import com.openradar.core.engine.ar.CommaArTelemetry
import com.openradar.core.engine.ar.CommaLeadAssistEngine
import com.openradar.core.engine.ar.CommaLeadAssistState
import com.openradar.core.engine.ar.DashcamStatusState
import com.openradar.core.engine.ar.EnforcementPostPassHoldTracker
import com.openradar.core.engine.ar.LeadAssistAlert
import com.openradar.core.engine.ar.LeadAssistAlertKind
import com.openradar.core.engine.ar.LeadAssistSeverity
import com.openradar.core.engine.ar.MultiEntityTracker
import com.openradar.core.engine.ar.MultiEntityTrackingSnapshot
import com.openradar.core.engine.ar.PathIntersectKind
import com.openradar.core.engine.ar.RawEntityObservation
import com.openradar.core.engine.ar.TboxAssistUplinkPayload
import com.openradar.core.engine.ar.TboxBridgeLinkStatus
import com.openradar.core.engine.ar.TboxTacticalSynthesizer
import com.openradar.core.engine.ar.TboxThermalState
import com.openradar.core.engine.ar.TboxVisionSnapshot
import com.openradar.core.engine.ar.VisualNavStatus
import com.openradar.core.engine.ar.VisualOpticalFlowEstimator
import com.openradar.core.engine.ar.VisualRoadNavigationEngine
import com.openradar.core.engine.ar.VisionRoi
import com.openradar.core.engine.kinematics.KinematicInterpolator
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.NavRoute
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import com.openradar.core.engine.navigation.SearchPlaceResult
import com.openradar.core.engine.rally.RallyCopilotState
import com.openradar.core.engine.rally.RallyPacenoteEngine
import com.openradar.core.engine.rally.RallyRoadSegment
import com.openradar.core.engine.rally.RallyRoadSign
import com.openradar.core.engine.rally.RallySignKind
import com.openradar.core.engine.risk.RiskScoreEstimator
import com.openradar.core.engine.settings.AlertHistoryEntry
import com.openradar.core.engine.settings.DetectorDriverMode
import com.openradar.core.engine.settings.DrivingMode
import com.openradar.core.engine.settings.FrequencyRule
import com.openradar.core.engine.settings.LocalSightingRecord
import com.openradar.core.engine.settings.GoogleMapLayerMode
import com.openradar.core.engine.settings.MapEngineMode
import com.openradar.core.engine.settings.OpenRadarSettings
import com.openradar.core.engine.settings.SavedDestination
import com.openradar.core.engine.settings.ThemeMode
import com.openradar.core.engine.settings.UnitSystem
import com.openradar.core.engine.settings.WeatherSettings
import com.openradar.core.engine.threat.AircraftTrack
import com.openradar.core.engine.threat.AutoPoliceAction
import com.openradar.core.engine.threat.AutoPoliceReporter
import com.openradar.core.engine.threat.CrowdsourcedAlertRecord
import com.openradar.core.engine.threat.DetectorBogeyInput
import com.openradar.core.engine.threat.FixedCameraRecord
import com.openradar.core.engine.threat.PotholeAutoMapEngine
import com.openradar.core.engine.threat.PotholeAutoMapTelemetry
import com.openradar.core.engine.threat.PotholeEventKind
import com.openradar.core.engine.threat.ThreatFusionEngine
import com.openradar.core.engine.time.AstronomicalThemeSolver
import com.openradar.core.engine.voice.VoiceCommand
import com.openradar.core.engine.voice.VoiceCommandParser
import com.openradar.core.gps.HybridGpsArbitrator
import com.openradar.core.gps.RaceBoxBleClient
import com.openradar.core.gps.RawGpsFix
import com.openradar.core.gps.SystemLocationSource
import com.openradar.core.radar.DetectorConnectionState
import com.openradar.core.radar.DetectorStatus
import com.openradar.core.radar.FrequencyRuleEngine
import com.openradar.core.radar.GpsLockoutStore
import com.openradar.core.radar.LockoutCategory
import com.openradar.core.radar.LockoutEntry
import com.openradar.core.radar.MuteReason
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarBogey
import com.openradar.core.radar.RadarDetectorDriver
import com.openradar.core.radar.RadarDirection
import com.openradar.core.radar.RadarVisionContext
import com.openradar.core.radar.SmartRadarFilterEngine
import com.openradar.core.radar.StandaloneDetectorDriver
import com.openradar.core.radar.TemporaryRadarLockout
import com.openradar.core.radar.UnidenBleDriver
import com.openradar.core.radar.UnidenHardwareSettingsState
import com.openradar.core.radar.UnidenSettingsCodec
import com.openradar.core.radar.ValentineV1G2BleDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Single-source-of-truth engine coordinator shared across MainActivity,
 * Obsidian Settings Studio, Floating HUD Overlay Service, and Android Auto CarAppService.
 */
class RadarEngineController(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val manifestRepository = ManifestRepository(appContext)
    val settingsRepository = SettingsRepository(appContext)
    val audioRouter = PriorityAudioRouter(appContext)
    val interpolator = KinematicInterpolator()
    val lockoutStore = GpsLockoutStore(File(appContext.filesDir, "gps_lockouts.json"))
    private val smartFilterEngine = SmartRadarFilterEngine(lockoutStore)

    private val overpassClient = OverpassClient()
    val offlinePackStore = OfflineRegionPackStore(File(appContext.filesDir, "offline_regions"), overpassClient)
    val offlineMapManager = OfflineMapRegionManager(appContext, offlinePackStore)

    private val arbitrator = HybridGpsArbitrator()
    private val gpsArbLock = Any()
    private val visualRoadNavEngine = VisualRoadNavigationEngine()
    private val opticalFlowEstimator = VisualOpticalFlowEstimator()
    private val _visualNavState = MutableStateFlow(VisualNavStatus())
    val visualNavState: StateFlow<VisualNavStatus> = _visualNavState.asStateFlow()
    private val lastPosePrefs by lazy {
        appContext.getSharedPreferences("openradar_last_pose", Context.MODE_PRIVATE)
    }
    @Volatile private var lastPersistedPoseMs: Long = 0L
    @Volatile private var lastVisualMapContextRefreshMs: Long = 0L
    @Volatile private var lastVisualNavUiPushMs: Long = 0L
    @Volatile private var lastLoggedVisualNavActive: Boolean = false
    private val roadsAndCamerasProvider = RoadsAndCamerasProvider(
        offlinePackStore = offlinePackStore,
        overpassClient = overpassClient,
    )
    private val adsbProvider = AdsbAircraftProvider()
    private val crowdsourcedProvider = CrowdsourcedAlertProvider()
    private val autoPoliceReporter = AutoPoliceReporter()
    private val sabreClient = SabrePluginClient(appContext) { alerts ->
        onSabreAlertsReceived(alerts)
    }
    private val voiceListener = HandsFreeVoiceListener(
        context = appContext,
        onWakeTriggered = {
            audioRouter.playReadyChime()
            emitSabreFeedback("Listening...")
        },
        onCommandText = { spoken, fromManualMic ->
            executeVoiceQuery(spoken, fallbackToNavigation = fromManualMic)
        },
    )
    private val weatherTileResolver = WeatherTileResolver()
    private val releaseUpdater = GitHubReleaseUpdater()
    private val navigationRepository = NavigationDataRepository(File(appContext.filesDir, "active_route_cache.json"))
    private val navigationGuidance = NavigationGuidanceEngine()
    private val rallyCorridorProvider = RallyCorridorProvider(
        offlineStore = offlinePackStore,
        overpassClient = overpassClient,
    )
    private val rallyPacenoteEngine = RallyPacenoteEngine()
    private val carPlayHudBridge = CarPlayHudBridge(appContext)
    private val thermalMonitor = TboxThermalMonitor(appContext)
    private val multiEntityTracker = MultiEntityTracker()
    private val _multiEntityState = MutableStateFlow(MultiEntityTrackingSnapshot())
    val multiEntityState: StateFlow<MultiEntityTrackingSnapshot> = _multiEntityState.asStateFlow()
    val thermalState: StateFlow<TboxThermalState> = thermalMonitor.state
    @Volatile private var lastPathIntersectAudioMs: Long = 0L
    @Volatile private var lastPathIntersectKind: PathIntersectKind = PathIntersectKind.NONE
    @Volatile private var lastThermalPollMs: Long = 0L

    private val tboxVisionEngine = TboxVisionEngine(
        appContext = appContext,
        onSnapshotUpdated = ::handleVisionSnapshotUpdated,
        onEntityObservations = ::handleEntityObservations,
        thermalStateProvider = { thermalMonitor.state.value },
    )
    val dashcamRecorder = CommaDashcamRecorder(appContext)
    val dashcamState: StateFlow<DashcamStatusState> = dashcamRecorder.state

    val commaArClient = CommaArClient(
        appContext = appContext,
        onTelemetrySample = ::handleCommaTelemetrySample,
        onConnectionLost = ::handleCommaDisconnected,
        onVisionArgbFrame = ::handleHeadlessVisionArgbFrame,
        onStrobeArgbFrame = ::handleHeadlessStrobeArgbFrame,
        onVisionSignOcrArgb = ::handleHeadlessSignOcrArgbFrame,
        onVisionSignBurstJob = ::handleHeadlessSignBurstJob,
        onAssistAck = ::handleBridgeAssistAck,
        onRawVideoPacket = dashcamRecorder::onVideoPacket,
        onCapabilitiesUpdated = { scope.launch { refreshArModeAndLens() } },
    )
    private val arModeArbiter = ArModeArbiter()
    private val leadAssistLock = Any()
    private val leadAssistEngine = CommaLeadAssistEngine()
    private var lastLoggedNativeRadarAvailable: Boolean? = null
    private var lastLoggedNativeRadarErrors: List<String> = emptyList()
    private var lastLoggedVehicleSensorSig: String? = null
    private var leadAssistPreviewJob: Job? = null
    private val bridgeLock = Any()
    private val enforcementHoldTracker = EnforcementPostPassHoldTracker()
    private var bridgeSeq: Long = 0L
    private var lastBridgeSendMs: Long = 0L
    private var lastBridgeSig: String = ""
    private var lastEmergencyAudioMs: Long = 0L
    private var lastHazardAudioMs: Long = 0L
    @Volatile private var lastOsmSpeedLimitMps: Double? = null
    @Volatile private var lastOsmSpeedLimitExplicit: Boolean = false
    @Volatile private var lastOsmSpeedLimitConfirmedAtMs: Long = 0L
    @Volatile private var lastOsmSpeedLimitCarriedOver: Boolean = false
    @Volatile private var lastOsmStreetName: String? = null
    @Volatile private var lastLoggedRoadPslKey: String? = null
    @Volatile private var activeOcrSpeedMph: Int = 0
    @Volatile private var activeOcrSpeedAtMs: Long = 0L
    @Volatile private var activeOcrStreetName: String? = null

    // Permanent IMU Pothole Auto-Mapping Engine (RaceBox 25 Hz IMU primary + Android accelerometer fallback)
    private val learnedPotholeStore = LearnedPotholeStore(appContext)
    private val potholeAutoMapEngine = PotholeAutoMapEngine(learnedPotholeStore.load())
    private val _potholeTelemetry = MutableStateFlow(potholeAutoMapEngine.telemetrySnapshot())
    val potholeTelemetry: StateFlow<PotholeAutoMapTelemetry> = _potholeTelemetry.asStateFlow()
    @Volatile private var lastRaceBoxImuMs: Long = 0L
    @Volatile private var lastPotholeUiPushMs: Long = 0L
    private val sensorManager: SensorManager? =
        appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var deviceAccelRegistered = false
    private val deviceAccelListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (_simulationEnabled.value) return
            val nowMs = System.currentTimeMillis()
            // Defer cleanly to 25 Hz RaceBox IMU whenever RaceBox IMU is actively streaming
            if ((nowMs - lastRaceBoxImuMs) <= 1_500L) return
            if (event.values.size < 3) return
            val axG = event.values[0].toDouble() / 9.80665
            val ayG = event.values[1].toDouble() / 9.80665
            val azG = event.values[2].toDouble() / 9.80665
            processImuSample(
                axG = axG,
                ayG = ayG,
                azG = azG,
                sampleNanos = event.timestamp,
                nowMs = nowMs,
                pose = _engineState.value.pose,
                imuSource = "DEVICE IMU",
            )
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val standaloneDriver = StandaloneDetectorDriver()
    private val unidenDriver = UnidenBleDriver(
        context = appContext,
        lockoutStore = lockoutStore,
        currentPositionProvider = { interpolator.sampleAt(SystemClock.elapsedRealtimeNanos())?.position },
    )
    private val v1g2Driver = ValentineV1G2BleDriver(
        context = appContext,
        lockoutStore = lockoutStore,
        currentPositionProvider = { interpolator.sampleAt(SystemClock.elapsedRealtimeNanos())?.position },
        darkModeOnConnectProvider = { settings.value.detector.v1DarkModeOnConnect },
    )

    val settings: StateFlow<OpenRadarSettings> = settingsRepository.settings
    val sightings: StateFlow<List<LocalSightingRecord>> = settingsRepository.sightings
    val alertLog: StateFlow<List<AlertHistoryEntry>> = settingsRepository.alertLog
    val manifestState: StateFlow<ManifestLoadState> = manifestRepository.state

    private val _engineState = MutableStateFlow(EngineState())
    val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

    private val _detectorStatus = MutableStateFlow(DetectorStatus())
    val detectorStatus: StateFlow<DetectorStatus> = _detectorStatus.asStateFlow()

    val unidenHardwareSettings: StateFlow<UnidenHardwareSettingsState> = unidenDriver.hardwareSettings

    private val _activeTempLockouts = MutableStateFlow<List<TemporaryRadarLockout>>(emptyList())
    val activeTempLockouts: StateFlow<List<TemporaryRadarLockout>> = _activeTempLockouts.asStateFlow()

    private val _smartFilterSafetyOverride = MutableStateFlow(false)
    val smartFilterSafetyOverride: StateFlow<Boolean> = _smartFilterSafetyOverride.asStateFlow()

    private val detectorFilterLock = Any()
    @Volatile private var lastRawDetectorStatus: DetectorStatus = DetectorStatus()

    private val _lockoutEntries = MutableStateFlow(lockoutStore.allEntries())
    val lockoutEntries: StateFlow<List<LockoutEntry>> = _lockoutEntries.asStateFlow()

    private val _lockoutCount = MutableStateFlow(lockoutStore.activeLockouts().size)
    val lockoutCount: StateFlow<Int> = _lockoutCount.asStateFlow()

    private val _exCamCount = MutableStateFlow(0)
    val exCamCount: StateFlow<Int> = _exCamCount.asStateFlow()

    private val _simulationEnabled = MutableStateFlow(false)
    val simulationEnabled: StateFlow<Boolean> = _simulationEnabled.asStateFlow()

    private val _externalBridgeDetected = MutableStateFlow(false)
    val externalBridgeDetected: StateFlow<Boolean> = _externalBridgeDetected.asStateFlow()

    private val _resolvedWeatherTileUrl = MutableStateFlow<String?>(null)
    val resolvedWeatherTileUrl: StateFlow<String?> = _resolvedWeatherTileUrl.asStateFlow()

    private val _weatherResolution = MutableStateFlow(ResolvedWeatherTiles())
    val weatherResolution: StateFlow<ResolvedWeatherTiles> = _weatherResolution.asStateFlow()

    private val _weatherRefreshing = MutableStateFlow(false)
    val weatherRefreshing: StateFlow<Boolean> = _weatherRefreshing.asStateFlow()

    private var weatherRefreshJob: Job? = null
    private var weatherLoopJob: Job? = null
    @Volatile private var lastWeatherResolveKey: String = ""

    private val _floatingHudRunning = MutableStateFlow(false)
    val floatingHudRunning: StateFlow<Boolean> = _floatingHudRunning.asStateFlow()

    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState: StateFlow<UpdateState> = _updateState.asStateFlow()

    private val _navigationState = MutableStateFlow(ActiveNavigationState())
    val navigationState: StateFlow<ActiveNavigationState> = _navigationState.asStateFlow()

    private val _rallyState = MutableStateFlow(RallyCopilotState())
    val rallyState: StateFlow<RallyCopilotState> = _rallyState.asStateFlow()

    private val _searchResults = MutableStateFlow<List<SearchPlaceResult>>(emptyList())
    val searchResults: StateFlow<List<SearchPlaceResult>> = _searchResults.asStateFlow()

    private val _searchBusy = MutableStateFlow(false)
    val searchBusy: StateFlow<Boolean> = _searchBusy.asStateFlow()

    private val _searchError = MutableStateFlow<String?>(null)
    val searchError: StateFlow<String?> = _searchError.asStateFlow()

    val offlineRegions: StateFlow<List<OfflineRegionPackMeta>> = offlineMapManager.regions
    val offlineDownloadProgress: StateFlow<OfflineDownloadProgress> = offlineMapManager.progress

    val sabreState: StateFlow<SabrePluginState> = sabreClient.state
    val voiceState: StateFlow<VoiceListenerState> = voiceListener.state
    val ttsState: StateFlow<TtsEngineState> = audioRouter.ttsState
    val commaArState: StateFlow<CommaArLinkState> = commaArClient.state
    private val _leadAssistState = MutableStateFlow(CommaLeadAssistState())
    val leadAssistState: StateFlow<CommaLeadAssistState> = _leadAssistState.asStateFlow()
    val visionState: StateFlow<TboxVisionSnapshot> = tboxVisionEngine.snapshot
    private val _bridgeLinkStatus = MutableStateFlow(TboxBridgeLinkStatus())
    val bridgeLinkStatus: StateFlow<TboxBridgeLinkStatus> = _bridgeLinkStatus.asStateFlow()
    private val _liveAircraftTracks = MutableStateFlow<List<AircraftTrack>>(emptyList())
    val liveAircraftTracks: StateFlow<List<AircraftTrack>> = _liveAircraftTracks.asStateFlow()
    private val _arManualDisplayOverride = MutableStateFlow<ArDisplayMode?>(null)
    private val _effectiveArDisplayMode = MutableStateFlow(ArDisplayMode.OFF)
    val effectiveArDisplayMode: StateFlow<ArDisplayMode> = _effectiveArDisplayMode.asStateFlow()
    private val _arHealthTestBusy = MutableStateFlow(false)
    val arHealthTestBusy: StateFlow<Boolean> = _arHealthTestBusy.asStateFlow()
    private val _arHealthTestResult = MutableStateFlow<String?>(null)
    val arHealthTestResult: StateFlow<String?> = _arHealthTestResult.asStateFlow()
    private val _sabreFeedback = MutableStateFlow<Pair<Long, String>?>(null)
    val sabreFeedback: StateFlow<Pair<Long, String>?> = _sabreFeedback.asStateFlow()

    private var startupUpdateChecked = false
    private var updateJob: Job? = null
    private var navRouteJob: Job? = null
    private var searchJob: Job? = null

    @Volatile private var liveRallyCorridor: RallyCorridorData = RallyCorridorData("Standby", emptyList(), emptyList())
    val googleMapsCapability: GoogleMapsCapability = GoogleMapsAvailability.check(appContext)

    fun isGoogleMapsEngineActive(cfg: OpenRadarSettings = settings.value): Boolean =
        cfg.display.mapEngine == MapEngineMode.GOOGLE_MAPS && googleMapsCapability.isReady

    @Volatile private var lastNavRallyEvalMs: Long = 0L
    @Volatile private var lastTrafficRefreshMs: Long = 0L

    // Cached live feed records for deterministic ThreatFusionEngine execution
    @Volatile private var livePmTilesCameras: List<FixedCameraRecord> = emptyList()
    @Volatile private var customExCamCameras: List<FixedCameraRecord> = emptyList()
    @Volatile private var liveAircraft: List<AircraftTrack> = emptyList()
    @Volatile private var liveHttpCrowdsourced: List<CrowdsourcedAlertRecord> = emptyList()
    @Volatile private var liveSabreAlerts: List<CrowdsourcedAlertRecord> = emptyList()
    @Volatile private var liveCrowdsourced: List<CrowdsourcedAlertRecord> = emptyList()
    @Volatile private var lastSabrePollMs: Long = 0L
    private var lastSabreEnabled: Boolean = false
    private var lastSabrePackage: String = ""
    @Volatile private var acknowledgedThreatIds: MutableSet<String> = HashSet()
    @Volatile private var lastFusionMs: Long = 0L
    @Volatile private var activeDriverMode: DetectorDriverMode = settingsRepository.settings.value.detector.driverMode

    private var started = false
    private var watchdogJob: Job? = null
    private var dataLoopJob: Job? = null
    private var roadsFetchJob: Job? = null
    private var adsbFetchJob: Job? = null
    private var crowdFetchJob: Job? = null
    private var rallyFetchJob: Job? = null
    private var beeperJob: Job? = null
    private var simJob: Job? = null

    private val activeDriver: RadarDetectorDriver
        get() = when (settings.value.detector.driverMode) {
            DetectorDriverMode.UNIDEN_BLE -> unidenDriver
            DetectorDriverMode.VALENTINE_V1G2_BLE -> v1g2Driver
            DetectorDriverMode.STANDALONE -> standaloneDriver
        }

    private val systemLocationSource = SystemLocationSource(appContext) { fix ->
        if (!_simulationEnabled.value) handleRawFix(fix)
    }

    private val raceBoxBleClient = RaceBoxBleClient(
        context = appContext,
        onFix = { fix -> if (!_simulationEnabled.value) handleRawFix(fix) },
        onLinkStateChanged = { active, _ -> arbitrator.setBleLinkActive(active) },
    )

    init {
        applySettingsToSubsystems(settingsRepository.settings.value, initial = true)
        restorePersistedPoseSeed()

        // Restore cached active route across quick ignition-off pit stops (< 4h old)
        // Enforce Google Maps Platform ToS §15.2: never restore a Google route onto MapLibre!
        navigationRepository.loadCachedRoute()?.let { cached ->
            val ageOk = (System.currentTimeMillis() - cached.createdAtMs) < 4 * 3_600_000L
            val tosCompliant = cached.provider != NavRoute.PROVIDER_GOOGLE || isGoogleMapsEngineActive()
            if (ageOk && tosCompliant) {
                navigationGuidance.startRoute(cached)
                lastTrafficRefreshMs = cached.createdAtMs
                _navigationState.value = ActiveNavigationState(
                    route = cached,
                    currentStep = cached.steps.getOrNull(1) ?: cached.steps.firstOrNull(),
                    nextStep = cached.steps.getOrNull(2),
                    remainingRouteMeters = cached.totalDistanceMeters,
                    remainingDurationSeconds = cached.totalDurationSeconds,
                    trafficDelaySeconds = (cached.totalDurationSeconds - cached.staticDurationSeconds).coerceAtLeast(0.0),
                    etaEpochMs = System.currentTimeMillis() + (cached.totalDurationSeconds * 1000.0).toLong(),
                )
            }
        }

        scope.launch {
            settingsRepository.settings.collect { cfg ->
                applySettingsToSubsystems(cfg, initial = false)
            }
        }
        scope.launch {
            manifestRepository.state.collect { ms ->
                roadsAndCamerasProvider.configure(ms.manifest.roadsPsl, ms.manifest.cameras)
                if (ms.manifest.crowdsourced.allowExternalPlugins) {
                    crowdsourcedProvider.registerExternalPluginReceiver(appContext)
                } else {
                    crowdsourcedProvider.unregisterExternalPluginReceiver()
                }
                _engineState.update {
                    it.copy(manifestName = ms.manifest.name, manifestUrl = ms.sourceUrl)
                }
                refreshWeatherUrlAsync()
            }
        }
        scope.launch {
            offlineMapManager.regions.collect {
                if (settings.value.rally.enabled) {
                    refreshRallyCorridorAsync(forceRefresh = true)
                }
            }
        }
        scope.launch {
            unidenDriver.status.collect { ds ->
                if (settings.value.detector.driverMode == DetectorDriverMode.UNIDEN_BLE && !_simulationEnabled.value) {
                    applyDetectorStatus(ds)
                }
            }
        }
        scope.launch {
            v1g2Driver.status.collect { ds ->
                if (settings.value.detector.driverMode == DetectorDriverMode.VALENTINE_V1G2_BLE && !_simulationEnabled.value) {
                    applyDetectorStatus(ds)
                }
            }
        }
        scope.launch {
            standaloneDriver.status.collect { ds ->
                if (settings.value.detector.driverMode == DetectorDriverMode.STANDALONE && !_simulationEnabled.value) {
                    applyDetectorStatus(ds)
                }
            }
        }
    }

    fun updateSettings(transform: (OpenRadarSettings) -> OpenRadarSettings) {
        settingsRepository.update(transform)
    }

    fun applyProfile(profileId: String): Boolean = settingsRepository.applyProfile(profileId)

    fun saveCurrentAsProfile(name: String, btTrigger: String? = null, autoTrigger: Boolean = false) {
        settingsRepository.saveCurrentAsProfile(name, btTrigger, autoTrigger)
    }

    fun deleteProfile(profileId: String) = settingsRepository.deleteProfile(profileId)

    fun resetAllSettings() = settingsRepository.resetToDefaults()

    fun exportSettingsJson(): String = settingsRepository.exportSettingsJson()

    fun importSettingsJson(rawJson: String): Result<OpenRadarSettings> =
        settingsRepository.importSettingsJson(rawJson)

    fun clearAlertLog() = settingsRepository.clearAlertLog()

    /**
     * Checks GitHub Releases for a newer OpenRadar APK.
     * When [autoDownload] is true (default), immediately streams & SHA-256 verifies the new APK.
     * When [triggerInstallWhenReady] is true (manual tap), launches the Android installer right away.
     */
    fun checkForUpdates(
        autoDownload: Boolean = settings.value.automation.autoDownloadUpdates,
        triggerInstallWhenReady: Boolean = false,
    ) {
        if (updateJob?.isActive == true) return
        val repoSlug = settings.value.automation.updateRepoSlug
        updateJob = scope.launch(Dispatchers.IO) {
            _updateState.value = UpdateState.Checking
            val latestRes = releaseUpdater.fetchLatestRelease(repoSlug)
            val release = latestRes.getOrElse { err ->
                _updateState.value = UpdateState.Failed(err.message ?: "Update check failed")
                return@launch
            }
            if (!GitHubReleaseUpdater.isNewerVersion(release.tagName, BuildConfig.VERSION_NAME)) {
                _updateState.value = UpdateState.UpToDate(BuildConfig.VERSION_NAME, System.currentTimeMillis())
                return@launch
            }
            _updateState.value = UpdateState.Available(release)
            if (!autoDownload) return@launch

            downloadReleaseInternal(release, triggerInstallWhenReady)
        }
    }

    fun downloadAvailableUpdate(triggerInstallWhenReady: Boolean = true) {
        val current = _updateState.value
        val release = when (current) {
            is UpdateState.Available -> current.release
            is UpdateState.ReadyToInstall -> {
                installReadyUpdate()
                return
            }
            else -> return
        }
        if (updateJob?.isActive == true) return
        updateJob = scope.launch(Dispatchers.IO) {
            downloadReleaseInternal(release, triggerInstallWhenReady)
        }
    }

    fun installReadyUpdate() {
        val ready = _updateState.value as? UpdateState.ReadyToInstall ?: return
        scope.launch(Dispatchers.Main.immediate) {
            ApkUpdateManager.installApk(appContext, ready.apkFile)
        }
    }

    private fun downloadReleaseInternal(
        release: com.openradar.core.data.update.GitHubReleaseInfo,
        triggerInstallWhenReady: Boolean,
    ) {
        _updateState.value = UpdateState.Downloading(release, 0L, release.apkSizeBytes)
        val destDir = File(appContext.cacheDir, "updates")
        val dlRes = releaseUpdater.downloadAndVerifyApk(release, destDir) { dl, total ->
            _updateState.value = UpdateState.Downloading(release, dl, total)
        }
        dlRes.onSuccess { (apkFile, shaVerified) ->
            _updateState.value = UpdateState.ReadyToInstall(release, apkFile, shaVerified)
            if (triggerInstallWhenReady) {
                scope.launch(Dispatchers.Main.immediate) {
                    ApkUpdateManager.installApk(appContext, apkFile)
                }
            }
        }.onFailure { err ->
            _updateState.value = UpdateState.Failed(err.message ?: "APK download failed")
        }
    }

    fun startSensors() {
        if (started) return
        started = true
        systemLocationSource.start()
        startDeviceAccelerometerFallback()
        if (settings.value.automation.directRaceBoxBleEnabled && !_externalBridgeDetected.value) {
            raceBoxBleClient.start()
        }
        startSelectedDetectorDriver()
        if (settings.value.sabre.enabled) {
            sabreClient.start(settings.value.sabre.selectedPackageName)
            if (settings.value.sabre.alternativeStartupEnabled) {
                triggerSabreAltStartup()
            }
        }
        val vc = settings.value.voice
        voiceListener.configure(vc.handsFreeWakeWordEnabled, vc.wakePhrase, vc.preferOfflineRecognition)
        commaArClient.configure(settings.value.commaAr, shouldRun = true)
        dashcamRecorder.configure(
            enabled = settings.value.commaAr.enabled && settings.value.commaAr.hqDashcamEnabled,
            maxStorageGb = settings.value.commaAr.hqDashcamMaxStorageGb,
            segmentSeconds = settings.value.commaAr.hqDashcamSegmentSeconds,
            storageMode = settings.value.commaAr.hqDashcamStorageMode,
        )
        refreshArModeAndLens()
        startHealthWatchdog()
        startLiveDataLoop()
        startWeatherRefreshLoop()
        startDynamicBeeperLoop()
        refreshWeatherUrlAsync(forceRefresh = false, verifyTile = false)
        if (!startupUpdateChecked && settings.value.automation.autoCheckUpdatesOnLaunch) {
            startupUpdateChecked = true
            checkForUpdates(
                autoDownload = settings.value.automation.autoDownloadUpdates,
                triggerInstallWhenReady = false,
            )
        }
    }

    fun stopSensors() {
        started = false
        watchdogJob?.cancel()
        watchdogJob = null
        dataLoopJob?.cancel()
        dataLoopJob = null
        weatherLoopJob?.cancel()
        weatherLoopJob = null
        beeperJob?.cancel()
        beeperJob = null
        simJob?.cancel()
        simJob = null
        systemLocationSource.stop()
        stopDeviceAccelerometerFallback()
        raceBoxBleClient.stop()
        unidenDriver.stop()
        v1g2Driver.stop()
        standaloneDriver.stop()
        adsbProvider.disconnectWebSocket()
        crowdsourcedProvider.unregisterExternalPluginReceiver()
        sabreClient.stop(sendShutdownBroadcast = true)
        voiceListener.stop()
        commaArClient.stop()
        dashcamRecorder.stopAndFlush()
        tboxVisionEngine.reset()
        handleCommaDisconnected()
        carPlayHudBridge.clear(settings.value.navigation.autoNaviBroadcastEnabled)
    }

    // =========================================================================
    // Comma Four Augmented Reality Link (HEVC/H.264 Video + 3D Tactical HUD)
    // =========================================================================

    fun attachArSurface(surface: Surface?) {
        commaArClient.attachSurface(surface)
    }

    fun syncedArTelemetry(): CommaArTelemetry? = commaArClient.syncedTelemetry()

    fun reconnectCommaAr() {
        commaArClient.reconnectNow()
    }

    private fun handleCommaTelemetrySample(telem: CommaArTelemetry, nowMs: Long) {
        val cfg = settings.value
        if (!telem.started && dashcamState.value.manualRecording) {
            commaArClient.setManualRecording(false)
            dashcamRecorder.stopManualRecording()
        }
        val radarOnline = telem.radarAvailable && telem.radarErrors.isEmpty()
        if (lastLoggedNativeRadarAvailable != radarOnline || lastLoggedNativeRadarErrors != telem.radarErrors) {
            lastLoggedNativeRadarAvailable = radarOnline
            lastLoggedNativeRadarErrors = telem.radarErrors
            val hasMandoExt = telem.radarTracks.any { it.hasMandoMetadata }
            Log.i(
                "CommaArRadar",
                "Native radar state: available=${telem.radarAvailable} tracks=${telem.radarTracks.size} mandoExt=$hasMandoExt errors=${telem.radarErrors}",
            )
        }
        val sensorSig = "bsm=${telem.bsm?.available == true}:${telem.bsm?.stat ?: -1}|" +
            "pas=${telem.parking?.available == true}:${telem.parking?.option ?: 0}|" +
            "mfc=${telem.mfc?.available == true}:${telem.mfc?.objects?.isNotEmpty() == true}"
        if (lastLoggedVehicleSensorSig != sensorSig) {
            lastLoggedVehicleSensorSig = sensorSig
            Log.i(
                "CommaArSensors",
                "Vehicle ADAS sensors: gear=${telem.gear.ifBlank { "none" }} $sensorSig",
            )
        }
        val nextState = synchronized(leadAssistLock) {
            leadAssistEngine.evaluate(
                telemetry = telem,
                commaConnected = true,
                settings = cfg.commaAr,
                nowMs = nowMs,
            )
        }
        // Preserve any active manual Settings preview banner unless a real live alert takes priority
        val current = _leadAssistState.value
        val merged = if (nextState.activeAlert == null && current.activeAlert?.isPreview == true) {
            nextState.copy(activeAlert = current.activeAlert)
        } else {
            nextState
        }
        _leadAssistState.value = merged

        val alert = nextState.activeAlert
        if (alert != null && alert.shouldTriggerAudio) {
            Log.i(
                "LeadAssist",
                "LeadAssist alert: kind=${alert.kind} sev=${alert.severity} dist=${"%.1f".format(alert.distanceMeters)}m " +
                    "close=${"%.1f".format(alert.closingSpeedMps)}m/s radar=${alert.radarConfirmed}",
            )
            if (cfg.commaAr.leadAssistAudioAlerts) {
                audioRouter.playDriverAssistAlert(
                    kind = alert.kind,
                    severity = alert.severity,
                    spokenText = alert.spokenCallout(),
                    speakVoice = cfg.commaAr.leadAssistVoiceWarnings,
                )
            }
            if (alert.severity == LeadAssistSeverity.CRITICAL && cfg.audio.visualScreenFlashOnCritical) {
                _engineState.update { it.copy(criticalFlashEpochMs = nowMs) }
            }
            if (alert.severity == LeadAssistSeverity.CRITICAL && cfg.commaAr.hqDashcamEnabled && cfg.commaAr.hqDashcamAutoLockEvents) {
                dashcamRecorder.lockCurrentEvent(alert.kind.name)
            }
        }

        if (nextState.shouldTriggerBsmAudio) {
            Log.i(
                "CommaArBsm",
                "BSM/RCTA alert: left=${nextState.bsmLeftLevel} right=${nextState.bsmRightLevel} " +
                    "rcta=${nextState.bsmRctaLeft}/${nextState.bsmRctaRight} rcw=${nextState.bsmRcwWarning} " +
                    "callout=${nextState.bsmAudioCallout}",
            )
            if (cfg.commaAr.leadAssistAudioAlerts) {
                audioRouter.playBlindSpotAlert(
                    spokenText = nextState.bsmAudioCallout,
                    isRcta = nextState.bsmAudioIsRcta,
                    speakVoice = cfg.commaAr.leadAssistVoiceWarnings,
                    nowMs = nowMs,
                )
            }
            if (cfg.audio.visualScreenFlashOnCritical) {
                _engineState.update { it.copy(criticalFlashEpochMs = nowMs) }
            }
        }

        // Fuse OEM Mobileye MFC TSR speed sign reading if the vehicle's firmware outputs live SLIF/TSR
        val mfcTsrKph = nextState.mfcTsrSpeedKph
        if (mfcTsrKph != null && cfg.commaAr.mfcFusionEnabled && cfg.commaAr.visionSpeedSignOcrEnabled) {
            val unitMetric = _engineState.value.unitMetric
            val tsrMps = if (unitMetric) {
                mfcTsrKph / 3.6
            } else {
                val approxMph = ((mfcTsrKph * 0.62137119) / 5.0).let { kotlin.math.round(it) * 5.0 }.toInt()
                if (approxMph in 15..85) approxMph * TboxTacticalSynthesizer.MPH_TO_MPS else 0.0
            }
            if (tsrMps > 0.0) {
                val tsrMph = (tsrMps / TboxTacticalSynthesizer.MPH_TO_MPS).toInt()
                if (activeOcrSpeedMph != tsrMph || (nowMs - activeOcrSpeedAtMs) > 4_000L) {
                    activeOcrSpeedMph = tsrMph
                    activeOcrSpeedAtMs = nowMs
                    activeOcrStreetName = _engineState.value.currentStreetName
                }
                val source = com.openradar.core.engine.model.SpeedLimitSourceEvaluator.resolve(
                    postedSpeedLimitMps = tsrMps,
                    fromOcr = true,
                    ocrConfirmedAtMs = activeOcrSpeedAtMs,
                    mapConfirmedAtMs = lastOsmSpeedLimitConfirmedAtMs,
                    mapCarriedOverWithoutMatch = lastOsmSpeedLimitCarriedOver,
                    nowMs = nowMs,
                )
                val prevPslForAnchor = _engineState.value.postedSpeedLimitMps
                if (cfg.commaAr.visualRoadNavigationEnabled) {
                    if (visualRoadNavEngine.onSpeedSignConfirmed(tsrMps, prevPslForAnchor, nowMs)) {
                        publishVisualNavStatus(visualRoadNavEngine.statusSnapshot(nowMs), nowMs, force = true)
                    }
                }
                _engineState.update { st ->
                    val prevPsl = st.postedSpeedLimitMps
                    if (st.speedLimitFromOcr && st.speedLimitSource == source && prevPsl != null && kotlin.math.abs(prevPsl - tsrMps) < 0.05) {
                        st
                    } else {
                        st.copy(
                            postedSpeedLimitMps = tsrMps,
                            speedLimitFromOcr = true,
                            speedLimitSource = source,
                        )
                    }
                }
            }
        }

        // 0. Comma Four windshield GNSS automatic failover & Phase 1/2 Visual-Inertial Road Navigation
        if (!_simulationEnabled.value) {
            val nowNanos = SystemClock.elapsedRealtimeNanos()
            if (telem.vEgoMps.isFinite() && telem.vEgoMps >= 0.0) {
                synchronized(gpsArbLock) {
                    arbitrator.updateCanMotionReference(
                        speedMps = telem.vEgoMps,
                        steerDeg = if (telem.steerDeg.isFinite()) telem.steerDeg else 0.0,
                        nowNanos = nowNanos,
                    )
                }
            }
            if (cfg.commaAr.commaGnssFailoverEnabled &&
                telem.gpsValid &&
                GeoPoint(telem.gpsLat, telem.gpsLon).isValid()
            ) {
                val hasSpd = telem.vEgoMps.isFinite() && telem.vEgoMps >= 0.0
                val hasBrg = telem.gpsBearingDeg.isFinite()
                handleRawFix(
                    RawGpsFix(
                        source = GpsSourceKind.COMMA_GNSS,
                        lat = telem.gpsLat,
                        lon = telem.gpsLon,
                        hasSpeed = hasSpd,
                        speedMps = if (hasSpd) telem.vEgoMps else 0.0,
                        hasBearing = hasBrg,
                        bearingDeg = if (hasBrg) telem.gpsBearingDeg else 0.0,
                        hasAccuracy = true,
                        accuracyM = 6.0,
                        altitudeM = if (telem.gpsAltM.isFinite()) telem.gpsAltM else 0.0,
                        elapsedRealtimeNanos = nowNanos,
                        fixValid = true,
                    ),
                )
            }

            if (cfg.commaAr.visualRoadNavigationEnabled) {
                val gnssHealthy = synchronized(gpsArbLock) { arbitrator.hasFreshRealGnss(nowNanos) }
                if (!gnssHealthy && (nowMs - lastVisualMapContextRefreshMs) >= 2_500L) {
                    refreshVisualNavMapContext(nowMs)
                }
                val visualEst = visualRoadNavEngine.onCommaTelemetry(
                    telemetry = telem,
                    gnssHealthy = gnssHealthy,
                    nowMs = nowMs,
                    nowNanos = nowNanos,
                )
                if (visualEst != null) {
                    handleRawFix(
                        RawGpsFix(
                            source = GpsSourceKind.VISUAL_DR,
                            lat = visualEst.position.lat,
                            lon = visualEst.position.lon,
                            hasSpeed = true,
                            speedMps = visualEst.speedMps,
                            hasBearing = true,
                            bearingDeg = visualEst.bearingDeg,
                            hasAccuracy = true,
                            accuracyM = visualEst.accuracyM,
                            altitudeM = visualEst.altitudeM,
                            elapsedRealtimeNanos = nowNanos,
                            fixValid = true,
                        ),
                    )
                    publishVisualNavStatus(visualEst.status, nowMs, force = !lastLoggedVisualNavActive)
                } else if (lastLoggedVisualNavActive) {
                    publishVisualNavStatus(visualRoadNavEngine.statusSnapshot(nowMs), nowMs, force = true)
                }
            } else if (lastLoggedVisualNavActive) {
                publishVisualNavStatus(VisualNavStatus(), nowMs, force = true)
            }
        }

        // Co-utilize Comma Four windshield IMU (m/s² -> g) for Dual-IMU or C4-standalone Pothole Auto-Mapping
        if (telem.accelMps2.size >= 3 && !_simulationEnabled.value) {
            val axG = telem.accelMps2[0] / 9.80665
            val ayG = telem.accelMps2[1] / 9.80665
            val azG = telem.accelMps2[2] / 9.80665
            val sampleNs = if (telem.tsNs > 0L) telem.tsNs else SystemClock.elapsedRealtimeNanos()
            processCommaImuSample(
                axG = axG,
                ayG = ayG,
                azG = azG,
                sampleNanos = sampleNs,
                nowMs = nowMs,
                pose = _engineState.value.pose,
            )
        }

        // Pump bidirectional Tactical + Vision advisory bridge back to Comma (2 Hz steady / instant on change)
        maybeSendTboxAssistUplink(nowMs, force = false)
    }

    private fun handleHeadlessStrobeArgbFrame(argb: IntArray, width: Int, height: Int, nowMs: Long) {
        val cfg = settings.value.commaAr
        if (cfg.enabled && cfg.visualRoadNavigationEnabled && !_simulationEnabled.value) {
            processOpticalFlowArgb(argb, width, height, nowMs)
        }
        if (!cfg.enabled || !cfg.tboxVisionEnabled || !cfg.visionEmergencyLightsEnabled) return
        tboxVisionEngine.submitStrobeArgb(
            argb = argb,
            width = width,
            height = height,
            settings = cfg,
            nowMs = nowMs,
        )
    }

    private fun handleHeadlessVisionArgbFrame(argb: IntArray, width: Int, height: Int, roi: VisionRoi, nowMs: Long) {
        val cfg = settings.value.commaAr
        if (!cfg.enabled || !cfg.tboxVisionEnabled) return
        tboxVisionEngine.submitArgbFrame(
            argb = argb,
            width = width,
            height = height,
            vEgoMps = currentEgoSpeedMps(),
            settings = cfg,
            roi = roi,
            nowMs = nowMs,
        )
    }

    fun submitArVisionBitmap(
        bitmap: Bitmap,
        viewportWidthPx: Float = 0f,
        viewportHeightPx: Float = 0f,
        horizonZoom: Boolean = false,
    ) {
        val cfg = settings.value.commaAr
        if (!cfg.enabled || !cfg.tboxVisionEnabled) return
        if (commaArState.value.telemetry?.started != true) return
        val vp = if (viewportWidthPx > 1f && viewportHeightPx > 1f) {
            ArViewport(viewportWidthPx, viewportHeightPx)
        } else {
            null
        }
        tboxVisionEngine.submitBitmapFrame(
            bitmap = bitmap,
            vEgoMps = currentEgoSpeedMps(),
            settings = cfg,
            sourceViewport = vp,
            roi = if (horizonZoom) VisionRoi.HORIZON_ZOOM else VisionRoi.FULL,
            nowMs = System.currentTimeMillis(),
        )
    }

    private fun handleEntityObservations(
        observations: List<RawEntityObservation>,
        sourceViewport: ArViewport?,
        activeRoi: VisionRoi,
        nowMs: Long,
    ) {
        val cfg = settings.value.commaAr
        if (!cfg.enabled || !cfg.tboxVisionEnabled || !cfg.visionMultiEntityTrackingEnabled) {
            if (_multiEntityState.value.entities.isNotEmpty()) {
                _multiEntityState.value = MultiEntityTrackingSnapshot()
            }
            return
        }
        val telemetry = syncedArTelemetry() ?: commaArState.value.telemetry
        val st = commaArState.value
        val camera = if (telemetry != null) {
            ArCameraModel.fromStream(telemetry, st.activeCamera)
        } else {
            ArCameraModel(
                camWidth = st.videoWidth.takeIf { it > 0 } ?: 1344,
                camHeight = st.videoHeight.takeIf { it > 0 } ?: 760,
                focalPx = 425.25,
            )
        }
        val thermal = thermalMonitor.state.value
        val snap = multiEntityTracker.update(
            observations = observations,
            camera = camera,
            telemetry = telemetry,
            vEgoMps = currentEgoSpeedMps(),
            settings = cfg,
            maxEntities = thermal.maxTrackedEntities,
            viewportForCroppedInput = sourceViewport,
            activeRoi = activeRoi,
            nowMs = nowMs,
        )
        _multiEntityState.value = snap

        val alert = snap.activeAlert
        if (alert != null && cfg.visionPathIntersectAlertsEnabled && cfg.leadAssistAudioAlerts) {
            val cooldownMs = if (alert.severity == LeadAssistSeverity.CRITICAL) 2_800L else 5_000L
            val escalated = alert.kind != lastPathIntersectKind && (nowMs - lastPathIntersectAudioMs) >= 1_800L
            if (escalated || (nowMs - lastPathIntersectAudioMs) >= cooldownMs) {
                lastPathIntersectAudioMs = nowMs
                lastPathIntersectKind = alert.kind
                Log.i(
                    "MultiEntityTrack",
                    "PathIntersect alert: kind=${alert.kind} sev=${alert.severity} ent=${alert.entityKind} " +
                        "side=${alert.lateralSide} dist=${"%.1f".format(alert.distanceMeters)}m tti=${"%.1f".format(alert.timeToIntersectSec)}s",
                )
                when (alert.kind) {
                    PathIntersectKind.ADJACENT_CUT_IN, PathIntersectKind.DRIFTING_VEHICLE -> {
                        audioRouter.playDriverAssistAlert(
                            kind = LeadAssistAlertKind.CUT_IN,
                            severity = alert.severity,
                            spokenText = alert.spokenText,
                            speakVoice = cfg.leadAssistVoiceWarnings,
                        )
                    }
                    PathIntersectKind.CROSS_TRAFFIC, PathIntersectKind.PEDESTRIAN_INTERSECT -> {
                        audioRouter.playVisionHazardChime(
                            spokenText = alert.spokenText,
                            isEmergency = alert.severity == LeadAssistSeverity.CRITICAL,
                            speakVoice = cfg.leadAssistVoiceWarnings,
                            nowMs = nowMs,
                        )
                    }
                    PathIntersectKind.NONE -> Unit
                }
                if (alert.severity == LeadAssistSeverity.CRITICAL && settings.value.audio.visualScreenFlashOnCritical) {
                    _engineState.update { it.copy(criticalFlashEpochMs = nowMs) }
                }
            }
        }
    }

    fun submitArStrobeBitmap(bitmap: Bitmap) {
        val cfg = settings.value.commaAr
        val nowMs = System.currentTimeMillis()
        if (cfg.enabled && cfg.visualRoadNavigationEnabled && !_simulationEnabled.value) {
            val nowNanos = SystemClock.elapsedRealtimeNanos()
            val needFlow = !synchronized(gpsArbLock) { arbitrator.hasFreshRealGnss(nowNanos) }
            if (needFlow && bitmap.width in 48..256 && bitmap.height in 32..160) {
                val px = IntArray(bitmap.width * bitmap.height)
                runCatching {
                    bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    processOpticalFlowArgb(px, bitmap.width, bitmap.height, nowMs)
                }
            }
        }
        if (!cfg.enabled || !cfg.tboxVisionEnabled || !cfg.visionEmergencyLightsEnabled) return
        if (commaArState.value.telemetry?.started != true) return
        tboxVisionEngine.submitStrobeBitmap(
            bitmap = bitmap,
            settings = cfg,
            nowMs = nowMs,
        )
    }

    private fun processOpticalFlowArgb(argb: IntArray, width: Int, height: Int, nowMs: Long) {
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val gnssHealthy = synchronized(gpsArbLock) { arbitrator.hasFreshRealGnss(nowNanos) }
        val knownSpeed = commaArState.value.telemetry?.vEgoMps?.takeIf { it.isFinite() && it >= 0.0 }
            ?: if (gnssHealthy) _engineState.value.pose?.speedMps else null
        val flow = opticalFlowEstimator.onArgbFrame(
            argb = argb,
            width = width,
            height = height,
            nowMs = nowMs,
            knownTrueSpeedMps = knownSpeed,
        ) ?: return
        if (!gnssHealthy) {
            if ((nowMs - lastVisualMapContextRefreshMs) >= 2_500L) {
                refreshVisualNavMapContext(nowMs)
            }
            val est = visualRoadNavEngine.onOpticalFlowSample(
                estimatedForwardMps = flow.estimatedSpeedMps,
                estimatedYawRateRadPerSec = flow.estimatedYawRateRadPerSec,
                gnssHealthy = false,
                nowMs = nowMs,
                nowNanos = nowNanos,
            ) ?: return
            handleRawFix(
                RawGpsFix(
                    source = GpsSourceKind.VISUAL_DR,
                    lat = est.position.lat,
                    lon = est.position.lon,
                    hasSpeed = true,
                    speedMps = est.speedMps,
                    hasBearing = true,
                    bearingDeg = est.bearingDeg,
                    hasAccuracy = true,
                    accuracyM = est.accuracyM,
                    altitudeM = est.altitudeM,
                    elapsedRealtimeNanos = nowNanos,
                    fixValid = true,
                ),
            )
            publishVisualNavStatus(est.status, nowMs, force = !lastLoggedVisualNavActive)
        }
    }

    fun submitArSignOcrBitmap(bitmap: Bitmap) {
        val cfg = settings.value.commaAr
        if (!cfg.enabled || !cfg.tboxVisionEnabled || !cfg.visionSpeedSignOcrEnabled) return
        if (commaArState.value.telemetry?.started != true) return
        tboxVisionEngine.submitSignOcrBitmap(
            bitmap = bitmap,
            vEgoMps = currentEgoSpeedMps(),
            settings = cfg,
            nowMs = System.currentTimeMillis(),
        )
    }

    private fun handleHeadlessSignBurstJob(job: com.openradar.core.engine.ar.SignBurstJob) {
        val cfg = settings.value.commaAr
        if (!cfg.enabled || !cfg.tboxVisionEnabled || !cfg.visionSpeedSignOcrEnabled) return
        if (currentEgoSpeedMps() < 2.2) return
        tboxVisionEngine.submitSignBurstJob(job = job, settings = cfg)
    }

    private fun handleHeadlessSignOcrArgbFrame(
        argb: IntArray,
        width: Int,
        height: Int,
        brightCrop: com.openradar.core.engine.ar.SignOcrToneMapper.BrightSignCrop?,
        sourceTag: String,
        nowMs: Long,
    ) {
        val cfg = settings.value.commaAr
        if (!cfg.enabled || !cfg.tboxVisionEnabled || !cfg.visionSpeedSignOcrEnabled) return
        tboxVisionEngine.submitSignOcrArgb(
            argb = argb,
            width = width,
            height = height,
            vEgoMps = currentEgoSpeedMps(),
            settings = cfg,
            brightCrop = brightCrop,
            sourceTag = sourceTag,
            nowMs = nowMs,
        )
    }

    private fun currentEgoSpeedMps(): Double =
        commaArState.value.telemetry?.vEgoMps?.takeIf { it.isFinite() && it >= 0.0 }
            ?: _engineState.value.pose?.speedMps
            ?: 0.0

    private fun handleVisionSnapshotUpdated(snap: TboxVisionSnapshot) {
        val cfg = settings.value.commaAr
        val nowMs = snap.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        if (cfg.leadAssistAudioAlerts) {
            if (snap.emergencyVehicle && (nowMs - lastEmergencyAudioMs) >= 12_000L) {
                lastEmergencyAudioMs = nowMs
                audioRouter.playVisionHazardChime(
                    spokenText = "Emergency vehicle ahead",
                    isEmergency = true,
                    speakVoice = cfg.leadAssistVoiceWarnings,
                    nowMs = nowMs,
                )
            } else if (snap.roadHazard && (nowMs - lastHazardAudioMs) >= 10_000L) {
                lastHazardAudioMs = nowMs
                val spoken = when (snap.hazardLabel) {
                    "PEDESTRIAN" -> "Pedestrian ahead"
                    "CYCLIST" -> "Cyclist ahead"
                    "ANIMAL" -> "Animal near road"
                    else -> "Road hazard ahead"
                }
                audioRouter.playVisionHazardChime(
                    spokenText = spoken,
                    isEmergency = false,
                    speakVoice = cfg.leadAssistVoiceWarnings,
                    nowMs = nowMs,
                )
            } else if (snap.greenLightGoEvent) {
                audioRouter.playGreenLightChime(nowMs = nowMs)
            }
        }
        // Phase 2B & 2C: Traffic-light and stop-sign visual pass-through anchoring during GPS blackout
        if (cfg.visualRoadNavigationEnabled && !_simulationEnabled.value) {
            if (visualRoadNavEngine.onVisionSnapshot(snap, nowMs)) {
                publishVisualNavStatus(visualRoadNavEngine.statusSnapshot(nowMs), nowMs, force = true)
            }
        }
        // Override the main HUD Speed Limit plaque immediately whenever live camera OCR confirms a sign
        if (cfg.visionSpeedSignOcrEnabled && snap.signSpeedLimitMph in 15..85) {
            val prevPslForAnchor = _engineState.value.postedSpeedLimitMps
            val confirmedAt = snap.signConfirmedAtMs.takeIf { it > 0L } ?: nowMs
            val isNewRead = activeOcrSpeedMph != snap.signSpeedLimitMph || confirmedAt > activeOcrSpeedAtMs
            activeOcrSpeedMph = snap.signSpeedLimitMph
            if (isNewRead) {
                activeOcrSpeedAtMs = confirmedAt
                activeOcrStreetName = _engineState.value.currentStreetName
            }
            val ocrMps = snap.signSpeedLimitMph * TboxTacticalSynthesizer.MPH_TO_MPS
            if (isNewRead && cfg.visualRoadNavigationEnabled && !_simulationEnabled.value) {
                if (visualRoadNavEngine.onSpeedSignConfirmed(ocrMps, prevPslForAnchor, nowMs)) {
                    publishVisualNavStatus(visualRoadNavEngine.statusSnapshot(nowMs), nowMs, force = true)
                }
            }
            val source = com.openradar.core.engine.model.SpeedLimitSourceEvaluator.resolve(
                postedSpeedLimitMps = ocrMps,
                fromOcr = true,
                ocrConfirmedAtMs = activeOcrSpeedAtMs,
                mapConfirmedAtMs = lastOsmSpeedLimitConfirmedAtMs,
                mapCarriedOverWithoutMatch = lastOsmSpeedLimitCarriedOver,
                nowMs = nowMs,
            )
            _engineState.update { st ->
                val prevPsl = st.postedSpeedLimitMps
                if (st.speedLimitFromOcr && st.speedLimitSource == source && prevPsl != null && kotlin.math.abs(prevPsl - ocrMps) < 0.05) {
                    st
                } else {
                    st.copy(
                        postedSpeedLimitMps = ocrMps,
                        speedLimitFromOcr = true,
                        speedLimitSource = source,
                    )
                }
            }
        } else if (activeOcrSpeedMph > 0 && (nowMs - activeOcrSpeedAtMs) > com.openradar.core.engine.ar.SpeedSignTemporalFilter.SIGN_HOLD_MS) {
            activeOcrSpeedMph = 0
            val fallbackPsl = lastOsmSpeedLimitMps
            val fallbackSource = com.openradar.core.engine.model.SpeedLimitSourceEvaluator.resolve(
                postedSpeedLimitMps = fallbackPsl,
                fromOcr = false,
                ocrConfirmedAtMs = 0L,
                mapConfirmedAtMs = lastOsmSpeedLimitConfirmedAtMs,
                mapCarriedOverWithoutMatch = lastOsmSpeedLimitCarriedOver,
                nowMs = nowMs,
            )
            _engineState.update { st ->
                if (st.speedLimitFromOcr) {
                    st.copy(
                        postedSpeedLimitMps = fallbackPsl,
                        speedLimitFromOcr = false,
                        speedLimitSource = fallbackSource,
                    )
                } else {
                    st
                }
            }
        } else {
            refreshSpeedLimitFreshness(nowMs)
        }

        val urgentVision = snap.greenLightGoEvent || snap.emergencyVehicle || snap.workZone || snap.signSpeedLimitMph > 0
        maybeSendTboxAssistUplink(nowMs, force = urgentVision)

        // Immediately re-evaluate active radar bogeys when camera vision updates
        // (instant K-band traffic-light sensor silencing or emergency-vehicle safety override!)
        if (lastRawDetectorStatus.activeBogeys.isNotEmpty() && !_simulationEnabled.value) {
            scope.launch {
                applyDetectorStatus(lastRawDetectorStatus)
            }
        }
    }

    private fun refreshSpeedLimitFreshness(nowMs: Long) {
        val st = _engineState.value
        val curPsl = st.postedSpeedLimitMps ?: return
        var fromOcr = st.speedLimitFromOcr
        var effectivePsl: Double? = curPsl
        if (fromOcr && activeOcrSpeedMph > 0 &&
            (nowMs - activeOcrSpeedAtMs) > com.openradar.core.engine.ar.SpeedSignTemporalFilter.SIGN_HOLD_MS
        ) {
            activeOcrSpeedMph = 0
            fromOcr = false
            effectivePsl = lastOsmSpeedLimitMps
        }
        val nextSource = com.openradar.core.engine.model.SpeedLimitSourceEvaluator.resolve(
            postedSpeedLimitMps = effectivePsl,
            fromOcr = fromOcr,
            ocrConfirmedAtMs = activeOcrSpeedAtMs,
            mapConfirmedAtMs = lastOsmSpeedLimitConfirmedAtMs,
            mapCarriedOverWithoutMatch = lastOsmSpeedLimitCarriedOver || (lastOsmSpeedLimitMps == null),
            nowMs = nowMs,
        )
        if (st.speedLimitSource != nextSource || st.speedLimitFromOcr != fromOcr || st.postedSpeedLimitMps != effectivePsl) {
            _engineState.update { cur ->
                cur.copy(
                    postedSpeedLimitMps = effectivePsl,
                    speedLimitFromOcr = fromOcr,
                    speedLimitSource = nextSource,
                )
            }
        }
    }

    private fun maybeSendTboxAssistUplink(nowMs: Long, force: Boolean) {
        val cfg = settings.value
        if (!cfg.commaAr.enabled || !cfg.commaAr.tboxTelemetryBridgeEnabled) {
            if (_bridgeLinkStatus.value.uplinkActive) {
                _bridgeLinkStatus.update { it.copy(uplinkActive = false) }
            }
            return
        }
        val vision = tboxVisionEngine.snapshot.value
        val curEngineState = _engineState.value
        val postPassHold = enforcementHoldTracker.update(
            engineState = curEngineState,
            settings = cfg.commaAr,
            nowMs = nowMs,
        )
        val tactical = TboxTacticalSynthesizer.synthesize(
            engineState = curEngineState,
            navigationState = _navigationState.value,
            vision = vision,
            settings = cfg.commaAr,
            heavyRainDetected = false,
            postPassHold = postPassHold,
        )
        val sig = "${tactical.advisoryReason}|${(tactical.recommendedSpeedCapMps * 10).toInt()}|${vision.trafficLight}|${vision.greenLightGoEvent}|${vision.emergencyVehicle}|${vision.workZone}|${vision.signSpeedLimitMph}"

        val seqToSend = synchronized(bridgeLock) {
            val changed = sig != lastBridgeSig
            val due = (nowMs - lastBridgeSendMs) >= 500L
            if (!force && !changed && !due) return
            if (changed && (nowMs - lastBridgeSendMs) < 120L && !force) return
            lastBridgeSendMs = nowMs
            lastBridgeSig = sig
            ++bridgeSeq
        }

        val payload = TboxAssistUplinkPayload(
            cmd = "tbox_assist",
            tsMs = nowMs,
            seq = seqToSend,
            tactical = tactical,
            vision = vision,
        )
        val json = runCatching {
            CommaArCodec.json.encodeToString(TboxAssistUplinkPayload.serializer(), payload)
        }.getOrNull() ?: return

        val sent = commaArClient.sendTboxAssistJson(json)
        if (sent) {
            _bridgeLinkStatus.update { prev ->
                prev.copy(
                    uplinkActive = true,
                    packetsSent = prev.packetsSent + 1L,
                    sunnypilotAcked = prev.lastAckAtMs > 0L && (nowMs - prev.lastAckAtMs) < 10_000L,
                    lastAdvisoryReason = tactical.advisoryReason,
                    lastSpeedCapMps = tactical.recommendedSpeedCapMps,
                    lastHeadwayAddSec = tactical.recommendedHeadwayAddSec,
                )
            }
        }
    }

    private fun handleBridgeAssistAck(seq: Long, reason: String, speedCapMps: Double) {
        val nowMs = System.currentTimeMillis()
        _bridgeLinkStatus.update { prev ->
            prev.copy(
                uplinkActive = true,
                lastAckSeq = seq,
                lastAckAtMs = nowMs,
                sunnypilotAcked = true,
                lastAdvisoryReason = reason.ifBlank { prev.lastAdvisoryReason },
                lastSpeedCapMps = if (speedCapMps > 0.0) speedCapMps else prev.lastSpeedCapMps,
            )
        }
    }

    private fun handleCommaDisconnected() {
        synchronized(leadAssistLock) {
            leadAssistEngine.reset()
        }
        lastLoggedNativeRadarAvailable = null
        lastLoggedNativeRadarErrors = emptyList()
        lastLoggedVehicleSensorSig = null
        commaArClient.setManualRecording(false)
        dashcamRecorder.stopAndFlush()
        tboxVisionEngine.reset()
        multiEntityTracker.reset()
        enforcementHoldTracker.reset()
        _multiEntityState.value = MultiEntityTrackingSnapshot()
        _bridgeLinkStatus.update { it.copy(uplinkActive = false, sunnypilotAcked = false) }
        val prev = _leadAssistState.value
        if (prev.activeAlert?.isPreview != true) {
            _leadAssistState.value = CommaLeadAssistState(commaPaired = false, active = false)
        }
    }

    fun triggerTestLeadAssistAlert(kind: LeadAssistAlertKind) {
        val nowMs = System.currentTimeMillis()
        val cfg = settings.value
        val preview = when (kind) {
            LeadAssistAlertKind.CLOSING_FAST -> LeadAssistAlert(
                kind = LeadAssistAlertKind.CLOSING_FAST,
                severity = LeadAssistSeverity.CRITICAL,
                distanceMeters = 18.5,
                closingSpeedMps = 9.4, // ~21 mph closing
                ttcSeconds = 1.9,
                timeHeadwaySeconds = 0.65,
                requiredDecelMps2 = 4.6,
                radarConfirmed = true,
                triggeredAtMs = nowMs,
                shouldTriggerAudio = true,
                isPreview = true,
            )
            LeadAssistAlertKind.CUT_IN -> LeadAssistAlert(
                kind = LeadAssistAlertKind.CUT_IN,
                severity = LeadAssistSeverity.CRITICAL,
                distanceMeters = 14.5,
                closingSpeedMps = 4.5, // ~10 mph closing
                ttcSeconds = 3.2,
                timeHeadwaySeconds = 0.52,
                requiredDecelMps2 = 2.4,
                radarConfirmed = true,
                triggeredAtMs = nowMs,
                shouldTriggerAudio = true,
                isPreview = true,
            )
        }
        if (cfg.commaAr.leadAssistAudioAlerts) {
            audioRouter.playDriverAssistAlert(
                kind = preview.kind,
                severity = preview.severity,
                spokenText = preview.spokenCallout(),
                speakVoice = cfg.commaAr.leadAssistVoiceWarnings,
            )
        }
        if (cfg.audio.visualScreenFlashOnCritical) {
            _engineState.update { it.copy(criticalFlashEpochMs = nowMs) }
        }
        _leadAssistState.update { it.copy(activeAlert = preview) }
        leadAssistPreviewJob?.cancel()
        leadAssistPreviewJob = scope.launch {
            delay(3_500L)
            _leadAssistState.update { st ->
                if (st.activeAlert?.triggeredAtMs == nowMs && st.activeAlert?.isPreview == true) {
                    st.copy(activeAlert = null)
                } else {
                    st
                }
            }
        }
    }

    fun cycleArDisplayMode() {
        val cfg = settings.value.commaAr
        if (!cfg.enabled) {
            updateSettings { it.copy(commaAr = it.commaAr.copy(enabled = true)) }
            _arManualDisplayOverride.value = ArDisplayMode.SPLIT
            refreshArModeAndLens()
            return
        }
        val current = _effectiveArDisplayMode.value
        _arManualDisplayOverride.value = when (current) {
            ArDisplayMode.OFF -> ArDisplayMode.SPLIT
            ArDisplayMode.SPLIT -> ArDisplayMode.FULLSCREEN
            ArDisplayMode.FULLSCREEN, ArDisplayMode.AUTO_TURN -> {
                if (cfg.displayMode == ArDisplayMode.AUTO_TURN) ArDisplayMode.OFF else ArDisplayMode.OFF
            }
        }
        refreshArModeAndLens()
    }

    fun toggleArSplitFullscreen() {
        val current = _effectiveArDisplayMode.value
        _arManualDisplayOverride.value = if (current == ArDisplayMode.FULLSCREEN) {
            ArDisplayMode.SPLIT
        } else {
            ArDisplayMode.FULLSCREEN
        }
        refreshArModeAndLens()
    }

    fun closeArToMap() {
        val cfg = settings.value.commaAr
        _arManualDisplayOverride.value = if (cfg.displayMode == ArDisplayMode.OFF) null else ArDisplayMode.OFF
        refreshArModeAndLens()
    }

    fun setArDisplayModeSetting(mode: ArDisplayMode) {
        _arManualDisplayOverride.value = null
        arModeArbiter.reset()
        updateSettings { it.copy(commaAr = it.commaAr.copy(displayMode = mode)) }
        refreshArModeAndLens()
    }

    fun lockDashcamEventClip(reason: String = "MANUAL") {
        dashcamRecorder.lockCurrentEvent(reason)
    }

    fun refreshDashcamStorageStatus() {
        dashcamRecorder.refreshStorageStatus()
    }

    /**
     * One-tap HUD manual video record toggle:
     * - When idle: starts an on-demand MP4 recording (saved to `OpenRadarDashcam/locked/` on stop)
     *   without turning on continuous background loop recording.
     * - When recording (manual or continuous): stops recording cleanly and saves the completed MP4.
     */
    fun toggleManualDashcamRecording() {
        val ds = dashcamState.value
        val cfg = settings.value.commaAr
        val currentlyRecording = dashcamRecorder.isActive() || ds.recording || ds.manualRecording
        if (currentlyRecording) {
            commaArClient.setManualRecording(false)
            if (cfg.hqDashcamEnabled) {
                // Stop continuous loop recording too when user explicitly hits Stop
                updateSettings { it.copy(commaAr = it.commaAr.copy(hqDashcamEnabled = false)) }
            }
            dashcamRecorder.stopManualRecording { elapsedSec ->
                val target = dashcamState.value.storageTargetLabel
                val msg = if (elapsedSec > 0) "Clip saved to $target (${elapsedSec}s)" else "Recording stopped"
                _sabreFeedback.value = System.currentTimeMillis() to msg
            }
            refreshArModeAndLens()
            return
        }

        val arSt = commaArState.value
        val onroad = arSt.status == CommaArConnectionStatus.STREAMING || arSt.telemetry?.started == true
        if (!cfg.enabled || !onroad) {
            _sabreFeedback.value = System.currentTimeMillis() to "Comma Four must be live to record"
            return
        }
        val freshDs = dashcamRecorder.refreshStorageStatusBlocking()
        if (cfg.hqDashcamStorageMode == com.openradar.core.engine.ar.DashcamStorageMode.SD_ONLY && !freshDs.removableSdAvailable) {
            _sabreFeedback.value = System.currentTimeMillis() to "Insert microSD card (SD Only mode)"
            return
        }

        dashcamRecorder.startManualRecording()
        commaArClient.setManualRecording(true)
        refreshArModeAndLens()
        val qualityLabel = when {
            arSt.atlasActive || (arSt.atlasReady && cfg.atlas4kEnabled) -> "4K Atlas"
            arSt.hqStreamActive || arSt.hqReady -> "4MP"
            else -> arSt.activeCamera.uppercase(Locale.US)
        }
        val target = when {
            cfg.hqDashcamStorageMode == com.openradar.core.engine.ar.DashcamStorageMode.INTERNAL -> "Internal"
            freshDs.usingRemovableSd || freshDs.removableSdAvailable -> "SD Card"
            else -> "Internal"
        }
        _sabreFeedback.value = System.currentTimeMillis() to "Recording started ($qualityLabel · $target)"
    }

    fun cycleArCameraLens() {
        val arSt = commaArState.value
        val cfg = settings.value.commaAr
        val atlasReady = arSt.atlasReady && cfg.atlas4kEnabled
        // Keep the cockpit CAM button streamlined to 3 driving modes: AUTO <-> WIDE <-> 4K ATLAS
        // (or AUTO <-> WIDE <-> NARROW on legacy bridges); diagnostic lenses stay accessible in Settings.
        val next = when (cfg.cameraLens) {
            ArCameraLens.AUTO -> ArCameraLens.WIDE
            ArCameraLens.WIDE -> if (atlasReady) ArCameraLens.ATLAS_HQ else ArCameraLens.NARROW
            ArCameraLens.ATLAS_HQ,
            ArCameraLens.NARROW,
            ArCameraLens.WIDE_HQ,
            ArCameraLens.NARROW_HQ,
            ArCameraLens.QCAM, -> ArCameraLens.AUTO
        }
        setArCameraLens(next)
    }

    fun setArCameraLens(lens: ArCameraLens) {
        updateSettings { it.copy(commaAr = it.commaAr.copy(cameraLens = lens)) }
        refreshArModeAndLens(userRequestedLens = true)
    }

    fun testCommaArConnection() {
        if (_arHealthTestBusy.value) return
        _arHealthTestBusy.value = true
        _arHealthTestResult.value = "Probing Comma Four…"
        scope.launch {
            val res = commaArClient.testHealth()
            _arHealthTestResult.value = res.fold(
                onSuccess = { it },
                onFailure = { "Failed: ${it.message ?: "Unreachable"}" },
            )
            _arHealthTestBusy.value = false
        }
    }

    private fun refreshArModeAndLens(
        nowMs: Long = System.currentTimeMillis(),
        userRequestedLens: Boolean = false,
    ) {
        val cfg = settings.value.commaAr
        val nav = _navigationState.value
        val mode = arModeArbiter.effectiveDisplayMode(
            settings = cfg,
            manualOverride = _arManualDisplayOverride.value,
            navState = nav,
            nowMs = nowMs,
        )
        if (_effectiveArDisplayMode.value != mode) {
            _effectiveArDisplayMode.value = mode
        }

        val speedMph = _engineState.value.pose?.speedMph
            ?: (commaArState.value.telemetry?.vEgoMps?.let { it * 2.2369362920544 } ?: 0.0)
        val arSt = commaArState.value
        val atlasAvailable = arSt.atlasReady && cfg.atlas4kEnabled
        val preferWideDualHq = (arSt.hqReady || atlasAvailable) &&
            arSt.capabilities.multiStream &&
            ((cfg.hqDualStreamVisionEnabled && cfg.tboxVisionEnabled) || cfg.hqDashcamEnabled || dashcamState.value.manualRecording)
        val desiredCam = arModeArbiter.desiredCameraName(
            settings = cfg,
            speedMph = speedMph,
            navState = nav,
            currentCameraName = arSt.activeCamera,
            hqAvailable = arSt.hqReady,
            preferWideForDualHq = preferWideDualHq,
            atlasAvailable = atlasAvailable,
        )
        commaArClient.setCamera(desiredCam, userRequested = userRequestedLens)
    }

    // =========================================================================
    // Navigation, Rally Co-Pilot, CarPlay HUD Bridge & Offline Region Actions
    // =========================================================================

    fun setDrivingMode(mode: DrivingMode) {
        val rallyOn = mode == DrivingMode.RALLY_COPILOT || mode == DrivingMode.NAV_AND_RALLY
        updateSettings { cfg ->
            cfg.copy(
                navigation = cfg.navigation.copy(drivingMode = mode),
                rally = cfg.rally.copy(enabled = rallyOn),
            )
        }
        if (!rallyOn) {
            rallyPacenoteEngine.reset()
            _rallyState.value = RallyCopilotState(active = false)
        } else {
            refreshRallyCorridorAsync()
        }
    }

    fun toggleRallyCopilot() {
        val currentlyOn = settings.value.rally.enabled
        val hasNav = _navigationState.value.isActive
        val nextMode = when {
            !currentlyOn && hasNav -> DrivingMode.NAV_AND_RALLY
            !currentlyOn -> DrivingMode.RALLY_COPILOT
            hasNav -> DrivingMode.NAVIGATION
            else -> DrivingMode.RADAR_ONLY
        }
        setDrivingMode(nextMode)
    }

    fun searchDestinations(query: String) {
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            _searchResults.value = emptyList()
            _searchError.value = null
            _searchBusy.value = false
            return
        }
        searchJob = scope.launch(Dispatchers.IO) {
            _searchBusy.value = true
            _searchError.value = null
            val pos = _engineState.value.pose?.position
            val res = if (isGoogleMapsEngineActive()) {
                val googleRes = navigationRepository.searchPlacesGoogle(
                    query = trimmed,
                    near = pos,
                    apiKey = BuildConfig.GOOGLE_MAPS_API_KEY,
                    androidPackage = appContext.packageName,
                    androidCertSha1 = googleMapsCapability.signingCertSha1Hex,
                )
                if (googleRes.isSuccess && !googleRes.getOrNull().isNullOrEmpty()) {
                    googleRes
                } else {
                    navigationRepository.searchPlaces(trimmed, pos)
                }
            } else {
                navigationRepository.searchPlaces(trimmed, pos)
            }
            res.onSuccess { list ->
                _searchResults.value = list
                if (list.isEmpty()) _searchError.value = "No matches found for \"$trimmed\""
            }.onFailure { err ->
                _searchError.value = err.message ?: "Destination search failed"
            }
            _searchBusy.value = false
        }
    }

    fun clearDestinationSearch() {
        searchJob?.cancel()
        _searchResults.value = emptyList()
        _searchError.value = null
        _searchBusy.value = false
    }

    fun startNavigationTo(
        destination: GeoPoint,
        name: String,
        subtitle: String = "",
        silentRefresh: Boolean = false,
        placeId: String? = null,
    ) {
        if (!destination.isValid()) return
        navRouteJob?.cancel()

        val cleanPlaceId = placeId?.trim()?.takeIf { it.isNotEmpty() }
        // Persist in recent saved destinations list
        val entry = SavedDestination(
            id = "${(destination.lat * 1e4).roundToInt()}_${(destination.lon * 1e4).roundToInt()}",
            name = name.ifBlank { "Dropped Pin" },
            subtitle = subtitle,
            lat = destination.lat,
            lon = destination.lon,
            lastUsedMs = System.currentTimeMillis(),
            googlePlaceId = cleanPlaceId,
        )
        if (!silentRefresh) {
            updateSettings { cfg ->
                val updated = (
                    listOf(entry) + cfg.navigation.savedDestinations.filterNot {
                        it.id == entry.id ||
                            (cleanPlaceId != null && it.googlePlaceId == cleanPlaceId) ||
                            (it.name.equals(entry.name, ignoreCase = true) && it.subtitle.equals(entry.subtitle, ignoreCase = true))
                    }
                    ).take(12)
                val nextMode = if (cfg.rally.enabled) DrivingMode.NAV_AND_RALLY else DrivingMode.NAVIGATION
                cfg.copy(navigation = cfg.navigation.copy(drivingMode = nextMode, savedDestinations = updated))
            }
        }

        val origin = _engineState.value.pose?.position?.takeIf { it.isValid() }
            ?: GeoPoint(39.9612, -82.9988) // Fallback if no GPS lock yet
        val useGoogle = isGoogleMapsEngineActive()
        val osrmBase = settings.value.navigation.osrmBaseUrl
        val metric = settings.value.display.unitSystem == UnitSystem.METRIC

        navRouteJob = scope.launch(Dispatchers.IO) {
            if (!silentRefresh) {
                _navigationState.update { it.copy(isRouting = true, errorMessage = null, arrived = false) }
            }
            val res = if (useGoogle) {
                navigationRepository.fetchGoogleDrivingRoute(
                    origin = origin,
                    destination = destination,
                    destinationName = entry.name,
                    destinationSubtitle = subtitle,
                    apiKey = BuildConfig.GOOGLE_MAPS_API_KEY,
                    unitMetric = metric,
                    androidPackage = appContext.packageName,
                    androidCertSha1 = googleMapsCapability.signingCertSha1Hex,
                    destinationPlaceId = cleanPlaceId,
                )
            } else {
                navigationRepository.fetchDrivingRoute(
                    origin = origin,
                    destination = destination,
                    destinationName = entry.name,
                    destinationSubtitle = subtitle,
                    osrmBaseUrl = osrmBase,
                )
            }
            res.onSuccess { route ->
                lastTrafficRefreshMs = System.currentTimeMillis()
                navigationGuidance.startRoute(route)
                val firstUpdate = navigationGuidance.onPositionUpdate(
                    pos = origin,
                    speedMps = _engineState.value.pose?.speedMps ?: 0.0,
                    unitMetric = metric,
                )
                _navigationState.value = firstUpdate.state
                val navCfg = settings.value.navigation
                carPlayHudBridge.update(
                    navState = firstUpdate.state,
                    unitMetric = metric,
                    bridgeEnabled = navCfg.carPlayHudBridgeEnabled,
                    autoNaviBroadcastEnabled = navCfg.autoNaviBroadcastEnabled,
                )
                if (!silentRefresh && navCfg.voiceGuidanceEnabled) {
                    val distStr = NavigationGuidanceEngine.formatSpokenDistance(route.totalDistanceMeters, metric)
                    val firstInstr = firstUpdate.state.currentStep?.instruction.orEmpty()
                    audioRouter.speakGuidance("Route to ${route.destinationName}, $distStr. $firstInstr", urgent = false)
                }
            }.onFailure { err ->
                if (!silentRefresh) {
                    _navigationState.update {
                        it.copy(isRouting = false, errorMessage = err.message ?: "Unable to calculate route")
                    }
                }
            }
        }
    }

    fun cancelNavigation() {
        navRouteJob?.cancel()
        navigationGuidance.clearRoute()
        navigationRepository.saveCachedRoute(null)
        _navigationState.value = ActiveNavigationState()
        carPlayHudBridge.clear(settings.value.navigation.autoNaviBroadcastEnabled)
        updateSettings { cfg ->
            val nextMode = if (cfg.rally.enabled) DrivingMode.RALLY_COPILOT else DrivingMode.RADAR_ONLY
            cfg.copy(navigation = cfg.navigation.copy(drivingMode = nextMode))
        }
    }

    fun preloadOfflineRegion(
        name: String,
        center: GeoPoint,
        radiusMiles: Double,
        maxZoom: Int,
        includeRallyAndPslPack: Boolean,
    ) {
        val styleUri = manifestRepository.state.value.manifest.basemap.styleNightUrl
        offlineMapManager.preloadRegion(
            name = name,
            center = center,
            radiusMiles = radiusMiles,
            maxZoom = maxZoom,
            includeRallyAndPslPack = includeRallyAndPslPack,
            styleUri = styleUri,
        )
    }

    fun cancelOfflineDownload() = offlineMapManager.cancelActiveDownload()

    fun retryOfflineRoadPack(regionId: String) = offlineMapManager.retryRoadPack(regionId)

    fun deleteOfflineRegion(regionId: String) = offlineMapManager.deleteRegion(regionId)

    // =========================================================================
    // Two-Way SABRE (WzSabre) Integration — Alerts, Manual Reports, Voting
    // =========================================================================

    fun rediscoverSabrePlugins() {
        val cfg = settings.value.sabre
        val ok = sabreClient.discoverAndHandshake(cfg.selectedPackageName)
        if (ok) {
            emitSabreFeedback("WzSabre handshake sent")
            fetchSabreAlertsNow()
        } else {
            emitSabreFeedback("WzSabre not installed (get at wzsabre.rocks)")
        }
    }

    fun fetchSabreAlertsNow() {
        val pos = _engineState.value.pose?.position ?: return
        if (!pos.isValid()) return
        val cfg = settings.value.sabre
        if (!cfg.enabled) return
        lastSabrePollMs = System.currentTimeMillis()
        sabreClient.requestAlerts(
            pos = pos,
            radiusMeters = cfg.fetchRadiusMiles * MILE_TO_METERS,
            preferredPackage = cfg.selectedPackageName,
        )
    }

    fun triggerSabreAltStartup(): Boolean {
        val cb = ComponentName(appContext.packageName, "com.openradar.app.MainActivity")
        val ok = sabreClient.launchAlternativeStartup(cb)
        if (ok) emitSabreFeedback("WzSabre wake-up launched")
        return ok
    }

    fun submitSabreReport(type: SabreReportType, isOpposite: Boolean = false): Boolean {
        val pose = _engineState.value.pose
        val pos = pose?.position
        if (pose == null || pos == null || !pos.isValid()) {
            emitSabreFeedback("Waiting for GPS lock to submit report")
            return false
        }
        val cfg = settings.value.sabre
        val nowMs = System.currentTimeMillis()
        val ok = sabreClient.submitReport(
            pos = pos,
            headingDeg = pose.bearingDeg,
            altitudeMeters = pose.altitudeM,
            type = type,
            isOpposite = isOpposite,
            timeDeltaSeconds = 0,
            test = cfg.dryRunTestMode,
            reason = "Manual",
        )
        if (ok) {
            if (type == SabreReportType.POLICE_VISIBLE || type == SabreReportType.POLICE_HIDING) {
                autoPoliceReporter.recordManualReport(pos, nowMs)
                settingsRepository.recordSighting(pos, ThreatKind.POLICE.name, nowMs)
            }
            val prefix = if (cfg.dryRunTestMode) "[TEST] " else "✓ "
            val opp = if (isOpposite) " (Opposite)" else ""
            emitSabreFeedback("${prefix}Reported ${type.label}$opp via WzSabre")
        } else {
            emitSabreFeedback("Install WzSabre from wzsabre.rocks to submit reports")
        }
        return ok
    }

    fun confirmSabreAlert(threatId: String, sabreAlertId: String): Boolean {
        val pos = _engineState.value.pose?.position
        if (pos == null || !pos.isValid()) {
            emitSabreFeedback("Waiting for GPS lock to confirm")
            return false
        }
        val cfg = settings.value.sabre
        val nowMs = System.currentTimeMillis()
        val ok = sabreClient.confirmAlert(
            pos = pos,
            sabreAlertId = sabreAlertId,
            test = cfg.dryRunTestMode,
            reason = "Manual",
        )
        if (ok) {
            enforcementHoldTracker.markConfirmedStillThere(threatId, nowMs)
            autoPoliceReporter.recordManualReport(pos, nowMs, sabreAlertId)
            val prefix = if (cfg.dryRunTestMode) "[TEST] " else "✓ "
            emitSabreFeedback("${prefix}Confirmed still there via WzSabre")
        }
        return ok
    }

    fun discardSabreAlert(threatId: String, sabreAlertId: String): Boolean {
        val pos = _engineState.value.pose?.position
        if (pos == null || !pos.isValid()) {
            emitSabreFeedback("Waiting for GPS lock")
            return false
        }
        val cfg = settings.value.sabre
        val ok = sabreClient.discardAlert(
            pos = pos,
            sabreAlertId = sabreAlertId,
            test = cfg.dryRunTestMode,
        )
        if (ok) {
            enforcementHoldTracker.cancelForThreat(threatId)
            acknowledgeThreat(threatId)
            val prefix = if (cfg.dryRunTestMode) "[TEST] " else "✓ "
            emitSabreFeedback("${prefix}Marked not there via WzSabre")
        }
        return ok
    }

    private fun onSabreAlertsReceived(alerts: List<CrowdsourcedAlertRecord>) {
        if (_simulationEnabled.value) return
        liveSabreAlerts = alerts
        rebuildMergedCrowdsourced()
        _engineState.value.pose?.let { p ->
            recomputeThreatFusion(p.position, p.bearingDeg, force = true)
            val nowMs = System.currentTimeMillis()
            val sabreFused = _engineState.value.activeThreats.filter { it.sabreAlertId != null }
            val inPathCnt = sabreFused.count { it.inPathOfTravel }
            val nearest = alerts.minByOrNull { p.position.distanceMetersTo(it.position) }
            val nearestTxt = if (nearest != null) {
                val distMi = p.position.distanceMetersTo(nearest.position) / MILE_TO_METERS
                val ageMin = (nowMs - nearest.timestampMs) / 60_000L
                "${nearest.kind.name}@${String.format(Locale.US, "%.1f", distMi)}mi(${ageMin}m)"
            } else {
                "none"
            }
            val cfgA = settings.value.alerts
            val maxRangeM = cfgA.policeRangeMiles * MILE_TO_METERS
            val maxAgeMs = cfgA.maxReportAgeMinutes * 60_000L
            val inRange = alerts.count { p.position.distanceMetersTo(it.position) <= maxRangeM }
            val freshInRange = alerts.count {
                p.position.distanceMetersTo(it.position) <= maxRangeM &&
                    (it.timestampMs <= 0L || (nowMs - it.timestampMs) <= maxAgeMs)
            }
            Log.i(
                "SabrePlugin",
                "SABRE fusion: raw=${alerts.size} inRange(${cfgA.policeRangeMiles}mi)=$inRange " +
                    "fresh(<=${cfgA.maxReportAgeMinutes}m)=$freshInRange fused=${sabreFused.size} " +
                    "inPath=$inPathCnt nearest=$nearestTxt",
            )
        }
    }

    private fun rebuildMergedCrowdsourced() {
        val map = LinkedHashMap<String, CrowdsourcedAlertRecord>(liveHttpCrowdsourced.size + liveSabreAlerts.size)
        for (a in liveHttpCrowdsourced) map[a.id] = a
        for (a in liveSabreAlerts) map[a.id] = a
        liveCrowdsourced = map.values.toList()
    }

    private fun emitSabreFeedback(message: String) {
        _sabreFeedback.value = System.currentTimeMillis() to message
    }

    // =========================================================================
    // Voice Commands & "Hey Google" Assistant / Deep-Link Execution
    // =========================================================================

    private var lastManualVoiceStartMs: Long = 0L

    fun startManualVoiceCommand(playReadyChime: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (voiceListener.state.value.mode == VoiceListenMode.AWAITING_COMMAND) {
            if (now - lastManualVoiceStartMs < 700L) return true
            voiceListener.cancelManualListening()
            return true
        }
        lastManualVoiceStartMs = now
        if (playReadyChime && !settings.value.audio.masterMuted) {
            audioRouter.playReadyChime()
        }
        return voiceListener.startManualListening(startDelayMs = if (playReadyChime) 320L else 100L)
    }

    fun refreshVoiceListener() {
        val vc = settings.value.voice
        voiceListener.configure(vc.handsFreeWakeWordEnabled, vc.wakePhrase, vc.preferOfflineRecognition)
    }

    fun executeVoiceQuery(rawSpeech: String, fallbackToNavigation: Boolean = false): Boolean {
        val navActive = _navigationState.value.isActive
        val parsed = VoiceCommandParser.parse(rawSpeech)
            ?: if (fallbackToNavigation && VoiceCommandParser.isSafeNavigationFallback(rawSpeech, hasActiveNavigation = navActive)) {
                VoiceCommand.NavigateTo(rawSpeech.trim())
            } else {
                Log.i("VoiceCmd", "Unrecognized voice input (manual=$fallbackToNavigation, navActive=$navActive): \"$rawSpeech\"")
                val hint = if (navActive) {
                    "Didn't catch \"$rawSpeech\" — say Police, Accident, or Navigate to..."
                } else {
                    "Didn't catch command: \"$rawSpeech\""
                }
                emitSabreFeedback(hint)
                if (fallbackToNavigation) {
                    voiceListener.pauseForTts(2_000L)
                    audioRouter.speakGuidance("Didn't catch that", urgent = false, nowMs = System.currentTimeMillis())
                }
                return false
            }
        Log.i("VoiceCmd", "Dispatching voice command for \"$rawSpeech\" -> $parsed")
        return executeVoiceCommand(parsed)
    }

    fun executeDeepLinkUri(uriString: String?): Boolean {
        val cmd = VoiceCommandParser.parseDeepLink(uriString) ?: return false
        return executeVoiceCommand(cmd)
    }

    fun executeVoiceCommand(cmd: VoiceCommand): Boolean {
        val nowMs = System.currentTimeMillis()
        return when (cmd) {
            is VoiceCommand.Report -> {
                val rType = SabreReportType.entries.firstOrNull { it.name == cmd.reportTypeName }
                    ?: SabreReportType.POLICE_VISIBLE
                val ok = submitSabreReport(rType, isOpposite = cmd.isOpposite)
                Log.i("VoiceCmd", "Voice report: type=${rType.name} opp=${cmd.isOpposite} ok=$ok")
                voiceListener.pauseForTts(2_400L)
                if (ok) {
                    val oppTxt = if (cmd.isOpposite) " opposite side" else ""
                    audioRouter.speakGuidance("Reported ${rType.label}$oppTxt", urgent = false, nowMs = nowMs)
                } else {
                    val reason = if (_engineState.value.pose?.position?.isValid() != true) {
                        "Waiting for GPS lock"
                    } else {
                        "Report failed, check Sabre"
                    }
                    audioRouter.speakGuidance(reason, urgent = false, nowMs = nowMs)
                }
                ok
            }

            VoiceCommand.ConfirmNearestAlert -> confirmNearestSabreAlert()

            VoiceCommand.DiscardNearestAlert -> discardNearestSabreAlert()

            is VoiceCommand.NavigateTo -> {
                navigateByVoiceQuery(cmd.query)
                true
            }

            is VoiceCommand.NavigateToPoint -> {
                startNavigationTo(cmd.destination, cmd.label, "Voice Destination")
                emitSabreFeedback("Navigating to ${cmd.label}")
                audioRouter.speakGuidance("Navigating to ${cmd.label}", urgent = false, nowMs = nowMs)
                true
            }

            VoiceCommand.CancelNavigation -> {
                cancelNavigation()
                emitSabreFeedback("Navigation cancelled")
                audioRouter.speakGuidance("Navigation cancelled", urgent = false, nowMs = nowMs)
                true
            }

            is VoiceCommand.SetRallyMode -> {
                val hasNav = _navigationState.value.isActive
                val nextMode = when {
                    cmd.enabled && hasNav -> DrivingMode.NAV_AND_RALLY
                    cmd.enabled -> DrivingMode.RALLY_COPILOT
                    hasNav -> DrivingMode.NAVIGATION
                    else -> DrivingMode.RADAR_ONLY
                }
                setDrivingMode(nextMode)
                val status = if (cmd.enabled) "Rally Co-Pilot enabled" else "Rally Co-Pilot disabled"
                emitSabreFeedback(status)
                audioRouter.speakGuidance(status, urgent = false, nowMs = nowMs)
                true
            }

            is VoiceCommand.SetMute -> {
                updateSettings { it.copy(audio = it.audio.copy(masterMuted = cmd.muted)) }
                if (cmd.muted) muteDetector()
                emitSabreFeedback(if (cmd.muted) "Audio & radar muted" else "Audio unmuted")
                if (!cmd.muted) audioRouter.speakGuidance("Audio unmuted", urgent = false, nowMs = nowMs)
                true
            }

            VoiceCommand.LockoutBogey -> {
                val locked = lockoutPrimaryBogey()
                val msg = if (locked) "Bogey locked out" else "No active bogey to lock out"
                emitSabreFeedback(msg)
                audioRouter.speakGuidance(msg, urgent = false, nowMs = nowMs)
                locked
            }

            is VoiceCommand.SetWeatherOverlay -> {
                updateSettings { it.copy(display = it.display.copy(weatherOverlayEnabled = cmd.enabled)) }
                if (cmd.enabled) refreshWeatherUrlAsync(forceRefresh = true, verifyTile = false)
                val msg = if (cmd.enabled) "Weather radar enabled" else "Weather radar hidden"
                emitSabreFeedback(msg)
                audioRouter.speakGuidance(msg, urgent = false, nowMs = nowMs)
                true
            }

            VoiceCommand.RecenterMap -> {
                emitSabreFeedback("Map recentered")
                true
            }
        }
    }

    fun confirmNearestSabreAlert(): Boolean {
        val target = findNearestVotableThreat()
        if (target == null || target.sabreAlertId == null) {
            emitSabreFeedback("No nearby WzSabre alert to confirm")
            audioRouter.speakGuidance("No nearby alert to confirm", urgent = false, nowMs = System.currentTimeMillis())
            return false
        }
        val ok = confirmSabreAlert(target.id, target.sabreAlertId!!)
        if (ok) {
            audioRouter.speakGuidance("Confirmed ${target.title}", urgent = false, nowMs = System.currentTimeMillis())
        }
        return ok
    }

    fun discardNearestSabreAlert(): Boolean {
        val target = findNearestVotableThreat()
        if (target == null || target.sabreAlertId == null) {
            emitSabreFeedback("No nearby WzSabre alert to clear")
            audioRouter.speakGuidance("No nearby alert to clear", urgent = false, nowMs = System.currentTimeMillis())
            return false
        }
        val ok = discardSabreAlert(target.id, target.sabreAlertId!!)
        if (ok) {
            audioRouter.speakGuidance("Marked not there", urgent = false, nowMs = System.currentTimeMillis())
        }
        return ok
    }

    private fun findNearestVotableThreat(): com.openradar.core.engine.model.MapThreat? {
        val candidates = _engineState.value.activeThreats
            .filter { it.canVote && !it.sabreAlertId.isNullOrBlank() && !it.acknowledged }
        return candidates
            .filter { it.inPathOfTravel && it.distanceMeters <= 2.5 * MILE_TO_METERS }
            .sortedWith(compareByDescending<com.openradar.core.engine.model.MapThreat> { it.kind == ThreatKind.POLICE }.thenBy { it.distanceMeters })
            .firstOrNull()
            ?: candidates
                .filter { it.distanceMeters <= 400.0 }
                .sortedWith(compareByDescending<com.openradar.core.engine.model.MapThreat> { it.kind == ThreatKind.POLICE }.thenBy { it.distanceMeters })
                .firstOrNull()
    }

    private fun navigateByVoiceQuery(query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        emitSabreFeedback("Searching \"$trimmed\"...")
        searchJob?.cancel()
        searchJob = scope.launch(Dispatchers.IO) {
            val bias = _engineState.value.pose?.position
            val candidates: List<SearchPlaceResult> = if (isGoogleMapsEngineActive()) {
                val googleRes = navigationRepository.searchPlacesGoogle(
                    query = trimmed,
                    near = bias,
                    apiKey = BuildConfig.GOOGLE_MAPS_API_KEY,
                    androidPackage = appContext.packageName,
                    androidCertSha1 = googleMapsCapability.signingCertSha1Hex,
                )
                if (googleRes.isSuccess) {
                    val list = googleRes.getOrNull().orEmpty()
                    Log.i("NavSearch", "Voice Google query=\"$trimmed\" count=${list.size} top=${list.firstOrNull()?.let { "${it.name}|${it.subtitle}|${it.lat},${it.lon}|premise=${it.isExactPremise}|pid=${it.googlePlaceId}" } ?: "none"}")
                    list
                } else {
                    Log.w("NavSearch", "Voice Google search failed for \"$trimmed\": ${googleRes.exceptionOrNull()?.message}; falling back to OSM")
                    navigationRepository.searchPlaces(trimmed, bias).getOrNull().orEmpty()
                }
            } else {
                navigationRepository.searchPlaces(trimmed, bias).getOrNull().orEmpty()
            }
            _searchResults.value = candidates
            val best = candidates.firstOrNull()
            if (best == null) {
                emitSabreFeedback("No destination found for \"$trimmed\"")
                voiceListener.pauseForTts(2_200L)
                audioRouter.speakGuidance("No destination found for $trimmed", urgent = false, nowMs = System.currentTimeMillis())
            } else {
                val spokenDest = formatSpokenDestination(best.name, best.subtitle)
                startNavigationTo(
                    destination = GeoPoint(best.lat, best.lon),
                    name = best.name,
                    subtitle = best.subtitle,
                    placeId = best.googlePlaceId,
                )
                emitSabreFeedback("Navigating to $spokenDest")
                voiceListener.pauseForTts(2_600L)
                audioRouter.speakGuidance("Navigating to $spokenDest", urgent = false, nowMs = System.currentTimeMillis())
            }
        }
    }

    private fun formatSpokenDestination(name: String, subtitle: String): String {
        val cleanName = name.trim()
        val parts = subtitle.split(",").map { it.trim() }.filter { it.isNotEmpty() && !it.equals("USA", ignoreCase = true) && !it.equals("United States", ignoreCase = true) }
        val cityPart = parts.firstOrNull { p ->
            !p.equals(cleanName, ignoreCase = true) && !cleanName.contains(p, ignoreCase = true) && !p.all { it.isDigit() || it == '-' }
        }
        return if (cityPart != null) "$cleanName, $cityPart" else cleanName
    }

    private fun refreshRallyCorridorAsync(forceRefresh: Boolean = true) {
        val pose = _engineState.value.pose ?: return
        val pos = pose.position
        if (!pos.isValid()) return
        if (liveRallyCorridor.segments.isEmpty()) {
            liveRallyCorridor = RallyCorridorData("Loading OSM...", emptyList(), emptyList())
            evaluateNavigationAndRally(pose, force = true)
        }
        scope.launch(Dispatchers.IO) {
            liveRallyCorridor = rallyCorridorProvider.fetchCorridor(pos, forceRefresh = forceRefresh)
            _engineState.value.pose?.let { p ->
                evaluateNavigationAndRally(p, force = true)
            }
        }
    }

    fun muteDetector() {
        activeDriver.requestMute(true)
    }

    fun setDetectorDarkMode(dark: Boolean) {
        updateSettings { it.copy(detector = it.detector.copy(v1DarkModeOnConnect = dark)) }
        activeDriver.setDarkMode(dark)
    }

    fun refreshDetectorHardwareSettings() {
        activeDriver.refreshHardwareSettings()
    }

    fun writeDetectorHardwareSetting(writeIndex: Int, value: Int): Boolean {
        val ok = activeDriver.writeHardwareSetting(writeIndex, value)
        if (ok) {
            Log.i("RadarEngineController", "Sent Uniden HW setting BTreqSETC:$writeIndex=$value")
        }
        return ok
    }

    fun writeUnidenUserKBlock(
        slot1To5: Int,
        minFreqMhz: Int,
        maxFreqMhz: Int,
        direction: Int = 0,
        mode: Int = 3,
    ): Boolean {
        val updates = UnidenSettingsCodec.buildUserKBlockUpdates(
            slot1To5 = slot1To5,
            minFreqMhz = minFreqMhz,
            maxFreqMhz = maxFreqMhz,
            direction = direction,
            mode = mode,
        )
        val ok = activeDriver.writeHardwareSettingsBatch(updates)
        if (ok) {
            Log.i("RadarEngineController", "Programmed Uniden User K Block #$slot1To5: $minFreqMhz..$maxFreqMhz MHz mode=$mode dir=$direction")
        }
        return ok
    }

    fun removeTemporaryLockout(id: String) {
        smartFilterEngine.removeTemporaryLockout(id)
        _activeTempLockouts.value = smartFilterEngine.activeTemporaryLockouts()
        if (lastRawDetectorStatus.activeBogeys.isNotEmpty()) {
            applyDetectorStatus(lastRawDetectorStatus)
        }
    }

    fun clearTemporaryLockouts() {
        smartFilterEngine.clearTemporaryLockouts()
        _activeTempLockouts.value = emptyList()
        if (lastRawDetectorStatus.activeBogeys.isNotEmpty()) {
            applyDetectorStatus(lastRawDetectorStatus)
        }
    }

    fun clearTrafficSensorLockouts() {
        lockoutStore.clearByCategory(LockoutCategory.TRAFFIC_SENSOR)
        refreshLockoutFlows()
    }

    fun acknowledgeThreat(threatId: String) {
        acknowledgedThreatIds.add(threatId)
        val pose = _engineState.value.pose
        if (pose != null) {
            recomputeThreatFusion(pose.position, pose.bearingDeg, force = true)
        }
    }

    fun muteAllActiveAlerts() {
        _engineState.value.activeThreats.forEach { acknowledgedThreatIds.add(it.id) }
        if (_detectorStatus.value.activeBogeys.isNotEmpty()) {
            activeDriver.requestMute(true)
        }
        val pose = _engineState.value.pose
        if (pose != null) {
            recomputeThreatFusion(pose.position, pose.bearingDeg, force = true)
        }
    }

    /** Manually locks out the highest-priority active non-Laser radar bogey at the current GPS position. */
    fun lockoutPrimaryBogey(): Boolean {
        val pos = _engineState.value.pose?.position ?: return false
        val primary = _detectorStatus.value.activeBogeys.firstOrNull { !it.muted && it.band != RadarBand.LASER }
            ?: _detectorStatus.value.activeBogeys.firstOrNull { it.band != RadarBand.LASER }
            ?: return false
        val freq = primary.frequencyMhz ?: return false
        val added = lockoutStore.addManualLockout(primary.band, freq, pos) ?: return false
        refreshLockoutFlows()
        activeDriver.requestMuteMemory(true)
        val updatedBogeys = _detectorStatus.value.activeBogeys.map { b ->
            if (b.id == primary.id) b.copy(lockedOut = true, muteReason = MuteReason.GPS_LOCKOUT) else b
        }
        applyDetectorStatus(_detectorStatus.value.copy(activeBogeys = updatedBogeys))
        return added.isLockedActive
    }

    fun removeLockout(id: String) {
        lockoutStore.removeLockout(id)
        refreshLockoutFlows()
    }

    fun clearAllLockouts() {
        lockoutStore.clearAll()
        refreshLockoutFlows()
    }

    fun addFrequencyRule(rule: FrequencyRule) {
        updateSettings { cfg ->
            cfg.copy(detector = cfg.detector.copy(frequencyRules = cfg.detector.frequencyRules + rule))
        }
    }

    fun toggleFrequencyRule(ruleId: String, enabled: Boolean) {
        updateSettings { cfg ->
            cfg.copy(
                detector = cfg.detector.copy(
                    frequencyRules = cfg.detector.frequencyRules.map {
                        if (it.id == ruleId) it.copy(enabled = enabled) else it
                    },
                ),
            )
        }
    }

    fun removeFrequencyRule(ruleId: String) {
        updateSettings { cfg ->
            cfg.copy(
                detector = cfg.detector.copy(
                    frequencyRules = cfg.detector.frequencyRules.filterNot { it.id == ruleId },
                ),
            )
        }
    }

    fun reloadExCamDatabase(path: String) {
        updateSettings { it.copy(automation = it.automation.copy(customExCamPath = path.trim())) }
        loadExCamAsync(path.trim())
    }

    fun setFloatingHudRunning(running: Boolean) {
        _floatingHudRunning.value = running
    }

    fun toggleDarkTheme() {
        val currentlyDark = _engineState.value.darkTheme
        updateSettings {
            it.copy(
                display = it.display.copy(
                    themeMode = if (currentlyDark) ThemeMode.DAY else ThemeMode.NIGHT,
                ),
            )
        }
    }

    fun toggleMute() {
        updateSettings {
            it.copy(audio = it.audio.copy(masterMuted = !it.audio.masterMuted))
        }
    }

    fun toggleTerrainOverlay() {
        updateSettings {
            it.copy(display = it.display.copy(terrainOverlayEnabled = !it.display.terrainOverlayEnabled))
        }
    }

    /**
     * Cycles active map presentation mode from the bottom-right Layers button:
     * Google 3D Terrain -> Google Satellite Hybrid -> MapLibre 3D Terrain -> Google 3D Terrain
     * (or MapLibre 3D Terrain <-> MapLibre Standard when Google Maps is unavailable).
     */
    fun cycleMapMode() {
        val d = settings.value.display
        if (googleMapsCapability.isReady) {
            when {
                d.mapEngine == MapEngineMode.GOOGLE_MAPS && d.googleMapLayerMode == GoogleMapLayerMode.TERRAIN -> {
                    updateSettings {
                        it.copy(
                            display = it.display.copy(
                                mapEngine = MapEngineMode.GOOGLE_MAPS,
                                googleMapLayerMode = GoogleMapLayerMode.SATELLITE,
                            ),
                        )
                    }
                    emitSabreFeedback("Map: Google Satellite")
                }
                d.mapEngine == MapEngineMode.GOOGLE_MAPS -> {
                    updateSettings {
                        it.copy(
                            display = it.display.copy(
                                mapEngine = MapEngineMode.MAPLIBRE,
                                terrainOverlayEnabled = true,
                            ),
                        )
                    }
                    emitSabreFeedback("Map: MapLibre 3D Terrain")
                }
                else -> {
                    updateSettings {
                        it.copy(
                            display = it.display.copy(
                                mapEngine = MapEngineMode.GOOGLE_MAPS,
                                googleMapLayerMode = GoogleMapLayerMode.TERRAIN,
                                terrainOverlayEnabled = true,
                            ),
                        )
                    }
                    emitSabreFeedback("Map: Google 3D Terrain")
                }
            }
        } else {
            val nextTerrain = !d.terrainOverlayEnabled
            updateSettings {
                it.copy(display = it.display.copy(terrainOverlayEnabled = nextTerrain))
            }
            emitSabreFeedback(if (nextTerrain) "Map: MapLibre 3D Terrain" else "Map: MapLibre Standard")
        }
    }

    fun toggleTrafficOverlay() {
        updateSettings {
            it.copy(display = it.display.copy(trafficOverlayEnabled = !it.display.trafficOverlayEnabled))
        }
    }

    fun toggleBuildings3d() {
        updateSettings {
            it.copy(display = it.display.copy(buildings3dEnabled = !it.display.buildings3dEnabled))
        }
    }

    fun toggleWeatherOverlay() {
        val next = !settings.value.display.weatherOverlayEnabled
        updateSettings {
            it.copy(display = it.display.copy(weatherOverlayEnabled = next))
        }
        if (next) refreshWeatherUrlAsync(forceRefresh = true, verifyTile = false)
    }

    fun refreshWeatherNow() {
        refreshWeatherUrlAsync(forceRefresh = true, verifyTile = true)
    }

    fun toggleHeatmapOverlay() {
        updateSettings {
            it.copy(display = it.display.copy(heatmapOverlayEnabled = !it.display.heatmapOverlayEnabled))
        }
    }

    fun testAudioAlert(critical: Boolean) {
        audioRouter.playTestAlert(critical)
        if (critical && settings.value.audio.visualScreenFlashOnCritical) {
            _engineState.update { it.copy(criticalFlashEpochMs = System.currentTimeMillis()) }
        }
    }

    fun previewAlertTone(category: com.openradar.core.audio.AlertSoundCategory) {
        audioRouter.previewCategoryTone(category)
    }

    fun testCopilotVoice(): Boolean {
        voiceListener.pauseForTts(4_000L)
        return audioRouter.playTestCopilotCallout()
    }

    fun retryTtsEngine() {
        audioRouter.ensureTtsInitialized(force = true)
    }

    fun setSimulationEnabled(enabled: Boolean) {
        if (_simulationEnabled.value == enabled) return
        _simulationEnabled.value = enabled
        simJob?.cancel()
        simJob = null
        arbitrator.reset()
        interpolator.reset()
        acknowledgedThreatIds.clear()

        if (!enabled) {
            livePmTilesCameras = emptyList()
            liveAircraft = emptyList()
            _liveAircraftTracks.value = emptyList()
            liveHttpCrowdsourced = emptyList()
            rebuildMergedCrowdsourced()
            applyDetectorStatus(activeDriver.status.value)
            _engineState.update {
                it.copy(
                    activeThreats = emptyList(),
                    postedSpeedLimitMps = null,
                    speedLimitFromOcr = false,
                    speedLimitSource = com.openradar.core.engine.model.SpeedLimitSource.NONE,
                    currentStreetName = null,
                )
            }
            return
        }

        simJob = scope.launch(Dispatchers.Default) {
            var pos = GeoPoint(39.9612, -82.9988)
            var heading = 42.0
            var tick = 0
            val speedMps = 31.3 // ~70 mph
            val stepMs = 40L

            while (isActive) {
                val nowNanos = SystemClock.elapsedRealtimeNanos()
                val turnRateDegPerSec = 4.5 * sin(tick * 0.025)
                heading = (heading + turnRateDegPerSec * (stepMs / 1000.0) + 360.0) % 360.0
                pos = pos.offsetBy(speedMps * (stepMs / 1000.0), heading)

                handleRawFix(
                    RawGpsFix(
                        source = GpsSourceKind.RACEBOX_BLE,
                        lat = pos.lat,
                        lon = pos.lon,
                        hasSpeed = true,
                        speedMps = speedMps,
                        hasBearing = true,
                        bearingDeg = heading,
                        hasAccuracy = true,
                        accuracyM = 0.8,
                        altitudeM = 240.0,
                        elapsedRealtimeNanos = nowNanos,
                        fixValid = true,
                    ),
                )

                if (tick % 25 == 0) {
                    // Provide synthetic twisty backroad + stop sign + intersection when Rally mode is enabled in Demo!
                    if (settings.value.rally.enabled) {
                        liveRallyCorridor = buildDemoRallyCorridor(pos, heading)
                    }
                    val phase = (tick / 25) % 16
                    val simBogeys = if (phase in 4..9) {
                        val strength = (phase - 2).coerceIn(2, 7)
                        listOf(
                            RadarBogey(
                                id = "sim_ka",
                                band = RadarBand.KA,
                                frequencyMhz = 34_712.0,
                                signalStrength = strength,
                                direction = RadarDirection.FRONT,
                            ),
                        )
                    } else emptyList()

                    applyDetectorStatus(
                        DetectorStatus(
                            driverId = "uniden_sim",
                            displayName = "Uniden R8w (Demo)",
                            modelName = "R8w",
                            firmwareVersion = "1.28",
                            voltageVolts = 14.1,
                            connectionState = DetectorConnectionState.CONNECTED,
                            activeBogeys = simBogeys,
                        ),
                    )
                    liveCrowdsourced = listOf(
                        CrowdsourcedAlertRecord(
                            id = "sim-police-1",
                            kind = ThreatKind.POLICE,
                            position = pos.offsetBy(0.9 * MILE_TO_METERS, heading),
                            title = "Police Hidden · I-71 N",
                            confidence = 4,
                        ),
                    )
                    livePmTilesCameras = listOf(
                        FixedCameraRecord(
                            id = "sim-cam-1",
                            position = pos.offsetBy(1.5 * MILE_TO_METERS, (heading + 6.0) % 360.0),
                            kind = "speed_camera",
                            speedLimitMph = 65,
                        ),
                    )
                    liveAircraft = listOf(
                        AircraftTrack(
                            hex = "a12345",
                            callsign = "OHP4",
                            registration = "N40HP",
                            position = pos.offsetBy(2.8 * MILE_TO_METERS, (heading - 20.0 + 360.0) % 360.0),
                            altitudeFeet = 1850,
                            groundSpeedKnots = 92.0,
                            trackDeg = (heading + 90.0) % 360.0,
                            category = "A1",
                            isOrbiting = true,
                            cumulativeTurnDeg = 270.0,
                        ),
                    )
                    _liveAircraftTracks.value = liveAircraft
                    _engineState.update {
                        it.copy(
                            postedSpeedLimitMps = 29.06,
                            speedLimitFromOcr = false,
                            speedLimitSource = com.openradar.core.engine.model.SpeedLimitSource.MAP_FRESH,
                            currentStreetName = "I-71 N · Demo 25 Hz",
                        )
                    }
                    recomputeThreatFusion(pos, heading, force = true)
                }
                tick++
                delay(stepMs)
            }
        }
    }

    fun samplePoseAt(frameNanos: Long): KinematicPose? = interpolator.sampleAt(frameNanos)

    fun loadManifestUrl(url: String) {
        scope.launch { manifestRepository.loadFromUrl(url) }
    }

    fun resetManifestToDefaults() = manifestRepository.resetToDefaults()

    private fun applySettingsToSubsystems(cfg: OpenRadarSettings, initial: Boolean) {
        // 1. Audio router sync
        audioRouter.audioSettings = cfg.audio
        audioRouter.unitMetric = cfg.display.unitSystem == UnitSystem.METRIC

        // 2. GPS Lockout config sync
        lockoutStore.updateConfig(
            radiusMeters = cfg.detector.autoLockoutRadiusMeters,
            passes = cfg.detector.autoLockoutPasses,
            enabled = cfg.detector.autoLockoutEnabled,
        )

        // 3. RaceBox BLE enable/disable
        if (!initial && started) {
            if (cfg.automation.directRaceBoxBleEnabled && !_externalBridgeDetected.value) {
                raceBoxBleClient.start()
            } else {
                raceBoxBleClient.stop()
            }
        }

        // 4. Detector driver switching
        if (!initial && cfg.detector.driverMode != activeDriverMode) {
            activeDriverMode = cfg.detector.driverMode
            if (started) startSelectedDetectorDriver()
        }

        // 5. Custom ExCam database load
        if (cfg.automation.customExCamPath.isNotBlank()) {
            loadExCamAsync(cfg.automation.customExCamPath)
        } else {
            customExCamCameras = emptyList()
            _exCamCount.value = 0
        }

        // 5b. Weather provider / Rainbow API configuration sync (ignore pure opacity tweaks)
        val wxKey = weatherResolveKey(cfg.weather)
        if (!initial && wxKey != lastWeatherResolveKey) {
            lastWeatherResolveKey = wxKey
            refreshWeatherUrlAsync(forceRefresh = false)
        } else if (initial) {
            lastWeatherResolveKey = wxKey
        }

        if (!cfg.rally.enabled && _rallyState.value.active) {
            rallyPacenoteEngine.reset()
            _rallyState.value = RallyCopilotState(active = false)
        }
        if (!cfg.navigation.carPlayHudBridgeEnabled) {
            carPlayHudBridge.clear(cfg.navigation.autoNaviBroadcastEnabled)
        }

        // 5c. SABRE (WzSabre) plugin lifecycle sync
        if (initial) {
            lastSabreEnabled = cfg.sabre.enabled
            lastSabrePackage = cfg.sabre.selectedPackageName
        } else if (cfg.sabre.enabled != lastSabreEnabled || cfg.sabre.selectedPackageName != lastSabrePackage) {
            lastSabreEnabled = cfg.sabre.enabled
            lastSabrePackage = cfg.sabre.selectedPackageName
            if (started) {
                if (cfg.sabre.enabled) {
                    sabreClient.start(cfg.sabre.selectedPackageName)
                    lastSabrePollMs = 0L
                } else {
                    sabreClient.stop(sendShutdownBroadcast = true)
                    liveSabreAlerts = emptyList()
                    rebuildMergedCrowdsourced()
                }
            }
        }

        // 5d. Hands-Free Custom Wake-Word Listener sync
        if (!initial && started) {
            voiceListener.configure(
                handsFreeEnabled = cfg.voice.handsFreeWakeWordEnabled,
                phrase = cfg.voice.wakePhrase,
                offlinePreferred = cfg.voice.preferOfflineRecognition,
            )
        }

        // 5e. Comma Four AR Link & Zero-Reencode Dashcam sync
        commaArClient.configure(cfg.commaAr, shouldRun = started)
        dashcamRecorder.configure(
            enabled = started && cfg.commaAr.enabled && cfg.commaAr.hqDashcamEnabled,
            maxStorageGb = cfg.commaAr.hqDashcamMaxStorageGb,
            segmentSeconds = cfg.commaAr.hqDashcamSegmentSeconds,
            storageMode = cfg.commaAr.hqDashcamStorageMode,
        )
        refreshArModeAndLens()

        // 6. Resolve Theme (Manual or Astronomical Sunrise/Sunset)
        val pose = _engineState.value.pose
        val dark = resolveIsDarkTheme(cfg.display.themeMode, pose?.position)
        val profName = cfg.profiles.firstOrNull { it.id == cfg.activeProfileId }?.name ?: "Custom"

        _engineState.update { st ->
            st.copy(
                darkTheme = dark,
                audioMuted = cfg.audio.masterMuted,
                terrainOverlayEnabled = cfg.display.terrainOverlayEnabled,
                buildings3dEnabled = cfg.display.buildings3dEnabled,
                weatherOverlayEnabled = cfg.display.weatherOverlayEnabled,
                heatmapOverlayEnabled = cfg.display.heatmapOverlayEnabled,
                trafficOverlayEnabled = cfg.display.trafficOverlayEnabled,
                showRangeRings = cfg.display.showRangeRings,
                showRiskScoreGauge = cfg.display.showRiskScoreGauge,
                unitMetric = cfg.display.unitSystem == UnitSystem.METRIC,
                activeProfileName = profName,
                rangeRingDistancesMeters = cfg.display.rangeRingMiles.map { it * MILE_TO_METERS },
            )
        }

        if (pose != null) {
            recomputeThreatFusion(pose.position, pose.bearingDeg, force = true)
        }

        // Enforce Google Maps Platform ToS §15.2 on live map-engine toggle:
        // Never draw a Google route on MapLibre; upgrade OSRM -> Google when switching to Google Maps!
        if (!initial) {
            val activeNav = _navigationState.value
            val activeRoute = activeNav.route
            if (activeNav.isActive && activeRoute != null && navRouteJob?.isActive != true) {
                val googleNow = isGoogleMapsEngineActive(cfg)
                if (!googleNow && activeRoute.provider == NavRoute.PROVIDER_GOOGLE) {
                    // Immediately strip Google geometry/traffic from state and re-route via OSRM
                    navigationGuidance.clearRoute()
                    _navigationState.update { it.copy(route = null, isRouting = true) }
                    startNavigationTo(
                        destination = activeRoute.destination,
                        name = activeRoute.destinationName,
                        subtitle = activeRoute.destinationSubtitle,
                        silentRefresh = true,
                    )
                } else if (googleNow && activeRoute.provider != NavRoute.PROVIDER_GOOGLE) {
                    startNavigationTo(
                        destination = activeRoute.destination,
                        name = activeRoute.destinationName,
                        subtitle = activeRoute.destinationSubtitle,
                        silentRefresh = true,
                    )
                }
            }
        }
    }

    private fun resolveIsDarkTheme(mode: ThemeMode, pos: GeoPoint?): Boolean = when (mode) {
        ThemeMode.NIGHT -> true
        ThemeMode.DAY -> false
        ThemeMode.AUTO_SUN -> {
            if (pos != null && pos.isValid()) {
                AstronomicalThemeSolver.isNightAt(pos.lat, pos.lon, System.currentTimeMillis())
            } else true
        }
    }

    private fun startSelectedDetectorDriver() {
        unidenDriver.stop()
        v1g2Driver.stop()
        standaloneDriver.stop()
        when (settings.value.detector.driverMode) {
            DetectorDriverMode.UNIDEN_BLE -> {
                unidenDriver.start()
                applyDetectorStatus(unidenDriver.status.value)
            }
            DetectorDriverMode.VALENTINE_V1G2_BLE -> {
                v1g2Driver.start()
                applyDetectorStatus(v1g2Driver.status.value)
            }
            DetectorDriverMode.STANDALONE -> {
                standaloneDriver.start()
                applyDetectorStatus(standaloneDriver.status.value)
            }
        }
    }

    private fun refreshLockoutFlows() {
        _lockoutEntries.value = lockoutStore.allEntries()
        _lockoutCount.value = lockoutStore.activeLockouts().size
    }

    private fun buildRadarVisionContext(nowMs: Long): RadarVisionContext {
        val st = _engineState.value
        val pose = st.pose
        val pos = pose?.position?.takeIf { it.isValid() }
        val speedMph = pose?.speedMph ?: 0.0

        val vis = tboxVisionEngine.snapshot.value
        val visionFresh = vis.updatedAtMs > 0L && (nowMs - vis.updatedAtMs) <= 2_500L
        val tlVisible = visionFresh && vis.trafficLight != com.openradar.core.engine.ar.TrafficLightState.NONE
        val emergencyVisible = visionFresh && vis.emergencyVehicle

        val leads = commaArState.value.telemetry?.leads.orEmpty()
        val bestLead = leads
            .filter { it.prob >= 0.45 && it.dRel > 1.0 && it.dRel <= 120.0 }
            .minByOrNull { it.dRel }

        val nearestPoliceMeters = st.activeThreats
            .filter { it.kind == ThreatKind.POLICE }
            .minOfOrNull { it.distanceMeters }

        var nearestSignalMeters: Double? = null
        var nearestSignalLabel: String? = null
        if (pos != null) {
            for (sign in liveRallyCorridor.signs) {
                if (sign.kind == RallySignKind.TRAFFIC_SIGNAL) {
                    val d = pos.distanceMetersTo(sign.position)
                    if (nearestSignalMeters == null || d < nearestSignalMeters) {
                        nearestSignalMeters = d
                        nearestSignalLabel = sign.label?.takeIf { it.isNotBlank() } ?: "Traffic Signal"
                    }
                }
            }
            for (sigPt in roadsAndCamerasProvider.nearbyTrafficSignals()) {
                val d = pos.distanceMetersTo(sigPt)
                if (nearestSignalMeters == null || d < nearestSignalMeters) {
                    nearestSignalMeters = d
                    nearestSignalLabel = "Traffic Signal"
                }
            }
        }

        return RadarVisionContext(
            driverPos = pos,
            driverSpeedMph = speedMph,
            trafficLightVisible = tlVisible,
            trafficLightStateLabel = if (tlVisible) vis.trafficLight.name else "",
            emergencyVehicleVisible = emergencyVisible,
            nearbyPoliceThreatMeters = nearestPoliceMeters,
            nearbyTrafficSignalMeters = nearestSignalMeters,
            nearbyTrafficSignalLabel = nearestSignalLabel,
            leadVehicleDistMeters = bestLead?.dRel,
            leadVehicleRelSpeedMps = bestLead?.vRel,
            visionVehicleCount = if (visionFresh) vis.nearbyVehicleCount else 0,
            closestVisionVehicleArea = if (visionFresh) vis.closestVehicleArea else 0f,
            streetName = st.currentStreetName,
        )
    }

    private fun applyDetectorStatus(rawDs: DetectorStatus) = synchronized(detectorFilterLock) {
        lastRawDetectorStatus = rawDs
        val nowMs = System.currentTimeMillis()
        val detCfg = settings.value.detector
        val speedMph = _engineState.value.pose?.speedMph ?: 0.0
        val ruleBogeys = FrequencyRuleEngine.apply(rawDs.activeBogeys, detCfg, speedMph)
        val visionCtx = buildRadarVisionContext(nowMs)
        val smartRes = smartFilterEngine.evaluate(
            bogeys = ruleBogeys,
            settings = detCfg,
            ctx = visionCtx,
            nowMs = nowMs,
        )
        val processedBogeys = smartRes.bogeys

        val alreadyHardwareMuted = rawDs.activeBogeys.isNotEmpty() && rawDs.activeBogeys.all {
            it.muteReason == MuteReason.USER_MUTED ||
                it.muteReason == MuteReason.MUTE_MEMORY ||
                it.muteReason == MuteReason.AUTO_MUTE_MEMORY ||
                it.muteReason == MuteReason.QUIET_RIDE_MUTE
        }
        if (smartRes.shouldMuteHardwareSpeaker && !alreadyHardwareMuted && !_simulationEnabled.value) {
            Log.i("SmartRadarFilter", "Auto-muting hardware detector speaker: ${smartRes.hardwareMuteReason}")
            activeDriver.requestMute(true)
        } else if (smartRes.shouldUnmuteHardwareSpeaker && !_simulationEnabled.value) {
            Log.i("SmartRadarFilter", "Unmuting hardware detector speaker on strong signal breakout")
            activeDriver.requestMute(false)
        }

        // Optional: promote recurring BSD K-band channel into a free Uniden hardware User K Block slot
        smartRes.bsdHardwareBlockCandidateMhz?.let { candMhz ->
            if (detCfg.bsdPromoteToHardwareBlock && detCfg.driverMode == DetectorDriverMode.UNIDEN_BLE && !_simulationEnabled.value) {
                val hw = unidenDriver.hardwareSettings.value
                if (hw.loaded && !hw.hasActiveHardwareKBlockCovering(candMhz)) {
                    val freeSlot = hw.findFreeUserKBlockSlot()
                    if (freeSlot != null) {
                        writeUnidenUserKBlock(
                            slot1To5 = freeSlot,
                            minFreqMhz = (candMhz - 4).coerceIn(23_900, 24_250),
                            maxFreqMhz = (candMhz + 4).coerceIn(23_900, 24_250),
                            direction = 0,
                            mode = 3, // Mute
                        )
                    }
                }
            }
        }

        _activeTempLockouts.value = smartRes.activeTempLockouts
        _smartFilterSafetyOverride.value = smartRes.safetyOverrideActive

        val ds = rawDs.copy(
            activeBogeys = processedBogeys,
            detectorMuted = processedBogeys.isNotEmpty() && processedBogeys.all { it.muted },
        )
        _detectorStatus.value = ds
        refreshLockoutFlows()

        _engineState.update {
            it.copy(
                detectorConnected = ds.connectionState == DetectorConnectionState.CONNECTED,
                detectorLabel = buildString {
                    append(ds.displayName)
                    if (ds.connectionState == DetectorConnectionState.SCANNING) append(" (Scan)")
                    else if (ds.connectionState == DetectorConnectionState.CONNECTING) append(" (Link)")
                    ds.voltageVolts?.let { v -> append(String.format(Locale.US, " · %.1fV", v)) }
                },
            )
        }
        val pose = _engineState.value.pose
        if (pose != null) {
            recomputeThreatFusion(pose.position, pose.bearingDeg, force = true)
        }
    }

    private fun recomputeThreatFusion(pos: GeoPoint, bearingDeg: Double, force: Boolean = false) {
        val nowMs = System.currentTimeMillis()
        if (!force && (nowMs - lastFusionMs) < 500L) return
        lastFusionMs = nowMs

        val cfg = settings.value
        val speedMph = _engineState.value.pose?.speedMph ?: 0.0
        val metric = cfg.display.unitSystem == UnitSystem.METRIC

        val bogeyInputs = _detectorStatus.value.activeBogeys.map { b ->
            DetectorBogeyInput(
                id = b.id,
                bandLabel = b.band.name,
                isLaser = b.band == RadarBand.LASER,
                isKa = b.band == RadarBand.KA || b.band == RadarBand.KA_POP,
                frequencyLabel = b.frequencyLabel,
                strength = b.signalStrength,
                directionLabel = b.direction.name,
                muted = b.muted,
                audioDucked = b.duckGain < 0.95f,
                prioritized = b.prioritized,
            )
        }

        val allCameras = if (customExCamCameras.isEmpty()) livePmTilesCameras else livePmTilesCameras + customExCamCameras

        // Automatic two-way WzSabre Police Reporting on Strong Ka & Any Laser detection
        val currentPose = _engineState.value.pose
        if (currentPose != null && !_simulationEnabled.value && bogeyInputs.isNotEmpty()) {
            val autoAction = autoPoliceReporter.evaluate(
                pose = currentPose,
                bogeys = bogeyInputs,
                crowdsourcedAlerts = liveCrowdsourced,
                settings = cfg.sabre,
                isSimulation = false,
                nowMs = nowMs,
            )
            when (autoAction) {
                is AutoPoliceAction.SubmitNewPolice -> {
                    val repType = if (autoAction.hidden) SabreReportType.POLICE_HIDING else SabreReportType.POLICE_VISIBLE
                    val sent = sabreClient.submitReport(
                        pos = autoAction.position,
                        headingDeg = autoAction.headingDeg,
                        altitudeMeters = autoAction.altitudeMeters,
                        type = repType,
                        isOpposite = false,
                        timeDeltaSeconds = 0,
                        test = autoAction.testMode,
                        reason = autoAction.reason,
                    )
                    if (sent) {
                        settingsRepository.recordSighting(autoAction.position, ThreatKind.POLICE.name, nowMs)
                        val prefix = if (autoAction.testMode) "[TEST] " else "✓ "
                        emitSabreFeedback("${prefix}Auto-reported Police (${autoAction.reason})")
                        if (cfg.sabre.announceAutoReportsTts) {
                            audioRouter.speakGuidance(
                                if (autoAction.testMode) "Test police report" else "Police reported",
                                urgent = false,
                                nowMs = nowMs,
                            )
                        }
                    }
                }
                is AutoPoliceAction.ConfirmExistingPolice -> {
                    val sent = sabreClient.confirmAlert(
                        pos = autoAction.position,
                        sabreAlertId = autoAction.sabreAlertId,
                        test = autoAction.testMode,
                        reason = autoAction.reason,
                    )
                    if (sent) {
                        val prefix = if (autoAction.testMode) "[TEST] " else "✓ "
                        emitSabreFeedback("${prefix}Auto-confirmed Police (${autoAction.reason})")
                        if (cfg.sabre.announceAutoReportsTts) {
                            audioRouter.speakGuidance(
                                if (autoAction.testMode) "Test police confirmed" else "Police confirmed",
                                urgent = false,
                                nowMs = nowMs,
                            )
                        }
                    }
                }
                null -> Unit
            }
        }

        val activeRouteAhead = _navigationState.value.takeIf { it.isActive }?.route?.geometry?.let { geom ->
            RallyPacenoteEngine.trimPolylineFromDriver(
                driverPos = pos,
                pts = geom,
                maxMeters = cfg.alerts.policeRangeMiles * MILE_TO_METERS + 500.0,
                driverBearingDeg = bearingDeg,
            )
        }
        val forwardPath = when {
            !activeRouteAhead.isNullOrEmpty() && activeRouteAhead.size >= 2 -> activeRouteAhead
            _rallyState.value.forwardPath.size >= 2 -> _rallyState.value.forwardPath
            else -> emptyList()
        }

        val potholeCfg = cfg.potholeAutoMap
        val learnedPotholeAlerts = if (potholeCfg.enabled) {
            potholeAutoMapEngine.toActiveAlertRecords(
                driverPos = pos,
                nowMs = nowMs,
                maxRangeMeters = potholeCfg.alertRangeMeters.coerceAtLeast(1_500.0),
            )
        } else {
            emptyList()
        }
        val combinedCrowdsourced = if (learnedPotholeAlerts.isEmpty()) {
            liveCrowdsourced
        } else {
            liveCrowdsourced + learnedPotholeAlerts
        }

        val fusedRaw = ThreatFusionEngine.fuse(
            driverPos = pos,
            driverBearingDeg = bearingDeg,
            detectorBogeys = bogeyInputs,
            cameras = allCameras,
            aircraft = liveAircraft,
            crowdsourced = combinedCrowdsourced,
            filters = cfg.alerts,
            driverSpeedMph = speedMph,
            acknowledgedIds = acknowledgedThreatIds,
            unitMetric = metric,
            nowMs = nowMs,
            forwardPath = forwardPath,
        )
        val fused = if (!potholeCfg.audioAlertsEnabled) {
            fusedRaw.map { t ->
                if (t.kind == ThreatKind.POTHOLE && t.id.startsWith("cs_${PotholeAutoMapEngine.LEARNED_POTHOLE_ID_PREFIX}")) {
                    t.copy(muted = true)
                } else {
                    t
                }
            }
        } else {
            fusedRaw
        }

        // Record local sightings & alert session log for unmuted enforcement threats
        if (!_simulationEnabled.value) {
            fused.firstOrNull { !it.muted && !it.acknowledged }?.let { top ->
                if (top.kind in setOf(ThreatKind.POLICE, ThreatKind.LASER, ThreatKind.RADAR, ThreatKind.AIRCRAFT)) {
                    settingsRepository.recordSighting(top.position, top.kind.name, nowMs)
                }
                if (top.severity == ThreatSeverity.CRITICAL || top.severity == ThreatSeverity.HIGH) {
                    settingsRepository.recordAlertLog(
                        AlertHistoryEntry(
                            id = UUID.randomUUID().toString().take(8),
                            timestampMs = nowMs,
                            kind = top.kind.name,
                            severity = top.severity.name,
                            title = top.title,
                            subtitle = top.subtitle,
                            lat = pos.lat,
                            lon = pos.lon,
                            speedMph = speedMph.roundToInt(),
                        ),
                    )
                }
            }
        }

        // Dynamic Risk Score (0..10)
        val risk = RiskScoreEstimator.estimate(
            driverPos = pos,
            activeThreats = fused,
            historicalSightings = settingsRepository.sightings.value,
            nowEpochMs = nowMs,
        )

        // Trigger critical edge flash when an unmuted, non-ducked CRITICAL threat is present
        val hasCritical = fused.any { !it.muted && !it.audioDucked && !it.acknowledged && it.severity == ThreatSeverity.CRITICAL }
        val nextFlashMs = if (hasCritical && cfg.audio.visualScreenFlashOnCritical) nowMs else _engineState.value.criticalFlashEpochMs

        val autoDark = resolveIsDarkTheme(cfg.display.themeMode, pos)
        _engineState.update {
            it.copy(
                activeThreats = fused,
                riskScore = risk.score,
                riskLabel = risk.label,
                darkTheme = autoDark,
                criticalFlashEpochMs = nextFlashMs,
            )
        }
        audioRouter.onThreatsUpdated(fused, nowMs)
    }

    private fun restorePersistedPoseSeed() {
        runCatching {
            val savedAt = lastPosePrefs.getLong("ts_ms", 0L)
            if (savedAt <= 0L || (System.currentTimeMillis() - savedAt) > 7L * 86_400_000L) return
            val lat = java.lang.Double.longBitsToDouble(lastPosePrefs.getLong("lat_bits", 0L))
            val lon = java.lang.Double.longBitsToDouble(lastPosePrefs.getLong("lon_bits", 0L))
            val brg = java.lang.Double.longBitsToDouble(lastPosePrefs.getLong("brg_bits", 0L))
            val alt = java.lang.Double.longBitsToDouble(lastPosePrefs.getLong("alt_bits", 0L))
            val pt = GeoPoint(lat, lon)
            if (pt.isValid()) {
                visualRoadNavEngine.seedFromLastKnown(
                    position = pt,
                    bearingDeg = if (brg.isFinite()) brg else 0.0,
                    altitudeM = if (alt.isFinite()) alt else 0.0,
                    accuracyM = 35.0,
                    nowNanos = SystemClock.elapsedRealtimeNanos(),
                )
            }
        }
    }

    private fun persistPoseSeed(pos: GeoPoint, bearingDeg: Double, altitudeM: Double, nowMs: Long) {
        if ((nowMs - lastPersistedPoseMs) < 15_000L || !pos.isValid()) return
        lastPersistedPoseMs = nowMs
        runCatching {
            lastPosePrefs.edit()
                .putLong("lat_bits", java.lang.Double.doubleToRawLongBits(pos.lat))
                .putLong("lon_bits", java.lang.Double.doubleToRawLongBits(pos.lon))
                .putLong("brg_bits", java.lang.Double.doubleToRawLongBits(bearingDeg))
                .putLong("alt_bits", java.lang.Double.doubleToRawLongBits(altitudeM))
                .putLong("ts_ms", nowMs)
                .apply()
        }
    }

    private fun refreshVisualNavMapContext(nowMs: Long = System.currentTimeMillis()) {
        lastVisualMapContextRefreshMs = nowMs
        val navRoute = _navigationState.value.route
        val pos = _engineState.value.pose?.position
        val ctx = roadsAndCamerasProvider.queryVisualMapContext(
            pos = pos,
            routeGeometry = navRoute?.geometry.orEmpty(),
            routeSteps = navRoute?.steps.orEmpty(),
        )
        visualRoadNavEngine.updateMapContext(ctx)
    }

    private fun publishVisualNavStatus(status: VisualNavStatus, nowMs: Long, force: Boolean) {
        if (status.active != lastLoggedVisualNavActive) {
            lastLoggedVisualNavActive = status.active
            Log.i(
                "VisualRoadNav",
                if (status.active) {
                    "Visual-Inertial Road Navigation ACTIVE (acc=±${"%.0f".format(status.estimatedAccuracyM)}m " +
                        "road=${status.matchedRoadName ?: "?"} anchor=${status.lastAnchorKind.shortLabel})"
                } else {
                    "Visual-Inertial Road Navigation STANDBY (real GNSS locked)"
                },
            )
        }
        if (force || (nowMs - lastVisualNavUiPushMs) >= 250L) {
            lastVisualNavUiPushMs = nowMs
            _visualNavState.value = status
        }
    }

    private fun handleRawFix(raw: RawGpsFix) {
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val nowMs = System.currentTimeMillis()
        val (result, sampled) = synchronized(gpsArbLock) {
            val res = arbitrator.onFix(raw, nowNanos)
            val acc = res.acceptedSample
            val smp = if (acc != null) {
                interpolator.onSample(acc, res.health)
                interpolator.sampleAt(nowNanos)
            } else {
                interpolator.updateHealth(res.health)
                null
            }
            res to smp
        }

        if (result.externalBridgeDetected != _externalBridgeDetected.value) {
            _externalBridgeDetected.value = result.externalBridgeDetected
            if (result.externalBridgeDetected) {
                raceBoxBleClient.stop()
            } else if (started && settings.value.automation.directRaceBoxBleEnabled) {
                raceBoxBleClient.start()
            }
        }

        val accepted = result.acceptedSample
        if (accepted != null) {
            if (accepted.source != GpsSourceKind.VISUAL_DR) {
                if (accepted.accuracyM <= 22.0) {
                    visualRoadNavEngine.onRealGnssAnchor(
                        position = accepted.position,
                        bearingDeg = accepted.bearingDeg,
                        speedMps = accepted.speedMps,
                        accuracyM = accepted.accuracyM,
                        altitudeM = accepted.altitudeM,
                        nowMs = nowMs,
                        nowNanos = nowNanos,
                    )
                    persistPoseSeed(accepted.position, accepted.bearingDeg, accepted.altitudeM, nowMs)
                    if (lastLoggedVisualNavActive) {
                        publishVisualNavStatus(visualRoadNavEngine.statusSnapshot(nowMs), nowMs, force = true)
                    }
                } else {
                    visualRoadNavEngine.seedFromLastKnown(
                        position = accepted.position,
                        bearingDeg = accepted.bearingDeg,
                        altitudeM = accepted.altitudeM,
                        accuracyM = accepted.accuracyM,
                        nowNanos = nowNanos,
                    )
                }
            }
            _engineState.update { st ->
                st.copy(
                    pose = sampled ?: st.pose,
                    health = result.health,
                    activeSource = result.activeSource,
                    gpsRateHz = result.activeRateHz,
                )
            }
            if (sampled != null) {
                recomputeThreatFusion(sampled.position, sampled.bearingDeg, force = false)
                evaluateNavigationAndRally(sampled, force = false)
            }
        } else {
            _engineState.update { st ->
                st.copy(
                    health = result.health,
                    activeSource = result.activeSource,
                    gpsRateHz = result.activeRateHz,
                )
            }
        }

        // Feed 25 Hz RaceBox 3-axis IMU (from StingerLauncher bridge or direct RaceBox BLE) into Pothole Auto-Mapper
        if (raw.hasImu && !_simulationEnabled.value) {
            val nowMs = System.currentTimeMillis()
            lastRaceBoxImuMs = nowMs
            val poseForImu = _engineState.value.pose
            processImuSample(
                axG = raw.accelXG,
                ayG = raw.accelYG,
                azG = raw.accelZG,
                sampleNanos = raw.elapsedRealtimeNanos,
                nowMs = nowMs,
                pose = poseForImu,
                imuSource = if (raw.source == GpsSourceKind.RACEBOX_BLE) "RACEBOX BLE" else "RACEBOX 25Hz",
            )
        }
    }

    fun clearLearnedPotholes() {
        potholeAutoMapEngine.clearAll()
        _potholeTelemetry.value = potholeAutoMapEngine.telemetrySnapshot()
        scope.launch(Dispatchers.IO) {
            learnedPotholeStore.clear()
        }
        _engineState.value.pose?.let { p ->
            recomputeThreatFusion(p.position, p.bearingDeg, force = true)
        }
    }

    private fun startDeviceAccelerometerFallback() {
        if (deviceAccelRegistered) return
        val sm = sensorManager ?: return
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val ok = runCatching {
            sm.registerListener(deviceAccelListener, accel, SensorManager.SENSOR_DELAY_GAME)
        }.getOrDefault(false)
        deviceAccelRegistered = ok
    }

    private fun stopDeviceAccelerometerFallback() {
        if (!deviceAccelRegistered) return
        deviceAccelRegistered = false
        runCatching { sensorManager?.unregisterListener(deviceAccelListener) }
    }

    private fun processImuSample(
        axG: Double,
        ayG: Double,
        azG: Double,
        sampleNanos: Long,
        nowMs: Long,
        pose: KinematicPose?,
        imuSource: String,
    ) {
        val cfg = settings.value.potholeAutoMap
        val events = potholeAutoMapEngine.onImuSample(
            accelXG = axG,
            accelYG = ayG,
            accelZG = azG,
            sampleNanos = sampleNanos,
            nowMs = nowMs,
            pose = pose,
            settings = cfg,
            imuSourceLabel = imuSource,
        )
        handlePotholeEvents(events, nowMs, pose)
    }

    private fun processCommaImuSample(
        axG: Double,
        ayG: Double,
        azG: Double,
        sampleNanos: Long,
        nowMs: Long,
        pose: KinematicPose?,
    ) {
        val cfg = settings.value.potholeAutoMap
        val events = potholeAutoMapEngine.onCommaImuSample(
            accelXG = axG,
            accelYG = ayG,
            accelZG = azG,
            sampleNanos = sampleNanos,
            nowMs = nowMs,
            pose = pose,
            settings = cfg,
        )
        handlePotholeEvents(events, nowMs, pose)
    }

    private fun handlePotholeEvents(
        events: List<com.openradar.core.engine.threat.PotholeEvent>,
        nowMs: Long,
        pose: KinematicPose?,
    ) {
        if (events.isNotEmpty() || (nowMs - lastPotholeUiPushMs) >= 200L) {
            lastPotholeUiPushMs = nowMs
            _potholeTelemetry.value = potholeAutoMapEngine.telemetrySnapshot(nowMs)
        }
        if (events.isNotEmpty()) {
            val dbSnapshot = potholeAutoMapEngine.exportDatabase()
            scope.launch(Dispatchers.IO) {
                learnedPotholeStore.save(dbSnapshot)
            }
            for (ev in events) {
                Log.i(
                    "PotholeAutoMap",
                    "${ev.kind}: id=${ev.pothole.id} @ ${ev.pothole.lat},${ev.pothole.lon} " +
                        "vertG=${"%.2f".format(ev.measuredVertG)} hits=${ev.pothole.hitCount} " +
                        "reopened=${ev.pothole.reopenedCount} clear=${ev.pothole.passClearCount}",
                )
            }
            if (pose != null && events.any { it.kind != PotholeEventKind.CONFIRMED }) {
                recomputeThreatFusion(pose.position, pose.bearingDeg, force = true)
            }
        }
    }

    private fun startDynamicBeeperLoop() {
        beeperJob?.cancel()
        beeperJob = scope.launch(Dispatchers.Default) {
            var lastFilterTickMs = 0L
            while (isActive) {
                val nowMs = System.currentTimeMillis()
                // Periodically re-evaluate time-based SmartRadarFilterEngine rules (Auto-Mute / Auto-Duck /
                // BSD timers) even when BLE StateFlow deduplicates steady identical bogey readings!
                val rawDs = lastRawDetectorStatus
                if (rawDs.activeBogeys.isNotEmpty() && (nowMs - lastFilterTickMs) >= 250L) {
                    lastFilterTickMs = nowMs
                    applyDetectorStatus(rawDs)
                }
                val bogeys = _detectorStatus.value.activeBogeys.filter { !it.muted }
                if (bogeys.isNotEmpty() && settings.value.audio.dynamicBeeperEnabled && !settings.value.audio.masterMuted) {
                    // Always prioritize highest-threat radar band first (Laser > Ka > MRCD > K > X),
                    // then strongest signal within that band so a strong K-band false never masks Ka.
                    val top = bogeys.maxWithOrNull(
                        compareBy<com.openradar.core.radar.RadarBogey> { mapRadarBeepBand(it.band).bandPriority }
                            .thenBy { it.signalStrength },
                    )
                    if (top != null) {
                        audioRouter.onRadarStrengthTick(
                            maxUnmutedStrength = top.signalStrength,
                            band = mapRadarBeepBand(top.band),
                            nowMs = nowMs,
                            gainMultiplier = top.duckGain,
                        )
                    }
                }
                delay(120L)
            }
        }
    }

    private fun mapRadarBeepBand(band: RadarBand): com.openradar.core.audio.RadarBeepBand = when (band) {
        RadarBand.LASER -> com.openradar.core.audio.RadarBeepBand.LASER
        RadarBand.KA, RadarBand.KA_POP -> com.openradar.core.audio.RadarBeepBand.KA
        RadarBand.MRCD, RadarBand.MRCT, RadarBand.GATSO -> com.openradar.core.audio.RadarBeepBand.MRCD
        RadarBand.K, RadarBand.K_POP -> com.openradar.core.audio.RadarBeepBand.K
        RadarBand.X, RadarBand.UNKNOWN -> com.openradar.core.audio.RadarBeepBand.X
    }

    private fun startHealthWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                val res = synchronized(gpsArbLock) {
                    val r = arbitrator.evaluateHealthAt(SystemClock.elapsedRealtimeNanos())
                    interpolator.updateHealth(r.health)
                    r
                }
                _engineState.update { st ->
                    if (st.health == res.health && st.activeSource == res.activeSource) st
                    else st.copy(
                        health = res.health,
                        activeSource = res.activeSource,
                        gpsRateHz = if (res.health == GpsHealthState.NO_FIX) 0.0 else res.activeRateHz,
                    )
                }
                refreshArModeAndLens()
                val nowThermalMs = System.currentTimeMillis()
                if ((nowThermalMs - lastThermalPollMs) >= 2_500L) {
                    lastThermalPollMs = nowThermalMs
                    val th = thermalMonitor.sample(
                        governorEnabled = settings.value.commaAr.visionThermalThrottleEnabled,
                        nowMs = nowThermalMs,
                    )
                    commaArClient.updateThermalBudget(
                        visionIntervalMs = th.targetVisionIntervalMs,
                        ocrIntervalMs = th.targetOcrIntervalMs,
                        signOcrAllowed = th.signOcrAllowed,
                        thermalTier = th.tier,
                    )
                }
            }
        }
    }

    private fun startLiveDataLoop() {
        dataLoopJob?.cancel()
        dataLoopJob = scope.launch(Dispatchers.IO) {
            var tick = 0
            while (isActive) {
                if (!_simulationEnabled.value) {
                    val pose = _engineState.value.pose
                    val manifest = manifestRepository.state.value.manifest
                    if (pose != null && pose.position.isValid()) {
                        // Run each data feed independently so a slow Overpass or Rally call
                        // NEVER blocks ADS-B, WzSabre, Cameras, or Roads while parked or driving!
                        if (tick % 2 == 0 && roadsFetchJob?.isActive != true) {
                            roadsFetchJob = launch(Dispatchers.IO) {
                                val road = roadsAndCamerasProvider.queryRoadContext(pose.position)
                                livePmTilesCameras = roadsAndCamerasProvider.queryNearbyCameras(pose.position)
                                refreshVisualNavMapContext(System.currentTimeMillis())
                                if (road != null) {
                                    val nowMs = System.currentTimeMillis()
                                    val newStreet = road.streetName
                                    val sameStreetAsLastOsm = !newStreet.isNullOrBlank() &&
                                        !lastOsmStreetName.isNullOrBlank() &&
                                        newStreet.equals(lastOsmStreetName, ignoreCase = true)
                                    val incomingPsl = road.postedSpeedLimitMps
                                    if (incomingPsl != null) {
                                        val keepExplicitOnSameStreet = road.isEstimatedDefault &&
                                            sameStreetAsLastOsm &&
                                            lastOsmSpeedLimitExplicit &&
                                            lastOsmSpeedLimitMps != null
                                        if (!keepExplicitOnSameStreet) {
                                            lastOsmSpeedLimitMps = incomingPsl
                                            lastOsmSpeedLimitExplicit = !road.isEstimatedDefault
                                        }
                                        lastOsmSpeedLimitConfirmedAtMs = nowMs
                                        lastOsmSpeedLimitCarriedOver = false
                                    } else if (!newStreet.isNullOrBlank() && !sameStreetAsLastOsm && lastOsmSpeedLimitMps != null) {
                                        // Entered a different road with no mapped speed limit: mark held limit stale
                                        lastOsmSpeedLimitCarriedOver = true
                                    }
                                    if (!newStreet.isNullOrBlank()) {
                                        lastOsmStreetName = newStreet
                                    }
                                    val roadChangedAfterOcr = !newStreet.isNullOrBlank() &&
                                        !activeOcrStreetName.isNullOrBlank() &&
                                        !newStreet.equals(activeOcrStreetName, ignoreCase = true)
                                    val ocrFresh = settings.value.commaAr.visionSpeedSignOcrEnabled &&
                                        activeOcrSpeedMph in 15..85 &&
                                        (nowMs - activeOcrSpeedAtMs) <= com.openradar.core.engine.ar.SpeedSignTemporalFilter.SIGN_HOLD_MS &&
                                        !roadChangedAfterOcr
                                    if (roadChangedAfterOcr) {
                                        activeOcrSpeedMph = 0
                                    }
                                    val effectiveDbPsl = lastOsmSpeedLimitMps ?: incomingPsl
                                    val resolvedPsl = if (ocrFresh) {
                                        activeOcrSpeedMph * TboxTacticalSynthesizer.MPH_TO_MPS
                                    } else {
                                        effectiveDbPsl ?: _engineState.value.postedSpeedLimitMps
                                    }
                                    val resolvedSource = com.openradar.core.engine.model.SpeedLimitSourceEvaluator.resolve(
                                        postedSpeedLimitMps = resolvedPsl,
                                        fromOcr = ocrFresh,
                                        ocrConfirmedAtMs = activeOcrSpeedAtMs,
                                        mapConfirmedAtMs = lastOsmSpeedLimitConfirmedAtMs,
                                        mapCarriedOverWithoutMatch = lastOsmSpeedLimitCarriedOver || (effectiveDbPsl == null),
                                        nowMs = nowMs,
                                    )
                                    val dbMphLog = effectiveDbPsl?.times(com.openradar.core.engine.model.MPS_TO_MPH)?.toInt() ?: -1
                                    val logKey = "${newStreet ?: "?"}|$dbMphLog|${road.isEstimatedDefault}|$ocrFresh|${resolvedSource.name}"
                                    if (logKey != lastLoggedRoadPslKey) {
                                        lastLoggedRoadPslKey = logKey
                                        Log.i(
                                            "RoadPsl",
                                            "street=${newStreet ?: "?"} dbMph=$dbMphLog " +
                                                "est=${road.isEstimatedDefault} ocrFresh=$ocrFresh src=${resolvedSource.name} dist=${"%.1f".format(road.distanceMeters)}m",
                                        )
                                    }
                                    _engineState.update {
                                        it.copy(
                                            currentStreetName = newStreet ?: it.currentStreetName,
                                            postedSpeedLimitMps = resolvedPsl,
                                            speedLimitFromOcr = ocrFresh,
                                            speedLimitSource = resolvedSource,
                                        )
                                    }
                                } else {
                                    refreshSpeedLimitFreshness(System.currentTimeMillis())
                                }
                                recomputeThreatFusion(pose.position, pose.bearingDeg, force = true)
                            }
                        } else {
                            refreshSpeedLimitFreshness(System.currentTimeMillis())
                        }

                        val adsbPeriodTicks = (manifest.aircraft.pollIntervalSec / 2).coerceAtLeast(2)
                        val wsUrl = manifest.aircraft.wsRelayUrl?.takeIf { it.isNotBlank() }
                        if (wsUrl != null) {
                            if (tick % adsbPeriodTicks == 0) {
                                adsbProvider.ensureWebSocket(wsUrl, pose.position) { tracks ->
                                    liveAircraft = tracks
                                    _liveAircraftTracks.value = tracks
                                    _engineState.value.pose?.let { p ->
                                        recomputeThreatFusion(p.position, p.bearingDeg, force = true)
                                    }
                                }
                            }
                        } else {
                            adsbProvider.disconnectWebSocket()
                            if (tick % adsbPeriodTicks == 0 && adsbFetchJob?.isActive != true) {
                                adsbFetchJob = launch(Dispatchers.IO) {
                                    liveAircraft = adsbProvider.fetchSnapshot(manifest.aircraft, pose.position)
                                    _liveAircraftTracks.value = liveAircraft
                                    recomputeThreatFusion(pose.position, pose.bearingDeg, force = true)
                                }
                            }
                        }

                        if (tick % 4 == 0 && crowdFetchJob?.isActive != true) {
                            crowdFetchJob = launch(Dispatchers.IO) {
                                liveHttpCrowdsourced = crowdsourcedProvider.fetchAlerts(manifest.crowdsourced, pose.position)
                                rebuildMergedCrowdsourced()
                                recomputeThreatFusion(pose.position, pose.bearingDeg, force = true)
                            }
                        }

                        val sabreCfg = settings.value.sabre
                        if (sabreCfg.enabled) {
                            val nowPollMs = System.currentTimeMillis()
                            val intervalMs = sabreCfg.pollIntervalSeconds.coerceIn(15, 300) * 1000L
                            if (lastSabrePollMs == 0L || (nowPollMs - lastSabrePollMs) >= intervalMs) {
                                lastSabrePollMs = nowPollMs
                                sabreClient.requestAlerts(
                                    pos = pose.position,
                                    radiusMeters = sabreCfg.fetchRadiusMiles * MILE_TO_METERS,
                                    preferredPackage = sabreCfg.selectedPackageName,
                                    nowMs = nowPollMs,
                                )
                            }
                        }

                        if (tick % 3 == 0 && settings.value.rally.enabled && rallyFetchJob?.isActive != true) {
                            rallyFetchJob = launch(Dispatchers.IO) {
                                liveRallyCorridor = rallyCorridorProvider.fetchCorridor(pose.position)
                                val latestPose = _engineState.value.pose
                                if (latestPose != null && latestPose.position.isValid()) {
                                    evaluateNavigationAndRally(latestPose, force = true)
                                }
                            }
                        }

                        recomputeThreatFusion(pose.position, pose.bearingDeg, force = false)
                    }
                }
                tick++
                delay(2_000L)
            }
        }
    }

    private fun evaluateNavigationAndRally(pose: KinematicPose, force: Boolean) {
        val nowMs = System.currentTimeMillis()
        val cfg = settings.value
        val minIntervalMs = if (cfg.rally.enabled) 250L else 450L
        if (!force && (nowMs - lastNavRallyEvalMs) < minIntervalMs) return
        lastNavRallyEvalMs = nowMs

        val metric = cfg.display.unitSystem == UnitSystem.METRIC

        // 1. Active Turn-by-Turn Navigation evaluation + CarPlay HUD Bridge update
        val currentNav = _navigationState.value
        val activeRoute = currentNav.route
        var routeAheadPts: List<GeoPoint>? = null
        if (activeRoute != null && !currentNav.arrived) {
            val res = navigationGuidance.onPositionUpdate(
                pos = pose.position,
                speedMps = pose.speedMps,
                unitMetric = metric,
                nowMs = nowMs,
            )
            _navigationState.value = res.state
            routeAheadPts = res.state.route?.geometry

            val ann = res.announcement
            if (ann != null && cfg.navigation.voiceGuidanceEnabled) {
                if (audioRouter.speakGuidance(ann.spokenText, urgent = ann.urgent, nowMs = nowMs)) {
                    voiceListener.pauseForTts(3_200L)
                }
            }
            carPlayHudBridge.update(
                navState = res.state,
                unitMetric = metric,
                bridgeEnabled = cfg.navigation.carPlayHudBridgeEnabled,
                autoNaviBroadcastEnabled = cfg.navigation.autoNaviBroadcastEnabled,
                nowMs = nowMs,
            )
            if (res.shouldReroute && cfg.navigation.autoRerouteEnabled) {
                startNavigationTo(
                    destination = activeRoute.destination,
                    name = activeRoute.destinationName,
                    subtitle = activeRoute.destinationSubtitle,
                    placeId = activeRoute.destinationPlaceId,
                )
            } else if (
                isGoogleMapsEngineActive(cfg) &&
                activeRoute.provider == NavRoute.PROVIDER_GOOGLE &&
                cfg.navigation.googleRoutesTrafficRefreshSec > 0 &&
                !res.state.offRoute &&
                navRouteJob?.isActive != true &&
                (nowMs - lastTrafficRefreshMs) >= cfg.navigation.googleRoutesTrafficRefreshSec * 1_000L
            ) {
                lastTrafficRefreshMs = nowMs
                startNavigationTo(
                    destination = activeRoute.destination,
                    name = activeRoute.destinationName,
                    subtitle = activeRoute.destinationSubtitle,
                    silentRefresh = true,
                    placeId = activeRoute.destinationPlaceId,
                )
            }
        }
        refreshArModeAndLens(nowMs)

        // 2. Rally Co-Pilot curvature, turn rate, intersection & stop-sign evaluation
        if (cfg.rally.enabled) {
            val corridor = liveRallyCorridor
            val effectiveSourceLabel = if (corridor.segments.isEmpty() && !routeAheadPts.isNullOrEmpty()) {
                "Active Route"
            } else {
                corridor.sourceLabel
            }
            val eval = rallyPacenoteEngine.evaluate(
                driverPos = pose.position,
                driverBearingDeg = pose.bearingDeg,
                speedMps = pose.speedMps,
                routeAheadPoints = routeAheadPts,
                corridorSegments = corridor.segments,
                corridorSigns = corridor.signs,
                settings = cfg.rally,
                unitMetric = metric,
                dataSourceLabel = effectiveSourceLabel,
                nowMs = nowMs,
            )
            _rallyState.value = eval.state
            eval.voiceCallout?.let { call ->
                // Flush any stale prior pacenote so Co-Pilot never piles up a backlog of old turns
                val spoken = audioRouter.speakGuidance(
                    text = call.spokenText,
                    urgent = call.urgent,
                    nowMs = nowMs,
                    flushQueue = true,
                )
                if (spoken) {
                    voiceListener.pauseForTts(3_200L)
                } else {
                    rallyPacenoteEngine.revertAnnouncement(call)
                }
            }
        }
    }

    private fun buildDemoRallyCorridor(origin: GeoPoint, headingDeg: Double): RallyCorridorData {
        // Synthesizes a 900m twisty backroad ahead with Left 3 -> Right 2 tightens + Stop Sign + Crossroads
        val pts = ArrayList<GeoPoint>(76)
        var cur = origin
        var hdg = headingDeg
        pts.add(cur)
        for (i in 1..75) {
            val turnStep = when (i) {
                in 14..24 -> -6.5  // Left 3 curve (~65 deg sweep)
                in 34..46 -> 8.2   // Right 2 tightens (~98 deg sweep)
                in 55..62 -> -4.5  // Left 4 sweep
                else -> 0.0
            }
            hdg = (hdg + turnStep + 360.0) % 360.0
            cur = cur.offsetBy(12.0, hdg)
            pts.add(cur)
        }
        val mainWay = RallyRoadSegment(
            id = 9001L,
            name = "Hocking Hills Demo Stage",
            highway = "secondary",
            maxSpeedMps = 24.59,
            points = pts,
        )
        val stopPos = pts[50]
        val xrdPos = pts[29]
        val signs = listOf(
            RallyRoadSign("demo_xrd", RallySignKind.INTERSECTION, xrdPos, "SR-374"),
            RallyRoadSign("demo_stop", RallySignKind.STOP_SIGN, stopPos, "Stop"),
        )
        return RallyCorridorData("Demo Rally Stage", listOf(mainWay), signs)
    }

    private fun loadExCamAsync(path: String) {
        scope.launch(Dispatchers.IO) {
            val loaded = ExCamCameraLoader.loadFromFile(path)
            customExCamCameras = loaded
            _exCamCount.value = loaded.size
        }
    }

    /**
     * Independent weather radar poller running every 2 minutes whenever the weather
     * overlay is enabled (decoupled from GPS lock, Demo Mode, and Overpass/ADS-B latency).
     * Advances the IEM Mesonet NEXRAD cache-buster cleanly on every 2–5 minute NOAA scan.
     */
    private fun startWeatherRefreshLoop() {
        weatherLoopJob?.cancel()
        weatherLoopJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(120_000L)
                if (_engineState.value.weatherOverlayEnabled) {
                    val manifest = manifestRepository.state.value.manifest
                    val resolved = weatherTileResolver.resolve(
                        manifestSource = manifest.weather,
                        weatherSettings = settings.value.weather,
                        forceRefresh = true,
                        verifyTile = false,
                    )
                    _weatherResolution.value = resolved
                    if (resolved.tileUrl != _resolvedWeatherTileUrl.value) {
                        _resolvedWeatherTileUrl.value = resolved.tileUrl
                    }
                }
            }
        }
    }

    private fun weatherResolveKey(w: WeatherSettings): String =
        "${w.provider}|${w.nexradLayer}|${w.nexradSiteCode.trim().uppercase()}|${w.smoothingMode}"

    private fun refreshWeatherUrlAsync(forceRefresh: Boolean = false, verifyTile: Boolean = false) {
        weatherRefreshJob?.cancel()
        weatherRefreshJob = scope.launch(Dispatchers.IO) {
            _weatherRefreshing.value = true
            try {
                val manifest = manifestRepository.state.value.manifest
                val resolved = weatherTileResolver.resolve(
                    manifestSource = manifest.weather,
                    weatherSettings = settings.value.weather,
                    forceRefresh = forceRefresh,
                    verifyTile = verifyTile,
                )
                _weatherResolution.value = resolved
                _resolvedWeatherTileUrl.value = resolved.tileUrl
            } finally {
                _weatherRefreshing.value = false
            }
        }
    }
}

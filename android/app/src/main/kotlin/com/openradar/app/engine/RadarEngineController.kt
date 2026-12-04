package com.openradar.app.engine

import android.content.Context
import android.os.SystemClock
import com.openradar.core.audio.PriorityAudioRouter
import com.openradar.core.data.ManifestLoadState
import com.openradar.core.data.ManifestRepository
import com.openradar.core.data.adsb.AdsbAircraftProvider
import com.openradar.core.data.crowdsourced.CrowdsourcedAlertProvider
import com.openradar.core.data.roads.RoadsAndCamerasProvider
import com.openradar.core.data.weather.WeatherTileResolver
import com.openradar.core.engine.kinematics.KinematicInterpolator
import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.threat.AircraftTrack
import com.openradar.core.engine.threat.CrowdsourcedAlertRecord
import com.openradar.core.engine.threat.DetectorBogeyInput
import com.openradar.core.engine.threat.FixedCameraRecord
import com.openradar.core.engine.threat.ThreatFusionEngine
import com.openradar.core.gps.HybridGpsArbitrator
import com.openradar.core.gps.RaceBoxBleClient
import com.openradar.core.gps.RawGpsFix
import com.openradar.core.gps.SystemLocationSource
import com.openradar.core.radar.DetectorConnectionState
import com.openradar.core.radar.DetectorStatus
import com.openradar.core.radar.GpsLockoutStore
import com.openradar.core.radar.MuteReason
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarBogey
import com.openradar.core.radar.RadarDetectorDriver
import com.openradar.core.radar.RadarDirection
import com.openradar.core.radar.StandaloneDetectorDriver
import com.openradar.core.radar.UnidenBleDriver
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
import kotlin.math.sin

/**
 * Single-source-of-truth engine coordinator shared across MainActivity,
 * Floating HUD Overlay Service, and Android Auto CarAppService.
 */
class RadarEngineController(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val manifestRepository = ManifestRepository(appContext)
    val audioRouter = PriorityAudioRouter(appContext)
    val interpolator = KinematicInterpolator()
    val lockoutStore = GpsLockoutStore(File(appContext.filesDir, "gps_lockouts.json"))

    private val arbitrator = HybridGpsArbitrator()
    private val roadsAndCamerasProvider = RoadsAndCamerasProvider()
    private val adsbProvider = AdsbAircraftProvider()
    private val crowdsourcedProvider = CrowdsourcedAlertProvider()
    private val weatherTileResolver = WeatherTileResolver()

    private val standaloneDriver = StandaloneDetectorDriver()
    private val unidenDriver = UnidenBleDriver(
        context = appContext,
        lockoutStore = lockoutStore,
        currentPositionProvider = { interpolator.sampleAt(SystemClock.elapsedRealtimeNanos())?.position },
    )

    private val _engineState = MutableStateFlow(EngineState())
    val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

    val manifestState: StateFlow<ManifestLoadState> = manifestRepository.state

    private val _detectorStatus = MutableStateFlow(DetectorStatus())
    val detectorStatus: StateFlow<DetectorStatus> = _detectorStatus.asStateFlow()

    private val _unidenBleEnabled = MutableStateFlow(true)
    val unidenBleEnabled: StateFlow<Boolean> = _unidenBleEnabled.asStateFlow()

    private val _directRaceBoxBleEnabled = MutableStateFlow(true)
    val directRaceBoxBleEnabled: StateFlow<Boolean> = _directRaceBoxBleEnabled.asStateFlow()

    private val _simulationEnabled = MutableStateFlow(false)
    val simulationEnabled: StateFlow<Boolean> = _simulationEnabled.asStateFlow()

    private val _externalBridgeDetected = MutableStateFlow(false)
    val externalBridgeDetected: StateFlow<Boolean> = _externalBridgeDetected.asStateFlow()

    private val _lockoutCount = MutableStateFlow(lockoutStore.activeLockouts().size)
    val lockoutCount: StateFlow<Int> = _lockoutCount.asStateFlow()

    private val _resolvedWeatherTileUrl = MutableStateFlow<String?>(null)
    val resolvedWeatherTileUrl: StateFlow<String?> = _resolvedWeatherTileUrl.asStateFlow()

    private val _floatingHudRunning = MutableStateFlow(false)
    val floatingHudRunning: StateFlow<Boolean> = _floatingHudRunning.asStateFlow()

    // Cached live feed records for deterministic ThreatFusionEngine execution
    @Volatile private var liveCameras: List<FixedCameraRecord> = emptyList()
    @Volatile private var liveAircraft: List<AircraftTrack> = emptyList()
    @Volatile private var liveCrowdsourced: List<CrowdsourcedAlertRecord> = emptyList()
    @Volatile private var lastFusionMs: Long = 0L

    private var started = false
    private var watchdogJob: Job? = null
    private var dataLoopJob: Job? = null
    private var simJob: Job? = null

    private val activeDriver: RadarDetectorDriver
        get() = if (_unidenBleEnabled.value) unidenDriver else standaloneDriver

    private val systemLocationSource = SystemLocationSource(appContext) { fix ->
        if (!_simulationEnabled.value) {
            handleRawFix(fix)
        }
    }

    private val raceBoxBleClient = RaceBoxBleClient(
        context = appContext,
        onFix = { fix ->
            if (!_simulationEnabled.value) {
                handleRawFix(fix)
            }
        },
        onLinkStateChanged = { active, _ ->
            arbitrator.setBleLinkActive(active)
        },
    )

    init {
        scope.launch {
            manifestRepository.state.collect { ms ->
                roadsAndCamerasProvider.configure(ms.manifest.roadsPsl, ms.manifest.cameras)
                if (ms.manifest.crowdsourced.allowExternalPlugins) {
                    crowdsourcedProvider.registerExternalPluginReceiver(appContext)
                } else {
                    crowdsourcedProvider.unregisterExternalPluginReceiver()
                }
                _engineState.update {
                    it.copy(
                        manifestName = ms.manifest.name,
                        manifestUrl = ms.sourceUrl,
                    )
                }
                refreshWeatherUrlAsync()
            }
        }
        scope.launch {
            unidenDriver.status.collect { ds ->
                if (_unidenBleEnabled.value && !_simulationEnabled.value) {
                    applyDetectorStatus(ds)
                }
            }
        }
        scope.launch {
            standaloneDriver.status.collect { ds ->
                if (!_unidenBleEnabled.value && !_simulationEnabled.value) {
                    applyDetectorStatus(ds)
                }
            }
        }
    }

    fun startSensors() {
        if (started) return
        started = true
        systemLocationSource.start()
        if (_directRaceBoxBleEnabled.value && !_externalBridgeDetected.value) {
            raceBoxBleClient.start()
        }
        if (_unidenBleEnabled.value) {
            unidenDriver.start()
        } else {
            standaloneDriver.start()
        }
        startHealthWatchdog()
        startLiveDataLoop()
        refreshWeatherUrlAsync()
    }

    fun stopSensors() {
        started = false
        watchdogJob?.cancel()
        watchdogJob = null
        dataLoopJob?.cancel()
        dataLoopJob = null
        simJob?.cancel()
        simJob = null
        systemLocationSource.stop()
        raceBoxBleClient.stop()
        unidenDriver.stop()
        standaloneDriver.stop()
        adsbProvider.disconnectWebSocket()
        crowdsourcedProvider.unregisterExternalPluginReceiver()
    }

    fun setDirectRaceBoxBleEnabled(enabled: Boolean) {
        _directRaceBoxBleEnabled.value = enabled
        if (!started) return
        if (enabled && !_externalBridgeDetected.value) {
            raceBoxBleClient.start()
        } else {
            raceBoxBleClient.stop()
        }
    }

    fun setUnidenBleEnabled(enabled: Boolean) {
        if (_unidenBleEnabled.value == enabled) return
        _unidenBleEnabled.value = enabled
        if (enabled) {
            standaloneDriver.stop()
            if (started) unidenDriver.start()
            applyDetectorStatus(unidenDriver.status.value)
        } else {
            unidenDriver.stop()
            if (started) standaloneDriver.start()
            applyDetectorStatus(standaloneDriver.status.value)
        }
    }

    fun muteDetector() {
        activeDriver.requestMute(true)
    }

    /** Manually locks out the highest-priority active non-Laser radar bogey at the current GPS position. */
    fun lockoutPrimaryBogey(): Boolean {
        val pos = _engineState.value.pose?.position ?: return false
        val primary = _detectorStatus.value.activeBogeys.firstOrNull { !it.muted && it.band != RadarBand.LASER }
            ?: _detectorStatus.value.activeBogeys.firstOrNull { it.band != RadarBand.LASER }
            ?: return false
        val freq = primary.frequencyMhz ?: return false
        val added = lockoutStore.addManualLockout(primary.band, freq, pos) ?: return false
        _lockoutCount.value = lockoutStore.activeLockouts().size
        // Mirror lockout to Uniden's hardware Mute Memory as well
        activeDriver.requestMuteMemory(true)
        // Immediately reflect lockedOut state on current bogeys
        val updatedBogeys = _detectorStatus.value.activeBogeys.map { b ->
            if (b.id == primary.id) b.copy(lockedOut = true, muteReason = MuteReason.GPS_LOCKOUT) else b
        }
        applyDetectorStatus(_detectorStatus.value.copy(activeBogeys = updatedBogeys))
        return added.isLockedActive
    }

    fun clearAllLockouts() {
        lockoutStore.clearAll()
        _lockoutCount.value = 0
    }

    fun setFloatingHudRunning(running: Boolean) {
        _floatingHudRunning.value = running
    }

    fun toggleDarkTheme() {
        _engineState.update { it.copy(darkTheme = !it.darkTheme) }
    }

    fun toggleMute() {
        _engineState.update { st ->
            val next = !st.audioMuted
            audioRouter.muted = next
            st.copy(audioMuted = next)
        }
    }

    fun toggleTerrainOverlay() {
        _engineState.update { it.copy(terrainOverlayEnabled = !it.terrainOverlayEnabled) }
    }

    fun toggleWeatherOverlay() {
        val next = !_engineState.value.weatherOverlayEnabled
        _engineState.update { it.copy(weatherOverlayEnabled = next) }
        if (next) {
            refreshWeatherUrlAsync()
        }
    }

    fun setSimulationEnabled(enabled: Boolean) {
        if (_simulationEnabled.value == enabled) return
        _simulationEnabled.value = enabled
        simJob?.cancel()
        simJob = null
        arbitrator.reset()
        interpolator.reset()

        if (!enabled) {
            liveCameras = emptyList()
            liveAircraft = emptyList()
            liveCrowdsourced = emptyList()
            applyDetectorStatus(activeDriver.status.value)
            _engineState.update {
                it.copy(
                    activeThreats = emptyList(),
                    postedSpeedLimitMps = null,
                    currentStreetName = null,
                )
            }
            return
        }

        // Smooth 25 Hz simulated highway cruise along I-71 with fused threats + simulated Uniden R8w bogey
        simJob = scope.launch(Dispatchers.Default) {
            var pos = GeoPoint(39.9612, -82.9988)
            var heading = 42.0
            var tick = 0
            val speedMps = 31.3 // ~70 mph
            val stepMs = 40L // 25 Hz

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
                    } else {
                        emptyList()
                    }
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
                        ),
                    )
                    liveCameras = listOf(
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
                    _engineState.update {
                        it.copy(
                            postedSpeedLimitMps = 29.06, // 65 mph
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

    /** Called by the UI 60 FPS Choreographer loop to sample the exact lockstep pose for this frame. */
    fun samplePoseAt(frameNanos: Long): KinematicPose? = interpolator.sampleAt(frameNanos)

    fun loadManifestUrl(url: String) {
        scope.launch {
            manifestRepository.loadFromUrl(url)
        }
    }

    fun resetManifestToDefaults() {
        manifestRepository.resetToDefaults()
    }

    private fun applyDetectorStatus(ds: DetectorStatus) {
        _detectorStatus.value = ds
        _lockoutCount.value = lockoutStore.activeLockouts().size
        _engineState.update {
            it.copy(
                detectorConnected = ds.connectionState == DetectorConnectionState.CONNECTED,
                detectorLabel = buildString {
                    append(ds.displayName)
                    if (ds.connectionState == DetectorConnectionState.SCANNING) append(" (Scan)")
                    else if (ds.connectionState == DetectorConnectionState.CONNECTING) append(" (Link)")
                    ds.voltageVolts?.let { v -> append(String.format(java.util.Locale.US, " · %.1fV", v)) }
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
            )
        }
        val fused = ThreatFusionEngine.fuse(
            driverPos = pos,
            driverBearingDeg = bearingDeg,
            detectorBogeys = bogeyInputs,
            cameras = liveCameras,
            aircraft = liveAircraft,
            crowdsourced = liveCrowdsourced,
        )
        _engineState.update { it.copy(activeThreats = fused) }
        audioRouter.onThreatsUpdated(fused, nowMs)
    }

    private fun handleRawFix(raw: RawGpsFix) {
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val result = arbitrator.onFix(raw, nowNanos)

        if (result.externalBridgeDetected != _externalBridgeDetected.value) {
            _externalBridgeDetected.value = result.externalBridgeDetected
            if (result.externalBridgeDetected) {
                raceBoxBleClient.stop()
            } else if (started && _directRaceBoxBleEnabled.value) {
                raceBoxBleClient.start()
            }
        }

        val accepted = result.acceptedSample
        if (accepted != null) {
            interpolator.onSample(accepted, result.health)
            val sampled = interpolator.sampleAt(nowNanos)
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
            }
        } else {
            interpolator.updateHealth(result.health)
            _engineState.update { st ->
                st.copy(
                    health = result.health,
                    activeSource = result.activeSource,
                    gpsRateHz = result.activeRateHz,
                )
            }
        }
    }

    private fun startHealthWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                val res = arbitrator.evaluateHealthAt(SystemClock.elapsedRealtimeNanos())
                interpolator.updateHealth(res.health)
                _engineState.update { st ->
                    if (st.health == res.health && st.activeSource == res.activeSource) st
                    else st.copy(
                        health = res.health,
                        activeSource = res.activeSource,
                        gpsRateHz = if (res.health == GpsHealthState.NO_FIX) 0.0 else res.activeRateHz,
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
                        // 1. Road / PSL snap + nearby fixed cameras (every 4s)
                        if (tick % 2 == 0) {
                            val road = roadsAndCamerasProvider.queryRoadContext(pose.position)
                            val cams = roadsAndCamerasProvider.queryNearbyCameras(pose.position)
                            liveCameras = cams
                            if (road != null) {
                                _engineState.update {
                                    it.copy(
                                        currentStreetName = road.streetName ?: it.currentStreetName,
                                        postedSpeedLimitMps = road.postedSpeedLimitMps ?: it.postedSpeedLimitMps,
                                    )
                                }
                            }
                        }

                        // 2. ADS-B aircraft (WebSocket relay if configured, else HTTP polling)
                        val adsbPeriodTicks = (manifest.aircraft.pollIntervalSec / 2).coerceAtLeast(2)
                        val wsUrl = manifest.aircraft.wsRelayUrl?.takeIf { it.isNotBlank() }
                        if (wsUrl != null) {
                            if (tick % adsbPeriodTicks == 0) {
                                adsbProvider.ensureWebSocket(wsUrl, pose.position) { tracks ->
                                    liveAircraft = tracks
                                    _engineState.value.pose?.let { p ->
                                        recomputeThreatFusion(p.position, p.bearingDeg, force = true)
                                    }
                                }
                            }
                        } else {
                            adsbProvider.disconnectWebSocket()
                            if (tick % adsbPeriodTicks == 0) {
                                liveAircraft = adsbProvider.fetchSnapshot(manifest.aircraft, pose.position)
                            }
                        }

                        // 3. Crowdsourced alerts (plugin bus + optional manifest endpoint, every 8s)
                        if (tick % 4 == 0) {
                            liveCrowdsourced = crowdsourcedProvider.fetchAlerts(manifest.crowdsourced, pose.position)
                        }

                        // 4. Refresh weather radar timestamp every ~5 minutes when overlay enabled
                        if (tick % 150 == 0 && _engineState.value.weatherOverlayEnabled) {
                            _resolvedWeatherTileUrl.value = weatherTileResolver.resolveTileUrl(manifest.weather)
                        }

                        recomputeThreatFusion(pose.position, pose.bearingDeg, force = true)
                    }
                }
                tick++
                delay(2_000L)
            }
        }
    }

    private fun refreshWeatherUrlAsync() {
        scope.launch(Dispatchers.IO) {
            val manifest = manifestRepository.state.value.manifest
            _resolvedWeatherTileUrl.value = weatherTileResolver.resolveTileUrl(manifest.weather)
        }
    }
}

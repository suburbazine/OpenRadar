package com.openradar.app.ar

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.openradar.core.engine.ar.ArCameraLens
import com.openradar.core.engine.ar.CommaArAtlasRect
import com.openradar.core.engine.ar.CommaArCapabilities
import com.openradar.core.engine.ar.CommaArCodec
import com.openradar.core.engine.ar.CommaArConnectionStatus
import com.openradar.core.engine.ar.CommaArHealthProbePolicy
import com.openradar.core.engine.ar.CommaArHqHealth
import com.openradar.core.engine.ar.CommaArLinkState
import com.openradar.core.engine.ar.CommaArSettings
import com.openradar.core.engine.ar.CommaArStreamPlan
import com.openradar.core.engine.ar.CommaArStreamPlanner
import com.openradar.core.engine.ar.CommaArTelemetry
import com.openradar.core.engine.ar.CommaArVideoFrameHeader
import com.openradar.core.engine.ar.PassingSignBurstDetector
import com.openradar.core.engine.ar.PassingSignBurstTracker
import com.openradar.core.engine.ar.SignBurstJob
import com.openradar.core.engine.ar.SignOcrToneMapper
import com.openradar.core.engine.ar.ThermalThrottleTier
import com.openradar.core.engine.ar.VisionRoi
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
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Low-latency Comma AR Link v1 client for OpenRadar.
 *
 * Responsibilities:
 * 1. Zero-config LAN auto-discovery on UDP port 8092 (broadcast + directed Wi-Fi subnet broadcast
 *    for Starlink 5 GHz / hotspot resilience) plus cached last-known host fast-reconnect.
 * 2. Persistent OkHttp WebSocket client (`ws://<host>:<port>/ar?cam=...`) carrying 20 Hz calibrated
 *    3D telemetry JSON, RTT pings, instant camera switching (`set_camera`), and binary `CARV` video frames.
 * 3. Dedicated-thread Android hardware `MediaCodec` (`video/hevc` + `video/avc`) low-latency decoder
 *    rendering straight onto an attached [Surface] with automatic H.264 `qcam` fallback if a device
 *    cannot decode HEVC, plus `frameId`-matched telemetry ring buffer for lockstep AR overlays.
 */
class CommaArClient(
    private val appContext: Context,
    private val onTelemetrySample: ((CommaArTelemetry, Long) -> Unit)? = null,
    private val onConnectionLost: (() -> Unit)? = null,
    private val onVisionArgbFrame: ((IntArray, Int, Int, VisionRoi, Long) -> Unit)? = null,
    private val onStrobeArgbFrame: ((IntArray, Int, Int, Long) -> Unit)? = null,
    private val onVisionSignOcrArgb: ((IntArray, Int, Int, SignOcrToneMapper.BrightSignCrop?, String, Long) -> Unit)? = null,
    private val onVisionSignBurstJob: ((SignBurstJob) -> Unit)? = null,
    private val onAssistAck: ((Long, String, Double) -> Unit)? = null,
    private val onRawVideoPacket: ((CommaArVideoFrameHeader, ByteArray, Boolean) -> Unit)? = null,
    private val onCapabilitiesUpdated: (() -> Unit)? = null,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket stays open indefinitely
        .writeTimeout(3, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val healthClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .writeTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    // Dedicated single-thread executor serializes all primary MediaCodec & Surface mutations safely
    private val decoderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CommaArDecoder").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
        }
    }

    // Independent single-thread executor for secondary 4MP HQ headless Sign OCR / Vision decoding
    // (completely decoupled from primary wide AR Surface rendering).
    private val hqDecoderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CommaArHqDecoder").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    private val _state = MutableStateFlow(CommaArLinkState())
    val state: StateFlow<CommaArLinkState> = _state.asStateFlow()

    @Volatile private var currentSettings: CommaArSettings = CommaArSettings()
    @Volatile private var running = false
    @Volatile private var desiredCamera: String = "wide"
    @Volatile private var lastKnownHost: String? = null
    @Volatile private var lastKnownWsPort: Int = 8091
    @Volatile private var connectedHost: String? = null
    @Volatile private var activeWebSocket: WebSocket? = null
    @Volatile private var activeServerCamera: String? = null
    @Volatile private var serverCapabilities: CommaArCapabilities = CommaArCapabilities()
    @Volatile private var serverHqConnected: Boolean = false
    @Volatile private var currentThermalTier: ThermalThrottleTier = ThermalThrottleTier.NOMINAL
    @Volatile private var manualRecordingActive: Boolean = false
    @Volatile private var currentStreamPlan: CommaArStreamPlan = CommaArStreamPlan(
        cams = listOf("wide"),
        primary = "wide",
        hqBitrateBps = CommaArStreamPlanner.DEFAULT_HQ_BITRATE_BPS,
        hqFps = CommaArStreamPlanner.MAX_HQ_FPS,
        hqActive = false,
        hqCameraName = null,
    )
    @Volatile private var primaryCamId: Int = CommaArVideoFrameHeader.CAM_WIDE
    @Volatile private var activeServerStreams: List<String> = emptyList()
    @Volatile private var activeServerHqBitrateBps: Int = 0
    @Volatile private var activeServerHqFps: Int = 0
    @Volatile private var secondaryHqSignOcrRunning: Boolean = false
    private val streamSyncLock = Any()

    /** True when the dedicated headless 4K Atlas / 4MP HQ decoder is actively handling 1:1 Sign OCR. */
    val isSecondaryHqSignOcrActive: Boolean
        get() = secondaryHqSignOcrRunning && currentStreamPlan.hqActive

    private var connectionLoopJob: Job? = null
    private var pingLoopJob: Job? = null
    private val wsConnected = AtomicBoolean(false)
    private val wsGeneration = AtomicLong(0L)

    // Frame-synced telemetry ring buffer (guarded by telemetryLock)
    private val telemetryLock = Any()
    private val telemetryRing = ArrayDeque<CommaArTelemetry>(TELEMETRY_RING_CAPACITY)
    @Volatile private var latestTelemetry: CommaArTelemetry? = null

    // Hardware MediaCodec decoder state (outputSurface read cross-thread for primary-HQ Surface tee)
    @Volatile private var outputSurface: Surface? = null
    private var configuredHeadless: Boolean = false
    private var visionArgbScratch: IntArray = IntArray(VISION_SAMPLE_SIZE * VISION_SAMPLE_SIZE)
    private var strobeArgbScratch: IntArray = IntArray(STROBE_SAMPLE_W * STROBE_SAMPLE_H)
    private var signOcrScratch: IntArray = IntArray(SIGN_OCR_MAX_W * SIGN_OCR_MAX_H)
    @Volatile private var dynamicVisionIntervalMs: Long = VISION_MIN_INTERVAL_MS
    @Volatile private var dynamicSignOcrIntervalMs: Long = SIGN_OCR_MIN_INTERVAL_MS
    @Volatile private var dynamicSignOcrAllowed: Boolean = true

    fun updateThermalBudget(
        visionIntervalMs: Long,
        ocrIntervalMs: Long,
        signOcrAllowed: Boolean,
        thermalTier: ThermalThrottleTier = ThermalThrottleTier.NOMINAL,
    ) {
        dynamicVisionIntervalMs = visionIntervalMs.coerceIn(150L, 2_000L)
        dynamicSignOcrIntervalMs = ocrIntervalMs.coerceIn(200L, 6_000L)
        dynamicSignOcrAllowed = signOcrAllowed
        val tierChanged = currentThermalTier != thermalTier
        currentThermalTier = thermalTier
        if (tierChanged && wsConnected.get()) {
            syncStreamsWithServer(forceResend = false)
        }
    }

    private var lastVisionEmitMs: Long = 0L
    private var lastStrobeEmitMs: Long = 0L
    private var lastSignOcrEmitMs: Long = 0L
    private var lastSignProbeEmitMs: Long = 0L
    private var lastNightBlindOcrMs: Long = 0L
    private var signOcrSlotIndex: Int = 0
    private val signLumaHistScratch: IntArray = IntArray(256)
    private val signLutScratch: IntArray = IntArray(256)
    private val signRawLumaScratch: ByteArray = ByteArray(SIGN_OCR_MAX_W * SIGN_OCR_MAX_H)
    private val headlessSignBurstTracker = PassingSignBurstTracker()
    private var lastSignToneLogMs: Long = 0L
    private var headlessFramesEmitted: Long = 0L
    private var loggedNullOutputImage: Boolean = false
    private var mediaCodec: MediaCodec? = null
    private var configuredMime: String? = null
    private var configuredWidth: Int = 0
    private var configuredHeight: Int = 0
    private var configuredSurface: Surface? = null
    private var awaitingKeyframe: Boolean = true
    private var awaitingKeyframeSinceMs: Long = 0L
    private var lastDecodedFrameId: Long = 0L
    private var fpsWindowStartMs: Long = 0L
    private var fpsFrameCount: Int = 0
    private var currentFps: Float = 0f
    @Volatile private var hevcEverSucceeded: Boolean = false
    @Volatile private var consecutiveHevcConfigFailures: Int = 0
    @Volatile private var hevcUnsupportedOnDevice: Boolean = false
    @Volatile private var consecutiveAtlasConfigFailures: Int = 0
    @Volatile private var atlasUnsupportedOnDevice: Boolean = false
    @Volatile private var lastRecoveryKeyframeReqMs: Long = 0L
    @Volatile private var lastHqPacketElapsedMs: Long = 0L
    @Volatile private var hqSubscribedAtElapsedMs: Long = 0L

    // Secondary 4MP HQ headless decoder state (ONLY accessed on hqDecoderExecutor!)
    private var hqMediaCodec: MediaCodec? = null
    private var hqConfiguredMime: String? = null
    private var hqConfiguredWidth: Int = 0
    private var hqConfiguredHeight: Int = 0
    private var hqAwaitingKeyframe: Boolean = true
    private var hqAwaitingKeyframeSinceMs: Long = 0L
    private var hqFpsWindowStartMs: Long = 0L
    private var hqFpsFrameCount: Int = 0
    private var hqCurrentFps: Float = 0f
    private var hqLastSignProbeEmitMs: Long = 0L
    private var hqLastSignOcrEmitMs: Long = 0L
    private var hqLastNightBlindOcrMs: Long = 0L
    private var hqSignOcrSlotIndex: Int = 0
    private var hqLastSignToneLogMs: Long = 0L
    private var hqLastRecoveryKeyframeReqMs: Long = 0L
    private var hqLoggedNullOutputImage: Boolean = false
    private val hqSignOcrScratch: IntArray = IntArray(SIGN_OCR_MAX_W * SIGN_OCR_MAX_H)
    private val hqSignRawLumaScratch: ByteArray = ByteArray(SIGN_OCR_MAX_W * SIGN_OCR_MAX_H)
    private val hqSignLumaHistScratch: IntArray = IntArray(256)
    private val hqSignLutScratch: IntArray = IntArray(256)
    private val hqSignBurstTracker = PassingSignBurstTracker()

    fun configure(settings: CommaArSettings, shouldRun: Boolean) {
        val prev = currentSettings
        currentSettings = settings

        val targetActive = shouldRun && settings.enabled
        val connectionParamsChanged = prev.manualHost.trim() != settings.manualHost.trim() ||
            prev.wsPort != settings.wsPort ||
            prev.discoveryPort != settings.discoveryPort ||
            prev.autoDiscover != settings.autoDiscover
        val streamParamsChanged = prev.atlas4kEnabled != settings.atlas4kEnabled ||
            prev.atlasBitrateMbps != settings.atlasBitrateMbps ||
            prev.atlasFps != settings.atlasFps ||
            prev.hqDualStreamVisionEnabled != settings.hqDualStreamVisionEnabled ||
            prev.hqDashcamEnabled != settings.hqDashcamEnabled ||
            prev.hqBitrateMbps != settings.hqBitrateMbps ||
            prev.hqFps != settings.hqFps ||
            prev.allowHqOverNonLan != settings.allowHqOverNonLan ||
            prev.tboxVisionEnabled != settings.tboxVisionEnabled

        if (!targetActive) {
            stop()
            return
        }

        if (!running) {
            start()
        } else if (connectionParamsChanged) {
            reconnectNow()
        } else if (streamParamsChanged && wsConnected.get()) {
            syncStreamsWithServer(forceResend = false)
        }
    }

    fun start() {
        if (running) return
        if (!currentSettings.enabled) {
            _state.value = CommaArLinkState(status = CommaArConnectionStatus.DISABLED)
            return
        }
        running = true
        launchConnectionSupervisor()
    }

    fun stop() {
        running = false
        wsGeneration.incrementAndGet()
        connectionLoopJob?.cancel()
        connectionLoopJob = null
        pingLoopJob?.cancel()
        pingLoopJob = null
        wsConnected.set(false)
        activeServerCamera = null
        activeServerStreams = emptyList()
        activeServerHqBitrateBps = 0
        activeServerHqFps = 0
        connectedHost = null
        secondaryHqSignOcrRunning = false
        consecutiveAtlasConfigFailures = 0
        atlasUnsupportedOnDevice = false
        lastHqPacketElapsedMs = 0L
        hqSubscribedAtElapsedMs = 0L
        runCatching { activeWebSocket?.close(1000, "Client stopped") }
        activeWebSocket = null

        decoderExecutor.execute {
            releaseCodecLocked()
            fpsFrameCount = 0
            currentFps = 0f
            lastDecodedFrameId = 0L
        }
        hqDecoderExecutor.execute {
            releaseHqCodecLocked()
            hqFpsFrameCount = 0
            hqCurrentFps = 0f
            secondaryHqSignOcrRunning = false
        }

        synchronized(telemetryLock) {
            telemetryRing.clear()
            latestTelemetry = null
        }
        onConnectionLost?.invoke()

        _state.value = CommaArLinkState(
            status = if (currentSettings.enabled) CommaArConnectionStatus.DISCOVERING else CommaArConnectionStatus.DISABLED,
            activeCamera = desiredCamera,
        )
    }

    fun reconnectNow() {
        if (!currentSettings.enabled) {
            stop()
            return
        }
        running = true
        wsGeneration.incrementAndGet()
        wsConnected.set(false)
        activeServerCamera = null
        activeServerStreams = emptyList()
        activeServerHqBitrateBps = 0
        activeServerHqFps = 0
        consecutiveAtlasConfigFailures = 0
        atlasUnsupportedOnDevice = false
        lastHqPacketElapsedMs = 0L
        hqSubscribedAtElapsedMs = 0L
        runCatching { activeWebSocket?.close(1000, "Reconnect requested") }
        activeWebSocket = null
        launchConnectionSupervisor()
    }

    /**
     * Switches the active primary Comma camera stream (`"wide"`, `"narrow"`, `"qcam"`, `"narrow_hq"`, or `"wide_hq"`).
     * Automatically reconciles multi-stream subscriptions (`set_streams`) on 4MP-capable bridges or
     * falls back cleanly to legacy `set_camera` on older bridges.
     */
    fun setCamera(cameraName: String, userRequested: Boolean = false) {
        val normalized = when (cameraName.trim().lowercase()) {
            "narrow", "road", "fcam" -> "narrow"
            "qcam" -> "qcam"
            "narrow_hq" -> "narrow_hq"
            "wide_hq" -> "wide_hq"
            "atlas_hq", "atlas" -> "atlas_hq"
            else -> "wide"
        }
        if (userRequested) {
            consecutiveHevcConfigFailures = 0
            if (hevcEverSucceeded) {
                hevcUnsupportedOnDevice = false
            }
            if (normalized == "atlas_hq") {
                consecutiveAtlasConfigFailures = 0
                atlasUnsupportedOnDevice = false
            }
        }
        val effective = if (hevcUnsupportedOnDevice && normalized != "qcam") "qcam" else normalized
        desiredCamera = effective

        val forceResend = userRequested && (mediaCodec == null || awaitingKeyframe)
        if (wsConnected.get()) {
            syncStreamsWithServer(forceResend = forceResend)
        } else {
            _state.update { it.copy(activeCamera = effective) }
        }
    }

    /**
     * Enables/disables on-demand manual video recording. When activated, ensures HQ stream
     * subscription (if eligible) and requests an immediate IDR keyframe so MP4 muxing starts < 100 ms.
     */
    fun setManualRecording(active: Boolean) {
        val changed = manualRecordingActive != active
        manualRecordingActive = active
        if (!wsConnected.get()) return
        if (changed) {
            syncStreamsWithServer(forceResend = false)
        }
        if (active) {
            val targetCam = currentStreamPlan.hqCameraName ?: currentStreamPlan.primary
            requestKeyframe(targetCam)
        }
    }

    /** Sends `{"cmd":"request_keyframe","cam":"<cam>"}` on 4MP-capable bridges (or `set_camera` fallback). */
    fun requestKeyframe(cameraName: String) {
        val ws = activeWebSocket ?: return
        if (!wsConnected.get()) return
        if (serverCapabilities.multiStream || serverCapabilities.hq4mp || serverCapabilities.atlas4k) {
            runCatching { ws.send("""{"cmd":"request_keyframe","cam":"$cameraName"}""") }
        } else {
            runCatching { ws.send("""{"cmd":"set_camera","cam":"$cameraName"}""") }
        }
    }

    private fun computeStreamPlan(hostOverride: String? = null, commaOnroadOverride: Boolean? = null): CommaArStreamPlan =
        CommaArStreamPlanner.plan(
            settings = currentSettings,
            primaryCameraName = desiredCamera,
            capabilities = serverCapabilities,
            hqConnected = serverHqConnected,
            host = hostOverride ?: connectedHost ?: lastKnownHost,
            thermalTier = currentThermalTier,
            hevcUnsupported = hevcUnsupportedOnDevice,
            commaOnroad = commaOnroadOverride ?: (latestTelemetry?.started != false),
            manualRecording = manualRecordingActive,
            atlasUnsupported = atlasUnsupportedOnDevice,
        )

    private fun syncStreamsWithServer(forceResend: Boolean = false) = synchronized(streamSyncLock) {
        val ws = activeWebSocket ?: return
        if (!wsConnected.get()) return
        val plan = computeStreamPlan()
        currentStreamPlan = plan
        primaryCamId = CommaArVideoFrameHeader.camIdForName(plan.primary)
            .takeIf { it >= 0 } ?: CommaArVideoFrameHeader.CAM_WIDE

        val primaryHqNeedsTee = plan.hqActive &&
            plan.cams.size <= 1 &&
            (plan.primary == "atlas_hq" || plan.primary == "narrow_hq") &&
            outputSurface?.isValid == true
        if (!plan.hqActive || (plan.cams.size <= 1 && !primaryHqNeedsTee)) {
            hqDecoderExecutor.execute {
                releaseHqCodecLocked()
                hqCurrentFps = 0f
                secondaryHqSignOcrRunning = false
            }
        }

        val useMultiStreamCmd = serverCapabilities.multiStream
        val streamsChanged = forceResend ||
            activeServerStreams != plan.cams ||
            activeServerCamera != plan.primary
        val hqConfigChanged = plan.hqActive &&
            (activeServerHqBitrateBps != plan.hqBitrateBps || activeServerHqFps != plan.hqFps)

        if (useMultiStreamCmd) {
            if (streamsChanged) {
                val camsJson = plan.cams.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
                val cmd = """{"cmd":"set_streams","cams":$camsJson,"primary":"${plan.primary}","hqBitrateBps":${plan.hqBitrateBps},"hqFps":${plan.hqFps}}"""
                val sent = runCatching { ws.send(cmd) }.getOrDefault(false)
                if (sent) {
                    val primaryChanged = activeServerCamera != plan.primary
                    activeServerStreams = plan.cams
                    activeServerCamera = plan.primary
                    activeServerHqBitrateBps = plan.hqBitrateBps
                    activeServerHqFps = plan.hqFps
                    if (plan.hqActive) {
                        hqSubscribedAtElapsedMs = SystemClock.elapsedRealtime()
                    }
                    if (primaryChanged || forceResend) {
                        decoderExecutor.execute {
                            awaitingKeyframe = true
                            awaitingKeyframeSinceMs = SystemClock.elapsedRealtime()
                        }
                    }
                    Log.i(TAG, "set_streams -> cams=${plan.cams} primary=${plan.primary} hq=${plan.hqBitrateBps / 1_000_000}Mbps@${plan.hqFps}fps")
                }
            } else if (hqConfigChanged) {
                val cmd = """{"cmd":"set_hq_config","bitrateBps":${plan.hqBitrateBps},"fps":${plan.hqFps}}"""
                val sent = runCatching { ws.send(cmd) }.getOrDefault(false)
                if (sent) {
                    activeServerHqBitrateBps = plan.hqBitrateBps
                    activeServerHqFps = plan.hqFps
                    Log.i(TAG, "set_hq_config -> ${plan.hqBitrateBps / 1_000_000}Mbps @ ${plan.hqFps}fps")
                }
            }
        } else if (streamsChanged) {
            val sent = runCatching { ws.send("""{"cmd":"set_camera","cam":"${plan.primary}"}""") }.getOrDefault(false)
            if (sent) {
                activeServerStreams = listOf(plan.primary)
                activeServerCamera = plan.primary
                decoderExecutor.execute { awaitingKeyframe = true }
            }
        }

        _state.update {
            it.copy(
                activeCamera = plan.primary,
                activeStreams = plan.cams,
                hqStreamActive = plan.hqActive,
                hqStreamName = plan.hqCameraName,
                hqBitrateBps = plan.hqBitrateBps,
                hqTargetFps = plan.hqFps,
                hqVideoFps = if (plan.hqActive) it.hqVideoFps else 0f,
                hqVideoWidth = if (plan.hqActive) it.hqVideoWidth else 0,
                hqVideoHeight = if (plan.hqActive) it.hqVideoHeight else 0,
            )
        }
    }

    /**
     * Attaches or detaches the Android video output [Surface] (e.g., from `TextureView`).
     * Passing `null` releases the hardware `MediaCodec` while keeping the WebSocket telemetry alive.
     */
    fun attachSurface(surface: Surface?) {
        val future = decoderExecutor.submit {
            if (outputSurface === surface) return@submit
            outputSurface = surface
            if (surface == null || !surface.isValid) {
                releaseCodecLocked()
                configuredSurface = null
                configuredHeadless = false
                awaitingKeyframe = true
                awaitingKeyframeSinceMs = SystemClock.elapsedRealtime()
                // When returning to headless Map mode on single-stream primary HQ (e.g. atlas_hq),
                // release the tee decoder so primary headless MediaCodec handles vision + 1:1 Sign OCR
                // in a single decode pass without double-decoding.
                if (currentStreamPlan.cams.size <= 1) {
                    hqDecoderExecutor.execute {
                        releaseHqCodecLocked()
                        hqCurrentFps = 0f
                        secondaryHqSignOcrRunning = false
                    }
                }
            } else {
                // Switching to visible TextureView Surface
                releaseCodecLocked()
                configuredSurface = null
                configuredHeadless = false
                awaitingKeyframe = true
                awaitingKeyframeSinceMs = SystemClock.elapsedRealtime()
                // Ask server to immediately burst cached IDR GOP so new Surface renders in <50 ms!
                val cam = currentStreamPlan.primary
                if (activeWebSocket != null && wsConnected.get()) {
                    requestKeyframe(cam)
                }
            }
        }
        // On Surface detach (e.g., TextureView destroyed during mode switch), wait briefly so
        // MediaCodec stops before the underlying SurfaceTexture is freed (prevents OMX NO_INIT -19).
        if (surface == null) {
            runCatching { future.get(120, TimeUnit.MILLISECONDS) }
        }
    }

    /** Sends a JSON tactical+vision advisory packet back to sunnypilot over the active WebSocket. */
    fun sendTboxAssistJson(payloadJson: String): Boolean {
        val ws = activeWebSocket ?: return false
        if (!wsConnected.get()) return false
        return runCatching { ws.send(payloadJson) }.getOrDefault(false)
    }

    /**
     * Returns the telemetry frame closest to the most recently decoded video frame,
     * falling back to the freshest telemetry packet when video is idle.
     */
    fun syncedTelemetry(): CommaArTelemetry? {
        val decodedId = lastDecodedFrameId
        synchronized(telemetryLock) {
            if (telemetryRing.isEmpty()) return latestTelemetry
            if (decodedId <= 0L) return latestTelemetry
            var best: CommaArTelemetry? = null
            var bestDiff = Long.MAX_VALUE
            for (t in telemetryRing) {
                if (t.frameId <= 0L) continue
                val diff = abs(t.frameId - decodedId)
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = t
                }
            }
            return if (best != null && bestDiff <= 6L) best else latestTelemetry
        }
    }

    /**
     * Probes `GET http://<host>:<port>/health` for Settings Studio diagnostics.
     */
    suspend fun testHealth(hostOverride: String? = null, portOverride: Int? = null): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cfg = currentSettings
                val host = hostOverride?.trim()?.takeIf { it.isNotBlank() }
                    ?: cfg.manualHost.trim().takeIf { it.isNotBlank() }
                    ?: lastKnownHost?.takeIf { it.isNotBlank() }
                    ?: discoverOnce(cfg.discoveryPort, timeoutMs = 3_000L)?.first
                    ?: error("No Comma Four found on LAN (UDP ${cfg.discoveryPort})")
                val port = (portOverride ?: cfg.wsPort).coerceIn(1, 65535)
                val t0 = SystemClock.elapsedRealtime()
                val req = Request.Builder()
                    .url("http://$host:$port/health")
                    .get()
                    .build()
                healthClient.newCall(req).execute().use { resp ->
                    val rttMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                    if (!resp.isSuccessful) {
                        error("HTTP ${resp.code} from $host:$port")
                    }
                    val body = resp.body?.string().orEmpty()
                    val obj = runCatching { CommaArCodec.json.parseToJsonElement(body).jsonObject }.getOrNull()
                    val started = obj?.get("started")?.jsonPrimitive?.booleanOrNull == true
                    val clients = obj?.get("clients")?.jsonPrimitive?.intOrNull ?: 0
                    val camsObj = obj?.get("cameras") as? JsonObject
                    val wideReady = (camsObj?.get("wide") as? JsonObject)
                        ?.get("hasKeyframe")?.jsonPrimitive?.booleanOrNull == true
                    val capsObj = obj?.get("capabilities") as? JsonObject
                    val hqObj = obj?.get("hq") as? JsonObject
                    val hqCap = capsObj?.get("hq4mp")?.jsonPrimitive?.booleanOrNull == true
                    val atlasCap = capsObj?.get("atlas4k")?.jsonPrimitive?.booleanOrNull == true
                    val hqConn = hqObj?.get("connected")?.jsonPrimitive?.booleanOrNull == true
                    val modeTxt = if (started) {
                        if (wideReady) "Onroad · HEVC IDR ready" else "Onroad · Warming cameras"
                    } else {
                        "Parked (Idle)"
                    }
                    val hqTxt = when {
                        atlasCap && hqConn -> " · 4K Atlas ready"
                        hqCap && hqConn -> " · 4MP HQ ready"
                        else -> ""
                    }
                    "OK ($host:$port · ${rttMs} ms) · $modeTxt$hqTxt · $clients client(s)"
                }
            }
        }

    private fun launchConnectionSupervisor() {
        connectionLoopJob?.cancel()
        pingLoopJob?.cancel()

        connectionLoopJob = scope.launch {
            var backoffMs = 1_000L
            var consecutiveFailures = 0

            while (isActive && running) {
                val cfg = currentSettings
                if (!cfg.enabled) {
                    _state.update { it.copy(status = CommaArConnectionStatus.DISABLED, lastError = null) }
                    return@launch
                }

                // 1. Resolve target host + wsPort
                val manual = cfg.manualHost.trim()
                var targetHost: String? = null
                var targetPort: Int = cfg.wsPort.coerceIn(1, 65535)

                if (manual.isNotBlank()) {
                    targetHost = manual
                } else if (!lastKnownHost.isNullOrBlank() && consecutiveFailures < 3) {
                    targetHost = lastKnownHost
                    targetPort = lastKnownWsPort
                } else if (cfg.autoDiscover) {
                    _state.update {
                        it.copy(
                            status = CommaArConnectionStatus.DISCOVERING,
                            lastError = null,
                        )
                    }
                    val found = discoverOnce(cfg.discoveryPort, timeoutMs = 4_500L)
                    if (found != null) {
                        targetHost = found.first
                        targetPort = found.second
                        lastKnownHost = targetHost
                        lastKnownWsPort = targetPort
                    }
                } else {
                    _state.update {
                        it.copy(
                            status = CommaArConnectionStatus.ERROR,
                            lastError = "Set Comma IP or enable Auto-Discover",
                        )
                    }
                    delay(3_000L)
                    continue
                }

                if (targetHost.isNullOrBlank()) {
                    delay(1_000L)
                    continue
                }

                // 1b. Probe GET /health for 4MP HQ / 4K Atlas capability & live encoder status before connecting
                var initialHealthProbeSucceeded = probeHealthCapabilities(targetHost, targetPort)

                // 2. Open WebSocket & hold until closed/errored
                val gen = wsGeneration.incrementAndGet()
                val initialPlan = computeStreamPlan(hostOverride = targetHost, commaOnroadOverride = true)
                currentStreamPlan = initialPlan
                primaryCamId = CommaArVideoFrameHeader.camIdForName(initialPlan.primary)
                    .takeIf { it >= 0 } ?: CommaArVideoFrameHeader.CAM_WIDE
                val cam = initialPlan.primary
                val url = if (serverCapabilities.multiStream && (initialPlan.cams.size > 1 || initialPlan.hqActive)) {
                    val camsParam = initialPlan.cams.joinToString(",")
                    "ws://$targetHost:$targetPort/ar?cams=$camsParam&cam=${initialPlan.primary}" +
                        "&hqBitrateBps=${initialPlan.hqBitrateBps}&hqFps=${initialPlan.hqFps}"
                } else {
                    "ws://$targetHost:$targetPort/ar?cam=$cam"
                }
                _state.update {
                    it.copy(
                        status = if (consecutiveFailures == 0) {
                            CommaArConnectionStatus.CONNECTING
                        } else {
                            CommaArConnectionStatus.RECONNECTING
                        },
                        host = targetHost,
                        activeCamera = cam,
                        capabilities = serverCapabilities,
                        hqConnected = serverHqConnected,
                        activeStreams = initialPlan.cams,
                        hqStreamActive = initialPlan.hqActive,
                        hqStreamName = initialPlan.hqCameraName,
                        hqBitrateBps = initialPlan.hqBitrateBps,
                        hqTargetFps = initialPlan.hqFps,
                    )
                }

                val closedSignal = AtomicBoolean(false)
                var openedSuccessfully = false

                val listener = object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (gen != wsGeneration.get()) {
                            webSocket.close(1000, "Stale socket")
                            return
                        }
                        openedSuccessfully = true
                        wsConnected.set(true)
                        connectedHost = targetHost
                        activeServerCamera = initialPlan.primary
                        activeServerStreams = initialPlan.cams
                        activeServerHqBitrateBps = initialPlan.hqBitrateBps
                        activeServerHqFps = initialPlan.hqFps
                        if (initialPlan.hqActive) {
                            hqSubscribedAtElapsedMs = SystemClock.elapsedRealtime()
                        }
                        lastKnownHost = targetHost
                        lastKnownWsPort = targetPort
                        backoffMs = 1_000L
                        consecutiveFailures = 0

                        _state.update {
                            it.copy(
                                status = CommaArConnectionStatus.CONNECTED_IDLE,
                                host = targetHost,
                                activeCamera = initialPlan.primary,
                                activeStreams = initialPlan.cams,
                                hqStreamActive = initialPlan.hqActive,
                                hqStreamName = initialPlan.hqCameraName,
                                lastError = null,
                            )
                        }
                        startPingLoop(gen, webSocket)

                        // Notify controller if capabilities/HQ readiness are now live, and sync desired streams
                        onCapabilitiesUpdated?.invoke()
                        syncStreamsWithServer(forceResend = false)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (gen != wsGeneration.get()) return
                        handleTextMessage(text)
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (gen != wsGeneration.get()) return
                        handleBinaryVideoMessage(bytes.toByteArray())
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (gen == wsGeneration.get()) {
                            wsConnected.set(false)
                            activeWebSocket = null
                            activeServerCamera = null
                            activeServerStreams = emptyList()
                            connectedHost = null
                            secondaryHqSignOcrRunning = false
                            lastHqPacketElapsedMs = 0L
                            hqSubscribedAtElapsedMs = 0L
                            hqDecoderExecutor.execute { releaseHqCodecLocked() }
                            onConnectionLost?.invoke()
                        }
                        closedSignal.set(true)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (gen == wsGeneration.get()) {
                            wsConnected.set(false)
                            activeWebSocket = null
                            activeServerCamera = null
                            activeServerStreams = emptyList()
                            connectedHost = null
                            secondaryHqSignOcrRunning = false
                            lastHqPacketElapsedMs = 0L
                            hqSubscribedAtElapsedMs = 0L
                            hqDecoderExecutor.execute { releaseHqCodecLocked() }
                            onConnectionLost?.invoke()
                            _state.update {
                                it.copy(
                                    status = CommaArConnectionStatus.RECONNECTING,
                                    videoFps = 0f,
                                    hqVideoFps = 0f,
                                    hqStreamActive = false,
                                    lastError = t.message ?: "Connection lost",
                                )
                            }
                        }
                        closedSignal.set(true)
                    }
                }

                val ws = httpClient.newWebSocket(Request.Builder().url(url).build(), listener)
                activeWebSocket = ws

                // Wait for this socket session to end while auto-healing two common Comma Four daemon races:
                // 1. `ar_streamd` opens port 8091 several seconds before `camerad` connects `/tmp/camss_hq.sock`
                //    (initially reporting `multiStream=true, hq4mp=false, atlas4k=false, hq.connected=false`),
                //    or initial `/health` failed transiently during daemon startup.
                // 2. `camerad` restarts underneath an open `ar_streamd` WebSocket, stalling an active HQ/Atlas feed.
                var lastHqReprobeMs = SystemClock.elapsedRealtime()
                var consecutiveUnreadyProbes = 0
                var lastHqStallRecoveryMs = 0L
                while (isActive && running && gen == wsGeneration.get() && !closedSignal.get()) {
                    delay(200L)
                    if (!wsConnected.get()) continue
                    val commaOnroad = latestTelemetry?.started == true
                    val nowElapsed = SystemClock.elapsedRealtime()

                    val reprobeIntervalMs = CommaArHealthProbePolicy.nextHealthReprobeIntervalMs(
                        commaOnroad = commaOnroad,
                        initialProbeSucceeded = initialHealthProbeSucceeded,
                        capabilities = serverCapabilities,
                        hqConnected = serverHqConnected,
                        consecutiveUnreadyProbes = consecutiveUnreadyProbes,
                    )
                    if (reprobeIntervalMs != null && (nowElapsed - lastHqReprobeMs) >= reprobeIntervalMs) {
                        lastHqReprobeMs = nowElapsed
                        val prevCaps = serverCapabilities
                        val prevHqConn = serverHqConnected
                        val ok = probeHealthCapabilities(targetHost, targetPort)
                        if (ok) {
                            initialHealthProbeSucceeded = true
                        }
                        val hqNowReady = serverHqConnected && (serverCapabilities.atlas4k || serverCapabilities.hq4mp)
                        consecutiveUnreadyProbes = if (hqNowReady) 0 else (consecutiveUnreadyProbes + 1)
                        if (ok && (serverCapabilities != prevCaps || serverHqConnected != prevHqConn)) {
                            _state.update {
                                it.copy(
                                    capabilities = serverCapabilities,
                                    hqConnected = serverHqConnected,
                                )
                            }
                            onCapabilitiesUpdated?.invoke()
                            syncStreamsWithServer(forceResend = false)
                        }
                    } else if (CommaArHealthProbePolicy.shouldRecoverStalledHqStream(
                            commaOnroad = commaOnroad,
                            hqStreamActive = currentStreamPlan.hqActive,
                            lastHqPacketElapsedMs = lastHqPacketElapsedMs,
                            hqSubscribedAtElapsedMs = hqSubscribedAtElapsedMs,
                            lastRecoveryAttemptElapsedMs = lastHqStallRecoveryMs,
                            nowElapsedMs = nowElapsed,
                        )
                    ) {
                        lastHqStallRecoveryMs = nowElapsed
                        lastHqReprobeMs = nowElapsed
                        val stalledCam = currentStreamPlan.hqCameraName ?: currentStreamPlan.primary
                        Log.w(TAG, "HQ stream ($stalledCam) stalled >= ${CommaArHealthProbePolicy.HQ_STALL_TIMEOUT_MS}ms; re-probing /health & resyncing")
                        val ok = probeHealthCapabilities(targetHost, targetPort)
                        if (ok) {
                            initialHealthProbeSucceeded = true
                            _state.update {
                                it.copy(
                                    capabilities = serverCapabilities,
                                    hqConnected = serverHqConnected,
                                )
                            }
                            onCapabilitiesUpdated?.invoke()
                        }
                        if (serverHqConnected && (serverCapabilities.atlas4k || serverCapabilities.hq4mp)) {
                            syncStreamsWithServer(forceResend = true)
                            requestKeyframe(currentStreamPlan.hqCameraName ?: stalledCam)
                        } else {
                            consecutiveUnreadyProbes = 0
                            syncStreamsWithServer(forceResend = false)
                        }
                    }
                }

                pingLoopJob?.cancel()
                pingLoopJob = null

                if (!running) break

                if (openedSuccessfully) {
                    consecutiveFailures = 0
                    backoffMs = 1_000L
                } else {
                    consecutiveFailures++
                    backoffMs = (backoffMs * 2L).coerceAtMost(5_000L)
                }
                delay(backoffMs)
            }
        }
    }

    private fun startPingLoop(gen: Long, ws: WebSocket) {
        pingLoopJob?.cancel()
        pingLoopJob = scope.launch {
            while (isActive && running && gen == wsGeneration.get() && wsConnected.get()) {
                val nowMs = SystemClock.elapsedRealtime()
                val ok = runCatching { ws.send("""{"cmd":"ping","t":$nowMs}""") }.getOrDefault(false)
                if (!ok) break
                delay(2_500L)
            }
        }
    }

    private fun handleTextMessage(text: String) {
        val root = runCatching { CommaArCodec.json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        when (root["type"]?.jsonPrimitive?.content) {
            "pong" -> {
                val sentT = root["t"]?.jsonPrimitive?.longOrNull ?: return
                val rtt = (SystemClock.elapsedRealtime() - sentT).coerceIn(0L, 9_999L).toInt()
                _state.update { it.copy(latencyMs = rtt) }
            }

            "camera_switched" -> {
                val newCam = root["cam"]?.jsonPrimitive?.content ?: return
                activeServerCamera = newCam
                activeServerStreams = listOf(newCam)
                primaryCamId = CommaArVideoFrameHeader.camIdForName(newCam)
                    .takeIf { it >= 0 } ?: primaryCamId
                _state.update {
                    it.copy(
                        activeCamera = newCam,
                        activeStreams = listOf(newCam),
                        hqStreamActive = CommaArVideoFrameHeader.isHqCameraName(newCam),
                        hqStreamName = newCam.takeIf { c -> CommaArVideoFrameHeader.isHqCameraName(c) },
                    )
                }
            }

            "streams_updated" -> {
                val cams = (root["cams"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.content.takeIf { s -> s.isNotBlank() } }
                    .orEmpty()
                val primary = root["primary"]?.jsonPrimitive?.content ?: cams.firstOrNull() ?: return
                val bps = root["hqBitrateBps"]?.jsonPrimitive?.intOrNull ?: activeServerHqBitrateBps
                val fps = root["hqFps"]?.jsonPrimitive?.intOrNull ?: activeServerHqFps
                activeServerStreams = cams
                activeServerCamera = primary
                activeServerHqBitrateBps = bps
                activeServerHqFps = fps
                primaryCamId = CommaArVideoFrameHeader.camIdForName(primary)
                    .takeIf { it >= 0 } ?: primaryCamId
                val hqCam = cams.firstOrNull { CommaArVideoFrameHeader.isHqCameraName(it) }
                _state.update {
                    it.copy(
                        activeCamera = primary,
                        activeStreams = cams,
                        hqStreamActive = hqCam != null,
                        hqStreamName = hqCam,
                        hqBitrateBps = if (bps > 0) bps else it.hqBitrateBps,
                        hqTargetFps = if (fps > 0) fps else it.hqTargetFps,
                    )
                }
            }

            "hq_config_updated" -> {
                val bps = root["bitrateBps"]?.jsonPrimitive?.intOrNull
                val fps = root["fps"]?.jsonPrimitive?.intOrNull
                if (bps != null) activeServerHqBitrateBps = bps
                if (fps != null) activeServerHqFps = fps
                _state.update {
                    it.copy(
                        hqBitrateBps = bps ?: it.hqBitrateBps,
                        hqTargetFps = fps ?: it.hqTargetFps,
                    )
                }
            }

            "tbox_assist_ack" -> {
                val seq = root["seq"]?.jsonPrimitive?.longOrNull ?: 0L
                val reason = root["advisoryReason"]?.jsonPrimitive?.content ?: "NONE"
                val cap = root["speedCapMps"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
                onAssistAck?.invoke(seq, reason, cap)
            }

            "telemetry" -> {
                val telem = CommaArCodec.parseTelemetry(text).getOrNull() ?: return
                val nowMs = System.currentTimeMillis()
                val prevStarted = latestTelemetry?.started
                synchronized(telemetryLock) {
                    if (telemetryRing.size >= TELEMETRY_RING_CAPACITY) {
                        telemetryRing.removeFirst()
                    }
                    telemetryRing.addLast(telem)
                    latestTelemetry = telem
                }
                if (prevStarted != null && prevStarted != telem.started) {
                    if (!telem.started) {
                        manualRecordingActive = false
                    }
                    if (serverCapabilities.multiStream) {
                        // Release 4MP HQ session cleanly when going offroad; re-subscribe automatically when onroad!
                        syncStreamsWithServer(forceResend = false)
                    }
                }
                onTelemetrySample?.invoke(telem, nowMs)
                _state.update { prev ->
                    val nextStatus = when {
                        !telem.started -> CommaArConnectionStatus.CONNECTED_IDLE
                        prev.videoFps > 0.5f || prev.frameId > 0L -> CommaArConnectionStatus.STREAMING
                        else -> CommaArConnectionStatus.CONNECTED_IDLE
                    }
                    prev.copy(
                        status = nextStatus,
                        activeCamera = telem.cam.ifBlank { prev.activeCamera },
                        telemetry = telem,
                        videoFps = if (!telem.started) 0f else prev.videoFps,
                    )
                }
            }
        }
    }

    private fun handleBinaryVideoMessage(packet: ByteArray) {
        val parsed = CommaArVideoFrameHeader.parse(packet) ?: return
        val (hdr, payload) = parsed
        if (payload.isEmpty()) return
        if (hdr.isHqStream) {
            lastHqPacketElapsedMs = SystemClock.elapsedRealtime()
        }

        // Zero-reencode raw CARV tap for 4MP HEVC ring dashcam muxer
        onRawVideoPacket?.invoke(hdr, payload, !currentStreamPlan.hqActive)

        // Demux strictly by cam_id into independent decoder executors (primary display vs secondary 4MP HQ).
        // When primary is already 4K Atlas or 4MP narrow_hq AND displayed on a UI Surface (where primary
        // MediaCodec cannot call getOutputImage()), tee the already-received packet into hqDecoderExecutor
        // so Sign OCR stays full 1:1 native 4MP (1371x760) with zero extra Wi-Fi bandwidth and zero
        // TextureView GPU downscale!
        val isPrimaryStream = hdr.camId == primaryCamId || currentStreamPlan.cams.size <= 1
        if (isPrimaryStream) {
            decoderExecutor.execute {
                decodeVideoPacketLocked(hdr, payload)
            }
            val primaryOnSurface = outputSurface?.isValid == true
            if (primaryOnSurface && hdr.isHqStream && hdr.camId != CommaArVideoFrameHeader.CAM_WIDE_HQ) {
                hqDecoderExecutor.execute {
                    decodeSecondaryHqPacketLocked(hdr, payload)
                }
            }
        } else if (hdr.isHqStream) {
            hqDecoderExecutor.execute {
                decodeSecondaryHqPacketLocked(hdr, payload)
            }
        }
    }

    private fun decodeVideoPacketLocked(hdr: CommaArVideoFrameHeader, payload: ByteArray) {
        val nowMs = SystemClock.elapsedRealtime()

        // Always update stream metadata even if Surface isn't attached yet (e.g. Auto-AR standby)
        if (fpsWindowStartMs == 0L) fpsWindowStartMs = nowMs
        fpsFrameCount++
        val elapsedMs = nowMs - fpsWindowStartMs
        if (elapsedMs >= 1_000L) {
            currentFps = (fpsFrameCount * 1000f) / elapsedMs.toFloat()
            fpsFrameCount = 0
            fpsWindowStartMs = nowMs
        }
        lastDecodedFrameId = hdr.frameId

        val uiSurface = outputSurface?.takeIf { it.isValid }
        val useHeadlessVision = uiSurface == null &&
            currentSettings.tboxVisionEnabled &&
            onVisionArgbFrame != null &&
            latestTelemetry?.started == true

        if (uiSurface == null && !useHeadlessVision) {
            if (configuredHeadless) {
                releaseCodecLocked()
                configuredHeadless = false
            }
            _state.update {
                it.copy(
                    status = CommaArConnectionStatus.STREAMING,
                    activeCamera = hdr.camName,
                    codecName = hdr.codecName,
                    videoWidth = hdr.width,
                    videoHeight = hdr.height,
                    videoFps = currentFps,
                    frameId = hdr.frameId,
                )
            }
            return
        }

        val mime = when (hdr.codec) {
            CommaArVideoFrameHeader.CODEC_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
            CommaArVideoFrameHeader.CODEC_H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
            else -> return
        }

        val needsReconfigure = mediaCodec == null ||
            configuredMime != mime ||
            configuredWidth != hdr.width ||
            configuredHeight != hdr.height ||
            configuredHeadless != useHeadlessVision ||
            (!useHeadlessVision && configuredSurface !== uiSurface)

        if (needsReconfigure) {
            if (!hdr.isKeyframe) {
                // Drop P-frames until IDR keyframe with inline VPS/SPS/PPS arrives
                if (!awaitingKeyframe || awaitingKeyframeSinceMs == 0L) {
                    awaitingKeyframeSinceMs = nowMs
                }
                awaitingKeyframe = true
                if ((nowMs - awaitingKeyframeSinceMs) >= 1_500L && (nowMs - lastRecoveryKeyframeReqMs) >= 2_000L) {
                    lastRecoveryKeyframeReqMs = nowMs
                    requestKeyframe(hdr.camName)
                }
                return
            }
            if (!reconfigureCodecLocked(
                    mime = mime,
                    width = hdr.width,
                    height = hdr.height,
                    surface = if (useHeadlessVision) null else uiSurface,
                    isAtlas = hdr.isAtlasStream,
                )
            ) {
                return
            }
            configuredHeadless = useHeadlessVision
            awaitingKeyframe = false
            awaitingKeyframeSinceMs = 0L
        } else if (awaitingKeyframe) {
            if (!hdr.isKeyframe) {
                if (awaitingKeyframeSinceMs == 0L) awaitingKeyframeSinceMs = nowMs
                if ((nowMs - awaitingKeyframeSinceMs) >= 1_500L && (nowMs - lastRecoveryKeyframeReqMs) >= 2_000L) {
                    lastRecoveryKeyframeReqMs = nowMs
                    requestKeyframe(hdr.camName)
                }
                return
            }
            awaitingKeyframe = false
            awaitingKeyframeSinceMs = 0L
        }

        val codec = mediaCodec ?: return
        try {
            val inIdx = codec.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
            if (inIdx >= 0) {
                val inputBuf = codec.getInputBuffer(inIdx)
                if (inputBuf != null) {
                    inputBuf.clear()
                    if (payload.size <= inputBuf.capacity()) {
                        inputBuf.put(payload)
                        val ptsUs = if (hdr.timestampEofNs > 0L) {
                            (hdr.timestampEofNs / 1_000L) and 0x7FFFFFFFFFFFFFFFL
                        } else {
                            SystemClock.elapsedRealtimeNanos() / 1_000L
                        }
                        val flags = if (hdr.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        codec.queueInputBuffer(inIdx, 0, payload.size, ptsUs, flags)
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                    }
                }
            }

            // Drain all ready output frames immediately to the Surface (lowest possible latency)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, 0L)
                when {
                    outIdx >= 0 -> {
                        if (useHeadlessVision) {
                            val wantVision = (nowMs - lastVisionEmitMs) >= dynamicVisionIntervalMs
                            val wantStrobe = onStrobeArgbFrame != null &&
                                currentSettings.visionEmergencyLightsEnabled &&
                                (nowMs - lastStrobeEmitMs) >= STROBE_MIN_INTERVAL_MS
                            val wantSignProbe = (onVisionSignOcrArgb != null || onVisionSignBurstJob != null) &&
                                currentSettings.visionSpeedSignOcrEnabled &&
                                dynamicSignOcrAllowed &&
                                !isSecondaryHqSignOcrActive &&
                                (nowMs - lastSignProbeEmitMs) >= SIGN_PROBE_MIN_INTERVAL_MS
                            if (wantVision || wantStrobe || wantSignProbe) {
                                val outImg = runCatching { codec.getOutputImage(outIdx) }.getOrNull()
                                if (outImg != null) {
                                    val wallNow = System.currentTimeMillis()
                                    val atlasPanel = if (hdr.isAtlasStream) resolveAtlasNarrowPanelBounds(outImg) else null
                                    try {
                                        if (wantStrobe) {
                                            lastStrobeEmitMs = nowMs
                                            val strobeRoi = subsampleYuv420ToArgb(
                                                image = outImg,
                                                outArgb = strobeArgbScratch,
                                                dstW = STROBE_SAMPLE_W,
                                                dstH = STROBE_SAMPLE_H,
                                                roi = VisionRoi.FULL,
                                                panelBounds = atlasPanel,
                                            )
                                            if (strobeRoi != null) {
                                                onStrobeArgbFrame?.invoke(
                                                    strobeArgbScratch,
                                                    STROBE_SAMPLE_W,
                                                    STROBE_SAMPLE_H,
                                                    wallNow,
                                                )
                                            }
                                        }
                                        if (wantVision) {
                                            lastVisionEmitMs = nowMs
                                            val wantZoom = currentSettings.visionMultiEntityTrackingEnabled &&
                                                ((headlessFramesEmitted and 1L) == 1L)
                                            val targetRoi = if (wantZoom) VisionRoi.HORIZON_ZOOM else VisionRoi.FULL
                                            val actualRoi = subsampleYuv420ToArgb(
                                                image = outImg,
                                                outArgb = visionArgbScratch,
                                                dstW = VISION_SAMPLE_SIZE,
                                                dstH = VISION_SAMPLE_SIZE,
                                                roi = targetRoi,
                                                panelBounds = atlasPanel,
                                            )
                                            if (actualRoi != null) {
                                                headlessFramesEmitted++
                                                if (headlessFramesEmitted == 1L) {
                                                    Log.i(TAG, "Headless vision decode active (${hdr.codecName} ${outImg.width}x${outImg.height}, crop=${outImg.cropRect}, panel=$atlasPanel)")
                                                }
                                                onVisionArgbFrame?.invoke(
                                                    visionArgbScratch,
                                                    VISION_SAMPLE_SIZE,
                                                    VISION_SAMPLE_SIZE,
                                                    actualRoi,
                                                    wallNow,
                                                )
                                            }
                                        }
                                        if (wantSignProbe) {
                                            lastSignProbeEmitMs = nowMs
                                            val slot = signOcrSlotIndex++
                                            val scanLeft = !headlessSignBurstTracker.isBurstActive && (slot % 10) >= 8
                                            val frame = extractNativeSignOcrLuma(
                                                image = outImg,
                                                outArgb = signOcrScratch,
                                                scanLeftSide = scanLeft,
                                                slotIndex = slot,
                                                nowMs = nowMs,
                                                wallNowMs = wallNow,
                                                panelBounds = atlasPanel,
                                            )
                                            if (frame != null) {
                                                frame.burstJob?.let { onVisionSignBurstJob?.invoke(it) }
                                                if (frame.emitLiveOcr) {
                                                    lastSignOcrEmitMs = nowMs
                                                    onVisionSignOcrArgb?.invoke(
                                                        signOcrScratch,
                                                        frame.width,
                                                        frame.height,
                                                        frame.brightCrop,
                                                        frame.sourceTag,
                                                        wallNow,
                                                    )
                                                }
                                            }
                                        }
                                    } finally {
                                        runCatching { outImg.close() }
                                    }
                                } else if (!loggedNullOutputImage) {
                                    loggedNullOutputImage = true
                                    Log.w(TAG, "Headless MediaCodec getOutputImage returned null for ${hdr.codecName} ${hdr.width}x${hdr.height}")
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                        } else {
                            codec.releaseOutputBuffer(outIdx, true)
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        // Format changes handled automatically by Surface pipeline
                    }
                    else -> break
                }
            }

            _state.update {
                it.copy(
                    status = CommaArConnectionStatus.STREAMING,
                    activeCamera = hdr.camName,
                    codecName = hdr.codecName,
                    videoWidth = hdr.width,
                    videoHeight = hdr.height,
                    videoFps = currentFps,
                    frameId = hdr.frameId,
                    hqStreamActive = if (hdr.isHqStream) true else it.hqStreamActive,
                    hqStreamName = if (hdr.isHqStream) hdr.camName else it.hqStreamName,
                    hqVideoWidth = if (hdr.isHqStream) hdr.width else it.hqVideoWidth,
                    hqVideoHeight = if (hdr.isHqStream) hdr.height else it.hqVideoHeight,
                    hqVideoFps = if (hdr.isHqStream) currentFps else it.hqVideoFps,
                    lastError = null,
                )
            }
        } catch (err: Exception) {
            Log.w(TAG, "MediaCodec decode error (${hdr.codecName} ${hdr.width}x${hdr.height}): ${err.message}")
            releaseCodecLocked()
            awaitingKeyframe = true
            // Transient runtime decode errors (e.g. Surface transition or frame drop) must NEVER
            // permanently blacklist HEVC; request a fresh IDR burst on the active camera instead.
            val nowElapsed = SystemClock.elapsedRealtime()
            val ws = activeWebSocket
            if (ws != null && wsConnected.get() && (nowElapsed - lastRecoveryKeyframeReqMs) >= 1_500L) {
                lastRecoveryKeyframeReqMs = nowElapsed
                requestKeyframe(currentStreamPlan.primary)
            }
        }
    }

    /**
     * Independent headless 4MP (`2688×1520` HEVC, `focalPx = 2283.0`) telephoto decoder for
     * secondary `narrow_hq` streams running alongside the primary `wide` AR display.
     * Feeds full 1:1 native telephoto crops straight into Sign OCR & Passing-Sign Burst tracking
     * with zero TextureView GPU readback and zero interference with `wide` AR rendering.
     */
    private fun decodeSecondaryHqPacketLocked(hdr: CommaArVideoFrameHeader, payload: ByteArray) {
        val nowMs = SystemClock.elapsedRealtime()
        if (hqFpsWindowStartMs == 0L) hqFpsWindowStartMs = nowMs
        hqFpsFrameCount++
        val elapsedMs = nowMs - hqFpsWindowStartMs
        if (elapsedMs >= 1_000L) {
            hqCurrentFps = (hqFpsFrameCount * 1000f) / elapsedMs.toFloat()
            hqFpsFrameCount = 0
            hqFpsWindowStartMs = nowMs
            _state.update {
                it.copy(
                    hqStreamActive = true,
                    hqStreamName = hdr.camName,
                    hqVideoWidth = hdr.width,
                    hqVideoHeight = hdr.height,
                    hqVideoFps = hqCurrentFps,
                )
            }
        }

        // Only run secondary 4MP decode when Sign OCR is enabled & thermal headroom allows;
        // zero-reencode Dashcam recording still runs above even if decode is paused under THROTTLED!
        val wantHqDecode = currentSettings.tboxVisionEnabled &&
            currentSettings.hqDualStreamVisionEnabled &&
            currentSettings.visionSpeedSignOcrEnabled &&
            dynamicSignOcrAllowed &&
            (onVisionSignOcrArgb != null || onVisionSignBurstJob != null) &&
            latestTelemetry?.started == true &&
            currentThermalTier != ThermalThrottleTier.THROTTLED &&
            currentThermalTier != ThermalThrottleTier.CRITICAL

        if (!wantHqDecode) {
            if (hqMediaCodec != null) {
                releaseHqCodecLocked()
            }
            secondaryHqSignOcrRunning = false
            return
        }

        val mime = when (hdr.codec) {
            CommaArVideoFrameHeader.CODEC_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
            CommaArVideoFrameHeader.CODEC_H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
            else -> return
        }

        val needsReconfigure = hqMediaCodec == null ||
            hqConfiguredMime != mime ||
            hqConfiguredWidth != hdr.width ||
            hqConfiguredHeight != hdr.height

        if (needsReconfigure) {
            if (!hdr.isKeyframe) {
                if (!hqAwaitingKeyframe || hqAwaitingKeyframeSinceMs == 0L) {
                    hqAwaitingKeyframeSinceMs = nowMs
                }
                hqAwaitingKeyframe = true
                if ((nowMs - hqAwaitingKeyframeSinceMs) >= 1_500L && (nowMs - hqLastRecoveryKeyframeReqMs) >= 2_500L) {
                    hqLastRecoveryKeyframeReqMs = nowMs
                    requestKeyframe(hdr.camName)
                }
                return
            }
            if (!reconfigureHqCodecLocked(mime, hdr.width, hdr.height, isAtlas = hdr.isAtlasStream)) {
                return
            }
            hqAwaitingKeyframe = false
            hqAwaitingKeyframeSinceMs = 0L
        } else if (hqAwaitingKeyframe) {
            if (!hdr.isKeyframe) {
                if (hqAwaitingKeyframeSinceMs == 0L) hqAwaitingKeyframeSinceMs = nowMs
                if ((nowMs - hqAwaitingKeyframeSinceMs) >= 1_500L && (nowMs - hqLastRecoveryKeyframeReqMs) >= 2_500L) {
                    hqLastRecoveryKeyframeReqMs = nowMs
                    requestKeyframe(hdr.camName)
                }
                return
            }
            hqAwaitingKeyframe = false
            hqAwaitingKeyframeSinceMs = 0L
        }

        val codec = hqMediaCodec ?: return
        try {
            val inIdx = codec.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
            if (inIdx >= 0) {
                val inputBuf = codec.getInputBuffer(inIdx)
                if (inputBuf != null) {
                    inputBuf.clear()
                    if (payload.size <= inputBuf.capacity()) {
                        inputBuf.put(payload)
                        val ptsUs = if (hdr.timestampEofNs > 0L) {
                            (hdr.timestampEofNs / 1_000L) and 0x7FFFFFFFFFFFFFFFL
                        } else {
                            SystemClock.elapsedRealtimeNanos() / 1_000L
                        }
                        val flags = if (hdr.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        codec.queueInputBuffer(inIdx, 0, payload.size, ptsUs, flags)
                    } else {
                        Log.w(TAG, "HQ IDR payload (${payload.size}B) exceeded MediaCodec input capacity (${inputBuf.capacity()}B)")
                        codec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                    }
                }
            }

            val info = MediaCodec.BufferInfo()
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, 0L)
                when {
                    outIdx >= 0 -> {
                        secondaryHqSignOcrRunning = true
                        val wantSignProbe = (nowMs - hqLastSignProbeEmitMs) >= SIGN_PROBE_MIN_INTERVAL_MS
                        if (wantSignProbe) {
                            val outImg = runCatching { codec.getOutputImage(outIdx) }.getOrNull()
                            if (outImg != null) {
                                val wallNow = System.currentTimeMillis()
                                try {
                                    hqLastSignProbeEmitMs = nowMs
                                    val slot = hqSignOcrSlotIndex++
                                    val scanLeft = !hqSignBurstTracker.isBurstActive && (slot % 10) >= 8
                                    val frame = extractHqTelephotoSignOcrLuma(
                                        image = outImg,
                                        scanLeftSide = scanLeft,
                                        slotIndex = slot,
                                        nowMs = nowMs,
                                        wallNowMs = wallNow,
                                        isAtlas = hdr.isAtlasStream,
                                    )
                                    if (frame != null) {
                                        frame.burstJob?.let { onVisionSignBurstJob?.invoke(it) }
                                        if (frame.emitLiveOcr) {
                                            hqLastSignOcrEmitMs = nowMs
                                            onVisionSignOcrArgb?.invoke(
                                                hqSignOcrScratch,
                                                frame.width,
                                                frame.height,
                                                frame.brightCrop,
                                                frame.sourceTag,
                                                wallNow,
                                            )
                                        }
                                    }
                                } finally {
                                    runCatching { outImg.close() }
                                }
                            } else if (!hqLoggedNullOutputImage) {
                                hqLoggedNullOutputImage = true
                                Log.w(TAG, "HQ MediaCodec getOutputImage returned null for ${hdr.codecName} ${hdr.width}x${hdr.height}")
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    else -> break
                }
            }
        } catch (err: Exception) {
            Log.w(TAG, "HQ MediaCodec decode error (${hdr.codecName} ${hdr.width}x${hdr.height}): ${err.message}")
            releaseHqCodecLocked()
            hqAwaitingKeyframe = true
            secondaryHqSignOcrRunning = false
            val nowElapsed = SystemClock.elapsedRealtime()
            if (wsConnected.get() && (nowElapsed - hqLastRecoveryKeyframeReqMs) >= 2_000L) {
                hqLastRecoveryKeyframeReqMs = nowElapsed
                requestKeyframe(hdr.camName)
            }
        }
    }

    /**
     * Resolves the pixel bounds of the top 4MP `narrow` panel inside a 4K `atlas_hq` (`2688×2160`)
     * frame, guaranteeing zero bleed from the bottom `wide` panel (`y >= 1520`) into Sign OCR or vision.
     */
    private fun resolveAtlasNarrowPanelBounds(image: Image): CommaArAtlasRect {
        val crop = image.cropRect
        val baseLeft = crop.left.coerceAtLeast(0)
        val baseTop = crop.top.coerceAtLeast(0)
        val fullW = crop.width().takeIf { it > 0 } ?: image.width
        val fullH = crop.height().takeIf { it > 0 } ?: image.height
        val telemPanel = latestTelemetry?.atlas?.panels?.get("narrow")
        val capPanel = serverCapabilities.atlasLayout?.narrow
        val rawX = telemPanel?.x ?: capPanel?.x ?: 0
        val rawY = telemPanel?.y ?: capPanel?.y ?: 0
        val rawW = (telemPanel?.w ?: capPanel?.w ?: fullW).takeIf { it > 0 } ?: fullW
        val rawH = (telemPanel?.h ?: capPanel?.h ?: ((fullH * 1520) / 2160)).takeIf { it > 0 } ?: ((fullH * 1520) / 2160)
        val px = (baseLeft + rawX).coerceIn(baseLeft, (baseLeft + fullW - 64).coerceAtLeast(baseLeft))
        val py = (baseTop + rawY).coerceIn(baseTop, (baseTop + fullH - 64).coerceAtLeast(baseTop))
        val pw = rawW.coerceIn(64, (baseLeft + fullW - px).coerceAtLeast(64))
        val ph = rawH.coerceIn(64, (baseTop + fullH - py).coerceAtLeast(64))
        return CommaArAtlasRect(x = px, y = py, w = pw, h = ph, srcCropY = 0)
    }

    /**
     * Extracts a 1:1 native 4MP (`2688×1520` telephoto, `focalPx=2283`) Y-luma crop of the road
     * shoulder (`step=1`, ~5.4× linear / ~29× pixel-area zoom vs wide!) for PassingSignBurstTracker
     * and daylight/night Sign OCR. For 4K `atlas_hq` (`2688×2160`), restricts extraction strictly
     * inside the top WDR+sharpened `narrow` panel (`y=[0..1520)`) with zero seam bleed.
     */
    private fun extractHqTelephotoSignOcrLuma(
        image: Image,
        scanLeftSide: Boolean,
        slotIndex: Int,
        nowMs: Long,
        wallNowMs: Long,
        isAtlas: Boolean = false,
    ): NativeSignOcrFrame? {
        val planes = image.planes
        if (planes.isEmpty()) return null
        val cropLeft: Int
        val cropTop: Int
        val srcW: Int
        val srcH: Int
        if (isAtlas) {
            val panel = resolveAtlasNarrowPanelBounds(image)
            cropLeft = panel.x
            cropTop = panel.y
            srcW = panel.w
            srcH = panel.h
        } else {
            val crop = image.cropRect
            cropLeft = crop.left.coerceAtLeast(0)
            cropTop = crop.top.coerceAtLeast(0)
            srcW = crop.width().takeIf { it > 0 } ?: image.width
            srcH = crop.height().takeIf { it > 0 } ?: image.height
        }
        if (srcW < 64 || srcH < 64) return null

        // On 8 mm telephoto (narrow_hq 2688x1520), roadside signs sit squarely in the outer 51% horizontally
        // and middle 50% vertically -> ~1371x760 native pixels (fits inside 1408x768 at step=1!).
        val xFrac0 = if (scanLeftSide) 0.01f else 0.48f
        val xFrac1 = if (scanLeftSide) 0.52f else 0.99f
        val yFrac0 = 0.16f
        val yFrac1 = 0.66f

        val rx0 = cropLeft + (srcW * xFrac0).toInt().coerceIn(0, srcW - 2)
        val rx1 = cropLeft + (srcW * xFrac1).toInt().coerceIn(rx0 - cropLeft + 16, srcW)
        val ry0 = cropTop + (srcH * yFrac0).toInt().coerceIn(0, srcH - 2)
        val ry1 = cropTop + (srcH * yFrac1).toInt().coerceIn(ry0 - cropTop + 16, srcH)

        val rawW = (rx1 - rx0).coerceAtLeast(16)
        val rawH = (ry1 - ry0).coerceAtLeast(16)
        val step = if (rawW > SIGN_OCR_MAX_W || rawH > SIGN_OCR_MAX_H) 2 else 1
        val dstW = (rawW / step).coerceIn(16, SIGN_OCR_MAX_W)
        val dstH = (rawH / step).coerceIn(16, SIGN_OCR_MAX_H)
        if (hqSignOcrScratch.size < dstW * dstH) return null

        val yPlane = planes[0]
        val yBuf = yPlane.buffer
        val yOffset = yBuf.position()
        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val yLimit = yBuf.limit()

        hqSignLumaHistScratch.fill(0)
        var sum = 0L
        var count = 0
        var maxY = 0
        var probeY = 0
        while (probeY < dstH) {
            val sy = ry0 + probeY * step
            val rowBase = yOffset + sy * yRowStride
            var probeX = 0
            while (probeX < dstW) {
                val sx = rx0 + probeX * step
                val pos = rowBase + sx * yPixStride
                if (pos < yLimit) {
                    val luma = yBuf.get(pos).toInt() and 0xFF
                    hqSignLumaHistScratch[luma]++
                    sum += luma
                    if (luma > maxY) maxY = luma
                    count++
                }
                probeX += 16
            }
            probeY += 16
        }
        val stats = SignOcrToneMapper.finalizeHistogram(hqSignLumaHistScratch, sum, count, maxY)
        val mode = SignOcrToneMapper.selectMode(stats, slotIndex)
        SignOcrToneMapper.fillAdaptiveLut(mode, stats, hqSignLutScratch)
        val lut = hqSignLutScratch

        // Copy raw Y-luma once (< 0.3 ms) and build YUV neutral-white chroma checker for BOTH night
        // AND daylight/overcast R2-1 passing-sign burst detection!
        var lumaIdx = 0
        for (dy in 0 until dstH) {
            val sy = ry0 + dy * step
            val rowBase = yOffset + sy * yRowStride
            for (dx in 0 until dstW) {
                val sx = rx0 + dx * step
                val pos = rowBase + sx * yPixStride
                hqSignRawLumaScratch[lumaIdx++] = if (pos < yLimit) yBuf.get(pos) else 0
            }
        }
        val uvChromaCheck: ((Int, Int) -> Boolean)? = if (planes.size >= 3) {
            val uPlane = planes[1]
            val vPlane = planes[2]
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val uOff = uBuf.position()
            val vOff = vBuf.position()
            val uRowStride = uPlane.rowStride
            val vRowStride = vPlane.rowStride
            val uPixStride = uPlane.pixelStride
            val vPixStride = vPlane.pixelStride
            val uLim = uBuf.limit()
            val vLim = vBuf.limit()
            val checker: (Int, Int) -> Boolean = { roiX, roiY ->
                val sy = ry0 + roiY * step
                val sx = rx0 + roiX * step
                val uPos = uOff + (sy ushr 1) * uRowStride + (sx ushr 1) * uPixStride
                val vPos = vOff + (sy ushr 1) * vRowStride + (sx ushr 1) * vPixStride
                if (uPos in 0 until uLim && vPos in 0 until vLim) {
                    val u = (uBuf.get(uPos).toInt() and 0xFF) - 128
                    val v = (vBuf.get(vPos).toInt() and 0xFF) - 128
                    abs(u) <= 28 && abs(v) <= 28 && u >= -24
                } else {
                    false
                }
            }
            checker
        } else {
            null
        }

        val burstJob: SignBurstJob?
        val wantLiveOcr: Boolean

        if (stats.isNightScene) {
            val cand = PassingSignBurstDetector.extractCandidateFromLuma(
                roiLuma = hqSignRawLumaScratch,
                width = dstW,
                height = dstH,
                stats = stats,
                scanLeftSide = scanLeftSide,
                nowMs = wallNowMs,
                isNeutralWhiteChromaAt = uvChromaCheck,
                innerMarginFrac = 0.06f,
            )
            burstJob = hqSignBurstTracker.update(cand, wallNowMs)
            wantLiveOcr = !hqSignBurstTracker.isBurstActive &&
                (nowMs - hqLastNightBlindOcrMs) >= NIGHT_BLIND_OCR_INTERVAL_MS
            if (wantLiveOcr) {
                hqLastNightBlindOcrMs = nowMs
                for (i in 0 until (dstW * dstH)) {
                    hqSignOcrScratch[i] = lut[hqSignRawLumaScratch[i].toInt() and 0xFF]
                }
            }
        } else {
            // Daylight / overcast 12-bit WDR: run BOTH strictly-certified White R2-1 burst tracking
            // (for tight 3x upscaled local-contrast OCR of distant/fast signs) AND full-ROI live OCR!
            val dayCand = PassingSignBurstDetector.extractDaylightR21CandidateFromLuma(
                roiLuma = hqSignRawLumaScratch,
                width = dstW,
                height = dstH,
                stats = stats,
                scanLeftSide = scanLeftSide,
                nowMs = wallNowMs,
                isNeutralWhiteChromaAt = uvChromaCheck,
                innerMarginFrac = 0.06f,
            )
            burstJob = hqSignBurstTracker.update(dayCand, wallNowMs)
            wantLiveOcr = (nowMs - hqLastSignOcrEmitMs) >= dynamicSignOcrIntervalMs
            if (wantLiveOcr) {
                for (i in 0 until (dstW * dstH)) {
                    hqSignOcrScratch[i] = lut[hqSignRawLumaScratch[i].toInt() and 0xFF]
                }
            }
        }

        val brightCrop = if (wantLiveOcr && stats.isNightScene) {
            val rawThresh = maxOf(95, (stats.p95Luma + 35).coerceAtMost(175))
            val mappedThresh = lut[rawThresh] and 0xFF
            SignOcrToneMapper.findBrightSignCrop(
                argb = hqSignOcrScratch,
                width = dstW,
                height = dstH,
                stats = stats,
                scanLeftSide = scanLeftSide,
                overrideBrightThresh = mappedThresh,
            )
        } else {
            null
        }
        val srcTag = if (isAtlas) "atlas_4k_wdr" else "narrow_hq_4mp"
        if (hqLastSignToneLogMs == 0L || (nowMs - hqLastSignToneLogMs) >= 15_000L) {
            hqLastSignToneLogMs = nowMs
            val burstLabel = if (hqSignBurstTracker.isBurstActive) "CAPTURING" else "idle"
            val cropLabel = brightCrop?.let { "${it.width}x${it.height}->2x" } ?: "full"
            Log.i(
                "SignOcrTone",
                "mode=$mode mean=${stats.meanLuma} p95=${stats.p95Luma} max=${stats.maxLuma} " +
                    "roi=${dstW}x${dstH} step=$step burst=$burstLabel crop=$cropLabel side=${if (scanLeftSide) "L" else "R"} src=$srcTag",
            )
        }
        return NativeSignOcrFrame(dstW, dstH, brightCrop, burstJob, wantLiveOcr, srcTag)
    }

    private fun reconfigureHqCodecLocked(mime: String, width: Int, height: Int, isAtlas: Boolean = false): Boolean {
        releaseHqCodecLocked()
        return try {
            val codec = MediaCodec.createDecoderByType(mime)
            val format = MediaFormat.createVideoFormat(mime, width, height)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, MIN_ATLAS_INPUT_BUFFER_BYTES))
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            runCatching { format.setInteger(MediaFormat.KEY_PRIORITY, 1) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            }
            codec.configure(format, null, null, 0)
            codec.start()

            hqMediaCodec = codec
            hqConfiguredMime = mime
            hqConfiguredWidth = width
            hqConfiguredHeight = height
            if (isAtlas) {
                consecutiveAtlasConfigFailures = 0
            }
            Log.i(TAG, "Secondary ${if (isAtlas) "4K Atlas" else "4MP HQ"} decoder active ($mime ${width}x${height})")
            true
        } catch (err: Exception) {
            Log.w(TAG, "Failed to configure HQ MediaCodec ($mime ${width}x${height}): ${err.message}")
            releaseHqCodecLocked()
            secondaryHqSignOcrRunning = false
            if (isAtlas) {
                handleAtlasConfigFailure("Secondary 4K Atlas decoder unsupported; falling back to 4MP narrow_hq")
            }
            false
        }
    }

    private fun handleAtlasConfigFailure(reason: String) {
        consecutiveAtlasConfigFailures++
        if (consecutiveAtlasConfigFailures >= 2 && !atlasUnsupportedOnDevice) {
            atlasUnsupportedOnDevice = true
            Log.w(TAG, reason)
            _state.update { it.copy(lastError = reason) }
            scope.launch {
                syncStreamsWithServer(forceResend = true)
            }
        }
    }

    private fun releaseHqCodecLocked() {
        val codec = hqMediaCodec ?: return
        hqMediaCodec = null
        hqConfiguredMime = null
        hqConfiguredWidth = 0
        hqConfiguredHeight = 0
        hqLoggedNullOutputImage = false
        secondaryHqSignOcrRunning = false
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    /**
     * Queries `GET http://<host>:<port>/health` (fast 2.5 s timeout, non-fatal on legacy bridges)
     * to detect `capabilities.hq4mp`, `capabilities.atlas4k`, and `hq.connected` before negotiating
     * 4K Atlas / 4MP multi-stream mode. Returns `true` when HTTP 200 JSON was parsed cleanly.
     */
    private fun probeHealthCapabilities(host: String, port: Int): Boolean {
        return runCatching {
            val req = Request.Builder()
                .url("http://$host:$port/health")
                .get()
                .build()
            healthClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Health probe HTTP ${resp.code} ($host:$port)")
                    return@use false
                }
                val body = resp.body?.string().orEmpty()
                val root = CommaArCodec.json.parseToJsonElement(body).jsonObject
                val capsObj = root["capabilities"] as? JsonObject
                val caps = if (capsObj != null) {
                    runCatching { CommaArCodec.json.decodeFromJsonElement<CommaArCapabilities>(capsObj) }
                        .getOrElse {
                            CommaArCapabilities(
                                multiStream = capsObj["multiStream"]?.jsonPrimitive?.booleanOrNull == true,
                                hq4mp = capsObj["hq4mp"]?.jsonPrimitive?.booleanOrNull == true,
                                atlas4k = capsObj["atlas4k"]?.jsonPrimitive?.booleanOrNull == true,
                                maxHqWidth = capsObj["maxHqWidth"]?.jsonPrimitive?.intOrNull ?: 2688,
                                maxHqHeight = capsObj["maxHqHeight"]?.jsonPrimitive?.intOrNull ?: 1520,
                                maxHqBitrateBps = capsObj["maxHqBitrateBps"]?.jsonPrimitive?.intOrNull ?: 25_000_000,
                            )
                        }
                } else {
                    CommaArCapabilities()
                }
                val hqObj = root["hq"] as? JsonObject
                val hqConnected = hqObj?.get("connected")?.jsonPrimitive?.booleanOrNull == true
                serverCapabilities = caps
                serverHqConnected = hqConnected
                Log.i(
                    TAG,
                    "Health capabilities ($host:$port): multiStream=${caps.multiStream} " +
                        "hq4mp=${caps.hq4mp} atlas4k=${caps.atlas4k} hqConnected=$hqConnected " +
                        "max=${caps.maxHqWidth}x${caps.maxHqHeight} maxBps=${caps.maxHqBitrateBps}",
                )
                true
            }
        }.onFailure { err ->
            Log.w(TAG, "Health probe failed ($host:$port): ${err.message}")
        }.getOrDefault(false)
    }

    private data class NativeSignOcrFrame(
        val width: Int,
        val height: Int,
        val brightCrop: SignOcrToneMapper.BrightSignCrop?,
        val burstJob: SignBurstJob?,
        val emitLiveOcr: Boolean,
        val sourceTag: String,
    )

    /**
     * Probes the native 1344x760 HEVC Y-luma plane at ~6.6 FPS for passing retroreflective signs:
     * - At night: captures raw 50 KB golden crops into [headlessSignBurstTracker] for 2–6 s async
     *   multi-exposure post-processing while throttling blind live OCR to 2.5 s (~85% CPU savings!).
     * - In daylight: runs full live native-res OCR at `dynamicSignOcrIntervalMs`.
     */
    private fun extractNativeSignOcrLuma(
        image: Image,
        outArgb: IntArray,
        scanLeftSide: Boolean,
        slotIndex: Int,
        nowMs: Long,
        wallNowMs: Long,
        panelBounds: CommaArAtlasRect? = null,
    ): NativeSignOcrFrame? {
        val planes = image.planes
        if (planes.isEmpty()) return null
        val cropLeft: Int
        val cropTop: Int
        val srcW: Int
        val srcH: Int
        if (panelBounds != null) {
            cropLeft = panelBounds.x
            cropTop = panelBounds.y
            srcW = panelBounds.w
            srcH = panelBounds.h
        } else {
            val crop = image.cropRect
            cropLeft = crop.left.coerceAtLeast(0)
            cropTop = crop.top.coerceAtLeast(0)
            srcW = crop.width().takeIf { it > 0 } ?: image.width
            srcH = crop.height().takeIf { it > 0 } ?: image.height
        }
        if (srcW < 64 || srcH < 64) return null

        val xFrac0 = if (scanLeftSide) 0.01f else if (panelBounds != null) 0.48f else 0.40f
        val xFrac1 = if (scanLeftSide) 0.52f else 0.99f
        val yFrac0 = if (panelBounds != null) 0.16f else 0.12f
        val yFrac1 = 0.66f

        val rx0 = cropLeft + (srcW * xFrac0).toInt().coerceIn(0, srcW - 2)
        val rx1 = cropLeft + (srcW * xFrac1).toInt().coerceIn(rx0 - cropLeft + 16, srcW)
        val ry0 = cropTop + (srcH * yFrac0).toInt().coerceIn(0, srcH - 2)
        val ry1 = cropTop + (srcH * yFrac1).toInt().coerceIn(ry0 - cropTop + 16, srcH)

        val rawW = (rx1 - rx0).coerceAtLeast(16)
        val rawH = (ry1 - ry0).coerceAtLeast(16)
        val step = if (rawW > SIGN_OCR_MAX_W || rawH > SIGN_OCR_MAX_H) 2 else 1
        val dstW = (rawW / step).coerceIn(16, SIGN_OCR_MAX_W)
        val dstH = (rawH / step).coerceIn(16, SIGN_OCR_MAX_H)
        if (outArgb.size < dstW * dstH) return null

        val yPlane = planes[0]
        val yBuf = yPlane.buffer
        val yOffset = yBuf.position()
        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val yLimit = yBuf.limit()

        // Coarse stride-16 luma probe (~1,250 samples, <0.03 ms) to pick night shadow-lift vs glare-recovery LUT
        signLumaHistScratch.fill(0)
        var sum = 0L
        var count = 0
        var maxY = 0
        var probeY = 0
        while (probeY < dstH) {
            val sy = ry0 + probeY * step
            val rowBase = yOffset + sy * yRowStride
            var probeX = 0
            while (probeX < dstW) {
                val sx = rx0 + probeX * step
                val pos = rowBase + sx * yPixStride
                if (pos < yLimit) {
                    val luma = yBuf.get(pos).toInt() and 0xFF
                    signLumaHistScratch[luma]++
                    sum += luma
                    if (luma > maxY) maxY = luma
                    count++
                }
                probeX += 16
            }
            probeY += 16
        }
        val stats = SignOcrToneMapper.finalizeHistogram(signLumaHistScratch, sum, count, maxY)
        val mode = SignOcrToneMapper.selectMode(stats, slotIndex)
        SignOcrToneMapper.fillAdaptiveLut(mode, stats, signLutScratch)
        val lut = signLutScratch

        // Copy raw Y-luma once (< 0.3 ms) and build YUV neutral-white chroma checker for BOTH night
        // AND daylight/overcast R2-1 passing-sign burst detection!
        var lumaIdx = 0
        for (dy in 0 until dstH) {
            val sy = ry0 + dy * step
            val rowBase = yOffset + sy * yRowStride
            for (dx in 0 until dstW) {
                val sx = rx0 + dx * step
                val pos = rowBase + sx * yPixStride
                signRawLumaScratch[lumaIdx++] = if (pos < yLimit) yBuf.get(pos) else 0
            }
        }
        val uvChromaCheck: ((Int, Int) -> Boolean)? = if (planes.size >= 3) {
            val uPlane = planes[1]
            val vPlane = planes[2]
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val uOff = uBuf.position()
            val vOff = vBuf.position()
            val uRowStride = uPlane.rowStride
            val vRowStride = vPlane.rowStride
            val uPixStride = uPlane.pixelStride
            val vPixStride = vPlane.pixelStride
            val uLim = uBuf.limit()
            val vLim = vBuf.limit()
            val checker: (Int, Int) -> Boolean = { roiX, roiY ->
                val sy = ry0 + roiY * step
                val sx = rx0 + roiX * step
                val uPos = uOff + (sy ushr 1) * uRowStride + (sx ushr 1) * uPixStride
                val vPos = vOff + (sy ushr 1) * vRowStride + (sx ushr 1) * vPixStride
                if (uPos in 0 until uLim && vPos in 0 until vLim) {
                    val u = (uBuf.get(uPos).toInt() and 0xFF) - 128
                    val v = (vBuf.get(vPos).toInt() and 0xFF) - 128
                    // Neutral white sheeting under warm/cool headlights stays near (0, 0) chroma;
                    // yellow advisory (u << -32), green exit (u < -22, v < -22), and blue/red shields fail!
                    abs(u) <= 28 && abs(v) <= 28 && u >= -24
                } else {
                    false
                }
            }
            checker
        } else {
            null
        }

        val burstJob: SignBurstJob?
        val wantLiveOcr: Boolean

        if (stats.isNightScene) {
            val cand = PassingSignBurstDetector.extractCandidateFromLuma(
                roiLuma = signRawLumaScratch,
                width = dstW,
                height = dstH,
                stats = stats,
                scanLeftSide = scanLeftSide,
                nowMs = wallNowMs,
                isNeutralWhiteChromaAt = uvChromaCheck,
                innerMarginFrac = if (panelBounds != null) 0.06f else 0.14f,
            )
            burstJob = headlessSignBurstTracker.update(cand, wallNowMs)
            wantLiveOcr = !headlessSignBurstTracker.isBurstActive &&
                (nowMs - lastNightBlindOcrMs) >= NIGHT_BLIND_OCR_INTERVAL_MS
            if (wantLiveOcr) {
                lastNightBlindOcrMs = nowMs
                for (i in 0 until (dstW * dstH)) {
                    outArgb[i] = lut[signRawLumaScratch[i].toInt() and 0xFF]
                }
            }
        } else {
            val dayCand = PassingSignBurstDetector.extractDaylightR21CandidateFromLuma(
                roiLuma = signRawLumaScratch,
                width = dstW,
                height = dstH,
                stats = stats,
                scanLeftSide = scanLeftSide,
                nowMs = wallNowMs,
                isNeutralWhiteChromaAt = uvChromaCheck,
                innerMarginFrac = if (panelBounds != null) 0.06f else 0.14f,
            )
            burstJob = headlessSignBurstTracker.update(dayCand, wallNowMs)
            wantLiveOcr = (nowMs - lastSignOcrEmitMs) >= dynamicSignOcrIntervalMs
            if (wantLiveOcr) {
                for (i in 0 until (dstW * dstH)) {
                    outArgb[i] = lut[signRawLumaScratch[i].toInt() and 0xFF]
                }
            }
        }

        val brightCrop = if (wantLiveOcr && stats.isNightScene) {
            val rawThresh = maxOf(95, (stats.p95Luma + 35).coerceAtMost(175))
            val mappedThresh = lut[rawThresh] and 0xFF
            SignOcrToneMapper.findBrightSignCrop(
                argb = outArgb,
                width = dstW,
                height = dstH,
                stats = stats,
                scanLeftSide = scanLeftSide,
                overrideBrightThresh = mappedThresh,
            )
        } else {
            null
        }
        val srcTag = if (panelBounds != null) "atlas_4k_wdr_primary" else "hevc_y"
        if (lastSignToneLogMs == 0L || (nowMs - lastSignToneLogMs) >= 15_000L) {
            lastSignToneLogMs = nowMs
            val burstLabel = if (headlessSignBurstTracker.isBurstActive) "CAPTURING" else "idle"
            val cropLabel = brightCrop?.let { "${it.width}x${it.height}->2x" } ?: "full"
            Log.i(
                "SignOcrTone",
                "mode=$mode mean=${stats.meanLuma} p95=${stats.p95Luma} max=${stats.maxLuma} " +
                    "roi=${dstW}x${dstH} step=$step burst=$burstLabel crop=$cropLabel side=${if (scanLeftSide) "L" else "R"} src=$srcTag",
            )
        }
        return NativeSignOcrFrame(dstW, dstH, brightCrop, burstJob, wantLiveOcr, srcTag)
    }

    /** Fast subsampled YUV_420_888 -> 320x320 ARGB conversion with optional Horizon-Zoom ROI & Atlas panel bounds (~1.2 ms, zero allocations). */
    private fun subsampleYuv420ToArgb(
        image: Image,
        outArgb: IntArray,
        dstW: Int,
        dstH: Int,
        roi: VisionRoi = VisionRoi.FULL,
        panelBounds: CommaArAtlasRect? = null,
    ): VisionRoi? {
        val planes = image.planes
        if (planes.size < 3) return null
        val cropLeft: Int
        val cropTop: Int
        val srcW: Int
        val srcH: Int
        if (panelBounds != null) {
            cropLeft = panelBounds.x
            cropTop = panelBounds.y
            srcW = panelBounds.w
            srcH = panelBounds.h
        } else {
            val crop = image.cropRect
            cropLeft = crop.left.coerceAtLeast(0)
            cropTop = crop.top.coerceAtLeast(0)
            srcW = crop.width().takeIf { it > 0 } ?: image.width
            srcH = crop.height().takeIf { it > 0 } ?: image.height
        }
        if (srcW <= 0 || srcH <= 0 || outArgb.size < dstW * dstH) return null

        val roiOffX = if (roi.isFullFrame) 0 else (srcW * roi.x0).toInt().coerceIn(0, (srcW - 16).coerceAtLeast(0))
        val roiOffY = if (roi.isFullFrame) 0 else (srcH * roi.y0).toInt().coerceIn(0, (srcH - 16).coerceAtLeast(0))
        val roiW = if (roi.isFullFrame) srcW else (srcW * roi.width).toInt().coerceIn(16, srcW - roiOffX)
        val roiH = if (roi.isFullFrame) srcH else (srcH * roi.height).toInt().coerceIn(16, srcH - roiOffY)
        val sampleLeft = cropLeft + roiOffX
        val sampleTop = cropTop + roiOffY

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yOffset = yBuf.position()
        val uOffset = uBuf.position()
        val vOffset = vBuf.position()
        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride
        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        var outIdx = 0
        for (dy in 0 until dstH) {
            val sy = sampleTop + (dy * roiH) / dstH
            val yRowBase = yOffset + sy * yRowStride
            val uvRow = sy ushr 1
            val uRowBase = uOffset + uvRow * uRowStride
            val vRowBase = vOffset + uvRow * vRowStride
            for (dx in 0 until dstW) {
                val sx = sampleLeft + (dx * roiW) / dstW
                val yPos = yRowBase + sx * yPixStride
                val uvCol = sx ushr 1
                val uPos = uRowBase + uvCol * uPixStride
                val vPos = vRowBase + uvCol * vPixStride
                val yVal = if (yPos < yLimit) (yBuf.get(yPos).toInt() and 0xFF) else 0
                val uVal = (if (uPos < uLimit) (uBuf.get(uPos).toInt() and 0xFF) else 128) - 128
                val vVal = (if (vPos < vLimit) (vBuf.get(vPos).toInt() and 0xFF) else 128) - 128
                val r = (yVal + ((1436 * vVal) shr 10)).coerceIn(0, 255)
                val g = (yVal - ((352 * uVal + 731 * vVal) shr 10)).coerceIn(0, 255)
                val b = (yVal + ((1814 * uVal) shr 10)).coerceIn(0, 255)
                outArgb[outIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return if (roi.isFullFrame) {
            VisionRoi.FULL
        } else {
            VisionRoi(
                x0 = roiOffX.toFloat() / srcW.toFloat(),
                y0 = roiOffY.toFloat() / srcH.toFloat(),
                width = roiW.toFloat() / srcW.toFloat(),
                height = roiH.toFloat() / srcH.toFloat(),
            )
        }
    }

    private fun reconfigureCodecLocked(
        mime: String,
        width: Int,
        height: Int,
        surface: Surface?,
        isAtlas: Boolean = false,
    ): Boolean {
        releaseCodecLocked()
        if (surface != null && !surface.isValid) {
            return false
        }
        return try {
            val codec = MediaCodec.createDecoderByType(mime)
            val format = MediaFormat.createVideoFormat(mime, width, height)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(width * height, MIN_ATLAS_INPUT_BUFFER_BYTES))
            if (surface == null) {
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            } else {
                // Comma Four Venus HEVC/H.264 streams encode BT.601 limited-range NV12 (Y=16..235)
                // without explicit VUI color flags; declare range/standard/transfer so SurfaceTexture
                // expands black floor 16->0 cleanly instead of lifting dark scenes into milky gray.
                runCatching { format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED) }
                runCatching { format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC) }
                runCatching { format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO) }
            }
            runCatching { format.setInteger(MediaFormat.KEY_PRIORITY, 0) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            }
            codec.configure(format, surface, null, 0)
            codec.start()

            mediaCodec = codec
            configuredMime = mime
            configuredWidth = width
            configuredHeight = height
            configuredSurface = surface
            if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                hevcEverSucceeded = true
                consecutiveHevcConfigFailures = 0
                hevcUnsupportedOnDevice = false
            }
            if (isAtlas) {
                consecutiveAtlasConfigFailures = 0
            }
            true
        } catch (err: Exception) {
            Log.w(TAG, "Failed to configure MediaCodec ($mime ${width}x$height): ${err.message}")
            releaseCodecLocked()
            val surfaceHealthy = surface == null || surface.isValid
            if (isAtlas && surfaceHealthy) {
                handleAtlasConfigFailure("4K Atlas decoder unsupported on device; falling back to 4MP narrow_hq")
            } else if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC && !hevcEverSucceeded && surfaceHealthy) {
                consecutiveHevcConfigFailures++
                if (consecutiveHevcConfigFailures >= 3 && !hevcUnsupportedOnDevice) {
                    hevcUnsupportedOnDevice = true
                    _state.update { it.copy(lastError = "HEVC unsupported on device; falling back to Qcam H.264") }
                    setCamera(ArCameraLens.QCAM.wireName)
                }
            } else {
                _state.update { it.copy(lastError = "Video decoder error: ${err.message}") }
            }
            false
        }
    }

    private fun releaseCodecLocked() {
        val codec = mediaCodec ?: return
        mediaCodec = null
        configuredMime = null
        configuredWidth = 0
        configuredHeight = 0
        configuredSurface = null
        configuredHeadless = false
        loggedNullOutputImage = false
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    /**
     * Listens on UDP [discoveryPort] and actively probes both `255.255.255.255` and every local
     * Wi-Fi/LAN directed subnet broadcast (e.g. `192.168.1.255` on Starlink 5 GHz routers).
     */
    private fun discoverOnce(discoveryPort: Int, timeoutMs: Long): Pair<String, Int>? {
        val port = discoveryPort.coerceIn(1, 65535)
        val wifiMgr = runCatching {
            appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        }.getOrNull()
        val multicastLock = runCatching {
            wifiMgr?.createMulticastLock("OpenRadarCommaArDiscovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        var socket: DatagramSocket? = null
        try {
            socket = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(java.net.InetSocketAddress(port))
                }
            }.getOrElse {
                // Fallback to ephemeral port if another app bound 8092 (probe replies still arrive!)
                DatagramSocket().apply {
                    reuseAddress = true
                    broadcast = true
                }
            }
            socket.soTimeout = 1_200

            val probeBytes = DISCOVERY_PROBE_TOKEN.toByteArray(Charsets.US_ASCII)
            val targets = resolveBroadcastAddresses()
            val deadlineMs = SystemClock.elapsedRealtime() + timeoutMs
            var nextProbeMs = 0L
            val rxBuf = ByteArray(2048)

            while (running && SystemClock.elapsedRealtime() < deadlineMs) {
                val now = SystemClock.elapsedRealtime()
                if (now >= nextProbeMs) {
                    nextProbeMs = now + 1_600L
                    for (addr in targets) {
                        runCatching {
                            socket.send(DatagramPacket(probeBytes, probeBytes.size, addr, port))
                        }
                    }
                }

                try {
                    val packet = DatagramPacket(rxBuf, rxBuf.size)
                    socket.receive(packet)
                    val raw = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                    if (!raw.startsWith("{")) continue
                    val beacon = CommaArCodec.parseBeacon(raw).getOrNull() ?: continue
                    if (beacon.proto != PROTO_VERSION) continue

                    val senderHost = packet.address?.hostAddress?.takeIf { it.isNotBlank() } ?: continue
                    val wsPort = beacon.wsPort.takeIf { it in 1..65535 } ?: currentSettings.wsPort
                    val hasRichCaps = beacon.capabilities.atlas4k || beacon.capabilities.hq4mp || beacon.capabilities.multiStream
                    if (hasRichCaps) {
                        serverCapabilities = beacon.capabilities
                    }
                    _state.update {
                        it.copy(
                            host = senderHost,
                            dongleId = beacon.dongleId.ifBlank { it.dongleId },
                            carFingerprint = beacon.carFingerprint.ifBlank { it.carFingerprint },
                            capabilities = if (hasRichCaps) {
                                beacon.capabilities
                            } else {
                                it.capabilities
                            },
                        )
                    }
                    return senderHost to wsPort
                } catch (_: SocketTimeoutException) {
                    // Retry probe until deadline
                }
            }
            return null
        } catch (err: Exception) {
            Log.d(TAG, "UDP discovery pass ended: ${err.message}")
            return null
        } finally {
            runCatching { socket?.close() }
            runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
        }
    }

    private fun resolveBroadcastAddresses(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val bcast = ifaceAddr.broadcast
                    if (bcast is Inet4Address) {
                        out.add(bcast)
                    }
                }
            }
        }
        runCatching { out.add(InetAddress.getByName("255.255.255.255")) }
        return out.toList()
    }

    companion object {
        private const val TAG = "CommaArClient"
        private const val PROTO_VERSION = "comma_ar_v1"
        private const val DISCOVERY_PROBE_TOKEN = "OPENRADAR_AR_DISCOVER"
        private const val TELEMETRY_RING_CAPACITY = 32
        private const val INPUT_DEQUEUE_TIMEOUT_US = 8_000L
        private const val MIN_ATLAS_INPUT_BUFFER_BYTES = 6 * 1024 * 1024 // >= 6 MiB per Comma AR Link v1 4K Atlas contract
        private const val VISION_SAMPLE_SIZE = 320
        private const val VISION_MIN_INTERVAL_MS = 200L // 5 FPS thermal-safe NPU budget
        private const val STROBE_SAMPLE_W = 160
        private const val STROBE_SAMPLE_H = 90
        private const val STROBE_MIN_INTERVAL_MS = 100L // ~10 FPS dedicated emergency strobe pass (<0.4 ms)
        private const val SIGN_OCR_MIN_INTERVAL_MS = 320L // ~3.1 Hz native-res highway sign OCR (daylight)
        private const val SIGN_PROBE_MIN_INTERVAL_MS = 150L // ~6.6 Hz lightweight passing-sign burst probe (<0.4 ms)
        private const val NIGHT_BLIND_OCR_INTERVAL_MS = 2_500L // Light night fallback when no sign burst is active
        private const val SIGN_OCR_MAX_W = 1408
        private const val SIGN_OCR_MAX_H = 768
    }
}

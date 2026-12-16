package com.openradar.app.ar

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.openradar.core.engine.ar.ArViewport
import com.openradar.core.engine.ar.CommaArSettings
import com.openradar.core.engine.ar.EfficientDetRawDecoder
import com.openradar.core.engine.ar.EmergencyStrobeDetector
import com.openradar.core.engine.ar.NightTaillightDetector
import com.openradar.core.engine.ar.ParsedSpeedSign
import com.openradar.core.engine.ar.PassingSignBurstDetector
import com.openradar.core.engine.ar.PassingSignBurstTracker
import com.openradar.core.engine.ar.RawEntityObservation
import com.openradar.core.engine.ar.SignBurstConsensusVoter
import com.openradar.core.engine.ar.SignBurstEnhancer
import com.openradar.core.engine.ar.SignBurstJob
import com.openradar.core.engine.ar.SignEnhancementBracket
import com.openradar.core.engine.ar.SignOcrToneMapper
import com.openradar.core.engine.ar.SpeedLimitSignOcrParser
import com.openradar.core.engine.ar.SpeedSignTemporalFilter
import com.openradar.core.engine.ar.TboxThermalState
import com.openradar.core.engine.ar.TboxVisionSnapshot
import com.openradar.core.engine.ar.ThermalThrottleTier
import com.openradar.core.engine.ar.TrackedEntityKind
import com.openradar.core.engine.ar.TrafficLightColorClassifier
import com.openradar.core.engine.ar.TrafficLightState
import com.openradar.core.engine.ar.TrafficLightTemporalFilter
import com.openradar.core.engine.ar.VehicleBoxConsolidator
import com.openradar.core.engine.ar.VisionDetectionBox
import com.openradar.core.engine.ar.VisionNightEnhancer
import com.openradar.core.engine.ar.VisionRoi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Tbox NPU Vision Co-Processor running quantized EfficientDet-Lite0 INT8 on Qualcomm Hexagon HTA
 * via Android NNAPI (with automatic XNNPACK CPU fallback), fused with:
 * - HSV + lamp-position traffic-light state classification (RED / YELLOW / GREEN + Green-Light Go),
 * - Multi-frame chromatic strobe detection (Emergency Police/EMS lightbars & Work-Zone cones/amber),
 * - Throttled offline ML Kit OCR for dynamic/construction Speed Limit signs.
 *
 * Strictly drop-if-busy on a single low-priority background thread at <= 5 FPS so CarPlay video
 * encoding and 60 FPS map rendering stay thermally & CPU isolated.
 */
class TboxVisionEngine(
    private val appContext: Context,
    private val onSnapshotUpdated: ((TboxVisionSnapshot) -> Unit)? = null,
    private val onEntityObservations: ((List<RawEntityObservation>, ArViewport?, VisionRoi, Long) -> Unit)? = null,
    private val thermalStateProvider: () -> TboxThermalState = { TboxThermalState() },
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TboxVisionNpu").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    // Dedicated low-priority background worker for 2–6 s multi-bracket post-processing of passing-sign
    // burst snapshots (zero contention with 60 FPS UI, 10 FPS strobe, or NPU vehicle tracking).
    private val signBurstExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SignBurstPostProc").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

    private val busy = AtomicBoolean(false)
    private val ocrBusy = AtomicBoolean(false)
    private val signProbeBusy = AtomicBoolean(false)
    private val signBurstDraining = AtomicBoolean(false)

    private val _snapshot = MutableStateFlow(TboxVisionSnapshot())
    val snapshot: StateFlow<TboxVisionSnapshot> = _snapshot.asStateFlow()

    @Volatile private var closed = false
    @Volatile private var activeDelegateName = "INIT"
    @Volatile private var lastOcrStartMs = 0L
    @Volatile private var lastSignProbeMs = 0L
    @Volatile private var lastNightBlindOcrMs = 0L
    @Volatile private var lastHighResOcrSubmitMs = 0L
    @Volatile private var totalOcrRuns = 0L
    @Volatile private var totalSignProbes = 0L
    @Volatile private var totalBurstJobsDone = 0L
    @Volatile private var lastNonR21BurstMs = 0L
    @Volatile private var lastConfirmedSignLogMph = 0
    @Volatile private var lastSignToneLogMs = 0L
    @Volatile private var lastRawOcrLogMs = 0L

    private val arSignBurstTracker = PassingSignBurstTracker()
    private val signBurstLock = Any()
    private val signBurstQueue = ArrayDeque<SignBurstJob>(2)

    // Interpreter & delegates (ONLY touched on executor!)
    private var initialized = false
    private var nnApiFailed = false
    private var nnApiParityVerified = false
    private var nnApiParityChecksDone = 0
    private var nnApiZeroOutputStreak = 0
    private var nnApiLowCeilingStreak = 0
    private var cachedModelBuf: MappedByteBuffer? = null
    private var interpreter: Interpreter? = null
    private var nnApiDelegate: NnApiDelegate? = null
    private var textRecognizer: TextRecognizer? = null
    private var inputWidth = MODEL_INPUT_SIZE
    private var inputHeight = MODEL_INPUT_SIZE
    private var inputIsUint8 = true

    // Dynamic output schema (supports MediaPipe 2-tensor raw SSD outputs AND 4-tensor postprocessed exports)
    private var useRawSsdOutputs = false
    private var idxRawScores = 0
    private var idxRawBoxes = 1
    private var rawNumAnchors = EfficientDetRawDecoder.LITE0_NUM_ANCHORS
    private var rawNumClasses = EfficientDetRawDecoder.LITE0_NUM_CLASSES
    private var rawAnchors: FloatArray = FloatArray(0)
    private var rawScoresBuf: ByteBuffer? = null
    private var rawBoxesBuf: ByteBuffer? = null
    private var rawScoresArray: FloatArray = FloatArray(0)
    private var rawBoxesArray: FloatArray = FloatArray(0)

    private var idxLocations = 0
    private var idxClasses = 1
    private var idxScores = 2
    private var idxCount = 3
    private var maxDetections = 25

    // Pre-allocated inference buffers (ONLY touched on executor!)
    private var inputBuffer: ByteBuffer? = null
    private var outLocations: Array<Array<FloatArray>> = Array(1) { Array(25) { FloatArray(4) } }
    private var outClasses: Array<FloatArray> = Array(1) { FloatArray(25) }
    private var outScores: Array<FloatArray> = Array(1) { FloatArray(25) }
    private var outCount: FloatArray = FloatArray(1)
    private var lastDiagLogMs: Long = 0L
    private var totalInferredFrames: Long = 0L
    private var windowZoomFrames: Int = 0
    private var windowZoomEntities: Int = 0
    private var windowTaillightPairs: Int = 0

    // Temporal filters
    private val trafficLightFilter = TrafficLightTemporalFilter()
    private val strobeLock = Any()
    private val strobeDetector = EmergencyStrobeDetector()
    @Volatile private var latestStrobeResult = EmergencyStrobeDetector.Result(false, 0f, null, false, 0f, null)
    @Volatile private var latestStrobeAtMs: Long = 0L
    @Volatile private var strobeFramesInWindow: Int = 0
    @Volatile private var windowPeakBlue: Float = 0f
    @Volatile private var windowPeakRed: Float = 0f
    @Volatile private var lastLoggedEmergencyActive: Boolean = false
    private val speedSignFilter = SpeedSignTemporalFilter()

    // FPS tracking
    private var fpsWindowStartMs = 0L
    private var fpsCount = 0
    private var currentFps = 0f

    // Latest async OCR parse result (safe cross-thread handoff)
    @Volatile private var latestRawOcrBlocks: List<String>? = null
    @Volatile private var latestRawOcrAtMs: Long = 0L

    fun reset() {
        executor.execute {
            trafficLightFilter.reset()
            synchronized(strobeLock) {
                strobeDetector.reset()
                latestStrobeResult = EmergencyStrobeDetector.Result(false, 0f, null, false, 0f, null)
                latestStrobeAtMs = 0L
                strobeFramesInWindow = 0
                windowPeakBlue = 0f
                windowPeakRed = 0f
                lastLoggedEmergencyActive = false
            }
            speedSignFilter.reset()
            arSignBurstTracker.reset()
            synchronized(signBurstLock) { signBurstQueue.clear() }
            latestRawOcrBlocks = null
            fpsWindowStartMs = 0L
            fpsCount = 0
            currentFps = 0f
            val idle = TboxVisionSnapshot(delegate = if (interpreter != null) activeDelegateName else "IDLE")
            _snapshot.value = idle
            onSnapshotUpdated?.invoke(idle)
        }
    }

    /**
     * Lightweight ~10 FPS dedicated emergency strobe & work-zone pass (<0.5 ms on 160x90 full frame).
     * Runs independently of EfficientDet's 76 ms CPU cadence and HORIZON_ZOOM alternation so 2–4 Hz
     * police blue/red/white LED lightbars never suffer temporal aliasing or 2-second highway lag.
     */
    fun submitStrobeArgb(
        argb: IntArray,
        width: Int,
        height: Int,
        settings: CommaArSettings,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (closed || !settings.enabled || !settings.tboxVisionEnabled || !settings.visionEmergencyLightsEnabled) return
        if (width < 32 || height < 32 || argb.size < width * height) return

        val res = synchronized(strobeLock) {
            val r = strobeDetector.analyzeArgb(argb, width, height, nowMs)
            latestStrobeResult = r
            latestStrobeAtMs = nowMs
            strobeFramesInWindow++
            if (r.peakBlue > windowPeakBlue) windowPeakBlue = r.peakBlue
            if (r.peakRed > windowPeakRed) windowPeakRed = r.peakRed
            if (r.emergencyVehicle && !lastLoggedEmergencyActive) {
                Log.i(
                    TAG,
                    "EMERGENCY STROBE DETECTED: mode=${r.emergencyMode} conf=${"%.2f".format(r.emergencyConf)} " +
                        "score=${"%.3f".format(r.bestEmergencyScore)} peakB=${"%.3f".format(r.peakBlue)} " +
                        "peakR=${"%.3f".format(r.peakRed)} cell=(${r.emergencyCellX},${r.emergencyCellY}) res=${width}x${height}",
                )
            }
            lastLoggedEmergencyActive = r.emergencyVehicle
            r
        }

        val prev = _snapshot.value
        val emergChanged = res.emergencyVehicle != prev.emergencyVehicle
        val wzChanged = res.workZone && !prev.workZone
        if (emergChanged || wzChanged || res.emergencyVehicle) {
            val filteredBoxes = prev.boxes.filterNot { it.cls == "emergency" || it.cls == "work_zone" }.toMutableList()
            res.emergencyBox?.let { filteredBoxes.add(0, it) }
            res.workZoneBox?.let { filteredBoxes.add(it) }
            val updated = prev.copy(
                emergencyVehicle = res.emergencyVehicle,
                emergencyConf = res.emergencyConf,
                workZone = res.workZone || prev.signWorkZone,
                workZoneConf = max(res.workZoneConf, if (prev.signWorkZone) prev.signConf else 0f),
                boxes = filteredBoxes.take(8),
                updatedAtMs = nowMs,
            )
            _snapshot.value = updated
            if (emergChanged || wzChanged) {
                onSnapshotUpdated?.invoke(updated)
            }
        }
    }

    /**
     * Submits a dedicated 160x90 TextureView bitmap (~10 FPS in AR mode) to the uniform-resolution
     * emergency strobe pipeline so AR mode matches headless Map mode with zero mixed-resolution aliasing.
     */
    fun submitStrobeBitmap(
        bitmap: Bitmap,
        settings: CommaArSettings,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (closed || !settings.enabled || !settings.tboxVisionEnabled || !settings.visionEmergencyLightsEnabled) return
        if (bitmap.isRecycled || bitmap.width < 32 || bitmap.height < 32) return
        val scaled = if (bitmap.width == STROBE_W && bitmap.height == STROBE_H) {
            bitmap
        } else {
            runCatching { Bitmap.createScaledBitmap(bitmap, STROBE_W, STROBE_H, true) }.getOrNull() ?: return
        }
        val pixels = IntArray(STROBE_W * STROBE_H)
        val ok = runCatching {
            scaled.getPixels(pixels, 0, STROBE_W, 0, 0, STROBE_W, STROBE_H)
            true
        }.getOrDefault(false)
        if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        if (!ok) return
        executor.execute {
            submitStrobeArgb(pixels, STROBE_W, STROBE_H, settings, nowMs)
        }
    }

    /**
     * Submits a 320x320 ARGB frame (from headless MediaCodec ImageReader or TextureView) for NPU inference.
     * Drops immediately if the previous frame is still running (zero queue lag).
     */
    fun submitArgbFrame(
        argb: IntArray,
        width: Int,
        height: Int,
        vEgoMps: Double,
        settings: CommaArSettings,
        roi: VisionRoi = VisionRoi.FULL,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (closed || !settings.enabled || !settings.tboxVisionEnabled) return
        if (width < 32 || height < 32 || argb.size < width * height) return
        if (!busy.compareAndSet(false, true)) return

        // Copy lightweight ARGB array so caller can reuse its scratch buffer immediately
        val frameCopy = argb.copyOf(width * height)
        executor.execute {
            try {
                processFrameLocked(frameCopy, width, height, vEgoMps, settings, null, roi, nowMs)
            } catch (t: Throwable) {
                Log.w(TAG, "Vision inference frame error: ${t.message}")
            } finally {
                busy.set(false)
            }
        }
    }

    fun submitBitmapFrame(
        bitmap: Bitmap,
        vEgoMps: Double,
        settings: CommaArSettings,
        sourceViewport: ArViewport? = null,
        roi: VisionRoi = VisionRoi.FULL,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (closed || !settings.enabled || !settings.tboxVisionEnabled) return
        if (bitmap.isRecycled || bitmap.width < 32 || bitmap.height < 32) return
        if (!busy.compareAndSet(false, true)) return

        val pixels: IntArray
        val w: Int
        val h: Int
        val effectiveRoi: VisionRoi
        if (roi.isFullFrame) {
            val scaled = if (bitmap.width == MODEL_INPUT_SIZE && bitmap.height == MODEL_INPUT_SIZE) {
                bitmap
            } else {
                runCatching { Bitmap.createScaledBitmap(bitmap, MODEL_INPUT_SIZE, MODEL_INPUT_SIZE, false) }.getOrNull()
            }
            if (scaled == null) {
                busy.set(false)
                return
            }
            w = scaled.width
            h = scaled.height
            pixels = IntArray(w * h)
            scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            if (scaled !== bitmap) scaled.recycle()
            effectiveRoi = VisionRoi.FULL
        } else {
            // Horizon-band zoom crop extracted directly from higher-res TextureView bitmap with exact sub-pixel ROI mapping
            val bw = bitmap.width
            val bh = bitmap.height
            val rx0 = (bw * roi.x0).toInt().coerceIn(0, bw - 16)
            val ry0 = (bh * roi.y0).toInt().coerceIn(0, bh - 16)
            val rw = (bw * roi.width).toInt().coerceIn(16, bw - rx0)
            val rh = (bh * roi.height).toInt().coerceIn(16, bh - ry0)
            pixels = IntArray(rw * rh)
            val ok = runCatching {
                bitmap.getPixels(pixels, 0, rw, rx0, ry0, rw, rh)
                true
            }.getOrDefault(false)
            if (!ok) {
                busy.set(false)
                return
            }
            w = rw
            h = rh
            effectiveRoi = VisionRoi(
                x0 = rx0.toFloat() / bw.toFloat(),
                y0 = ry0.toFloat() / bh.toFloat(),
                width = rw.toFloat() / bw.toFloat(),
                height = rh.toFloat() / bh.toFloat(),
            )
        }

        executor.execute {
            try {
                processFrameLocked(pixels, w, h, vEgoMps, settings, sourceViewport, effectiveRoi, nowMs)
            } catch (t: Throwable) {
                Log.w(TAG, "Vision bitmap inference error: ${t.message}")
            } finally {
                busy.set(false)
            }
        }
    }

    /**
     * Submits a native-resolution high-contrast sign ROI (`~768x410` from the decoded 1344x760 HEVC
     * frame) directly to offline ML Kit Latin OCR at thermally governed cadence (4.2x sharper than 320x320 NPU).
     */
    fun submitSignOcrArgb(
        argb: IntArray,
        width: Int,
        height: Int,
        vEgoMps: Double,
        settings: CommaArSettings,
        brightCrop: SignOcrToneMapper.BrightSignCrop? = null,
        sourceTag: String = "hevc_full",
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (closed || !settings.enabled || !settings.tboxVisionEnabled || !settings.visionSpeedSignOcrEnabled) return
        val thermal = thermalStateProvider()
        if (!thermal.signOcrAllowed) return
        if (vEgoMps < MIN_OCR_SPEED_MPS || width < 32 || height < 32 || argb.size < width * height) return
        if ((nowMs - lastOcrStartMs) < thermal.targetOcrIntervalMs.coerceAtLeast(OCR_INTERVAL_MS)) return
        val recognizer = textRecognizer ?: return
        if (!ocrBusy.compareAndSet(false, true)) return
        lastOcrStartMs = nowMs
        lastHighResOcrSubmitMs = nowMs
        totalOcrRuns++

        val roiCopy = argb.copyOf(width * height)
        executor.execute {
            val bmp = buildSignOcrBitmap(roiCopy, width, height, brightCrop)
            if (bmp == null) {
                ocrBusy.set(false)
                return@execute
            }
            val srcTag = if (brightCrop != null) "${sourceTag}_2x" else sourceTag
            runSignRecognizer(recognizer, bmp, nowMs, srcTag)
        }
    }

    /**
     * Enqueues a finalized passing-sign burst (top-3 sharpest raw crops from native 1344x760 video)
     * for asynchronous 2–6 s multi-exposure + unsharp-masked OCR post-processing on [signBurstExecutor].
     */
    fun submitSignBurstJob(
        job: SignBurstJob,
        settings: CommaArSettings,
    ) {
        if (closed || !settings.enabled || !settings.tboxVisionEnabled || !settings.visionSpeedSignOcrEnabled) return
        val thermal = thermalStateProvider()
        if (!thermal.signOcrAllowed || job.frames.isEmpty()) return
        val r21Count = job.frames.count { it.isWhiteR21Plate }
        val nowElapsed = SystemClock.elapsedRealtime()
        // Under WARM/THROTTLED thermal tiers, throttle uncertified non-R2-1 bursts (storefront neon /
        // non-white roadside signs) so they never flood CPU or evict genuine white speed-limit plates!
        if (r21Count == 0) {
            val nonR21CooldownMs = when (thermal.tier) {
                ThermalThrottleTier.NOMINAL -> 800L
                ThermalThrottleTier.WARM -> 1_800L
                ThermalThrottleTier.THROTTLED, ThermalThrottleTier.CRITICAL -> 3_500L
            }
            if ((nowElapsed - lastNonR21BurstMs) < nonR21CooldownMs) return
            lastNonR21BurstMs = nowElapsed
        }
        synchronized(signBurstLock) {
            // Never let a non-R2-1 job evict a pending certified White R2-1 speed limit job!
            if (r21Count == 0 && signBurstQueue.any { q -> q.frames.any { it.isWhiteR21Plate } }) {
                return
            }
            while (signBurstQueue.size >= MAX_PENDING_BURST_JOBS) {
                val dropIdx = signBurstQueue.indexOfFirst { q -> q.frames.none { it.isWhiteR21Plate } }
                if (dropIdx >= 0) {
                    signBurstQueue.removeAt(dropIdx)
                } else {
                    signBurstQueue.removeFirst()
                }
            }
            signBurstQueue.addLast(job)
        }
        val frameSummary = job.frames.joinToString(",") { f ->
            "${f.signRelW}x${f.signRelH}@${(f.signCenterXNorm * 100).toInt()}%:${f.peakLuma}"
        }
        Log.i(
            "SignBurst",
            "Queued job #${job.jobId}: side=${job.side} frames=${job.frames.size} r21=$r21Count/${job.frames.size} " +
                "peakArea=${job.peakAreaPx}px peakLuma=${job.peakLuma} signs=[$frameSummary]",
        )
        if (signBurstDraining.compareAndSet(false, true)) {
            signBurstExecutor.execute { drainSignBurstQueue() }
        }
    }

    private fun drainSignBurstQueue() {
        try {
            while (!closed) {
                val job = synchronized(signBurstLock) {
                    if (signBurstQueue.isEmpty()) null else signBurstQueue.removeFirst()
                } ?: break
                val recognizer = textRecognizer ?: continue
                if (!thermalStateProvider().signOcrAllowed) continue
                processSignBurstJob(job, recognizer)
            }
        } catch (t: Throwable) {
            Log.w("SignBurst", "Burst post-processor error: ${t.message}")
        } finally {
            signBurstDraining.set(false)
            val hasMore = synchronized(signBurstLock) { signBurstQueue.isNotEmpty() }
            if (hasMore && !closed && signBurstDraining.compareAndSet(false, true)) {
                signBurstExecutor.execute { drainSignBurstQueue() }
            }
        }
    }

    private fun processSignBurstJob(job: SignBurstJob, recognizer: TextRecognizer) {
        val t0 = SystemClock.elapsedRealtime()
        val fullNightBrackets = listOf(
            SignEnhancementBracket.LOCAL_ADAPTIVE_SHARP,
            SignEnhancementBracket.GLARE_MID_SHARP,
            SignEnhancementBracket.GLARE_HIGH_SHARP,
            SignEnhancementBracket.SHADOW_LIFT_SHARP,
        )
        val daylightBrackets = listOf(
            SignEnhancementBracket.LOCAL_ADAPTIVE_SHARP,
            SignEnhancementBracket.LOCAL_ADAPTIVE_CLEAN,
        )
        val fastBrackets = listOf(
            SignEnhancementBracket.LOCAL_ADAPTIVE_SHARP,
            SignEnhancementBracket.GLARE_MID_SHARP,
        )
        val hasAnyR21 = job.frames.any { it.isWhiteR21Plate }
        val totalPlanned = job.frames.sumOf {
            when {
                it.isDaylight -> daylightBrackets.size
                it.isWhiteR21Plate -> fullNightBrackets.size
                else -> fastBrackets.size
            }
        }
        val voter = SignBurstConsensusVoter()
        var earlyConfirmed: ParsedSpeedSign? = null
        var passIndex = 0

        outer@ for (fIdx in job.frames.indices) {
            val frame = job.frames[fIdx]
            val frameBrackets = when {
                frame.isDaylight -> daylightBrackets
                frame.isWhiteR21Plate -> fullNightBrackets
                else -> fastBrackets
            }
            var frameSawDigit = false
            for (bracket in frameBrackets) {
                if (closed || !thermalStateProvider().signOcrAllowed) break@outer
                passIndex++
                // Render a tight, crisp crop around the detected sign (+35% margin so borders stay intact)
                // and upscale strictly aspect-ratio-preserving into ML Kit's sweet-spot glyph height (~28-48 px)!
                val tight = SignBurstEnhancer.renderTightBracket(frame, bracket)
                if (tight.argb.isEmpty() || tight.width < 8 || tight.height < 8) continue
                var cropBmp: Bitmap? = null
                var upBmp: Bitmap? = null
                try {
                    cropBmp = Bitmap.createBitmap(tight.argb, tight.width, tight.height, Bitmap.Config.ARGB_8888)
                    val maxDim = max(tight.width, tight.height).coerceAtLeast(1).toFloat()
                    val scale = (400f / maxDim).coerceIn(1.0f, 3.2f)
                    val targetW = (tight.width * scale).toInt().coerceIn(48, 512)
                    val targetH = (tight.height * scale).toInt().coerceIn(48, 512)
                    upBmp = if (targetW == tight.width && targetH == tight.height) {
                        cropBmp
                    } else {
                        Bitmap.createScaledBitmap(cropBmp, targetW, targetH, true)
                    }
                    if (fIdx == 0 && bracket == SignEnhancementBracket.LOCAL_ADAPTIVE_SHARP) {
                        saveDebugSignCrop(upBmp, job.jobId, frame.isWhiteR21Plate)
                    }
                    val textResult = Tasks.await(
                        recognizer.process(InputImage.fromBitmap(upBmp, 0)),
                        2_000L,
                        TimeUnit.MILLISECONDS,
                    )
                    totalOcrRuns++
                    val blocks = textResult.textBlocks.mapNotNull { it.text?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    if (blocks.isNotEmpty()) {
                        if (blocks.any { b -> b.any { ch -> ch.isDigit() } }) {
                            frameSawDigit = true
                        }
                        Log.i(
                            "SignBurst",
                            "Job #${job.jobId} pass $passIndex/$totalPlanned [f$fIdx ${bracket.label} r21=${frame.isWhiteR21Plate}] blocks=${blocks.take(4)}",
                        )
                    }
                    val consensus = voter.recordPass(fIdx, blocks, frame.isWhiteR21Plate)
                    if (consensus != null) {
                        earlyConfirmed = consensus
                        break@outer
                    }
                    // Immediately stop burning CPU on business neon signs ("WAFFLE", "SUBWAY", etc.)
                    if (!hasAnyR21 && voter.hasDisqualifierOrNonSpeedWord && !voter.hasAnySpeedCandidateVote) {
                        break@outer
                    }
                } catch (t: Throwable) {
                    Log.w("SignBurst", "Job #${job.jobId} pass $passIndex error: ${t.message}")
                } finally {
                    if (upBmp != null && upBmp !== cropBmp && !upBmp.isRecycled) upBmp.recycle()
                    if (cropBmp != null && !cropBmp.isRecycled) cropBmp.recycle()
                }

                // Gentle thermal-aware yield between passes so post-processing glides smoothly
                val paceMs = when (thermalStateProvider().tier) {
                    ThermalThrottleTier.NOMINAL -> 45L
                    ThermalThrottleTier.WARM -> 90L
                    ThermalThrottleTier.THROTTLED -> 150L
                    ThermalThrottleTier.CRITICAL -> 250L
                }
                try {
                    Thread.sleep(paceMs)
                } catch (_: InterruptedException) {
                    break@outer
                }
            }
            // Fast-abort blank streetlight / non-R2-1 blobs after Frame 0 produces zero digits!
            if (!hasAnyR21 && fIdx == 0 && !frameSawDigit && !voter.hasAnySpeedCandidateVote) {
                break@outer
            }
        }

        totalBurstJobsDone++
        val elapsedMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
        val decision = earlyConfirmed ?: voter.finalizeDecision()
        if (decision != null) {
            Log.i(
                "SignBurst",
                "Job #${job.jobId} CONFIRMED ${decision.speedMph} mph " +
                    "(wz=${decision.isWorkZone}, conf=${"%.2f".format(decision.confidence)}, " +
                    "passes=${voter.totalPassesRun}/$totalPlanned, elapsed=${elapsedMs}ms)",
            )
            publishParsedSpeedSign(decision, listOf("BURST#${job.jobId}"))
        } else {
            Log.i(
                "SignBurst",
                "Job #${job.jobId} finished (${voter.totalPassesRun}/$totalPlanned passes, ${elapsedMs}ms) -> no speed limit",
            )
        }
    }

    /** Saves a rolling 3-slot PNG debug ring (plus dedicated latest White R2-1 crop) in app cache. */
    private fun saveDebugSignCrop(bmp: Bitmap, jobId: Long, isR21: Boolean) {
        runCatching {
            val baseDir = appContext.externalCacheDir ?: appContext.cacheDir
            val dir = java.io.File(baseDir, "sign_debug")
            if (!dir.exists()) dir.mkdirs()
            val slot = (jobId % 3L).toInt()
            val file = java.io.File(dir, "sign_last_$slot.png")
            java.io.FileOutputStream(file).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (isR21) {
                val r21File = java.io.File(dir, "sign_r21_last.png")
                java.io.FileOutputStream(r21File).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            }
        }
    }

    private fun publishParsedSpeedSign(parsed: ParsedSpeedSign, rawBlocks: List<String>) {
        executor.execute {
            val now = System.currentTimeMillis()
            val confirmed = speedSignFilter.update(parsed, now)
            if (confirmed != null) {
                if (confirmed.speedMph != lastConfirmedSignLogMph) {
                    lastConfirmedSignLogMph = confirmed.speedMph
                    Log.i(
                        TAG,
                        "Speed sign OCR confirmed: ${confirmed.speedMph} mph " +
                            "(wz=${confirmed.isWorkZone}, conf=${"%.2f".format(confirmed.confidence)}, raw=${rawBlocks.take(3)})",
                    )
                }
                val prev = _snapshot.value
                val updated = prev.copy(
                    signSpeedLimitMph = confirmed.speedMph,
                    signWorkZone = confirmed.isWorkZone,
                    signConf = confirmed.confidence,
                    signConfirmedAtMs = confirmed.confirmedAtMs,
                    workZone = prev.workZone || confirmed.isWorkZone,
                    workZoneConf = max(prev.workZoneConf, if (confirmed.isWorkZone) confirmed.confidence else 0f),
                    updatedAtMs = now,
                )
                _snapshot.value = updated
                onSnapshotUpdated?.invoke(updated)
            }
        }
    }

    /**
     * Submits a high-resolution camera bitmap (when the AR TextureView is open) for native sign ROI
     * burst probing (~5.5 FPS at night -> captures top-3 golden crops for async 2–6 s multi-bracket
     * post-processing while keeping blind night ML Kit idle ~85% of the time) + live daylight OCR.
     */
    fun submitSignOcrBitmap(
        bitmap: Bitmap,
        vEgoMps: Double,
        settings: CommaArSettings,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (closed || !settings.enabled || !settings.tboxVisionEnabled || !settings.visionSpeedSignOcrEnabled) return
        val thermal = thermalStateProvider()
        if (!thermal.signOcrAllowed) return
        if (vEgoMps < MIN_OCR_SPEED_MPS || bitmap.isRecycled || bitmap.width < 64 || bitmap.height < 64) return
        val probeIntervalMs = if (thermal.tier == ThermalThrottleTier.THROTTLED) 300L else SIGN_PROBE_INTERVAL_MS
        if ((nowMs - lastSignProbeMs) < probeIntervalMs) return
        val recognizer = textRecognizer ?: return
        if (!signProbeBusy.compareAndSet(false, true)) return
        lastSignProbeMs = nowMs
        lastHighResOcrSubmitMs = nowMs
        totalSignProbes++

        val w = bitmap.width
        val h = bitmap.height
        val slot = totalSignProbes.toInt()
        // Keep locked on right shoulder while a passing-sign burst is actively growing;
        // check left median in 2-frame pairs (slots 8,9 of every 10) so real median signs get >= 2 frames!
        val scanLeft = !arSignBurstTracker.isBurstActive && (slot % 10) >= 8
        val rx0 = (w * (if (scanLeft) 0.02f else 0.38f)).toInt().coerceIn(0, w - 16)
        val ry0 = (h * 0.10f).toInt().coerceIn(0, h - 16)
        val rw = (w * (if (scanLeft) 0.50f else 0.60f)).toInt().coerceIn(16, w - rx0)
        val rh = (h * 0.56f).toInt().coerceIn(16, h - ry0)
        val roiPixels = IntArray(rw * rh)
        val ok = runCatching {
            bitmap.getPixels(roiPixels, 0, rw, rx0, ry0, rw, rh)
            true
        }.getOrDefault(false)
        if (!ok) {
            signProbeBusy.set(false)
            return
        }
        executor.execute {
            try {
                val stats = SignOcrToneMapper.analyzeArgbLuma(roiPixels, rw, rh)
                val mode = SignOcrToneMapper.selectMode(stats, slot)

                if (stats.isNightScene) {
                    // 1. Ultra-fast passing-sign burst probe on RAW pixels (< 1 ms, zero ML Kit load!)
                    val candidate = PassingSignBurstDetector.extractCandidateFromArgb(
                        roiArgb = roiPixels,
                        width = rw,
                        height = rh,
                        stats = stats,
                        scanLeftSide = scanLeft,
                        nowMs = nowMs,
                    )
                    val burstJob = arSignBurstTracker.update(candidate, nowMs)
                    if (burstJob != null) {
                        submitSignBurstJob(burstJob, settings)
                    }

                    if (lastSignToneLogMs == 0L || (nowMs - lastSignToneLogMs) >= 15_000L) {
                        lastSignToneLogMs = nowMs
                        val burstTag = if (arSignBurstTracker.isBurstActive) "CAPTURING" else "idle(jobs=$totalBurstJobsDone)"
                        Log.i(
                            "SignOcrTone",
                            "mode=$mode mean=${stats.meanLuma} p95=${stats.p95Luma} max=${stats.maxLuma} " +
                                "roi=${rw}x${rh} burst=$burstTag side=${if (scanLeft) "L" else "R"} src=ar_bmp",
                        )
                    }

                    // 2. Skip blind live ML Kit OCR on dark empty night highway except a light 2.5 s safety-net scan
                    if (arSignBurstTracker.isBurstActive ||
                        (nowMs - lastNightBlindOcrMs) < NIGHT_BLIND_OCR_INTERVAL_MS
                    ) {
                        return@execute
                    }
                    if (!ocrBusy.compareAndSet(false, true)) return@execute
                    lastOcrStartMs = nowMs
                    lastNightBlindOcrMs = nowMs
                    totalOcrRuns++
                    val brightCrop = SignOcrToneMapper.findBrightSignCrop(roiPixels, rw, rh, stats, scanLeft)
                    SignOcrToneMapper.applyLutInPlace(roiPixels, rw, rh, mode)
                    val enhanced = buildSignOcrBitmap(roiPixels, rw, rh, brightCrop)
                    if (enhanced == null) {
                        ocrBusy.set(false)
                        return@execute
                    }
                    runSignRecognizer(recognizer, enhanced, nowMs, if (brightCrop != null) "ar_2x" else "ar_full")
                } else {
                    // Daylight: apply adaptive WDR/overcast contrast stretch + flush any trailing night burst
                    arSignBurstTracker.update(null, nowMs)?.let { submitSignBurstJob(it, settings) }
                    if ((nowMs - lastOcrStartMs) < thermal.targetOcrIntervalMs.coerceAtLeast(OCR_INTERVAL_MS)) {
                        return@execute
                    }
                    if (!ocrBusy.compareAndSet(false, true)) return@execute
                    lastOcrStartMs = nowMs
                    totalOcrRuns++
                    val adaptiveLut = IntArray(256)
                    SignOcrToneMapper.fillAdaptiveLut(mode, stats, adaptiveLut)
                    val totalPx = (rw * rh).coerceAtMost(roiPixels.size)
                    for (i in 0 until totalPx) {
                        val px = roiPixels[i]
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF
                        val luma = ((77 * r + 150 * g + 29 * b) ushr 8).coerceIn(0, 255)
                        roiPixels[i] = adaptiveLut[luma]
                    }
                    if (lastSignToneLogMs == 0L || (nowMs - lastSignToneLogMs) >= 15_000L) {
                        lastSignToneLogMs = nowMs
                        Log.i(
                            "SignOcrTone",
                            "mode=$mode mean=${stats.meanLuma} p95=${stats.p95Luma} max=${stats.maxLuma} " +
                                "roi=${rw}x${rh} crop=full side=${if (scanLeft) "L" else "R"} src=ar_bmp",
                        )
                    }
                    val enhanced = buildSignOcrBitmap(roiPixels, rw, rh, null)
                    if (enhanced == null) {
                        ocrBusy.set(false)
                        return@execute
                    }
                    runSignRecognizer(recognizer, enhanced, nowMs, "ar_day")
                }
            } finally {
                signProbeBusy.set(false)
            }
        }
    }

    private fun buildSignOcrBitmap(
        roiPixels: IntArray,
        rw: Int,
        rh: Int,
        brightCrop: SignOcrToneMapper.BrightSignCrop?,
    ): Bitmap? {
        if (brightCrop != null && brightCrop.width >= 32 && brightCrop.height >= 32) {
            val cw = brightCrop.width.coerceAtMost(rw - brightCrop.x0)
            val ch = brightCrop.height.coerceAtMost(rh - brightCrop.y0)
            if (cw >= 32 && ch >= 32) {
                val cropPixels = IntArray(cw * ch)
                for (row in 0 until ch) {
                    System.arraycopy(roiPixels, (brightCrop.y0 + row) * rw + brightCrop.x0, cropPixels, row * cw, cw)
                }
                val cropBmp = runCatching { Bitmap.createBitmap(cropPixels, cw, ch, Bitmap.Config.ARGB_8888) }.getOrNull()
                if (cropBmp != null) {
                    val upW = (cw * 2).coerceAtMost(640)
                    val upH = (ch * 2).coerceAtMost(480)
                    val upBmp = runCatching { Bitmap.createScaledBitmap(cropBmp, upW, upH, true) }.getOrNull()
                    if (upBmp != null) {
                        if (upBmp !== cropBmp && !cropBmp.isRecycled) cropBmp.recycle()
                        return upBmp
                    }
                    return cropBmp
                }
            }
        }
        return runCatching { Bitmap.createBitmap(roiPixels, rw, rh, Bitmap.Config.ARGB_8888) }.getOrNull()
    }

    private fun runSignRecognizer(
        recognizer: TextRecognizer,
        bmp: Bitmap,
        submittedAtMs: Long,
        sourceTag: String = "roi",
    ) {
        val img = InputImage.fromBitmap(bmp, 0)
        recognizer.process(img)
            .addOnSuccessListener { result ->
                val blocks = result.textBlocks.mapNotNull { it.text?.trim()?.takeIf { s -> s.isNotEmpty() } }
                latestRawOcrBlocks = blocks
                latestRawOcrAtMs = System.currentTimeMillis()
                if (blocks.isNotEmpty()) {
                    val parsed = SpeedLimitSignOcrParser.parse(blocks)
                    val nowLog = System.currentTimeMillis()
                    if (parsed != null || (nowLog - lastRawOcrLogMs) >= 3_000L) {
                        lastRawOcrLogMs = nowLog
                        Log.i(
                            "SignOcrRaw",
                            "src=$sourceTag parsed=${parsed?.speedMph ?: 0}" +
                                "(conf=${"%.2f".format(parsed?.confidence ?: 0f)}) blocks=${blocks.take(4)}",
                        )
                    }
                    if (parsed != null) {
                        publishParsedSpeedSign(parsed, blocks)
                    }
                }
            }
            .addOnCompleteListener {
                if (!bmp.isRecycled) bmp.recycle()
                ocrBusy.set(false)
            }
    }

    fun shutdown() {
        closed = true
        synchronized(signBurstLock) { signBurstQueue.clear() }
        signBurstExecutor.shutdownNow()
        executor.execute {
            runCatching { interpreter?.close() }
            runCatching { nnApiDelegate?.close() }
            runCatching { textRecognizer?.close() }
            interpreter = null
            nnApiDelegate = null
            textRecognizer = null
        }
        executor.shutdown()
    }

    private fun ensureInitializedLocked() {
        if (initialized) return
        initialized = true
        val modelBuf = cachedModelBuf ?: loadModelAsset(MODEL_ASSET_PATH)?.also { cachedModelBuf = it }
        if (modelBuf == null) {
            activeDelegateName = "NO_MODEL"
            Log.e(TAG, "Missing asset $MODEL_ASSET_PATH")
            return
        }

        // 1. Try Qualcomm Hexagon HTA / Android NNAPI delegate first (dedicated low-power INT8 NPU)
        var interp: Interpreter? = null
        if (!nnApiFailed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val nnOpts = NnApiDelegate.Options().apply {
                    setExecutionPreference(NnApiDelegate.Options.EXECUTION_PREFERENCE_SUSTAINED_SPEED)
                    setAllowFp16(false)
                    setUseNnapiCpu(false)
                }
                val delegate = NnApiDelegate(nnOpts)
                val opts = Interpreter.Options().apply {
                    addDelegate(delegate)
                    setNumThreads(2)
                }
                interp = Interpreter(modelBuf, opts)
                nnApiDelegate = delegate
                activeDelegateName = "NNAPI_NPU"
                nnApiParityVerified = false
                nnApiParityChecksDone = 0
                nnApiZeroOutputStreak = 0
                nnApiLowCeilingStreak = 0
                Log.i(TAG, "EfficientDet-Lite0 initialized on Qualcomm NNAPI/Hexagon NPU (INT8 strict)")
            } catch (t: Throwable) {
                Log.w(TAG, "NNAPI delegate init failed (${t.message}); falling back to XNNPACK CPU")
                runCatching { nnApiDelegate?.close() }
                nnApiDelegate = null
                interp = null
            }
        }

        // 2. Clean XNNPACK 2-thread CPU fallback
        if (interp == null) {
            try {
                val opts = Interpreter.Options().apply {
                    setUseXNNPACK(true)
                    setNumThreads(2)
                }
                interp = Interpreter(modelBuf, opts)
                activeDelegateName = "XNNPACK_CPU"
                Log.i(TAG, "EfficientDet-Lite0 initialized on XNNPACK 2-thread CPU")
            } catch (t: Throwable) {
                activeDelegateName = "INIT_ERR"
                Log.e(TAG, "LiteRT interpreter failed to initialize: ${t.message}")
                return
            }
        }

        interpreter = interp
        inspectModelTensorsLocked(interp)
        textRecognizer = runCatching { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }.getOrNull()
    }

    private fun inspectModelTensorsLocked(interp: Interpreter) {
        val inTensor = interp.getInputTensor(0)
        val inShape = inTensor.shape()
        if (inShape.size >= 3) {
            inputHeight = inShape[1].coerceAtLeast(160)
            inputWidth = inShape[2].coerceAtLeast(160)
        }
        inputIsUint8 = inTensor.dataType() == DataType.UINT8
        val bytesPerElem = if (inputIsUint8) 1 else 4
        inputBuffer = ByteBuffer.allocateDirect(inputWidth * inputHeight * 3 * bytesPerElem)
            .order(ByteOrder.nativeOrder())

        // Inspect all output tensors: detect MediaPipe 2-tensor raw SSD ([1,19206,90] + [1,19206,4])
        // vs 4-tensor postprocessed DetectionPostProcess ([1,N,4], [1,N], [1,N], [1]).
        val outCountTotal = interp.outputTensorCount
        useRawSsdOutputs = false
        idxRawScores = -1
        idxRawBoxes = -1
        idxLocations = -1
        idxClasses = -1
        idxScores = -1
        idxCount = -1
        val twoDimIndices = mutableListOf<Int>()

        for (i in 0 until outCountTotal) {
            val t = interp.getOutputTensor(i)
            val s = t.shape()
            val n = t.name().lowercase()
            Log.i(TAG, "Output[$i] name=${t.name()} shape=${s.contentToString()} type=${t.dataType()}")
            if (outCountTotal == 2 && s.size == 3) {
                if (s[2] == 4) {
                    idxRawBoxes = i
                    rawNumAnchors = s[1]
                } else if (s[2] > 4) {
                    idxRawScores = i
                    rawNumAnchors = s[1]
                    rawNumClasses = s[2]
                }
            } else {
                when {
                    s.size == 3 && s[2] == 4 -> {
                        idxLocations = i
                        maxDetections = s[1].coerceIn(1, 100)
                    }
                    s.size == 1 && s[0] == 1 -> idxCount = i
                    s.size == 2 -> {
                        maxDetections = s[1].coerceIn(1, 100)
                        twoDimIndices += i
                        if (n.contains("score")) idxScores = i
                        else if (n.contains("cat") || n.contains("class")) idxClasses = i
                    }
                }
            }
        }

        if (outCountTotal == 2 && idxRawScores >= 0 && idxRawBoxes >= 0) {
            useRawSsdOutputs = true
            rawAnchors = EfficientDetRawDecoder.buildLite0Anchors()
            rawScoresBuf = ByteBuffer.allocateDirect(rawNumAnchors * rawNumClasses * 4).order(ByteOrder.nativeOrder())
            rawBoxesBuf = ByteBuffer.allocateDirect(rawNumAnchors * 4 * 4).order(ByteOrder.nativeOrder())
            rawScoresArray = FloatArray(rawNumAnchors * rawNumClasses)
            rawBoxesArray = FloatArray(rawNumAnchors * 4)
            Log.i(
                TAG,
                "Model tensors bound (MediaPipe Raw SSD): in=${inputWidth}x${inputHeight} uint8=$inputIsUint8 " +
                    "scoresIdx=$idxRawScores boxesIdx=$idxRawBoxes anchors=$rawNumAnchors classes=$rawNumClasses",
            )
            return
        }

        if (idxLocations < 0) idxLocations = 0
        if (idxCount < 0) idxCount = 3
        if (idxScores < 0 || idxClasses < 0) {
            if (twoDimIndices.size >= 2) {
                if (idxClasses < 0) idxClasses = twoDimIndices[0]
                if (idxScores < 0) idxScores = twoDimIndices.firstOrNull { it != idxClasses } ?: twoDimIndices[1]
            } else {
                idxClasses = 1
                idxScores = 2
            }
        }

        outLocations = Array(1) { Array(maxDetections) { FloatArray(4) } }
        outClasses = Array(1) { FloatArray(maxDetections) }
        outScores = Array(1) { FloatArray(maxDetections) }
        outCount = FloatArray(1)
        Log.i(
            TAG,
            "Model tensors bound (PostProcess): in=${inputWidth}x${inputHeight} uint8=$inputIsUint8 " +
                "loc=$idxLocations cls=$idxClasses score=$idxScores cnt=$idxCount max=$maxDetections",
        )
    }

    private fun processFrameLocked(
        argb: IntArray,
        width: Int,
        height: Int,
        vEgoMps: Double,
        settings: CommaArSettings,
        sourceViewport: ArViewport?,
        roi: VisionRoi,
        nowMs: Long,
    ) {
        ensureInitializedLocked()
        val t0 = SystemClock.elapsedRealtime()
        val thermal = thermalStateProvider()
        val isFullFrame = roi.isFullFrame
        val roadMeanLuma = VisionNightEnhancer.estimateRoadBandLuma(argb, width, height, roi)
        val nightLiftLut = VisionNightEnhancer.selectLutForLuma(roadMeanLuma)

        val boxes = mutableListOf<VisionDetectionBox>()
        val rawEntities = mutableListOf<RawEntityObservation>()
        var bestTlState = TrafficLightState.NONE
        var bestTlConf = 0f
        var stopSign = false
        var stopSignConf = 0f
        var roadHazard = false
        var hazardLabel = ""
        var hazardConf = 0f
        var nearbyVehicleCount = 0
        var closestVehicleArea = 0f
        var rawDecodedCount = 0
        var peakTargetScore = 0f
        var peakTargetClass = -1
        var peakAnyScore = 0f
        var taillightPairCount = 0
        val sourceAspectRatio = sourceViewport?.takeIf { it.isValid }?.let {
            it.widthPx / it.heightPx
        } ?: (1344f / 760f)
        var detectedVehiclesForDedup: List<EfficientDetRawDecoder.DecodedDetection> = emptyList()

        // 1. Run EfficientDet-Lite0 INT8 on Qualcomm Hexagon NNAPI / XNNPACK
        val interp = interpreter
        val inBuf = inputBuffer
        if (interp != null && inBuf != null &&
            (settings.visionTrafficLightsEnabled || settings.visionHazardsEnabled || settings.visionMultiEntityTrackingEnabled)
        ) {
            fillInputBuffer(argb, width, height, inBuf, nightLiftLut)
            try {
                var nonFiniteOutputs = 0
                var decodedList: List<EfficientDetRawDecoder.DecodedDetection> = if (useRawSsdOutputs) {
                    val sBuf = rawScoresBuf!!
                    val bBuf = rawBoxesBuf!!
                    sBuf.rewind()
                    bBuf.rewind()
                    val outputs = HashMap<Int, Any>(2).apply {
                        put(idxRawScores, sBuf)
                        put(idxRawBoxes, bBuf)
                    }
                    interp.runForMultipleInputsOutputs(arrayOf(inBuf), outputs)
                    sBuf.rewind()
                    bBuf.rewind()
                    sBuf.asFloatBuffer().get(rawScoresArray)
                    bBuf.asFloatBuffer().get(rawBoxesArray)
                    val stats = EfficientDetRawDecoder.decodeAndNmsWithStats(
                        scores = rawScoresArray,
                        boxes = rawBoxesArray,
                        anchors = rawAnchors,
                        numAnchors = rawNumAnchors,
                        numClasses = rawNumClasses,
                        targetClasses = TARGET_COCO_CLASSES,
                        scoreThreshold = MIN_DET_SCORE,
                        iouThreshold = 0.45f,
                        maxResults = 24,
                    )
                    peakTargetScore = stats.maxTargetScore
                    peakTargetClass = stats.maxTargetClassId
                    peakAnyScore = stats.maxAnyClassScore
                    nonFiniteOutputs = stats.nonFiniteCount
                    stats.detections
                } else {
                    val outputs = HashMap<Int, Any>(4).apply {
                        put(idxLocations, outLocations)
                        put(idxClasses, outClasses)
                        put(idxScores, outScores)
                        put(idxCount, outCount)
                    }
                    interp.runForMultipleInputsOutputs(arrayOf(inBuf), outputs)
                    var scoreArr = outScores[0]
                    var classArr = outClasses[0]
                    val count = outCount[0].toInt().coerceIn(0, maxDetections)
                    if (count > 0 && scoreArr[0] > 1.05f && classArr[0] in 0f..1.01f) {
                        val tmp = idxScores
                        idxScores = idxClasses
                        idxClasses = tmp
                        val tmpArr = scoreArr
                        scoreArr = classArr
                        classArr = tmpArr
                    }
                    buildList(count) {
                        for (i in 0 until count) {
                            val score = scoreArr[i]
                            if (!score.isFinite()) {
                                nonFiniteOutputs++
                                continue
                            }
                            if (score > peakAnyScore) peakAnyScore = score
                            if (score > peakTargetScore) {
                                peakTargetScore = score
                                peakTargetClass = classArr[i].toInt()
                            }
                            if (score < MIN_DET_SCORE) continue
                            val loc = outLocations[0][i]
                            val y1 = loc[0].coerceIn(0f, 1f)
                            val x1 = loc[1].coerceIn(0f, 1f)
                            val y2 = loc[2].coerceIn(0f, 1f)
                            val x2 = loc[3].coerceIn(0f, 1f)
                            if (x2 <= x1 + 0.01f || y2 <= y1 + 0.01f) continue
                            add(EfficientDetRawDecoder.DecodedDetection(classArr[i].toInt(), score, x1, y1, x2, y2))
                        }
                    }
                }
                rawDecodedCount = decodedList.size

                // Automatic NNAPI numeric parity & sanity guard:
                // Older Qualcomm Hexagon NNAPI drivers (e.g. qti-default 1.3-20.01:build_lito) can silently
                // collapse signed INT8 per-channel EfficientDet-Lite0 outputs to flat sigmoid bias (~0.04-0.08).
                // Cross-check NNAPI against bit-exact XNNPACK_CPU on the first illuminated frame (and re-check
                // once after 15 low-ceiling frames) and permanently fail over to XNNPACK_CPU if they diverge.
                if (activeDelegateName == "NNAPI_NPU" && useRawSsdOutputs) {
                    val meanLuma = estimateMeanLuma(argb)
                    if (meanLuma >= 18) {
                        if (peakAnyScore < 0.14f) {
                            nnApiLowCeilingStreak++
                        } else {
                            nnApiLowCeilingStreak = 0
                        }
                        val needParityCheck = (!nnApiParityVerified && nnApiParityChecksDone == 0) ||
                            (nnApiParityChecksDone < 2 && nnApiLowCeilingStreak >= NNAPI_LOW_CEILING_RECHECK_FRAMES)
                        if (needParityCheck) {
                            nnApiParityChecksDone++
                            val cpuOverride = runNnapiParityCheckLocked(
                                inBuf = inBuf,
                                nnapiScores = rawScoresArray,
                                nnapiPeakTarget = peakTargetScore,
                                nnapiPeakAny = peakAnyScore,
                                nnapiRawCount = rawDecodedCount,
                                nnapiNonFinite = nonFiniteOutputs,
                            )
                            if (cpuOverride != null) {
                                decodedList = cpuOverride.detections
                                rawDecodedCount = decodedList.size
                                peakTargetScore = cpuOverride.maxTargetScore
                                peakTargetClass = cpuOverride.maxTargetClassId
                                peakAnyScore = cpuOverride.maxAnyClassScore
                            } else {
                                nnApiParityVerified = true
                                nnApiLowCeilingStreak = 0
                            }
                        } else {
                            val suspiciousOutput = nonFiniteOutputs > 0 || peakAnyScore < 0.005f
                            if (suspiciousOutput) {
                                nnApiZeroOutputStreak++
                                if (nnApiZeroOutputStreak >= NNAPI_ZERO_FAILOVER_FRAMES) {
                                    Log.w(
                                        TAG,
                                        "NNAPI_NPU output sanity failed for $nnApiZeroOutputStreak frames " +
                                            "(peakAny=${"%.4f".format(peakAnyScore)}, nonFinite=$nonFiniteOutputs, luma=$meanLuma) " +
                                            "— failing over to XNNPACK_CPU",
                                    )
                                    nnApiFailed = true
                                    nnApiZeroOutputStreak = 0
                                    runCatching { interp.close() }
                                    runCatching { nnApiDelegate?.close() }
                                    nnApiDelegate = null
                                    interpreter = null
                                    initialized = false
                                }
                            } else if (peakAnyScore >= 0.01f) {
                                nnApiZeroOutputStreak = 0
                            }
                        }
                    }
                }

                // Remap horizon-zoom detections back into full-frame [0..1] x [0..1] coordinates
                val mappedList = if (isFullFrame) {
                    decodedList
                } else {
                    decodedList.map { roi.mapDetectionToFullFrame(it) }
                }

                val vehicleScoreFloor = if (nightLiftLut != null) {
                    MIN_VEHICLE_DET_SCORE_NIGHT
                } else {
                    MIN_VEHICLE_DET_SCORE_DAY
                }
                val heavyScoreFloor = if (nightLiftLut != null) {
                    MIN_HEAVY_DET_SCORE_NIGHT
                } else {
                    MIN_HEAVY_DET_SCORE_DAY
                }
                // Truck-aware cross-class NMS & tractor+trailer consolidation:
                // - Preserves tall rear-view 13'6" semi-trailers (aspect down to 0.44)
                // - Prevents lower-bumper CAR sub-boxes from overwriting or duplicating a TRUCK
                // - Unifies split tractor + trailer fragments into ONE single TRUCK box
                val vehicleDetections = VehicleBoxConsolidator.consolidate(
                    detections = mappedList,
                    scoreFloor = vehicleScoreFloor,
                    sourceAspectRatio = sourceAspectRatio,
                    heavyScoreFloor = heavyScoreFloor,
                )
                detectedVehiclesForDedup = vehicleDetections

                for (det in vehicleDetections) {
                    val clsId = det.classId
                    val score = det.score
                    val x1 = det.x1
                    val y1 = det.y1
                    val x2 = det.x2
                    val y2 = det.y2
                    val bw = (x2 - x1).coerceAtLeast(0f)
                    val bh = (y2 - y1).coerceAtLeast(0f)
                    val boxArea = bw * bh
                    if (score >= 0.34f && boxArea >= 0.0020f) {
                        nearbyVehicleCount++
                        if (boxArea > closestVehicleArea) {
                            closestVehicleArea = boxArea
                        }
                    }
                    if (settings.visionMultiEntityTrackingEnabled) {
                        val entKind = when (clsId) {
                            COCO_TRUCK -> TrackedEntityKind.TRUCK
                            COCO_BUS -> TrackedEntityKind.BUS
                            COCO_MOTORCYCLE -> TrackedEntityKind.MOTORCYCLE
                            else -> TrackedEntityKind.CAR
                        }
                        rawEntities += RawEntityObservation(
                            kind = entKind,
                            conf = score,
                            x1 = x1,
                            y1 = y1,
                            x2 = x2,
                            y2 = y2,
                        )
                    }
                }

                for (det in mappedList) {
                    val clsId = det.classId
                    val score = det.score
                    val x1 = det.x1
                    val y1 = det.y1
                    val x2 = det.x2
                    val y2 = det.y2

                    when (clsId) {
                        COCO_TRAFFIC_LIGHT -> {
                            // Overhead signals are evaluated on full-frame passes (horizon zoom crops below overhead gantries)
                            if (isFullFrame && settings.visionTrafficLightsEnabled && score >= 0.36f && y1 < 0.68f) {
                                val (tlState, tlColorConf) = TrafficLightColorClassifier.classifyArgb(
                                    argbPixels = argb,
                                    imgWidth = width,
                                    imgHeight = height,
                                    x1Norm = x1,
                                    y1Norm = y1,
                                    x2Norm = x2,
                                    y2Norm = y2,
                                )
                                val combined = if (tlState != TrafficLightState.NONE) {
                                    (score * 0.55f + tlColorConf * 0.45f).coerceIn(0f, 0.99f)
                                } else {
                                    0f
                                }
                                if (tlState != TrafficLightState.NONE && combined > bestTlConf) {
                                    bestTlState = tlState
                                    bestTlConf = combined
                                }
                                boxes += VisionDetectionBox(
                                    cls = "traffic_light",
                                    sub = tlState.name,
                                    conf = if (combined > 0f) combined else score,
                                    x1 = x1,
                                    y1 = y1,
                                    x2 = x2,
                                    y2 = y2,
                                )
                            }
                        }

                        COCO_CAR, COCO_MOTORCYCLE, COCO_BUS, COCO_TRUCK -> {
                            // Handled above via VehicleBoxConsolidator.consolidate(...)
                        }

                        COCO_STOP_SIGN -> {
                            if (isFullFrame && settings.visionHazardsEnabled && score >= 0.48f) {
                                stopSign = true
                                stopSignConf = max(stopSignConf, score)
                                boxes += VisionDetectionBox("stop_sign", "STOP", score, x1, y1, x2, y2)
                            }
                        }

                        COCO_PERSON, COCO_BICYCLE, COCO_CAT, COCO_DOG, COCO_HORSE, COCO_SHEEP, COCO_COW, COCO_BEAR -> {
                            val cx = (x1 + x2) * 0.5f
                            val boxH = y2 - y1
                            val boxArea = ((x2 - x1).coerceAtLeast(0f) * boxH.coerceAtLeast(0f))
                            val isPerson = clsId == COCO_PERSON
                            val minTrackScore = if (isPerson) 0.52f else 0.44f
                            val minHazardScore = if (isPerson) 0.56f else 0.50f
                            val plausible = EfficientDetRawDecoder.isPlausibleVulnerableUser(
                                isPerson = isPerson,
                                x1 = x1,
                                y1 = y1,
                                x2 = x2,
                                y2 = y2,
                                sourceAspectRatio = sourceAspectRatio,
                                vehicleBoxes = vehicleDetections,
                            )
                            if (plausible) {
                                // Feed vulnerable road users into multi-entity 3D path-intersect tracker across full frame
                                if (settings.visionMultiEntityTrackingEnabled && score >= minTrackScore && y2 >= 0.32f && boxArea >= 0.00045f) {
                                    val entKind = when (clsId) {
                                        COCO_PERSON -> TrackedEntityKind.PEDESTRIAN
                                        COCO_BICYCLE -> TrackedEntityKind.BICYCLE
                                        else -> TrackedEntityKind.ANIMAL
                                    }
                                    rawEntities += RawEntityObservation(
                                        kind = entKind,
                                        conf = score,
                                        x1 = x1,
                                        y1 = y1,
                                        x2 = x2,
                                        y2 = y2,
                                    )
                                }
                                // Only flag direct corridor hazard audio/box near driving corridor (full-frame passes)
                                val inRoadCorridor = cx in 0.18f..0.82f && y2 >= 0.42f && boxH >= 0.08f
                                if (isFullFrame && settings.visionHazardsEnabled && inRoadCorridor && score >= minHazardScore) {
                                    val label = when (clsId) {
                                        COCO_PERSON -> "PEDESTRIAN"
                                        COCO_BICYCLE -> "CYCLIST"
                                        else -> "ANIMAL"
                                    }
                                    if (score > hazardConf) {
                                        roadHazard = true
                                        hazardLabel = label
                                        hazardConf = score
                                    }
                                    boxes += VisionDetectionBox("hazard", label, score, x1, y1, x2, y2)
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "LiteRT inference failed on $activeDelegateName: ${t.message}")
                if (activeDelegateName == "NNAPI_NPU") {
                    // Permanent graceful downgrade to XNNPACK CPU if NNAPI runtime rejects a frame
                    nnApiFailed = true
                    runCatching { interp.close() }
                    runCatching { nnApiDelegate?.close() }
                    nnApiDelegate = null
                    interpreter = null
                    initialized = false
                }
            }
        }

        // 1b. Dedicated Nighttime Symmetric Taillight-Pair Detector on raw un-lifted pixels (< 0.6 ms):
        // Catches distant pitch-black highway vehicles (45–115 m) missed by daytime-trained EfficientDet-Lite0.
        if (settings.visionMultiEntityTrackingEnabled && roadMeanLuma < NightTaillightDetector.MAX_NIGHT_LUMA) {
            val tlVehicles = NightTaillightDetector.detect(
                argb = argb,
                width = width,
                height = height,
                roi = roi,
                sourceAspectRatio = sourceAspectRatio,
                existingVehicleBoxes = detectedVehiclesForDedup,
            )
            taillightPairCount = tlVehicles.size
            if (tlVehicles.isNotEmpty()) {
                rawEntities.addAll(tlVehicles)
                windowTaillightPairs += tlVehicles.size
            }
        }
        if (!isFullFrame) {
            windowZoomFrames++
            windowZoomEntities += rawEntities.size
        }

        val inferMs = (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
        totalInferredFrames++
        if (fpsWindowStartMs == 0L) fpsWindowStartMs = nowMs
        fpsCount++
        val winElapsed = nowMs - fpsWindowStartMs
        if (winElapsed >= 1_500L) {
            currentFps = (fpsCount * 1000f) / winElapsed.toFloat()
            fpsCount = 0
            fpsWindowStartMs = nowMs
        }

        if (settings.visionMultiEntityTrackingEnabled) {
            onEntityObservations?.invoke(rawEntities, sourceViewport, roi, nowMs)
        }

        // Horizon-zoom passes focus exclusively on long-range vehicle/entity tracking while preserving
        // full-frame traffic lights, stop signs, strobes, and OCR state without flicker.
        if (!isFullFrame) {
            val prev = _snapshot.value
            val updated = prev.copy(
                fps = currentFps,
                delegate = activeDelegateName,
                inferenceMs = inferMs,
                nearbyVehicleCount = max(prev.nearbyVehicleCount, nearbyVehicleCount),
                closestVehicleArea = max(prev.closestVehicleArea, closestVehicleArea),
                updatedAtMs = nowMs,
            )
            _snapshot.value = updated
            onSnapshotUpdated?.invoke(updated)
            return
        }

        val tlFiltered = if (settings.visionTrafficLightsEnabled) {
            trafficLightFilter.update(bestTlState, bestTlConf, vEgoMps, nowMs)
        } else {
            TrafficLightTemporalFilter.Result(TrafficLightState.NONE, 0f, false)
        }

        // 2. Multi-Frame Emergency Strobe & Work-Zone Detector (<0.5 ms):
        // ALWAYS reuse the dedicated ~10 FPS 160x90 strobe pipeline whenever active (<= 1.5 s)
        // so 320x320 NPU frames NEVER interleave with 160x90 strobe frames and synthesize false oscillation.
        val strobe = if (settings.visionEmergencyLightsEnabled) {
            synchronized(strobeLock) {
                if (latestStrobeAtMs > 0L && (nowMs - latestStrobeAtMs) <= 1_500L) {
                    latestStrobeResult
                } else {
                    val r = strobeDetector.analyzeArgb(argb, width, height, nowMs)
                    latestStrobeResult = r
                    latestStrobeAtMs = nowMs
                    strobeFramesInWindow++
                    if (r.peakBlue > windowPeakBlue) windowPeakBlue = r.peakBlue
                    if (r.peakRed > windowPeakRed) windowPeakRed = r.peakRed
                    if (r.emergencyVehicle && !lastLoggedEmergencyActive) {
                        Log.i(
                            TAG,
                            "EMERGENCY STROBE DETECTED: mode=${r.emergencyMode} conf=${"%.2f".format(r.emergencyConf)} " +
                                "score=${"%.3f".format(r.bestEmergencyScore)} peakB=${"%.3f".format(r.peakBlue)} " +
                                "peakR=${"%.3f".format(r.peakRed)} cell=(${r.emergencyCellX},${r.emergencyCellY}) res=${width}x${height}",
                        )
                    }
                    lastLoggedEmergencyActive = r.emergencyVehicle
                    r
                }
            }
        } else {
            EmergencyStrobeDetector.Result(false, 0f, null, false, 0f, null)
        }
        strobe.emergencyBox?.let { boxes += it }
        strobe.workZoneBox?.let { boxes += it }

        // 3. Fallback Sign OCR on 320x320 frame ONLY when no native high-res sign ROI arrived recently & thermally allowed
        if (settings.visionSpeedSignOcrEnabled &&
            thermal.signOcrAllowed &&
            vEgoMps >= MIN_OCR_SPEED_MPS &&
            (nowMs - lastHighResOcrSubmitMs) > 1_500L &&
            (nowMs - lastOcrStartMs) >= thermal.targetOcrIntervalMs.coerceAtLeast(OCR_INTERVAL_MS)
        ) {
            triggerSignOcrAsync(argb, width, height, nowMs)
        }
        val freshOcrBlocks = if ((nowMs - latestRawOcrAtMs) <= 1_500L) latestRawOcrBlocks else null
        val parsedSign = if (freshOcrBlocks != null) SpeedLimitSignOcrParser.parse(freshOcrBlocks) else null
        val confirmedSign = if (settings.visionSpeedSignOcrEnabled) {
            speedSignFilter.update(parsedSign, nowMs)
        } else {
            null
        }

        if (totalInferredFrames == 1L || (nowMs - lastDiagLogMs) >= 15_000L) {
            lastDiagLogMs = nowMs
            val zFrames = windowZoomFrames
            val zEnt = windowZoomEntities
            val tlHits = windowTaillightPairs
            val strobeCnt = strobeFramesInWindow
            val pBlue = windowPeakBlue
            val pRed = windowPeakRed
            windowZoomFrames = 0
            windowZoomEntities = 0
            windowTaillightPairs = 0
            strobeFramesInWindow = 0
            windowPeakBlue = 0f
            windowPeakRed = 0f
            Log.i(
                TAG,
                "Vision heartbeat #$totalInferredFrames: delegate=$activeDelegateName infer=${inferMs}ms " +
                    "fps=${"%.1f".format(currentFps)} luma=$roadMeanLuma(${VisionNightEnhancer.modeLabel(roadMeanLuma)}) " +
                    "tl=${tlFiltered.state} sign=${confirmedSign?.speedMph ?: 0} ocr=$totalOcrRuns " +
                    "raw=$rawDecodedCount peak=${"%.2f".format(peakTargetScore)}(c$peakTargetClass) " +
                    "any=${"%.2f".format(peakAnyScore)} veh=$nearbyVehicleCount boxes=${boxes.size} " +
                    "entities=${rawEntities.size} tlPairs=$taillightPairCount " +
                    "emerg=${strobe.emergencyVehicle}(${strobe.emergencyMode}:${"%.2f".format(strobe.emergencyConf)} sf=$strobeCnt pB=${"%.3f".format(pBlue)} pR=${"%.3f".format(pRed)}) " +
                    "winZoom=${zEnt}/${zFrames}f winTl=$tlHits thermal=${thermal.tier.name}",
            )
        }

        val snap = TboxVisionSnapshot(
            fps = currentFps,
            delegate = activeDelegateName,
            inferenceMs = inferMs,
            trafficLight = tlFiltered.state,
            trafficLightConf = tlFiltered.confidence,
            greenLightGoEvent = tlFiltered.greenLightGoEvent,
            stopSign = stopSign,
            stopSignConf = stopSignConf,
            emergencyVehicle = strobe.emergencyVehicle,
            emergencyConf = strobe.emergencyConf,
            workZone = strobe.workZone || (confirmedSign?.isWorkZone == true),
            workZoneConf = max(strobe.workZoneConf, if (confirmedSign?.isWorkZone == true) confirmedSign.confidence else 0f),
            roadHazard = roadHazard,
            hazardLabel = hazardLabel,
            hazardConf = hazardConf,
            signSpeedLimitMph = confirmedSign?.speedMph ?: 0,
            signWorkZone = confirmedSign?.isWorkZone == true,
            signConf = confirmedSign?.confidence ?: 0f,
            signConfirmedAtMs = confirmedSign?.confirmedAtMs ?: 0L,
            nearbyVehicleCount = nearbyVehicleCount,
            closestVehicleArea = closestVehicleArea,
            boxes = boxes.take(8),
            updatedAtMs = nowMs,
        )
        _snapshot.value = snap
        onSnapshotUpdated?.invoke(snap)
    }

    private fun triggerSignOcrAsync(argb: IntArray, width: Int, height: Int, nowMs: Long) {
        val recognizer = textRecognizer ?: return
        if (!ocrBusy.compareAndSet(false, true)) return
        lastOcrStartMs = nowMs

        // Crop right-side & overhead sign zone (x = 38%..98%, y = 8%..62%) to maximize OCR speed & precision
        val rx0 = (width * 0.38f).toInt().coerceIn(0, width - 2)
        val ry0 = (height * 0.08f).toInt().coerceIn(0, height - 2)
        val rw = ((width * 0.60f).toInt()).coerceIn(16, width - rx0)
        val rh = ((height * 0.54f).toInt()).coerceIn(16, height - ry0)
        val roiPixels = IntArray(rw * rh)
        for (row in 0 until rh) {
            System.arraycopy(argb, (ry0 + row) * width + rx0, roiPixels, row * rw, rw)
        }
        com.openradar.core.engine.ar.SignOcrToneMapper.applyToArgbInPlace(roiPixels, rw, rh, totalOcrRuns.toInt())
        val bmp = Bitmap.createBitmap(roiPixels, rw, rh, Bitmap.Config.ARGB_8888)
        totalOcrRuns++
        runSignRecognizer(recognizer, bmp, nowMs)
    }

    private fun fillInputBuffer(
        argb: IntArray,
        srcW: Int,
        srcH: Int,
        dst: ByteBuffer,
        rgbLut: IntArray? = null,
    ) {
        dst.rewind()
        val dstW = inputWidth
        val dstH = inputHeight
        if (srcW == dstW && srcH == dstH) {
            if (inputIsUint8) {
                if (rgbLut != null) {
                    for (px in argb) {
                        dst.put(rgbLut[(px ushr 16) and 0xFF].toByte())
                        dst.put(rgbLut[(px ushr 8) and 0xFF].toByte())
                        dst.put(rgbLut[px and 0xFF].toByte())
                    }
                } else {
                    for (px in argb) {
                        dst.put(((px ushr 16) and 0xFF).toByte())
                        dst.put(((px ushr 8) and 0xFF).toByte())
                        dst.put((px and 0xFF).toByte())
                    }
                }
            } else {
                if (rgbLut != null) {
                    for (px in argb) {
                        dst.putFloat((rgbLut[(px ushr 16) and 0xFF] - 127.5f) / 127.5f)
                        dst.putFloat((rgbLut[(px ushr 8) and 0xFF] - 127.5f) / 127.5f)
                        dst.putFloat((rgbLut[px and 0xFF] - 127.5f) / 127.5f)
                    }
                } else {
                    for (px in argb) {
                        dst.putFloat((((px ushr 16) and 0xFF) - 127.5f) / 127.5f)
                        dst.putFloat((((px ushr 8) and 0xFF) - 127.5f) / 127.5f)
                        dst.putFloat(((px and 0xFF) - 127.5f) / 127.5f)
                    }
                }
            }
        } else {
            for (y in 0 until dstH) {
                val sy = min((y * srcH) / dstH, srcH - 1)
                val rowOff = sy * srcW
                for (x in 0 until dstW) {
                    val sx = min((x * srcW) / dstW, srcW - 1)
                    val px = argb[rowOff + sx]
                    val r0 = (px ushr 16) and 0xFF
                    val g0 = (px ushr 8) and 0xFF
                    val b0 = px and 0xFF
                    val r = if (rgbLut != null) rgbLut[r0] else r0
                    val g = if (rgbLut != null) rgbLut[g0] else g0
                    val b = if (rgbLut != null) rgbLut[b0] else b0
                    if (inputIsUint8) {
                        dst.put(r.toByte())
                        dst.put(g.toByte())
                        dst.put(b.toByte())
                    } else {
                        dst.putFloat((r - 127.5f) / 127.5f)
                        dst.putFloat((g - 127.5f) / 127.5f)
                        dst.putFloat((b - 127.5f) / 127.5f)
                    }
                }
            }
        }
        dst.rewind()
    }

    /**
     * Cross-checks NNAPI output scores on the current [inBuf] against a reference XNNPACK 2-thread CPU
     * interpreter. If NNAPI numerically diverges or collapses detections, swaps the active [interpreter]
     * permanently to that already-initialized XNNPACK CPU interpreter and returns the exact CPU stats.
     * Returns `null` when NNAPI passes numeric parity.
     */
    private fun runNnapiParityCheckLocked(
        inBuf: ByteBuffer,
        nnapiScores: FloatArray,
        nnapiPeakTarget: Float,
        nnapiPeakAny: Float,
        nnapiRawCount: Int,
        nnapiNonFinite: Int,
    ): EfficientDetRawDecoder.DecodeStats? {
        val modelBuf = cachedModelBuf ?: return null
        val cpuOpts = Interpreter.Options().apply {
            setUseXNNPACK(true)
            setNumThreads(2)
        }
        val cpuInterp = runCatching { Interpreter(modelBuf, cpuOpts) }.getOrNull() ?: return null
        var adoptedCpu = false
        try {
            val t0 = SystemClock.elapsedRealtime()
            val cpuScoresBuf = ByteBuffer.allocateDirect(rawNumAnchors * rawNumClasses * 4).order(ByteOrder.nativeOrder())
            val cpuBoxesBuf = ByteBuffer.allocateDirect(rawNumAnchors * 4 * 4).order(ByteOrder.nativeOrder())
            inBuf.rewind()
            val outputs = HashMap<Int, Any>(2).apply {
                put(idxRawScores, cpuScoresBuf)
                put(idxRawBoxes, cpuBoxesBuf)
            }
            cpuInterp.runForMultipleInputsOutputs(arrayOf(inBuf), outputs)
            val cpuMs = (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
            cpuScoresBuf.rewind()
            cpuBoxesBuf.rewind()
            val cpuScoresArr = FloatArray(rawNumAnchors * rawNumClasses)
            val cpuBoxesArr = FloatArray(rawNumAnchors * 4)
            cpuScoresBuf.asFloatBuffer().get(cpuScoresArr)
            cpuBoxesBuf.asFloatBuffer().get(cpuBoxesArr)

            val cpuStats = EfficientDetRawDecoder.decodeAndNmsWithStats(
                scores = cpuScoresArr,
                boxes = cpuBoxesArr,
                anchors = rawAnchors,
                numAnchors = rawNumAnchors,
                numClasses = rawNumClasses,
                targetClasses = TARGET_COCO_CLASSES,
                scoreThreshold = MIN_DET_SCORE,
                iouThreshold = 0.45f,
                maxResults = 20,
            )

            // Measure max absolute probability divergence across target classes on all anchors
            var maxAbsDiff = 0f
            for (a in 0 until rawNumAnchors) {
                val base = a * rawNumClasses
                for (c in TARGET_COCO_CLASSES) {
                    if (c < rawNumClasses) {
                        val n = nnapiScores[base + c]
                        val r = cpuScoresArr[base + c]
                        if (n.isFinite() && r.isFinite()) {
                            val d = kotlin.math.abs(n - r)
                            if (d > maxAbsDiff) maxAbsDiff = d
                        }
                    }
                }
            }

            val failed = nnapiNonFinite > 0 ||
                maxAbsDiff > NNAPI_PARITY_MAX_DIFF ||
                (cpuStats.detections.isNotEmpty() && nnapiRawCount == 0) ||
                (cpuStats.maxAnyClassScore >= 0.16f && nnapiPeakAny < cpuStats.maxAnyClassScore * 0.55f)

            Log.i(
                TAG,
                "NNAPI parity check #$nnApiParityChecksDone: " +
                    "nnapi(peak=${"%.2f".format(nnapiPeakTarget)} any=${"%.2f".format(nnapiPeakAny)} raw=$nnapiRawCount) " +
                    "vs XNNPACK_CPU(${cpuMs}ms peak=${"%.2f".format(cpuStats.maxTargetScore)} any=${"%.2f".format(cpuStats.maxAnyClassScore)} raw=${cpuStats.detections.size}) " +
                    "maxDiff=${"%.3f".format(maxAbsDiff)} -> ${if (failed) "FAILOVER_CPU" else "PASS"}",
            )

            if (failed) {
                nnApiFailed = true
                runCatching { interpreter?.close() }
                runCatching { nnApiDelegate?.close() }
                nnApiDelegate = null
                interpreter = cpuInterp
                activeDelegateName = "XNNPACK_CPU"
                adoptedCpu = true
                // Reuse the exact buffers already allocated for raw SSD decoding
                System.arraycopy(cpuScoresArr, 0, rawScoresArray, 0, rawScoresArray.size)
                System.arraycopy(cpuBoxesArr, 0, rawBoxesArray, 0, rawBoxesArray.size)
                return cpuStats
            }
            return null
        } catch (t: Throwable) {
            Log.w(TAG, "NNAPI parity check skipped: ${t.message}")
            return null
        } finally {
            if (!adoptedCpu) {
                runCatching { cpuInterp.close() }
            }
        }
    }

    private fun detBoxIoU(
        a: EfficientDetRawDecoder.DecodedDetection,
        b: EfficientDetRawDecoder.DecodedDetection,
    ): Float {
        val ix1 = max(a.x1, b.x1)
        val iy1 = max(a.y1, b.y1)
        val ix2 = min(a.x2, b.x2)
        val iy2 = min(a.y2, b.y2)
        val iw = (ix2 - ix1).coerceAtLeast(0f)
        val ih = (iy2 - iy1).coerceAtLeast(0f)
        val inter = iw * ih
        if (inter <= 0f) return 0f
        val areaA = (a.x2 - a.x1).coerceAtLeast(0f) * (a.y2 - a.y1).coerceAtLeast(0f)
        val areaB = (b.x2 - b.x1).coerceAtLeast(0f) * (b.y2 - b.y1).coerceAtLeast(0f)
        val union = areaA + areaB - inter
        return if (union > 1e-6f) inter / union else 0f
    }

    private fun estimateMeanLuma(argb: IntArray): Int {
        if (argb.isEmpty()) return 0
        val step = (argb.size / 64).coerceAtLeast(1)
        var sum = 0L
        var count = 0
        var i = 0
        while (i < argb.size) {
            val px = argb[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            sum += (r * 77 + g * 150 + b * 29) ushr 8
            count++
            i += step
        }
        return if (count > 0) (sum / count).toInt() else 0
    }

    private fun loadModelAsset(assetPath: String): MappedByteBuffer? = runCatching {
        appContext.assets.openFd(assetPath).use { afd ->
            FileInputStream(afd.fileDescriptor).use { fis ->
                fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
            }
        }
    }.getOrNull()

    companion object {
        private const val TAG = "TboxVisionEngine"
        private const val MODEL_ASSET_PATH = "models/efficientdet_lite0.tflite"
        const val MODEL_INPUT_SIZE = 320
        private const val STROBE_W = 160
        private const val STROBE_H = 90
        private const val MIN_DET_SCORE = 0.30f
        private const val MIN_VEHICLE_DET_SCORE_DAY = 0.31f
        private const val MIN_VEHICLE_DET_SCORE_NIGHT = 0.34f
        private const val MIN_HEAVY_DET_SCORE_DAY = 0.42f
        private const val MIN_HEAVY_DET_SCORE_NIGHT = 0.46f
        private const val NNAPI_ZERO_FAILOVER_FRAMES = 8
        private const val NNAPI_LOW_CEILING_RECHECK_FRAMES = 15
        private const val NNAPI_PARITY_MAX_DIFF = 0.12f
        private const val OCR_INTERVAL_MS = 200L
        private const val SIGN_PROBE_INTERVAL_MS = 175L // ~5.7 FPS lightweight passing-sign burst trigger
        private const val NIGHT_BLIND_OCR_INTERVAL_MS = 2_500L // Light night fallback when no sign burst is active
        private const val MAX_PENDING_BURST_JOBS = 4
        private const val MIN_OCR_SPEED_MPS = 2.2 // ~5 mph (catches city & school-zone signs too)

        // Verified 0-based indices against labels.txt embedded inside official efficientdet_lite0.tflite
        private const val COCO_PERSON = 0
        private const val COCO_BICYCLE = 1
        private const val COCO_CAR = 2
        private const val COCO_MOTORCYCLE = 3
        private const val COCO_BUS = 5
        private const val COCO_TRUCK = 7
        private const val COCO_TRAFFIC_LIGHT = 9
        private const val COCO_STOP_SIGN = 12
        private const val COCO_CAT = 16
        private const val COCO_DOG = 17
        private const val COCO_HORSE = 18
        private const val COCO_SHEEP = 19
        private const val COCO_COW = 20
        private const val COCO_BEAR = 22

        private val TARGET_COCO_CLASSES = intArrayOf(
            COCO_PERSON,
            COCO_BICYCLE,
            COCO_CAR,
            COCO_MOTORCYCLE,
            COCO_BUS,
            COCO_TRUCK,
            COCO_TRAFFIC_LIGHT,
            COCO_STOP_SIGN,
            COCO_CAT,
            COCO_DOG,
            COCO_HORSE,
            COCO_SHEEP,
            COCO_COW,
            COCO_BEAR,
        )
    }
}

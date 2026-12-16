package com.openradar.app.ar

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.util.Log
import com.openradar.core.engine.ar.AnnexBCsdExtractor
import com.openradar.core.engine.ar.CommaArVideoFrameHeader
import com.openradar.core.engine.ar.DashcamStatusState
import com.openradar.core.engine.ar.DashcamStorageCandidate
import com.openradar.core.engine.ar.DashcamStorageMode
import com.openradar.core.engine.ar.DashcamStorageMountPolicy
import com.openradar.core.engine.ar.DashcamStorageSelector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Zero-reencode ring-buffered 4MP HEVC / H.264 MP4 dashcam muxer for Comma AR Link v1.
 *
 * Consumes raw `CARV` Annex-B bitstream packets directly (preferring `narrow_hq` 2688×1520 @ 20 FPS,
 * 1.0 s random-access IDRs with prepended VPS+SPS+PPS) and writes standalone MP4 segments through
 * Android `MediaMuxer` with zero decode/re-encode CPU overhead.
 *
 * - Rolling loop clips live in `<externalFilesDir>/dashcam/loop/` and auto-prune to `maxStorageGb`.
 * - Locked incident clips (manual save or FCW/Cut-In/Laser/Ka/Pothole triggers) move to `locked/`
 *   along with the immediately preceding clip if closed within 45 s so pre-event context is kept.
 */
class CommaDashcamRecorder(
    private val appContext: Context,
) {
    private val muxerExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "OpenRadarDashcamMux").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    private val _state = MutableStateFlow(DashcamStatusState())
    val state: StateFlow<DashcamStatusState> = _state.asStateFlow()

    @Volatile private var loopEnabled: Boolean = false
    @Volatile private var manualActive: Boolean = false
    @Volatile private var storageMode: DashcamStorageMode = DashcamStorageMode.AUTO_SD
    @Volatile private var maxStorageBytes: Long = 4L * 1024L * 1024L * 1024L
    @Volatile private var segmentDurationMs: Long = 60_000L

    private val isRecordingEnabled: Boolean
        get() = loopEnabled || manualActive

    fun isActive(): Boolean = isRecordingEnabled || _state.value.recording || _state.value.manualRecording

    // All mutable fields below are accessed ONLY on muxerExecutor
    private var muxer: MediaMuxer? = null
    private var trackIndex: Int = -1
    private var activeFile: File? = null
    private var activeCamId: Int = -1
    private var activeCamName: String = ""
    private var activeCodec: Int = -1
    private var activeWidth: Int = 0
    private var activeHeight: Int = 0
    private var segmentStartWallMs: Long = 0L
    private var segmentStartTsNs: Long = 0L
    private var lastPtsUs: Long = -1L
    private var activeClipLockedReason: String? = null
    private var prevCompletedLoopFile: File? = null
    private var prevCompletedAtMs: Long = 0L
    private var lastStatusPublishMs: Long = 0L

    // Active resolved storage root (dynamically prefers removable microSD when mounted)
    private var resolvedRootDir: File? = null
    private var resolvedUsingRemovableSd: Boolean = false
    private var lastRemovableSdAvailable: Boolean = false
    private var lastAvailableBytes: Long = 0L
    private var activeSegmentOnRemovableSd: Boolean = false
    private var pendingStoragePromotion: Boolean = false
    private var sdMountRetryAttempt: Int = 0
    private var sdMountRetryFuture: ScheduledFuture<*>? = null

    private val mediaStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            muxerExecutor.execute {
                handleStorageEnvironmentChangeLocked(reason = action)
            }
        }
    }

    init {
        registerMediaMountReceiver()
    }

    private fun registerMediaMountReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(mediaStateReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appContext.registerReceiver(mediaStateReceiver, filter)
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to register media mount receiver: ${err.message}")
        }
    }

    private fun cancelSdMountRetryLocked() {
        sdMountRetryFuture?.cancel(false)
        sdMountRetryFuture = null
    }

    private fun scheduleNextSdMountRetryLocked(mode: DashcamStorageMode, sdAvailable: Boolean) {
        cancelSdMountRetryLocked()
        val delayMs = DashcamStorageMountPolicy.nextColdBootRetryDelayMs(
            mode = mode,
            removableSdAvailable = sdAvailable,
            attemptIndex = sdMountRetryAttempt,
        ) ?: return
        val attempt = sdMountRetryAttempt
        sdMountRetryFuture = muxerExecutor.schedule(
            {
                sdMountRetryFuture = null
                sdMountRetryAttempt = attempt + 1
                handleStorageEnvironmentChangeLocked(reason = "cold_boot_retry#${attempt + 1}")
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun handleStorageEnvironmentChangeLocked(reason: String) {
        val mode = storageMode
        val resolved = probeStorageVolumesLocked(mode)
        if (muxer != null) {
            if (DashcamStorageMountPolicy.shouldAbortActiveSegmentOnUnmount(
                    activeSegmentOnSd = activeSegmentOnRemovableSd,
                    newlyResolvedOnSd = resolved.usingRemovableSd,
                )
            ) {
                Log.w(TAG, "Removable SD unmounted ($reason) during recording -> finalizing active clip")
                finalizeActiveSegmentLocked()
            } else if (DashcamStorageMountPolicy.shouldPromoteActiveSegmentToSd(
                    mode = mode,
                    activeSegmentOnSd = activeSegmentOnRemovableSd,
                    newlyResolvedOnSd = resolved.usingRemovableSd,
                )
            ) {
                pendingStoragePromotion = true
                Log.i(TAG, "Removable SD mounted ($reason) -> promoting dashcam to SD on next keyframe")
            }
        }
        if (resolved.removableSdAvailable) {
            cancelSdMountRetryLocked()
            sdMountRetryAttempt = 0
            if (isRecordingEnabled && resolved.loopDir != null && resolved.lockedDir != null) {
                pruneStorageLocked(resolved.loopDir, resolved.lockedDir)
            }
        } else {
            scheduleNextSdMountRetryLocked(mode, resolved.removableSdAvailable)
        }
        publishStatusLocked(force = true, errorOverride = resolved.error)
    }

    private data class ResolvedStorage(
        val rootDir: File?,
        val loopDir: File?,
        val lockedDir: File?,
        val usingRemovableSd: Boolean,
        val removableSdAvailable: Boolean,
        val availableBytes: Long,
        val error: String? = null,
    )

    private fun probeStorageVolumesLocked(mode: DashcamStorageMode): ResolvedStorage {
        val rawDirs = runCatching {
            appContext.getExternalFilesDirs(Environment.DIRECTORY_MOVIES)
        }.getOrNull().orEmpty().filterNotNull()

        val candidates = ArrayList<DashcamStorageCandidate>(rawDirs.size + 1)
        val dirByPath = HashMap<String, File>(rawDirs.size + 1)
        for ((index, dir) in rawDirs.withIndex()) {
            val state = runCatching { Environment.getExternalStorageState(dir) }.getOrDefault("")
            val mounted = state == Environment.MEDIA_MOUNTED
            val removable = runCatching { Environment.isExternalStorageRemovable(dir) }
                .getOrDefault(index > 0)
            val writable = if (mounted) {
                val baseReady = dir.exists() || dir.mkdirs()
                val dashRoot = File(dir, "OpenRadarDashcam")
                baseReady && (dashRoot.exists() || dashRoot.mkdirs()) && dashRoot.canWrite()
            } else {
                false
            }
            val freeBytes = if (writable) runCatching { dir.usableSpace }.getOrDefault(0L) else 0L
            candidates.add(
                DashcamStorageCandidate(
                    path = dir.absolutePath,
                    isRemovable = removable,
                    isMounted = mounted,
                    isWritable = writable,
                    availableBytes = freeBytes,
                ),
            )
            dirByPath[dir.absolutePath] = dir
        }

        // Always include app internal filesDir as last-resort non-removable candidate
        val fallbackInternal = appContext.filesDir
        if (candidates.none { !it.isRemovable && it.isMounted && it.isWritable }) {
            val dashRoot = File(fallbackInternal, "OpenRadarDashcam")
            val ok = (dashRoot.exists() || dashRoot.mkdirs()) && dashRoot.canWrite()
            candidates.add(
                DashcamStorageCandidate(
                    path = fallbackInternal.absolutePath,
                    isRemovable = false,
                    isMounted = true,
                    isWritable = ok,
                    availableBytes = if (ok) runCatching { fallbackInternal.usableSpace }.getOrDefault(0L) else 0L,
                ),
            )
            dirByPath[fallbackInternal.absolutePath] = fallbackInternal
        }

        val sdAvailable = candidates.any { it.isRemovable && it.isMounted && it.isWritable }
        val chosen = DashcamStorageSelector.select(candidates, mode)
        if (chosen == null) {
            resolvedRootDir = null
            resolvedUsingRemovableSd = false
            lastRemovableSdAvailable = sdAvailable
            lastAvailableBytes = 0L
            val err = if (mode == DashcamStorageMode.SD_ONLY) {
                "No writable microSD card mounted (SD Only mode)"
            } else {
                "No writable dashcam storage available"
            }
            return ResolvedStorage(null, null, null, false, sdAvailable, 0L, err)
        }

        val chosenBase = dirByPath[chosen.path] ?: File(chosen.path)
        val root = File(chosenBase, "OpenRadarDashcam").apply { mkdirs() }
        val loop = File(root, "loop").apply { mkdirs() }
        val locked = File(root, "locked").apply { mkdirs() }
        val prevPath = resolvedRootDir?.absolutePath
        if (prevPath != root.absolutePath) {
            Log.i(
                TAG,
                "Dashcam storage target -> ${if (chosen.isRemovable) "SD Card" else "Internal"} " +
                    "(${root.absolutePath}, ${chosen.availableBytes / (1024L * 1024L)} MB free)",
            )
        }
        resolvedRootDir = root
        resolvedUsingRemovableSd = chosen.isRemovable
        lastRemovableSdAvailable = sdAvailable
        lastAvailableBytes = chosen.availableBytes
        return ResolvedStorage(root, loop, locked, chosen.isRemovable, sdAvailable, chosen.availableBytes, null)
    }

    fun configure(
        enabled: Boolean,
        maxStorageGb: Int,
        segmentSeconds: Int,
        storageMode: DashcamStorageMode = DashcamStorageMode.AUTO_SD,
    ) {
        val prevEffective = isRecordingEnabled
        val prevMode = this.storageMode
        this.loopEnabled = enabled
        this.storageMode = storageMode
        this.maxStorageBytes = maxStorageGb.coerceIn(1, 256).toLong() * 1024L * 1024L * 1024L
        this.segmentDurationMs = segmentSeconds.coerceIn(20, 180).toLong() * 1_000L
        muxerExecutor.execute {
            if (prevMode != storageMode && muxer != null) {
                finalizeActiveSegmentLocked()
            }
            val resolved = probeStorageVolumesLocked(storageMode)
            if (resolved.removableSdAvailable || storageMode == DashcamStorageMode.INTERNAL) {
                cancelSdMountRetryLocked()
                sdMountRetryAttempt = 0
            } else {
                sdMountRetryAttempt = 0
                scheduleNextSdMountRetryLocked(storageMode, resolved.removableSdAvailable)
            }
            if (!isRecordingEnabled) {
                if (muxer != null || prevEffective) {
                    finalizeActiveSegmentLocked()
                }
                publishStatusLocked(force = true, errorOverride = resolved.error)
            } else {
                if (resolved.loopDir != null && resolved.lockedDir != null) {
                    pruneStorageLocked(resolved.loopDir, resolved.lockedDir)
                }
                publishStatusLocked(force = true, errorOverride = resolved.error)
            }
        }
    }

    /** Refreshes live SD card / internal storage availability for Settings Studio even when idle. */
    fun refreshStorageStatus() {
        muxerExecutor.execute {
            handleStorageEnvironmentChangeLocked(reason = "manual_refresh")
        }
    }

    /**
     * Synchronously probes storage volumes on `muxerExecutor` (bounded by [timeoutMs]) so
     * one-tap Record button checks and status toasts always reflect a newly mounted microSD.
     */
    fun refreshStorageStatusBlocking(timeoutMs: Long = 300L): DashcamStatusState {
        val fut = muxerExecutor.submit {
            handleStorageEnvironmentChangeLocked(reason = "pre_record_refresh")
        }
        runCatching { fut.get(timeoutMs, TimeUnit.MILLISECONDS) }
        return _state.value
    }

    /**
     * Starts an on-demand manual recording session without turning on continuous loop recording.
     * The clip writes directly with zero re-encoding and saves into `OpenRadarDashcam/locked/`
     * when stopped so it is never overwritten by rolling loop cleanup.
     */
    fun startManualRecording() {
        manualActive = true
        muxerExecutor.execute {
            activeClipLockedReason = "MANUAL"
            val resolved = probeStorageVolumesLocked(storageMode)
            if (resolved.loopDir != null && resolved.lockedDir != null) {
                pruneStorageLocked(resolved.loopDir, resolved.lockedDir)
            }
            publishStatusLocked(force = true, eventOverride = "MANUAL", errorOverride = resolved.error)
        }
        Log.i(TAG, "Manual dashcam recording armed")
    }

    /**
     * Stops an active manual recording session and cleanly finalizes/saves the MP4 into `locked/`.
     */
    fun stopManualRecording(onSaved: ((elapsedSeconds: Int) -> Unit)? = null) {
        val wasManual = manualActive
        manualActive = false
        muxerExecutor.execute {
            val elapsedSec = if (muxer != null && segmentStartWallMs > 0L) {
                ((System.currentTimeMillis() - segmentStartWallMs) / 1_000L).toInt().coerceAtLeast(1)
            } else {
                0
            }
            if (muxer != null) {
                if (wasManual && activeClipLockedReason == null) {
                    activeClipLockedReason = "MANUAL"
                }
                finalizeActiveSegmentLocked()
            }
            publishStatusLocked(force = true)
            onSaved?.invoke(elapsedSec)
        }
        Log.i(TAG, "Manual dashcam recording stopped")
    }

    fun stopAndFlush() {
        val wasManual = manualActive
        manualActive = false
        muxerExecutor.execute {
            if (wasManual && muxer != null && activeClipLockedReason == null) {
                activeClipLockedReason = "MANUAL"
            }
            finalizeActiveSegmentLocked()
            publishStatusLocked(force = true)
        }
    }

    /**
     * Protects the active dashcam clip (and the preceding clip if it finished within 45 s)
     * in `locked/` so rolling loop pruning never overwrites it.
     */
    fun lockCurrentEvent(reasonLabel: String) {
        if (!isRecordingEnabled) return
        val cleanTag = reasonLabel
            .uppercase(Locale.US)
            .replace(Regex("[^A-Z0-9]+"), "_")
            .trim('_')
            .take(18)
            .ifBlank { "EVENT" }
        muxerExecutor.execute {
            activeClipLockedReason = cleanTag
            val nowMs = System.currentTimeMillis()
            val prevFile = prevCompletedLoopFile
            if (prevFile != null && prevFile.exists() && (nowMs - prevCompletedAtMs) <= PRE_EVENT_LOCK_WINDOW_MS) {
                moveClipToLockedLocked(prevFile, "${cleanTag}_PRE")
                prevCompletedLoopFile = null
            }
            Log.i(TAG, "Dashcam clip marked LOCKED ($cleanTag)")
            publishStatusLocked(force = true, eventOverride = cleanTag)
        }
    }

    /**
     * Submits a raw `CARV` binary video frame for zero-reencode MP4 muxing.
     * Cheap early-return when disabled so zero work happens on the WebSocket thread.
     */
    fun onVideoPacket(hdr: CommaArVideoFrameHeader, payload: ByteArray, isPrimaryPreferred: Boolean) {
        if (!isRecordingEnabled || payload.isEmpty()) return
        // Prefer 4MP HQ stream whenever active; fall back to primary stream only when no HQ stream is running
        if (!hdr.isHqStream && !isPrimaryPreferred) return
        val copy = payload.copyOf()
        muxerExecutor.execute {
            writePacketLocked(hdr, copy)
        }
    }

    private fun writePacketLocked(hdr: CommaArVideoFrameHeader, payload: ByteArray) {
        if (!isRecordingEnabled) {
            if (muxer != null) finalizeActiveSegmentLocked()
            return
        }
        val nowMs = System.currentTimeMillis()

        // If we were recording a standard stream and a 4MP HQ keyframe arrives, switch cleanly to HQ!
        val upgradingToHq = muxer != null && !isHqCamId(activeCamId) && hdr.isHqStream
        if (muxer != null && isHqCamId(activeCamId) && !hdr.isHqStream) {
            // Ignore lower-res companion stream packets while actively recording 4MP HQ
            return
        }

        val formatChanged = muxer != null && (
            activeCamId != hdr.camId ||
                activeCodec != hdr.codec ||
                activeWidth != hdr.width ||
                activeHeight != hdr.height
            )
        // Manual recordings stay one unbroken MP4 up to 10 minutes before seamless locked roll-over
        val effectiveSegMs = if (manualActive) maxOf(segmentDurationMs, MANUAL_MAX_SEGMENT_MS) else segmentDurationMs
        val rotationDue = muxer != null &&
            hdr.isKeyframe &&
            ((nowMs - segmentStartWallMs) >= effectiveSegMs || pendingStoragePromotion)

        if (upgradingToHq || formatChanged || rotationDue) {
            if (!hdr.isKeyframe) {
                if (formatChanged) {
                    finalizeActiveSegmentLocked()
                }
                return
            }
            pendingStoragePromotion = false
            finalizeActiveSegmentLocked()
        }

        if (muxer == null) {
            if (!hdr.isKeyframe) return
            if (!openNewSegmentLocked(hdr, payload, nowMs)) return
        }

        val activeMuxer = muxer ?: return
        if (trackIndex < 0) return

        val rawDeltaUs = if (hdr.timestampEofNs > 0L && segmentStartTsNs > 0L && hdr.timestampEofNs >= segmentStartTsNs) {
            (hdr.timestampEofNs - segmentStartTsNs) / 1_000L
        } else {
            ((nowMs - segmentStartWallMs).coerceAtLeast(0L)) * 1_000L
        }
        val ptsUs = if (lastPtsUs >= 0L && rawDeltaUs <= lastPtsUs) lastPtsUs + 1_000L else rawDeltaUs
        lastPtsUs = ptsUs

        val info = MediaCodec.BufferInfo().apply {
            offset = 0
            size = payload.size
            presentationTimeUs = ptsUs
            flags = if (hdr.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        }
        try {
            activeMuxer.writeSampleData(trackIndex, ByteBuffer.wrap(payload), info)
            publishStatusLocked(force = false)
        } catch (err: Exception) {
            Log.w(TAG, "MediaMuxer write failed: ${err.message}")
            finalizeActiveSegmentLocked(discardCorrupt = true)
            _state.value = _state.value.copy(recording = false, lastError = err.message)
        }
    }

    private fun openNewSegmentLocked(hdr: CommaArVideoFrameHeader, keyPayload: ByteArray, nowMs: Long): Boolean {
        val mime = when (hdr.codec) {
            CommaArVideoFrameHeader.CODEC_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
            CommaArVideoFrameHeader.CODEC_H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
            else -> return false
        }
        val csd = AnnexBCsdExtractor.extract(hdr.codec, keyPayload)
        if (csd == null) {
            Log.w(TAG, "Keyframe for ${hdr.camName} missing inline CSD; waiting for next IDR")
            return false
        }
        val resolved = probeStorageVolumesLocked(storageMode)
        val curLoopDir = resolved.loopDir
        val curLockedDir = resolved.lockedDir
        if (curLoopDir == null || curLockedDir == null) {
            publishStatusLocked(force = true, errorOverride = resolved.error)
            return false
        }
        pruneStorageLocked(curLoopDir, curLockedDir)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val resTag = when {
            hdr.isAtlasStream -> "4K_ATLAS"
            hdr.width >= 2000 -> "4MP"
            else -> "${hdr.width}p"
        }
        val outFile = File(curLoopDir, "OR_${resTag}_${stamp}_${hdr.camName}.mp4")

        return try {
            val fmt = MediaFormat.createVideoFormat(mime, hdr.width, hdr.height)
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd.csd0))
            csd.csd1?.let { csd1Bytes ->
                fmt.setByteBuffer("csd-1", ByteBuffer.wrap(csd1Bytes))
            }
            val newMuxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val tid = newMuxer.addTrack(fmt)
            newMuxer.start()

            muxer = newMuxer
            trackIndex = tid
            activeFile = outFile
            activeCamId = hdr.camId
            activeCamName = hdr.camName
            activeCodec = hdr.codec
            activeWidth = hdr.width
            activeHeight = hdr.height
            segmentStartWallMs = nowMs
            segmentStartTsNs = hdr.timestampEofNs
            lastPtsUs = -1L
            activeClipLockedReason = if (manualActive) "MANUAL" else null
            activeSegmentOnRemovableSd = resolved.usingRemovableSd
            pendingStoragePromotion = false

            Log.i(
                TAG,
                "Dashcam recording started (${if (resolved.usingRemovableSd) "SD" else "Internal"}): " +
                    "${outFile.name} (${hdr.codecName} ${hdr.width}x${hdr.height})",
            )
            publishStatusLocked(force = true)
            true
        } catch (err: Exception) {
            Log.w(TAG, "Failed to start MediaMuxer (${hdr.codecName} ${hdr.width}x${hdr.height}): ${err.message}")
            runCatching { outFile.delete() }
            _state.value = _state.value.copy(recording = false, lastError = err.message)
            false
        }
    }

    private fun finalizeActiveSegmentLocked(discardCorrupt: Boolean = false) {
        val m = muxer
        val file = activeFile
        val lockReason = activeClipLockedReason
        muxer = null
        trackIndex = -1
        activeFile = null
        activeCamId = -1
        activeCodec = -1
        activeWidth = 0
        activeHeight = 0
        segmentStartWallMs = 0L
        segmentStartTsNs = 0L
        lastPtsUs = -1L
        activeClipLockedReason = null
        activeSegmentOnRemovableSd = false
        pendingStoragePromotion = false

        if (m != null) {
            runCatching { m.stop() }
            runCatching { m.release() }
        }
        if (file != null && file.exists()) {
            if (discardCorrupt || file.length() < 8_192L) {
                runCatching { file.delete() }
            } else if (lockReason != null) {
                moveClipToLockedLocked(file, lockReason)
                prevCompletedLoopFile = null
            } else {
                prevCompletedLoopFile = file
                prevCompletedAtMs = System.currentTimeMillis()
            }
        }
        val root = resolvedRootDir
        if (root != null) {
            pruneStorageLocked(File(root, "loop"), File(root, "locked"))
        }
    }

    private fun moveClipToLockedLocked(src: File, tag: String) {
        val parentRoot = src.parentFile?.parentFile ?: resolvedRootDir ?: return
        val targetLockedDir = File(parentRoot, "locked").apply { mkdirs() }
        val baseName = src.nameWithoutExtension
        val dst = File(targetLockedDir, "${baseName}_${tag}.mp4")
        val moved = src.renameTo(dst)
        if (!moved) {
            runCatching {
                src.copyTo(dst, overwrite = true)
                src.delete()
            }
        }
    }

    private fun pruneStorageLocked(curLoopDir: File, curLockedDir: File) {
        val loopFiles = curLoopDir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }
            ?.sortedBy { it.lastModified() }
            ?.toMutableList()
            ?: mutableListOf()
        val lockedFiles = curLockedDir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }
            ?.sortedBy { it.lastModified() }
            ?.toMutableList()
            ?: mutableListOf()

        var totalBytes = loopFiles.sumOf { it.length() } + lockedFiles.sumOf { it.length() }
        var usableBytes = runCatching { curLoopDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        // First prune oldest rolling loop clips (never deleting the active in-progress file),
        // respecting BOTH maxStorageBytes AND a 512 MB volume free-space floor so SD cards never fill 100%.
        val activePath = activeFile?.absolutePath
        while ((totalBytes > maxStorageBytes || usableBytes < MIN_FREE_HEADROOM_BYTES) && loopFiles.isNotEmpty()) {
            val oldest = loopFiles.removeAt(0)
            if (oldest.absolutePath == activePath) continue
            val len = oldest.length()
            if (oldest.delete()) {
                totalBytes -= len
                usableBytes += len
            }
        }
        // Only if locked clips alone exceed quota/headroom, prune oldest locked clips while preserving newest 3
        while ((totalBytes > maxStorageBytes || usableBytes < MIN_FREE_HEADROOM_BYTES) && lockedFiles.size > 3) {
            val oldest = lockedFiles.removeAt(0)
            val len = oldest.length()
            if (oldest.delete()) {
                totalBytes -= len
                usableBytes += len
            }
        }
    }

    private fun publishStatusLocked(
        force: Boolean,
        eventOverride: String? = null,
        errorOverride: String? = null,
    ) {
        val nowMs = System.currentTimeMillis()
        if (!force && (nowMs - lastStatusPublishMs) < 1_000L) return
        lastStatusPublishMs = nowMs

        val root = resolvedRootDir
        val loopFiles = if (root != null) {
            File(root, "loop").listFiles { f -> f.isFile && f.name.endsWith(".mp4") }.orEmpty()
        } else {
            emptyArray()
        }
        val lockedFiles = if (root != null) {
            File(root, "locked").listFiles { f -> f.isFile && f.name.endsWith(".mp4") }.orEmpty()
        } else {
            emptyArray()
        }
        val totalMb = (loopFiles.sumOf { it.length() } + lockedFiles.sumOf { it.length() }) / (1024L * 1024L)
        val availMb = if (root != null) {
            runCatching { root.usableSpace / (1024L * 1024L) }.getOrDefault(lastAvailableBytes / (1024L * 1024L))
        } else {
            0L
        }
        val activeSec = if (muxer != null && segmentStartWallMs > 0L) {
            ((nowMs - segmentStartWallMs) / 1_000L).toInt().coerceAtLeast(0)
        } else {
            0
        }
        val targetLabel = when {
            root == null -> "No SD Card"
            resolvedUsingRemovableSd -> "SD Card"
            else -> "Internal"
        }
        val prev = _state.value
        _state.value = DashcamStatusState(
            enabled = isRecordingEnabled,
            recording = muxer != null,
            manualRecording = manualActive,
            sourceCamera = if (muxer != null) activeCamName else "",
            activeClipSeconds = activeSec,
            savedClipsCount = loopFiles.size,
            lockedClipsCount = lockedFiles.size,
            usedStorageMb = totalMb,
            storageTargetLabel = targetLabel,
            usingRemovableSd = resolvedUsingRemovableSd && root != null,
            removableSdAvailable = lastRemovableSdAvailable,
            availableStorageMb = availMb,
            storagePath = root?.absolutePath.orEmpty(),
            lastEventLabel = eventOverride ?: activeClipLockedReason ?: prev.lastEventLabel,
            lastError = when {
                errorOverride != null -> errorOverride
                muxer != null -> null
                root != null -> null
                else -> prev.lastError
            },
        )
    }

    private fun isHqCamId(camId: Int): Boolean =
        camId == CommaArVideoFrameHeader.CAM_NARROW_HQ ||
            camId == CommaArVideoFrameHeader.CAM_WIDE_HQ ||
            camId == CommaArVideoFrameHeader.CAM_ATLAS_HQ

    companion object {
        private const val TAG = "CommaDashcam"
        private const val PRE_EVENT_LOCK_WINDOW_MS = 45_000L
        private const val MANUAL_MAX_SEGMENT_MS = 600_000L // 10 min unbroken manual clip
        private const val MIN_FREE_HEADROOM_BYTES = 512L * 1024L * 1024L // Keep >= 512 MB free on SD/eMMC
    }
}

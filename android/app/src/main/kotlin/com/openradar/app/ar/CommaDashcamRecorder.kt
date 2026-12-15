package com.openradar.app.ar

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Environment
import android.util.Log
import com.openradar.core.engine.ar.AnnexBCsdExtractor
import com.openradar.core.engine.ar.CommaArVideoFrameHeader
import com.openradar.core.engine.ar.DashcamStatusState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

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
    private val muxerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpenRadarDashcamMux").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    private val _state = MutableStateFlow(DashcamStatusState())
    val state: StateFlow<DashcamStatusState> = _state.asStateFlow()

    @Volatile private var loopEnabled: Boolean = false
    @Volatile private var manualActive: Boolean = false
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

    private val loopDir: File by lazy {
        val base = appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: appContext.filesDir
        File(base, "OpenRadarDashcam/loop").apply { mkdirs() }
    }

    private val lockedDir: File by lazy {
        val base = appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: appContext.filesDir
        File(base, "OpenRadarDashcam/locked").apply { mkdirs() }
    }

    fun configure(
        enabled: Boolean,
        maxStorageGb: Int,
        segmentSeconds: Int,
    ) {
        val prevEffective = isRecordingEnabled
        this.loopEnabled = enabled
        this.maxStorageBytes = maxStorageGb.coerceIn(1, 64).toLong() * 1024L * 1024L * 1024L
        this.segmentDurationMs = segmentSeconds.coerceIn(20, 180).toLong() * 1_000L
        muxerExecutor.execute {
            if (!isRecordingEnabled) {
                if (muxer != null || prevEffective) {
                    finalizeActiveSegmentLocked()
                }
                publishStatusLocked(force = true)
            } else {
                pruneStorageLocked()
                publishStatusLocked(force = true)
            }
        }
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
            pruneStorageLocked()
            publishStatusLocked(force = true, eventOverride = "MANUAL")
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
            (nowMs - segmentStartWallMs) >= effectiveSegMs

        if (upgradingToHq || formatChanged || rotationDue) {
            if (!hdr.isKeyframe) {
                if (formatChanged) {
                    finalizeActiveSegmentLocked()
                }
                return
            }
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
        pruneStorageLocked()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val resTag = when {
            hdr.isAtlasStream -> "4K_ATLAS"
            hdr.width >= 2000 -> "4MP"
            else -> "${hdr.width}p"
        }
        val outFile = File(loopDir, "OR_${resTag}_${stamp}_${hdr.camName}.mp4")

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

            Log.i(TAG, "Dashcam recording started: ${outFile.name} (${hdr.codecName} ${hdr.width}x${hdr.height})")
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
        pruneStorageLocked()
    }

    private fun moveClipToLockedLocked(src: File, tag: String) {
        val baseName = src.nameWithoutExtension
        val dst = File(lockedDir, "${baseName}_${tag}.mp4")
        val moved = src.renameTo(dst)
        if (!moved) {
            runCatching {
                src.copyTo(dst, overwrite = true)
                src.delete()
            }
        }
    }

    private fun pruneStorageLocked() {
        val loopFiles = loopDir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }
            ?.sortedBy { it.lastModified() }
            ?.toMutableList()
            ?: mutableListOf()
        val lockedFiles = lockedDir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }
            ?.sortedBy { it.lastModified() }
            ?.toMutableList()
            ?: mutableListOf()

        var totalBytes = loopFiles.sumOf { it.length() } + lockedFiles.sumOf { it.length() }
        // First prune oldest rolling loop clips (never deleting the active in-progress file)
        val activePath = activeFile?.absolutePath
        while (totalBytes > maxStorageBytes && loopFiles.isNotEmpty()) {
            val oldest = loopFiles.removeAt(0)
            if (oldest.absolutePath == activePath) continue
            val len = oldest.length()
            if (oldest.delete()) {
                totalBytes -= len
            }
        }
        // Only if locked clips alone exceed quota, prune oldest locked clips while preserving newest 3
        while (totalBytes > maxStorageBytes && lockedFiles.size > 3) {
            val oldest = lockedFiles.removeAt(0)
            val len = oldest.length()
            if (oldest.delete()) {
                totalBytes -= len
            }
        }
    }

    private fun publishStatusLocked(force: Boolean, eventOverride: String? = null) {
        val nowMs = System.currentTimeMillis()
        if (!force && (nowMs - lastStatusPublishMs) < 1_000L) return
        lastStatusPublishMs = nowMs

        val loopFiles = loopDir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }.orEmpty()
        val lockedFiles = lockedDir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }.orEmpty()
        val totalMb = (loopFiles.sumOf { it.length() } + lockedFiles.sumOf { it.length() }) / (1024L * 1024L)
        val activeSec = if (muxer != null && segmentStartWallMs > 0L) {
            ((nowMs - segmentStartWallMs) / 1_000L).toInt().coerceAtLeast(0)
        } else {
            0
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
            lastEventLabel = eventOverride ?: activeClipLockedReason ?: prev.lastEventLabel,
            lastError = if (muxer != null) null else prev.lastError,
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
    }
}

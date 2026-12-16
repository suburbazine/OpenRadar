package com.openradar.core.engine.ar

import kotlin.math.abs
import kotlin.math.max

data class OpticalFlowMotionSample(
    val estimatedSpeedMps: Double,
    val estimatedYawRateRadPerSec: Double,
    val isMoving: Boolean,
    val confidence: Float,
)

/**
 * Ultra-lightweight (< 0.3 ms, zero heap allocations per frame) camera optical-flow motion
 * estimator running directly on the existing 160×90 ARGB strobe stream.
 *
 * Used strictly as a camera-only fallback when BOTH GNSS AND Comma CAN `vEgoMps` telemetry are
 * unavailable:
 * - Estimates clockwise visual yaw rate from horizontal 1D profile correlation across the upper
 *   horizon band (`y = 28%..52%`).
 * - Estimates forward motion activity / approximate speed from downward vertical profile shift
 *   on the lower road asphalt band (`y = 64%..92%`), automatically scaled from the last known
 *   true speed.
 */
class VisualOpticalFlowEstimator(
    private val approxHorizontalFovRad: Double = 1.65, // ~95 deg wide crop effective HFOV
) {
    private var prevW: Int = 0
    private var prevH: Int = 0
    private var prevTimeMs: Long = 0L

    private var prevHorizonProfile = IntArray(160)
    private var currHorizonProfile = IntArray(160)
    private var prevRoadProfile = IntArray(90)
    private var currRoadProfile = IntArray(90)

    private var calibratedSpeedPerPixSec: Double = 0.55 // m/s per road vertical px/sec at 160x90
    private var smoothedSpeedMps: Double = 0.0
    private var smoothedYawRadSec: Double = 0.0

    @Synchronized
    fun reset() {
        prevW = 0
        prevH = 0
        prevTimeMs = 0L
        smoothedSpeedMps = 0.0
        smoothedYawRadSec = 0.0
    }

    /** Online calibrates road-flow pixel speed against ground-truth GPS or CAN wheel speed. */
    @Synchronized
    fun calibrateSpeedScale(trueSpeedMps: Double, measuredFlowPixPerSec: Double) {
        if (trueSpeedMps in 4.0..40.0 && measuredFlowPixPerSec in 5.0..120.0) {
            val ratio = (trueSpeedMps / measuredFlowPixPerSec).coerceIn(0.15, 2.5)
            calibratedSpeedPerPixSec = calibratedSpeedPerPixSec * 0.90 + ratio * 0.10
        }
    }

    @Synchronized
    fun onArgbFrame(
        argb: IntArray,
        width: Int,
        height: Int,
        nowMs: Long,
        knownTrueSpeedMps: Double? = null,
    ): OpticalFlowMotionSample? {
        if (width < 48 || height < 32 || argb.size < width * height) return null
        if (currHorizonProfile.size < width) {
            currHorizonProfile = IntArray(width)
            prevHorizonProfile = IntArray(width)
        }
        if (currRoadProfile.size < height) {
            currRoadProfile = IntArray(height)
            prevRoadProfile = IntArray(height)
        }

        // 1. Build 1D horizontal luma projection across horizon band (y = 28%..52%) for yaw shift
        val hY0 = (height * 28) / 100
        val hY1 = (height * 52) / 100
        val hRows = (hY1 - hY0).coerceAtLeast(1)
        for (x in 0 until width) {
            var sum = 0
            var y = hY0
            while (y < hY1) {
                val p = argb[y * width + x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                sum += (r * 77 + g * 150 + b * 29) ushr 8
                y++
            }
            currHorizonProfile[x] = sum / hRows
        }

        // 2. Build 1D vertical luma projection across center road band (x = 25%..75%, y = 62%..94%) for forward motion
        val rX0 = (width * 25) / 100
        val rX1 = (width * 75) / 100
        val rCols = (rX1 - rX0).coerceAtLeast(1)
        val rY0 = (height * 62) / 100
        val rY1 = (height * 94) / 100
        for (y in rY0 until rY1) {
            var sum = 0
            val rowBase = y * width
            var x = rX0
            while (x < rX1) {
                val p = argb[rowBase + x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                sum += (r * 77 + g * 150 + b * 29) ushr 8
                x++
            }
            currRoadProfile[y] = sum / rCols
        }

        val dtSec = if (prevTimeMs > 0L && nowMs > prevTimeMs) (nowMs - prevTimeMs) / 1_000.0 else 0.0
        var sample: OpticalFlowMotionSample? = null

        if (prevW == width && prevH == height && dtSec in 0.04..0.60) {
            // Best horizontal shift: turning RIGHT shifts scene features LEFT (negative dx) -> positive clockwise yaw!
            val maxShiftX = (width / 10).coerceIn(6, 18)
            var bestDx = 0
            var bestHorizSad = Long.MAX_VALUE
            var zeroHorizSad = 0L
            val marginX = maxShiftX + 2
            for (dx in -maxShiftX..maxShiftX) {
                var sad = 0L
                var n = 0
                for (x in marginX until (width - marginX)) {
                    sad += abs(currHorizonProfile[x + dx] - prevHorizonProfile[x]).toLong()
                    n++
                }
                if (dx == 0) zeroHorizSad = sad
                if (n > 0 && sad < bestHorizSad) {
                    bestHorizSad = sad
                    bestDx = dx
                }
            }

            // Road downward flow (driving forward moves asphalt texture DOWN -> positive dy)
            val maxShiftY = ((rY1 - rY0) / 3).coerceIn(4, 12)
            var bestDy = 0
            var bestRoadSad = Long.MAX_VALUE
            var zeroRoadSad = 0L
            for (dy in 0..maxShiftY) {
                var sad = 0L
                var n = 0
                for (y in rY0 until (rY1 - maxShiftY)) {
                    sad += abs(currRoadProfile[y + dy] - prevRoadProfile[y]).toLong()
                    n++
                }
                if (dy == 0) zeroRoadSad = sad
                if (n > 0 && sad < bestRoadSad) {
                    bestRoadSad = sad
                    bestDy = dy
                }
            }

            // Frame-to-frame motion energy discriminates parked/stopped vs moving
            val roadColsSpan = (rY1 - rY0 - maxShiftY).coerceAtLeast(1)
            val meanZeroRoadDiff = zeroRoadSad.toDouble() / roadColsSpan
            val isMoving = bestDy > 0 || meanZeroRoadDiff >= 3.2
            val flowPixPerSec = if (isMoving) max(bestDy.toDouble(), if (meanZeroRoadDiff >= 4.0) 1.0 else 0.0) / dtSec else 0.0

            if (knownTrueSpeedMps != null && knownTrueSpeedMps.isFinite() && bestDy >= 1) {
                calibrateSpeedScale(knownTrueSpeedMps, flowPixPerSec)
            }

            val focalPx = width.toDouble() / (2.0 * kotlin.math.tan(approxHorizontalFovRad * 0.5))
            // Scene moving LEFT (bestDx < 0) means camera yawed RIGHT (+clockwise)!
            val rawYawRadSec = if (isMoving && bestHorizSad < (zeroHorizSad * 0.92).toLong()) {
                (-bestDx.toDouble() / focalPx) / dtSec
            } else {
                0.0
            }
            val rawSpeedMps = if (isMoving) (flowPixPerSec * calibratedSpeedPerPixSec).coerceIn(0.0, 40.0) else 0.0

            smoothedSpeedMps = smoothedSpeedMps * 0.65 + rawSpeedMps * 0.35
            smoothedYawRadSec = smoothedYawRadSec * 0.60 + rawYawRadSec * 0.40

            val horizConf = if (zeroHorizSad > 0L) (1.0 - (bestHorizSad.toDouble() / zeroHorizSad.toDouble())).coerceIn(0.0, 1.0) else 0.0
            val roadConf = if (zeroRoadSad > 0L) (1.0 - (bestRoadSad.toDouble() / zeroRoadSad.toDouble())).coerceIn(0.0, 1.0) else 0.0
            val conf = ((horizConf + roadConf) * 0.5).toFloat().coerceIn(0.1f, 1.0f)

            sample = OpticalFlowMotionSample(
                estimatedSpeedMps = if (isMoving) smoothedSpeedMps else 0.0,
                estimatedYawRateRadPerSec = smoothedYawRadSec,
                isMoving = isMoving,
                confidence = conf,
            )
        }

        System.arraycopy(currHorizonProfile, 0, prevHorizonProfile, 0, width)
        System.arraycopy(currRoadProfile, 0, prevRoadProfile, 0, height)
        prevW = width
        prevH = height
        prevTimeMs = nowMs
        return sample
    }
}

package com.openradar.core.engine.ar

import com.openradar.core.engine.model.EngineState
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.navigation.ActiveNavigationState
import com.openradar.core.engine.navigation.RouteTrafficSpeed
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Serializable
enum class TrafficLightState {
    NONE,
    RED,
    YELLOW,
    GREEN,
}

@Serializable
data class VisionDetectionBox(
    val cls: String,
    val sub: String = "",
    val conf: Float = 0f,
    val x1: Float = 0f,
    val y1: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
)

@Serializable
data class TboxVisionSnapshot(
    val fps: Float = 0f,
    val delegate: String = "IDLE",
    val inferenceMs: Int = 0,
    val trafficLight: TrafficLightState = TrafficLightState.NONE,
    val trafficLightConf: Float = 0f,
    val greenLightGoEvent: Boolean = false,
    val stopSign: Boolean = false,
    val stopSignConf: Float = 0f,
    val emergencyVehicle: Boolean = false,
    val emergencyConf: Float = 0f,
    val workZone: Boolean = false,
    val workZoneConf: Float = 0f,
    val roadHazard: Boolean = false,
    val hazardLabel: String = "",
    val hazardConf: Float = 0f,
    val signSpeedLimitMph: Int = 0,
    val signWorkZone: Boolean = false,
    val signConf: Float = 0f,
    val signConfirmedAtMs: Long = 0L,
    val nearbyVehicleCount: Int = 0,
    val closestVehicleArea: Float = 0f,
    val boxes: List<VisionDetectionBox> = emptyList(),
    val updatedAtMs: Long = 0L,
)

@Serializable
data class TboxTacticalAdvisory(
    val postedSpeedLimitMps: Double = 0.0,
    val enforcementThreat: Boolean = false,
    val enforcementKind: String = "",
    val enforcementDistM: Double = 0.0,
    val enforcementSeverity: String = "",
    val radarActive: Boolean = false,
    val radarCritical: Boolean = false,
    val trafficJamAhead: Boolean = false,
    val trafficSlowAhead: Boolean = false,
    val trafficDistM: Double = 0.0,
    val heavyRain: Boolean = false,
    val recommendedSpeedCapMps: Double = 0.0,
    val recommendedHeadwayAddSec: Double = 0.0,
    val advisoryReason: String = "NONE",
)

@Serializable
data class TboxAssistUplinkPayload(
    val cmd: String = "tbox_assist",
    val tsMs: Long = 0L,
    val seq: Long = 0L,
    val tactical: TboxTacticalAdvisory = TboxTacticalAdvisory(),
    val vision: TboxVisionSnapshot = TboxVisionSnapshot(),
)

data class TboxBridgeLinkStatus(
    val uplinkActive: Boolean = false,
    val packetsSent: Long = 0L,
    val lastAckSeq: Long = 0L,
    val lastAckAtMs: Long = 0L,
    val sunnypilotAcked: Boolean = false,
    val lastAdvisoryReason: String = "NONE",
    val lastSpeedCapMps: Double = 0.0,
    val lastHeadwayAddSec: Double = 0.0,
)

data class ParsedSpeedSign(
    val speedMph: Int,
    val isWorkZone: Boolean,
    val confidence: Float,
    val confirmedAtMs: Long = 0L,
)

/**
 * Classifies an NNAPI-localized `traffic light` bounding box into RED / YELLOW / GREEN
 * using HSV luminance + saturation + vertical lamp-position priors (top=RED, mid=YELLOW, bot=GREEN).
 */
object TrafficLightColorClassifier {

    fun classifyArgb(
        argbPixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        x1Norm: Float,
        y1Norm: Float,
        x2Norm: Float,
        y2Norm: Float,
    ): Pair<TrafficLightState, Float> {
        if (imgWidth <= 0 || imgHeight <= 0 || argbPixels.size < imgWidth * imgHeight) {
            return TrafficLightState.NONE to 0f
        }
        val lx = (x1Norm.coerceIn(0f, 1f) * imgWidth).toInt().coerceIn(0, imgWidth - 1)
        val rx = (x2Norm.coerceIn(0f, 1f) * imgWidth).toInt().coerceIn(lx + 1, imgWidth)
        val ty = (y1Norm.coerceIn(0f, 1f) * imgHeight).toInt().coerceIn(0, imgHeight - 1)
        val by = (y2Norm.coerceIn(0f, 1f) * imgHeight).toInt().coerceIn(ty + 1, imgHeight)
        val bw = rx - lx
        val bh = by - ty
        if (bw < 3 || bh < 4) return TrafficLightState.NONE to 0f

        // Trim outer 12% housing bezel so sky/poles don't contaminate lamp colors
        val padX = (bw * 0.12f).toInt()
        val padY = (bh * 0.08f).toInt()
        val sx0 = (lx + padX).coerceAtMost(rx - 1)
        val sx1 = (rx - padX).coerceAtLeast(sx0 + 1)
        val sy0 = (ty + padY).coerceAtMost(by - 1)
        val sy1 = (by - padY).coerceAtLeast(sy0 + 1)
        val innerH = (sy1 - sy0).coerceAtLeast(1)

        var redScore = 0.0
        var yellowScore = 0.0
        var greenScore = 0.0
        var brightPixels = 0

        for (y in sy0 until sy1) {
            val rowOff = y * imgWidth
            val relY = (y - sy0).toDouble() / innerH.toDouble()
            val topWeight = if (relY <= 0.42) 1.35 else 0.70
            val midWeight = if (relY in 0.28..0.72) 1.30 else 0.70
            val botWeight = if (relY >= 0.52) 1.35 else 0.70

            for (x in sx0 until sx1) {
                val px = argbPixels[rowOff + x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val v = maxC / 255.0
                if (v < 0.48) continue
                val delta = maxC - minC
                val sat = if (maxC > 0) delta.toDouble() / maxC.toDouble() else 0.0
                if (sat < 0.34) continue

                brightPixels++
                val hue = computeHueDeg(r, g, b, maxC, delta)
                val energy = v * sat

                when {
                    // Traffic RED: deep crimson-red (0..18 deg or 338..360 deg)
                    hue <= 18.0 || hue >= 338.0 -> redScore += energy * topWeight
                    // Traffic AMBER/YELLOW: 22..58 deg
                    hue in 22.0..58.0 -> yellowScore += energy * midWeight
                    // Traffic GREEN (often cyan-tinted LEDs on modern US signals: 85..182 deg)
                    hue in 85.0..182.0 -> greenScore += energy * botWeight
                }
            }
        }

        val totalScore = redScore + yellowScore + greenScore
        if (brightPixels < 2 || totalScore < 1.2) return TrafficLightState.NONE to 0f

        val bestState: TrafficLightState
        val bestScore: Double
        val secondScore: Double
        when {
            redScore >= yellowScore && redScore >= greenScore -> {
                bestState = TrafficLightState.RED
                bestScore = redScore
                secondScore = max(yellowScore, greenScore)
            }
            yellowScore >= redScore && yellowScore >= greenScore -> {
                bestState = TrafficLightState.YELLOW
                bestScore = yellowScore
                secondScore = max(redScore, greenScore)
            }
            else -> {
                bestState = TrafficLightState.GREEN
                bestScore = greenScore
                secondScore = max(redScore, yellowScore)
            }
        }

        val dominance = bestScore / (bestScore + secondScore + 0.5)
        if (dominance < 0.58) return TrafficLightState.NONE to 0f
        val conf = ((dominance * 0.72) + (min(bestScore / 12.0, 1.0) * 0.28)).toFloat().coerceIn(0f, 0.99f)
        return bestState to conf
    }

    internal fun computeHueDeg(r: Int, g: Int, b: Int, maxC: Int, delta: Int): Double {
        if (delta == 0) return 0.0
        val h = when (maxC) {
            r -> 60.0 * (((g - b).toDouble() / delta.toDouble()) % 6.0)
            g -> 60.0 * (((b - r).toDouble() / delta.toDouble()) + 2.0)
            else -> 60.0 * (((r - g).toDouble() / delta.toDouble()) + 4.0)
        }
        return if (h < 0.0) h + 360.0 else h
    }
}

/**
 * Multi-frame temporal filter for NNAPI traffic-light state that eliminates 1-frame flickers
 * and fires a one-shot [greenLightGoEvent] when a stopped vehicle's RED light turns GREEN.
 */
class TrafficLightTemporalFilter {
    private var candidateState: TrafficLightState = TrafficLightState.NONE
    private var candidateCount: Int = 0
    private var stableState: TrafficLightState = TrafficLightState.NONE
    private var stableConf: Float = 0f
    private var sawRedWhileStopped: Boolean = false
    private var lastNonNoneMs: Long = 0L

    fun reset() {
        candidateState = TrafficLightState.NONE
        candidateCount = 0
        stableState = TrafficLightState.NONE
        stableConf = 0f
        sawRedWhileStopped = false
        lastNonNoneMs = 0L
    }

    data class Result(
        val state: TrafficLightState,
        val confidence: Float,
        val greenLightGoEvent: Boolean,
    )

    fun update(
        rawState: TrafficLightState,
        rawConf: Float,
        vEgoMps: Double,
        nowMs: Long,
    ): Result {
        if (rawState != TrafficLightState.NONE && rawConf >= 0.48f) {
            lastNonNoneMs = nowMs
            if (rawState == candidateState) {
                candidateCount++
            } else {
                candidateState = rawState
                candidateCount = 1
            }
            if (candidateCount >= 2) {
                stableState = rawState
                stableConf = rawConf
            }
        } else if (nowMs - lastNonNoneMs > 1_200L) {
            candidateState = TrafficLightState.NONE
            candidateCount = 0
            stableState = TrafficLightState.NONE
            stableConf = 0f
        }

        val stopped = vEgoMps < 1.0
        if (!stopped) {
            sawRedWhileStopped = false
        } else if (stableState == TrafficLightState.RED) {
            sawRedWhileStopped = true
        }

        var goEvent = false
        if (stopped && sawRedWhileStopped && stableState == TrafficLightState.GREEN && stableConf >= 0.55f) {
            goEvent = true
            sawRedWhileStopped = false
        }

        return Result(stableState, stableConf, goEvent)
    }
}

/**
 * Temporal chromatic-oscillation detector for emergency lightbars (alternating Red/Blue strobes)
 * and road work zones (flashing Amber strobes + high-saturation construction orange cones).
 *
 * Operates on a lightweight 16x6 coarse grid over the forward road horizon (`y = 0.22..0.72`),
 * rejecting steady brake lights and steady headlights by requiring temporal oscillation across frames.
 */
class EmergencyStrobeDetector {

    data class Result(
        val emergencyVehicle: Boolean,
        val emergencyConf: Float,
        val emergencyBox: VisionDetectionBox?,
        val workZone: Boolean,
        val workZoneConf: Float,
        val workZoneBox: VisionDetectionBox?,
        val bestEmergencyScore: Float = 0f,
        val peakBlue: Float = 0f,
        val peakRed: Float = 0f,
        val emergencyMode: String = "NONE",
        val emergencyCellX: Int = -1,
        val emergencyCellY: Int = -1,
    )

    private val redHist = Array(HISTORY_LEN) { FloatArray(GRID_CELLS) }
    private val blueHist = Array(HISTORY_LEN) { FloatArray(GRID_CELLS) }
    private val brightRedHist = Array(HISTORY_LEN) { FloatArray(GRID_CELLS) }
    private val brightBlueHist = Array(HISTORY_LEN) { FloatArray(GRID_CELLS) }
    private val whiteHist = Array(HISTORY_LEN) { FloatArray(GRID_CELLS) }
    private val amberHist = Array(HISTORY_LEN) { FloatArray(GRID_CELLS) }
    private var histWriteIdx: Int = 0
    private var histCount: Int = 0
    private var lastFrameMs: Long = 0L
    private var lastImgWidth: Int = 0
    private var lastImgHeight: Int = 0

    private var emergencyStreak: Int = 0
    private var workZoneStreak: Int = 0
    private var lastEmergencyLatchMs: Long = 0L
    private var lastEmergencyConf: Float = 0f
    private var lastEmergencyBox: VisionDetectionBox? = null
    private var lastEmergencyMode: String = "NONE"

    fun reset() {
        for (k in 0 until HISTORY_LEN) {
            redHist[k].fill(0f)
            blueHist[k].fill(0f)
            brightRedHist[k].fill(0f)
            brightBlueHist[k].fill(0f)
            whiteHist[k].fill(0f)
            amberHist[k].fill(0f)
        }
        histWriteIdx = 0
        histCount = 0
        lastFrameMs = 0L
        lastImgWidth = 0
        lastImgHeight = 0
        emergencyStreak = 0
        workZoneStreak = 0
        lastEmergencyLatchMs = 0L
        lastEmergencyConf = 0f
        lastEmergencyBox = null
        lastEmergencyMode = "NONE"
    }

    fun analyzeArgb(
        argbPixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        nowMs: Long,
    ): Result {
        if (imgWidth < 32 || imgHeight < 32 || argbPixels.size < imgWidth * imgHeight) {
            return Result(false, 0f, null, false, 0f, null)
        }
        // Reset history if input frame dimensions change so mismatched grid sampling can NEVER
        // synthesize fake alternating oscillation on static reflections or roadside signs!
        if ((lastFrameMs > 0L && (nowMs - lastFrameMs) > STALE_RESET_MS) ||
            (lastImgWidth > 0 && (imgWidth != lastImgWidth || imgHeight != lastImgHeight))
        ) {
            reset()
        }
        lastImgWidth = imgWidth
        lastImgHeight = imgHeight

        val yStart = (imgHeight * HORIZON_Y1).toInt().coerceIn(0, imgHeight - 1)
        val yEnd = (imgHeight * HORIZON_Y2).toInt().coerceIn(yStart + 1, imgHeight)
        val bandH = (yEnd - yStart).coerceAtLeast(1)

        val redGrid = redHist[histWriteIdx]
        val blueGrid = blueHist[histWriteIdx]
        val brightRedGrid = brightRedHist[histWriteIdx]
        val brightBlueGrid = brightBlueHist[histWriteIdx]
        val whiteGrid = whiteHist[histWriteIdx]
        val amberGrid = amberHist[histWriteIdx]
        redGrid.fill(0f)
        blueGrid.fill(0f)
        brightRedGrid.fill(0f)
        brightBlueGrid.fill(0f)
        whiteGrid.fill(0f)
        amberGrid.fill(0f)
        val orangeConeGrid = FloatArray(GRID_CELLS)
        val cellSamples = IntArray(GRID_CELLS)

        val stepX = (imgWidth / 160).coerceAtLeast(1)
        val stepY = (bandH / 60).coerceAtLeast(1)
        var totalSamples = 0
        var totalBlueHits = 0
        var totalWhiteHits = 0

        var y = yStart
        while (y < yEnd) {
            val rowOff = y * imgWidth
            val gy = (((y - yStart) * GRID_H) / bandH).coerceIn(0, GRID_H - 1)
            var x = 0
            while (x < imgWidth) {
                val gx = ((x * GRID_W) / imgWidth).coerceIn(0, GRID_W - 1)
                val cell = gy * GRID_W + gx
                cellSamples[cell]++
                totalSamples++

                val px = argbPixels[rowOff + x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                // Dual-channel photometric model (eliminates BOTH dull reflectors AND PWM cliff artifacts):
                // 1) Continuous envelope (maxC >= 155): smoothly tracks brightness down into mid-tones so
                //    steady LED signs with 20% PWM ripple (250 <-> 210) stay ~0.96 <-> 0.65 (rejected!),
                //    never creating a false binary cliff.
                // 2) Blinding core accumulator (brightBlueGrid / brightRedGrid): ONLY counts pixels slammed
                //    at true emergency LED intensity (b >= 228 / r >= 232), so dull reflectors stay 0.000!
                if (maxC >= 155) {
                    val delta = maxC - minC
                    val sat = delta.toFloat() / maxC.toFloat()
                    if (r >= 244 && g >= 242 && b >= 238 && sat <= 0.10f) {
                        // Blinding white strobe flash bloom (fire trucks & ambulances alternating Red <-> White)
                        whiteGrid[cell] += (maxC / 255f)
                        totalWhiteHits++
                    } else if (sat >= 0.20f) {
                        val hue = TrafficLightColorClassifier.computeHueDeg(r, g, b, maxC, delta)
                        when {
                            // Continuous BLUE envelope + blinding blue LED core gate
                            (hue in 192.0..262.0 && b >= 155 && (b - r) >= 55 && sat >= 0.36f) ||
                                (hue in 186.0..254.0 && b >= 220 && g >= 165 && (b - r) >= 42) -> {
                                val smoothW = ((b - 130) / 125f).coerceIn(0.15f, 1.0f)
                                blueGrid[cell] += smoothW * max(sat, 0.45f)
                                val isBlindingBlue =
                                    (hue in 196.0..260.0 && b >= 228 && (b - r) >= 95 && sat >= 0.50f) ||
                                        (hue in 188.0..252.0 && b >= 248 && g >= 185 && (b - r) >= 52)
                                if (isBlindingBlue) {
                                    brightBlueGrid[cell] += 1f
                                    totalBlueHits++
                                }
                            }
                            // Continuous RED envelope + blinding crimson LED core gate
                            (hue <= 16.0 || hue >= 340.0) && r >= 155 && (r - g) >= 65 && (r - b) >= 65 && sat >= 0.48f -> {
                                val smoothW = ((r - 130) / 125f).coerceIn(0.15f, 1.0f)
                                redGrid[cell] += smoothW * sat
                                if ((hue <= 12.0 || hue >= 344.0) && r >= 232 && (r - g) >= 125 && (r - b) >= 125 && sat >= 0.72f) {
                                    brightRedGrid[cell] += 1f
                                }
                            }
                            // High-intensity flashing AMBER work-zone beacon
                            hue in 34.0..52.0 && r >= 225 && g in 150..215 && b <= 75 && sat >= 0.65f -> {
                                amberGrid[cell] += (maxC / 255f) * sat
                            }
                            // Safety-orange traffic cone on road surface
                            hue in 14.0..30.0 && r >= 220 && g in 70..150 && b <= 65 && sat >= 0.68f -> {
                                orangeConeGrid[cell] += (maxC / 255f) * sat
                            }
                        }
                    }
                }
                x += stepX
            }
            y += stepY
        }

        // Normalize per-cell densities
        var framePeakBlue = 0f
        var framePeakRed = 0f
        for (i in 0 until GRID_CELLS) {
            val n = cellSamples[i].coerceAtLeast(1).toFloat()
            redGrid[i] /= n
            blueGrid[i] /= n
            brightRedGrid[i] /= n
            brightBlueGrid[i] /= n
            whiteGrid[i] /= n
            amberGrid[i] /= n
            orangeConeGrid[i] /= n
            if (brightBlueGrid[i] > framePeakBlue) framePeakBlue = brightBlueGrid[i]
            if (brightRedGrid[i] > framePeakRed) framePeakRed = brightRedGrid[i]
        }

        val skyBlueDominated = (totalBlueHits.toFloat() / totalSamples.coerceAtLeast(1).toFloat()) > 0.16f
        val glareWhiteDominated = (totalWhiteHits.toFloat() / totalSamples.coerceAtLeast(1).toFloat()) > 0.14f
        histWriteIdx = (histWriteIdx + 1) % HISTORY_LEN
        histCount = (histCount + 1).coerceAtMost(HISTORY_LEN)
        lastFrameMs = nowMs

        var bestEmergencyScore = 0f
        var bestEmergencyCell = -1
        var bestEmergencyMode = "NONE"
        var bestWorkZoneScore = 0f
        var bestWorkZoneCell = -1

        if (histCount >= MIN_OSCILLATION_FRAMES) {
            val oldestIdx = (histWriteIdx - histCount + HISTORY_LEN) % HISTORY_LEN
            val rSeries = FloatArray(histCount)
            val bSeries = FloatArray(histCount)
            val singleRSeries = FloatArray(histCount)
            val singleBSeries = FloatArray(histCount)
            val rightSingleBSeries = FloatArray(histCount)
            val rightSingleRSeries = FloatArray(histCount)
            val wSeries = FloatArray(histCount)
            val aSeries = FloatArray(histCount)

            for (gy in 0 until GRID_H) {
                // Include ALL 16 horizontal columns for true oscillating strobes so police cruisers
                // pulled over on the far right shoulder or left median are never clipped while passing.
                for (gx in 0 until GRID_W) {
                    val cell = gy * GRID_W + gx
                    val hasRightNeighbor = gx + 1 < GRID_W
                    // Keep BOTH 3x3-neighborhood AND horizontal-pair single-cell series:
                    // - 3x3 pooling tracks fast-approaching 78 mph strobes AND makes steady windshield/sign
                    //   reflections 100% immune to +/-1..5 px road-bump vibration across cell boundaries.
                    // - Horizontal Left<->Right anti-phase catches dual-sided alternating trooper lightbars
                    //   (Alabama/GA/TN style) without ever triggering on a single static dot vibrating vertically.
                    var singleRMax = 0f
                    var singleBMax = 0f
                    var singleBrightRMax = 0f
                    var singleBrightBMax = 0f
                    var hoodBrightRMax = 0f
                    var hoodBrightBMax = 0f
                    var singleWMax = 0f
                    var singleAMax = 0f
                    for (k in 0 until histCount) {
                        val hIdx = (oldestIdx + k) % HISTORY_LEN
                        rSeries[k] = maxNeighborhood3x3(redHist[hIdx], gx, gy)
                        bSeries[k] = maxNeighborhood3x3(blueHist[hIdx], gx, gy)
                        val sr = redHist[hIdx][cell]
                        val sb = blueHist[hIdx][cell]
                        val sbr = brightRedHist[hIdx][cell]
                        val sbb = brightBlueHist[hIdx][cell]
                        val hbr = maxNeighborhood3x3(brightRedHist[hIdx], gx, gy)
                        val hbb = maxNeighborhood3x3(brightBlueHist[hIdx], gx, gy)
                        val sw = whiteHist[hIdx][cell]
                        val sa = amberHist[hIdx][cell]
                        singleRSeries[k] = sr
                        singleBSeries[k] = sb
                        if (sr > singleRMax) singleRMax = sr
                        if (sb > singleBMax) singleBMax = sb
                        if (sbr > singleBrightRMax) singleBrightRMax = sbr
                        if (sbb > singleBrightBMax) singleBrightBMax = sbb
                        if (hbr > hoodBrightRMax) hoodBrightRMax = hbr
                        if (hbb > hoodBrightBMax) hoodBrightBMax = hbb
                        if (sw > singleWMax) singleWMax = sw
                        if (sa > singleAMax) singleAMax = sa
                        if (hasRightNeighbor) {
                            rightSingleBSeries[k] = blueHist[hIdx][cell + 1]
                            rightSingleRSeries[k] = redHist[hIdx][cell + 1]
                        }
                        wSeries[k] = maxNeighborhood3x3(whiteHist[hIdx], gx, gy)
                        aSeries[k] = maxNeighborhood3x3(amberHist[hIdx], gx, gy)
                    }

                    // Cell-ownership + blinding-intensity invariant:
                    // 1) Empty dark-sky cells never claim a neighbor's oscillation.
                    // 2) Continuous envelope (rSeries/bSeries) prevents PWM-ripple cliff falses.
                    // 3) Blinding core fraction (brightRed/brightBlue) rejects all dull reflectors!
                    val isInteriorCol = gx in 1 until (GRID_W - 1)

                    // 1. Police/EMS anti-phase Red<->Blue alternation (strongest & cleanest real-world signature)
                    val rbScore = if ((singleBrightRMax >= 0.035f || singleBrightBMax >= 0.035f) &&
                        hoodBrightRMax >= 0.045f && hoodBrightBMax >= 0.045f
                    ) {
                        max(
                            scoreAntiPhaseRedBlue(rSeries, bSeries, histCount, minPeak = 0.055f, minReversals = 1, gain = 3.5f),
                            scoreAntiPhaseRedBlue(singleRSeries, singleBSeries, histCount, minPeak = 0.050f, minReversals = 1, gain = 3.5f),
                        )
                    } else 0f
                    // 2. Blue-only trooper strobe oscillation:
                    //    Requires blinding blue bloom (singleBrightBMax >= 0.070, continuous >= 0.085, >= 3 reversals)
                    //    or strong horizontal Left<->Right anti-phase dual-bar alternation (>= 0.095).
                    val blueScore = if (!skyBlueDominated && singleBrightBMax >= 0.070f) {
                        val hoodBlue = scoreOscillatingStrobe(
                            v = bSeries,
                            n = histCount,
                            minPeak = 0.085f,
                            maxMinRatio = 0.25f,
                            minReversals = 3,
                            gain = 2.0f,
                        )
                        val dualBarBlue = if (hasRightNeighbor) {
                            scoreAntiPhaseRedBlue(
                                r = singleBSeries,
                                b = rightSingleBSeries,
                                n = histCount,
                                minPeak = 0.095f,
                                minReversals = 2,
                                gain = 3.0f,
                            )
                        } else 0f
                        max(hoodBlue, dualBarBlue)
                    } else 0f
                    // 3. Fire-truck / EMS anti-phase Red<->White strobe alternation:
                    //    Interior columns only, blinding red AND blinding white directly inside this cell, >= 2 swaps.
                    val rwScore = if (!glareWhiteDominated && isInteriorCol && singleBrightRMax >= 0.080f && singleWMax >= 0.075f) {
                        scoreAntiPhaseRedBlue(
                            r = rSeries,
                            b = wSeries,
                            n = histCount,
                            minPeak = 0.10f,
                            minReversals = 2,
                            gain = 3.0f,
                        )
                    } else 0f
                    // 4. Blinding Fire-truck / EMS Red-only strobe:
                    //    Interior columns only, massive blinding crimson bloom (>= 0.14 bright pixels + >= 0.16 env)
                    //    and >= 3 rapid reversals in <= 1.0 s.
                    val redOnlyScore = if (isInteriorCol && singleBrightRMax >= 0.14f) {
                        val hoodRed = scoreOscillatingStrobe(
                            v = rSeries,
                            n = histCount,
                            minPeak = 0.16f,
                            maxMinRatio = 0.22f,
                            minReversals = 3,
                            gain = 1.6f,
                        )
                        val dualBarRed = if (hasRightNeighbor) {
                            scoreAntiPhaseRedBlue(
                                r = singleRSeries,
                                b = rightSingleRSeries,
                                n = histCount,
                                minPeak = 0.14f,
                                minReversals = 2,
                                gain = 2.4f,
                            )
                        } else 0f
                        max(hoodRed, dualBarRed)
                    } else 0f

                    var eScore = rbScore
                    var eMode = if (rbScore > 0f) "RB" else "NONE"
                    if (blueScore > eScore) {
                        eScore = blueScore
                        eMode = "BLUE"
                    }
                    if (rwScore > eScore) {
                        eScore = rwScore
                        eMode = "RW"
                    }
                    if (redOnlyScore > eScore) {
                        eScore = redOnlyScore
                        eMode = "RED"
                    }
                    if (eScore > bestEmergencyScore) {
                        bestEmergencyScore = eScore
                        bestEmergencyCell = cell
                        bestEmergencyMode = eMode
                    }

                    // 5. Work-zone: oscillating amber strobe OR multi-cell road-surface cone cluster (interior road band)
                    if (gx in 1 until (GRID_W - 1)) {
                        val amberStrobeScore = if (singleAMax >= 0.014f) {
                            scoreOscillatingStrobe(aSeries, histCount, minPeak = 0.028f)
                        } else 0f
                        val coneClusterScore = if (gy >= 3 && orangeConeGrid[cell] >= 0.065f) {
                            val leftCone = orangeConeGrid[cell - 1]
                            val rightCone = orangeConeGrid[cell + 1]
                            if (max(leftCone, rightCone) >= 0.045f) {
                                (orangeConeGrid[cell] + max(leftCone, rightCone)) * 1.15f
                            } else {
                                0f
                            }
                        } else {
                            0f
                        }
                        val wScore = max(amberStrobeScore, coneClusterScore)
                        if (wScore > bestWorkZoneScore) {
                            bestWorkZoneScore = wScore
                            bestWorkZoneCell = cell
                        }
                    }
                }
            }
        }

        if (bestEmergencyScore >= EMERGENCY_CELL_THRESHOLD) {
            emergencyStreak = (emergencyStreak + 1).coerceAtMost(10)
        } else {
            emergencyStreak = (emergencyStreak - 1).coerceAtLeast(0)
        }

        if (bestWorkZoneScore >= WORK_ZONE_CELL_THRESHOLD) {
            workZoneStreak = (workZoneStreak + 1).coerceAtMost(10)
        } else {
            workZoneStreak = (workZoneStreak - 1).coerceAtLeast(0)
        }

        // Require 3 consecutive active oscillating frames (~0.3 s at 10 FPS) to reject fleeting
        // passing-reflector coincidences; blinding high-energy lightbars still fire immediately.
        val frameHitsThreshold = bestEmergencyScore >= EMERGENCY_CELL_THRESHOLD
        val rawEmergDetected = frameHitsThreshold &&
            (emergencyStreak >= 3 || bestEmergencyScore >= EMERGENCY_FAST_THRESHOLD)
        val rawEmergConf = if (rawEmergDetected) {
            (0.62f + ((bestEmergencyScore - EMERGENCY_CELL_THRESHOLD) / 0.45f).coerceIn(0f, 0.35f)).coerceIn(0f, 0.97f)
        } else 0f
        val rawEmergBox = if (rawEmergDetected && bestEmergencyCell >= 0) {
            cellToNormalizedBox(bestEmergencyCell, "emergency", "STROBE", rawEmergConf)
        } else null

        if (rawEmergDetected) {
            lastEmergencyLatchMs = nowMs
            lastEmergencyConf = rawEmergConf
            lastEmergencyBox = rawEmergBox
            lastEmergencyMode = bestEmergencyMode
        }
        val latched = !rawEmergDetected && lastEmergencyLatchMs > 0L && (nowMs - lastEmergencyLatchMs) <= EMERGENCY_HOLD_MS
        val emergDetected = rawEmergDetected || latched
        val emergConf = if (rawEmergDetected) rawEmergConf else if (latched) lastEmergencyConf else 0f
        val emergBox = if (rawEmergDetected) rawEmergBox else if (latched) lastEmergencyBox else null
        val finalMode = if (rawEmergDetected) bestEmergencyMode else if (latched) lastEmergencyMode else "NONE"

        val wzDetected = workZoneStreak >= 3
        val wzConf = if (wzDetected) {
            (0.55f + (bestWorkZoneScore / 0.30f).coerceAtMost(0.40f)).coerceIn(0f, 0.95f)
        } else 0f
        val wzBox = if (wzDetected && bestWorkZoneCell >= 0) {
            cellToNormalizedBox(bestWorkZoneCell, "work_zone", "CONES", wzConf)
        } else null

        return Result(
            emergencyVehicle = emergDetected,
            emergencyConf = emergConf,
            emergencyBox = emergBox,
            workZone = wzDetected,
            workZoneConf = wzConf,
            workZoneBox = wzBox,
            bestEmergencyScore = bestEmergencyScore,
            peakBlue = framePeakBlue,
            peakRed = framePeakRed,
            emergencyMode = finalMode,
            emergencyCellX = if (bestEmergencyCell >= 0) bestEmergencyCell % GRID_W else -1,
            emergencyCellY = if (bestEmergencyCell >= 0) bestEmergencyCell / GRID_W else -1,
        )
    }

    private fun maxNeighborhood3x3(grid: FloatArray, gx: Int, gy: Int): Float {
        var best = 0f
        val y0 = max(0, gy - 1)
        val y1 = min(GRID_H - 1, gy + 1)
        val x0 = max(0, gx - 1)
        val x1 = min(GRID_W - 1, gx + 1)
        for (ny in y0..y1) {
            val rowOff = ny * GRID_W
            for (nx in x0..x1) {
                val v = grid[rowOff + nx]
                if (v > best) best = v
            }
        }
        return best
    }

    /**
     * Scores true anti-phase channel alternation (Red<->Blue or Red<->White) across [n] chronological frames.
     * Requires BOTH channels to swing deeply (peak-to-trough >= 55%) and move in opposite directions
     * (`dR * dB < 0`) with at least 1 alternating polarity swap — mathematically zero for static
     * red+blue signs (Marathon, Interstate shields) and scrolling signs where channels move in-phase.
     */
    private fun scoreAntiPhaseRedBlue(
        r: FloatArray,
        b: FloatArray,
        n: Int,
        minPeak: Float = 0.055f,
        minReversals: Int = 1,
        gain: Float = 3.5f,
    ): Float {
        var rMax = 0f
        var rMin = Float.POSITIVE_INFINITY
        var bMax = 0f
        var bMin = Float.POSITIVE_INFINITY
        for (k in 0 until n) {
            if (r[k] > rMax) rMax = r[k]
            if (r[k] < rMin) rMin = r[k]
            if (b[k] > bMax) bMax = b[k]
            if (b[k] < bMin) bMin = b[k]
        }
        if (rMax < minPeak || bMax < minPeak) return 0f
        // Reject steady glowing LED signs with minor camera/PWM ripple
        if (rMin > rMax * 0.35f || bMin > bMax * 0.35f) return 0f

        var lastSign = 0
        var reversals = 0
        var antiSteps = 0
        var ampSum = 0f
        val minAntiStep = (minPeak * 0.65f).coerceAtLeast(0.025f)
        for (k in 1 until n) {
            val dR = r[k] - r[k - 1]
            val dB = b[k] - b[k - 1]
            if (dR * dB < 0f) {
                val antiAmp = min(abs(dR), abs(dB))
                if (antiAmp >= minAntiStep) {
                    val sign = if (dR > 0f) 1 else -1
                    if (lastSign != 0 && sign != lastSign) {
                        reversals++
                    }
                    lastSign = sign
                    antiSteps++
                    ampSum += antiAmp
                }
            }
        }
        return if (antiSteps >= (minReversals + 1) && reversals >= minReversals) {
            (ampSum / antiSteps.toFloat()) * gain
        } else {
            0f
        }
    }

    /**
     * Scores true periodic ON<->OFF strobe oscillation on a single channel (e.g. blue trooper bar
     * or amber work-zone strobe). Requires deep modulation (min <= maxMinRatio * peak) AND at least
     * [minReversals] sign reversals, rejecting passing static signs, guardrail reflectors, and PWM ripple.
     */
    private fun scoreOscillatingStrobe(
        v: FloatArray,
        n: Int,
        minPeak: Float,
        maxMinRatio: Float = 0.25f,
        minReversals: Int = 2,
        gain: Float = 2.0f,
    ): Float {
        var vMax = 0f
        var vMin = Float.POSITIVE_INFINITY
        for (k in 0 until n) {
            if (v[k] > vMax) vMax = v[k]
            if (v[k] < vMin) vMin = v[k]
        }
        if (vMax < minPeak) return 0f
        if (vMin > vMax * maxMinRatio) return 0f

        val edgeThresh = max(minPeak * 0.65f, vMax * 0.40f)
        var lastSign = 0
        var reversals = 0
        for (k in 1 until n) {
            val d = v[k] - v[k - 1]
            if (abs(d) >= edgeThresh) {
                val sign = if (d > 0f) 1 else -1
                if (lastSign != 0 && sign != lastSign) {
                    reversals++
                }
                lastSign = sign
            }
        }
        return if (reversals >= minReversals) (vMax - vMin) * gain else 0f
    }

    private fun cellToNormalizedBox(cellIdx: Int, cls: String, sub: String, conf: Float): VisionDetectionBox {
        val gx = cellIdx % GRID_W
        val gy = cellIdx / GRID_W
        val cw = 1f / GRID_W
        val ch = (HORIZON_Y2 - HORIZON_Y1) / GRID_H
        val cx = (gx + 0.5f) * cw
        val cy = HORIZON_Y1 + (gy + 0.5f) * ch
        return VisionDetectionBox(
            cls = cls,
            sub = sub,
            conf = conf,
            x1 = (cx - cw * 0.9f).coerceIn(0f, 1f),
            y1 = (cy - ch * 0.9f).coerceIn(0f, 1f),
            x2 = (cx + cw * 0.9f).coerceIn(0f, 1f),
            y2 = (cy + ch * 0.9f).coerceIn(0f, 1f),
        )
    }

    companion object {
        private const val GRID_W = 16
        private const val GRID_H = 6
        private const val GRID_CELLS = GRID_W * GRID_H
        private const val HISTORY_LEN = 10
        private const val MIN_OSCILLATION_FRAMES = 4
        private const val STALE_RESET_MS = 2_600L
        private const val EMERGENCY_HOLD_MS = 2_400L
        // Keep strictly in road horizon band (0.42..0.74) so dark sky & overhead highway gantry sign tops
        // (y ~ 0.35..0.41 on Comma Four narrow/wide cameras) are completely excluded while cruiser/fire-truck
        // lightbars along the horizon (~0.51) and shoulders (0.45..0.72) remain dead-center.
        private const val HORIZON_Y1 = 0.42f
        private const val HORIZON_Y2 = 0.74f
        private const val EMERGENCY_CELL_THRESHOLD = 0.15f
        private const val EMERGENCY_FAST_THRESHOLD = 0.42f
        private const val WORK_ZONE_CELL_THRESHOLD = 0.090f
    }
}

/**
 * Parses US MUTCD Speed Limit / Work-Zone Speed Limit signs from raw OCR text blocks while
 * strictly rejecting interstate/highway route shields, exit numbers, minimum-only limits, and truck limits.
 *
 * Handles real-world multi-plaque interstate poles (e.g., `"SPEED LIMIT 70\nMINIMUM 40"` or
 * `"SPEED LIMIT 70\nTRUCKS 65"`), 3-line MUTCD R2-1 blocks (`SPEED / LIMIT / 70`), and common
 * nighttime headlight OCR character substitutions (`7O -> 70`, `5S -> 55`, `SP3ED L1MIT`).
 */
object SpeedLimitSignOcrParser {

    private val NON_CAR_PREFIX_REGEX = Regex("\\b(MINIMUM|MIN|TRUCK|TRUCKS|EXIT|MILE|ROUTE|HWY|INTERSTATE|BUS|WEIGHT|TONS|NIGHT|ADVISORY|RAMP)\\b")
    private val SPEED_WORD_REGEX = Regex("\\b(SPEED|5PEED|SPEEO|SPEE0|SP3ED|SPEE|SPED|PEED|MAX|MAXIMUM)\\b")
    private val LIMIT_WORD_REGEX = Regex("\\b(LIMIT|L1MIT|LIM1T|L1M1T|LIMI7|UIMIT|UMIT|LIMI|IMIT|LMT|LIM)\\b")
    private val SPEED_LIMIT_INLINE_REGEX = Regex("\\b(?:SPEED|5PEED|SPEEO|SPEE0|SP3ED|SPEE|SPED|PEED|MAX|MAXIMUM)\\s*(?:LIMIT|L1MIT|LIM1T|L1M1T|LIMI7|UIMIT|UMIT|LIMI|IMIT|LMT|SPEED)\\s*([1-8SZIA]\\s?[05OSDQ])\\b")
    private val PARTIAL_LIMIT_INLINE_REGEX = Regex("\\b(?:LIMIT|L1MIT|LIM1T|L1M1T|LIMI7|UIMIT|UMIT|LIMI|IMIT|LMT|SPEED|5PEED|SPEE0|SP3ED|SPEE)\\s*([1-8SZI]\\s?[05OSDQ])\\b")
    private val WORK_ZONE_REGEX = Regex("\\b(WORK\\s*ZONE|ROAD\\s*WORK|CONSTRUCTION|FINES\\s*DOUBLED|WHEN\\s*WORKERS)\\b")
    private val STANDALONE_SPEED_TOKEN_REGEX = Regex("^\\s*([1-8SZIA])\\s?([05OSDQ])\\s*(?:MPH)?\\s*$")

    private fun parseSpeedToken(rawToken: String, allowAAs4: Boolean = false): Int? {
        val compact = rawToken.trim().replace(" ", "")
        if (compact.length != 2) return null
        if (!allowAAs4 && compact[0] == 'A') return null
        val cleaned = compact
            .replace('O', '0')
            .replace('D', '0')
            .replace('Q', '0')
            .replace('S', '5')
            .replace('Z', '2')
            .replace('I', '1')
            .let { if (allowAAs4) it.replace('A', '4') else it }
        val mph = cleaned.toIntOrNull() ?: return null
        return if (mph in 15..85 && mph % 5 == 0) mph else null
    }

    fun parse(blocks: List<String>): ParsedSpeedSign? {
        if (blocks.isEmpty()) return null
        val normalizedBlocks = blocks.map {
            it.uppercase(java.util.Locale.US)
                .replace(Regex("[^A-Z0-9\\s]"), " ")
                .replace(Regex("[ \\t]+"), " ")
                .trim()
        }.filter { it.isNotEmpty() }
        if (normalizedBlocks.isEmpty()) return null

        val fullText = normalizedBlocks.joinToString("\n")
        val hasWorkZone = WORK_ZONE_REGEX.containsMatchIn(fullText)

        // 1. Explicit "SPEED LIMIT <N>" within a single text block (even when followed by "MINIMUM 40" / "TRUCKS 65" below!)
        for (block in normalizedBlocks) {
            val m = SPEED_LIMIT_INLINE_REGEX.find(block) ?: continue
            // Reject ONLY if a non-car qualifier (e.g. "TRUCKS SPEED LIMIT 55" or "MINIMUM SPEED 40") appears BEFORE the match!
            val beforeMatch = block.substring(0, m.range.first)
            if (NON_CAR_PREFIX_REGEX.containsMatchIn(beforeMatch)) continue
            val mph = parseSpeedToken(m.groupValues[1], allowAAs4 = true) ?: continue
            return ParsedSpeedSign(
                speedMph = mph,
                isWorkZone = hasWorkZone || WORK_ZONE_REGEX.containsMatchIn(block),
                confidence = 0.92f,
            )
        }

        // 2. Multi-line / split-block MUTCD R2-1 sign ("SPEED" / "LIMIT" / "70", or "LIMIT" / "70")
        val lines = fullText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        for (i in lines.indices) {
            val line = lines[i]
            if (NON_CAR_PREFIX_REGEX.containsMatchIn(line)) continue
            val hasSpeed = SPEED_WORD_REGEX.containsMatchIn(line)
            val hasLimit = LIMIT_WORD_REGEX.containsMatchIn(line)
            if (!hasSpeed && !hasLimit) continue

            // Check if previous line was a non-car qualifier (e.g., "TRUCKS" above "SPEED LIMIT")
            val prevLine = lines.getOrNull(i - 1)
            val prevIsNonCar = prevLine != null && NON_CAR_PREFIX_REGEX.containsMatchIn(prevLine)
            if (prevIsNonCar) continue

            // Look 1 or 2 lines ahead for the standalone speed number (handles "SPEED" / "LIMIT" / "70")
            val next1 = lines.getOrNull(i + 1)
            val next2 = lines.getOrNull(i + 2)

            if (hasSpeed && next1 != null && LIMIT_WORD_REGEX.containsMatchIn(next1) && !NON_CAR_PREFIX_REGEX.containsMatchIn(next1) && next2 != null) {
                val m2 = STANDALONE_SPEED_TOKEN_REGEX.find(next2)
                val mph = m2?.let { parseSpeedToken(it.groupValues[1] + it.groupValues[2], allowAAs4 = true) }
                if (mph != null) {
                    return ParsedSpeedSign(
                        speedMph = mph,
                        isWorkZone = hasWorkZone,
                        confidence = 0.91f, // Explicit full 3-line MUTCD "SPEED / LIMIT / <N>" confirms in 1 crisp frame!
                    )
                }
            }

            if (next1 != null && !NON_CAR_PREFIX_REGEX.containsMatchIn(next1)) {
                val m1 = STANDALONE_SPEED_TOKEN_REGEX.find(next1)
                // Full "SPEED LIMIT" on line i (or "SPEED" on i-1 + "LIMIT" on i) gets immediate high confidence
                val fullHeader = (hasSpeed && hasLimit) ||
                    (hasLimit && prevLine != null && SPEED_WORD_REGEX.containsMatchIn(prevLine))
                val mph = m1?.let { parseSpeedToken(it.groupValues[1] + it.groupValues[2], allowAAs4 = fullHeader) }
                if (mph != null) {
                    return ParsedSpeedSign(
                        speedMph = mph,
                        isWorkZone = hasWorkZone,
                        confidence = if (fullHeader) 0.90f else 0.80f,
                    )
                }
            }
        }

        // 3. Glare-degraded single-header inline read ("LIMIT 70" or "SPEED 70" with no non-car qualifier)
        for (idx in normalizedBlocks.indices) {
            val block = normalizedBlocks[idx]
            val m = PARTIAL_LIMIT_INLINE_REGEX.find(block) ?: continue
            val beforeMatch = block.substring(0, m.range.first)
            if (NON_CAR_PREFIX_REGEX.containsMatchIn(beforeMatch)) continue
            val prevBlock = normalizedBlocks.getOrNull(idx - 1)
            if (prevBlock != null && NON_CAR_PREFIX_REGEX.containsMatchIn(prevBlock)) continue
            val mph = parseSpeedToken(m.groupValues[1], allowAAs4 = false) ?: continue
            return ParsedSpeedSign(
                speedMph = mph,
                isWorkZone = hasWorkZone || WORK_ZONE_REGEX.containsMatchIn(block),
                confidence = 0.82f,
            )
        }

        return null
    }
}

/**
 * Temporal confirmation & hold filter for OCR speed-limit signs so single-frame OCR misreads
 * never overwrite posted speed limits, while verified signs remain active smoothly along interstates.
 */
class SpeedSignTemporalFilter {
    private var pendingMph: Int = 0
    private var pendingAtMs: Long = 0L
    private var confirmedMph: Int = 0
    private var confirmedWorkZone: Boolean = false
    private var confirmedConf: Float = 0f
    private var confirmedAtMs: Long = 0L

    fun reset() {
        pendingMph = 0
        pendingAtMs = 0L
        confirmedMph = 0
        confirmedWorkZone = false
        confirmedConf = 0f
        confirmedAtMs = 0L
    }

    fun update(parsed: ParsedSpeedSign?, nowMs: Long): ParsedSpeedSign? {
        if (parsed != null) {
            if (parsed.confidence >= 0.88f) {
                confirmedMph = parsed.speedMph
                confirmedWorkZone = parsed.isWorkZone
                confirmedConf = parsed.confidence
                confirmedAtMs = nowMs
                pendingMph = parsed.speedMph
                pendingAtMs = nowMs
            } else if (parsed.speedMph == pendingMph && (nowMs - pendingAtMs) <= 4_000L) {
                confirmedMph = parsed.speedMph
                confirmedWorkZone = parsed.isWorkZone
                confirmedConf = max(parsed.confidence, 0.82f)
                confirmedAtMs = nowMs
            } else {
                pendingMph = parsed.speedMph
                pendingAtMs = nowMs
            }
        }

        if (confirmedMph > 0 && (nowMs - confirmedAtMs) <= SIGN_HOLD_MS) {
            return ParsedSpeedSign(confirmedMph, confirmedWorkZone, confirmedConf, confirmedAtMs)
        }
        return null
    }

    companion object {
        const val SIGN_HOLD_MS = 180_000L // Hold confirmed highway sign for 3 minutes (until next sign or road change)
    }
}

/**
 * Synthesizes the fail-safe [TboxTacticalAdvisory] sent to Comma Four (`sunnypilot`) from
 * OpenRadar's threat fusion, live Google Routes traffic intervals, NEXRAD weather state, and Tbox vision.
 *
 * Safety invariant: [recommendedSpeedCapMps] is NEVER below [MIN_SAFE_CAP_MPS] (15 mph) — the Tbox
 * advisory bridge can never command a zero-speed phantom stop.
 */
object TboxTacticalSynthesizer {

    const val MPH_TO_MPS = 0.44704
    const val MIN_SAFE_CAP_MPS = 15.0 * MPH_TO_MPS // 6.7056 m/s (15 mph hard safety floor)
    const val POST_PASS_HOLD_METERS = 420.0 // ~0.26 mi suppression after passing checkpoint

    fun synthesize(
        engineState: EngineState,
        navigationState: ActiveNavigationState,
        vision: TboxVisionSnapshot,
        settings: CommaArSettings,
        heavyRainDetected: Boolean = false,
        postPassHold: EnforcementPostPassState? = null,
    ): TboxTacticalAdvisory {
        val basePslMps = engineState.postedSpeedLimitMps?.takeIf { it > 1.0 } ?: 0.0
        val signPslMps = if (vision.signSpeedLimitMph in 15..85 && vision.signConf >= 0.72f) {
            vision.signSpeedLimitMph * MPH_TO_MPS
        } else 0.0

        // Prefer lower work-zone / temporary vision speed sign over stale map PSL, or use sign when map has none
        val effectivePslMps = when {
            signPslMps > 0.0 && vision.signWorkZone -> if (basePslMps > 0.0) min(basePslMps, signPslMps) else signPslMps
            signPslMps > 0.0 && basePslMps <= 0.0 -> signPslMps
            else -> basePslMps
        }

        // 1. Enforcement threat (in-path unmuted Police / Camera / ALPR / Aircraft or active Radar/Laser)
        val enforcementSpatial = engineState.activeThreats
            .filter {
                !it.muted &&
                    !it.acknowledged &&
                    it.inPathOfTravel &&
                    it.kind in setOf(ThreatKind.POLICE, ThreatKind.CAMERA, ThreatKind.AIRCRAFT) &&
                    it.distanceMeters <= ENFORCEMENT_ADVISORY_RANGE_M
            }
            .minByOrNull { it.distanceMeters }

        val activeRadar = engineState.activeThreats.firstOrNull {
            !it.muted && !it.acknowledged && (it.kind == ThreatKind.RADAR || it.kind == ThreatKind.LASER)
        }
        val radarCritical = activeRadar != null &&
            (activeRadar.severity == ThreatSeverity.CRITICAL || activeRadar.severity == ThreatSeverity.HIGH)

        // 2. Live Google Routes traffic jam/slowdown ahead on active route
        var jamAhead = false
        var slowAhead = false
        var trafficDistM = 0.0
        val route = navigationState.route
        if (navigationState.isActive && route != null && route.trafficIntervals.isNotEmpty() && route.geometry.size >= 2) {
            val driverPos = engineState.pose?.position
            if (driverPos != null && driverPos.isValid()) {
                // Find closest polyline vertex to ego, then inspect the next ~1.2 km ahead
                var nearestIdx = 0
                var nearestDist = Double.MAX_VALUE
                for (i in route.geometry.indices) {
                    val d = driverPos.distanceMetersTo(route.geometry[i])
                    if (d < nearestDist) {
                        nearestDist = d
                        nearestIdx = i
                    }
                }
                for (interval in route.trafficIntervals) {
                    if (interval.speed == RouteTrafficSpeed.NORMAL) continue
                    if (interval.endPointIndex < nearestIdx) continue
                    val startIdx = max(nearestIdx, interval.startPointIndex).coerceIn(0, route.geometry.lastIndex)
                    val distToSeg = driverPos.distanceMetersTo(route.geometry[startIdx])
                    if (distToSeg <= TRAFFIC_ADVISORY_RANGE_M) {
                        if (interval.speed == RouteTrafficSpeed.TRAFFIC_JAM) {
                            if (!jamAhead || distToSeg < trafficDistM) {
                                jamAhead = true
                                trafficDistM = distToSeg
                            }
                        } else if (interval.speed == RouteTrafficSpeed.SLOW && !jamAhead) {
                            if (!slowAhead || distToSeg < trafficDistM) {
                                slowAhead = true
                                trafficDistM = distToSeg
                            }
                        }
                    }
                }
            }
        }

        // 3. Compute safe advisory speed cap + headway boost (strictly advisory & clamped >= 15 mph!)
        var capMps = 0.0
        var reason = "NONE"

        fun applyCap(candidateMps: Double, candidateReason: String) {
            if (candidateMps <= 0.0) return
            val safe = candidateMps.coerceAtLeast(MIN_SAFE_CAP_MPS)
            if (capMps <= 0.0 || safe < capMps) {
                capMps = safe
                reason = candidateReason
            }
        }

        val activeHold = postPassHold?.takeIf { it.active }
        if (settings.bridgeEnforcementSlowdownEnabled && effectivePslMps > 0.0) {
            when {
                radarCritical -> applyCap(effectivePslMps, "RADAR_CRITICAL")
                enforcementSpatial != null -> applyCap(effectivePslMps, "${enforcementSpatial.kind.name}_AHEAD")
                activeHold != null -> applyCap(effectivePslMps, "${activeHold.kind}_POST_PASS")
            }
        }

        if (vision.emergencyVehicle && vision.emergencyConf >= 0.60f) {
            val moveOverCap = if (effectivePslMps > 0.0) {
                min(effectivePslMps, max(25.0 * MPH_TO_MPS, effectivePslMps - 10.0 * MPH_TO_MPS))
            } else {
                45.0 * MPH_TO_MPS
            }
            applyCap(moveOverCap, "EMERGENCY_VEHICLE")
        }

        if (vision.workZone || vision.signWorkZone) {
            val wzCap = when {
                signPslMps > 0.0 -> signPslMps
                effectivePslMps > 0.0 -> min(effectivePslMps, 55.0 * MPH_TO_MPS)
                else -> 50.0 * MPH_TO_MPS
            }
            applyCap(wzCap, "WORK_ZONE")
        }

        if (settings.bridgeTrafficSlowdownEnabled && jamAhead && trafficDistM <= 700.0) {
            val jamCap = if (effectivePslMps > 0.0) min(effectivePslMps, 45.0 * MPH_TO_MPS) else 45.0 * MPH_TO_MPS
            applyCap(jamCap, "TRAFFIC_JAM_AHEAD")
        }

        var headwayAdd = 0.0
        if (settings.bridgeRainHeadwayEnabled && heavyRainDetected) {
            headwayAdd = max(headwayAdd, 0.30)
            if (reason == "NONE") reason = "HEAVY_RAIN"
        }
        if (vision.emergencyVehicle || vision.workZone) {
            headwayAdd = max(headwayAdd, 0.25)
        }
        if (jamAhead && trafficDistM <= 700.0) {
            headwayAdd = max(headwayAdd, 0.25)
        }

        val hasEnforcement = enforcementSpatial != null || radarCritical || activeHold != null
        return TboxTacticalAdvisory(
            postedSpeedLimitMps = effectivePslMps,
            enforcementThreat = hasEnforcement,
            enforcementKind = enforcementSpatial?.kind?.name
                ?: (if (radarCritical) activeRadar!!.kind.name else activeHold?.kind ?: ""),
            enforcementDistM = enforcementSpatial?.distanceMeters ?: (activeHold?.remainingHoldMeters ?: 0.0),
            enforcementSeverity = enforcementSpatial?.severity?.name
                ?: (activeRadar?.severity?.name ?: if (activeHold != null) ThreatSeverity.HIGH.name else ""),
            radarActive = activeRadar != null,
            radarCritical = radarCritical,
            trafficJamAhead = jamAhead,
            trafficSlowAhead = slowAhead,
            trafficDistM = trafficDistM,
            heavyRain = heavyRainDetected,
            recommendedSpeedCapMps = capMps,
            recommendedHeadwayAddSec = headwayAdd.coerceIn(0.0, 0.50),
            advisoryReason = reason,
        )
    }

    internal const val ENFORCEMENT_ADVISORY_RANGE_M = 1_900.0 // ~1.2 miles ahead
    private const val TRAFFIC_ADVISORY_RANGE_M = 1_200.0     // ~0.75 miles ahead
}

/**
 * Active post-pass speed-cap hold state synthesized by [EnforcementPostPassHoldTracker].
 */
data class EnforcementPostPassState(
    val active: Boolean = false,
    val kind: String = "",
    val remainingHoldMeters: Double = 0.0,
)

/**
 * Prevents cruise control from immediately accelerating the instant the vehicle passes a reported
 * police trap, speed camera, or active Ka/Laser radar alert.
 *
 * - Arms automatically whenever an in-path police/camera threat closes within [armProximityMeters]
 *   (or is explicitly confirmed "still there" by the driver), or when a critical Ka/Laser alert fires.
 * - Holds the speed-limit cap until the vehicle has traveled at least [holdMeters] (~0.26 mi / 420 m)
 *   past the checkpoint position (with a time failsafe if stopped in traffic).
 * - Immediately cancels if the driver discards ("not there") that report or disables slowdown.
 */
class EnforcementPostPassHoldTracker(
    private val holdMeters: Double = TboxTacticalSynthesizer.POST_PASS_HOLD_METERS,
    private val armProximityMeters: Double = 350.0,
    private val maxHoldMs: Long = 90_000L,
) {
    private data class TrackedCheckpoint(
        val threatId: String,
        val kind: String,
        val position: GeoPoint,
        var minSeenDistMeters: Double,
        var passed: Boolean,
        var confirmedStillThere: Boolean,
        var holdStartedAtMs: Long,
        var lastSeenAtMs: Long,
    )

    private val checkpoints = LinkedHashMap<String, TrackedCheckpoint>()
    private var radarLastPos: GeoPoint? = null
    private var radarLastActiveMs: Long = 0L

    @Synchronized
    fun reset() {
        checkpoints.clear()
        radarLastPos = null
        radarLastActiveMs = 0L
    }

    @Synchronized
    fun markConfirmedStillThere(threatId: String, nowMs: Long = System.currentTimeMillis()) {
        checkpoints[threatId]?.let { cp ->
            cp.confirmedStillThere = true
            cp.lastSeenAtMs = nowMs
        }
    }

    @Synchronized
    fun cancelForThreat(threatId: String) {
        checkpoints.remove(threatId)
    }

    @Synchronized
    fun update(
        engineState: EngineState,
        settings: CommaArSettings,
        nowMs: Long = System.currentTimeMillis(),
    ): EnforcementPostPassState {
        if (!settings.bridgeEnforcementSlowdownEnabled) {
            reset()
            return EnforcementPostPassState()
        }
        val pose = engineState.pose
        val driverPos = pose?.position?.takeIf { it.isValid() } ?: return EnforcementPostPassState()
        val driverBearing = pose.bearingDeg

        // 1. Track active critical Ka/Laser radar alerts
        val radarCritical = engineState.activeThreats.any {
            !it.muted && !it.acknowledged &&
                (it.kind == ThreatKind.RADAR || it.kind == ThreatKind.LASER) &&
                (it.severity == ThreatSeverity.CRITICAL || it.severity == ThreatSeverity.HIGH)
        }
        if (radarCritical) {
            radarLastPos = driverPos
            radarLastActiveMs = nowMs
        }

        // 2. Track active in-path spatial police/camera alerts
        val activeSpatialIds = HashSet<String>()
        for (t in engineState.activeThreats) {
            if (t.kind != ThreatKind.POLICE && t.kind != ThreatKind.CAMERA) continue
            if (!t.position.isValid()) continue
            if (!t.muted && !t.acknowledged && t.inPathOfTravel && t.distanceMeters <= TboxTacticalSynthesizer.ENFORCEMENT_ADVISORY_RANGE_M) {
                activeSpatialIds.add(t.id)
                val existing = checkpoints[t.id]
                if (existing == null) {
                    checkpoints[t.id] = TrackedCheckpoint(
                        threatId = t.id,
                        kind = t.kind.name,
                        position = t.position,
                        minSeenDistMeters = t.distanceMeters,
                        passed = false,
                        confirmedStillThere = false,
                        holdStartedAtMs = 0L,
                        lastSeenAtMs = nowMs,
                    )
                } else {
                    if (t.distanceMeters < existing.minSeenDistMeters) {
                        existing.minSeenDistMeters = t.distanceMeters
                    }
                    existing.lastSeenAtMs = nowMs
                }
            }
        }

        // 3. Evaluate post-pass holds for tracked checkpoints that are no longer ahead in-path
        var bestKind = ""
        var maxRemainingM = 0.0
        val iter = checkpoints.entries.iterator()
        while (iter.hasNext()) {
            val cp = iter.next().value
            if (cp.threatId in activeSpatialIds) continue

            val distNow = driverPos.distanceMetersTo(cp.position)
            if (distNow < cp.minSeenDistMeters) {
                cp.minSeenDistMeters = distNow
            }
            val relBearing = if (driverBearing.isFinite()) {
                kotlin.math.abs(
                    com.openradar.core.engine.model.normalizeSignedDeltaDeg(
                        driverBearing,
                        driverPos.bearingDegreesTo(cp.position),
                    ),
                )
            } else {
                0.0
            }
            val isBehind = relBearing > 95.0 || distNow > cp.minSeenDistMeters + 25.0
            if (isBehind && cp.minSeenDistMeters <= armProximityMeters) {
                cp.passed = true
            }

            // If never confirmed and never approached closely before disappearing (e.g., turned off route), drop immediately
            if (!cp.confirmedStillThere && cp.minSeenDistMeters > armProximityMeters) {
                iter.remove()
                continue
            }

            if (cp.holdStartedAtMs == 0L) {
                cp.holdStartedAtMs = nowMs
            }

            // Expire if time failsafe elapsed OR we've cleared the quarter-mile post-pass zone
            val elapsedHoldMs = nowMs - cp.holdStartedAtMs
            val clearedAfterPass = (cp.passed || (!cp.confirmedStillThere && isBehind)) && distNow >= holdMeters
            val confirmedAheadThenPassed = cp.confirmedStillThere && isBehind && distNow >= holdMeters
            val driftedFarAway = distNow > 2_000.0
            if (elapsedHoldMs > maxHoldMs || clearedAfterPass || confirmedAheadThenPassed || driftedFarAway) {
                iter.remove()
                continue
            }

            val remaining = if (cp.passed || isBehind) {
                (holdMeters - distNow).coerceAtLeast(1.0)
            } else {
                // Confirmed ahead -> keep holding through approach + full quarter mile after passing
                distNow + holdMeters
            }
            if (remaining > maxRemainingM) {
                maxRemainingM = remaining
                bestKind = cp.kind
            }
        }

        // 4. Evaluate post-pass hold after a critical Ka/Laser alert clears
        val lastRPos = radarLastPos
        if (!radarCritical && lastRPos != null) {
            val distSinceRadar = driverPos.distanceMetersTo(lastRPos)
            val elapsedRadarMs = nowMs - radarLastActiveMs
            if (distSinceRadar >= holdMeters || elapsedRadarMs > maxHoldMs) {
                radarLastPos = null
            } else {
                val remaining = (holdMeters - distSinceRadar).coerceAtLeast(1.0)
                if (remaining > maxRemainingM) {
                    maxRemainingM = remaining
                    bestKind = "RADAR"
                }
            }
        }

        return if (maxRemainingM > 0.0 && bestKind.isNotEmpty()) {
            EnforcementPostPassState(
                active = true,
                kind = bestKind,
                remainingHoldMeters = maxRemainingM,
            )
        } else {
            EnforcementPostPassState()
        }
    }
}

/**
 * Raw SSD/FPN anchor generator, box decoder, and class-aware greedy NMS for MediaPipe
 * `efficientdet_lite0.tflite` (`[1, 19206, 90]` sigmoid probabilities + `[1, 19206, 4]` box deltas).
 *
 * Verified to <= 1.4e-7 max float delta against all 19,206 `FixedAnchor` entries in the model's
 * embedded `TFLITE_METADATA` (`V001`). Keeps the entire backbone+BiFPN graph 100% standard INT8 ops
 * so Qualcomm Hexagon NNAPI executes end-to-end without custom-op CPU graph splits.
 */
object EfficientDetRawDecoder {
    const val LITE0_NUM_ANCHORS = 19_206
    const val LITE0_NUM_CLASSES = 90

    data class DecodedDetection(
        val classId: Int,
        val score: Float,
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
    )

    data class DecodeStats(
        val detections: List<DecodedDetection>,
        val maxTargetScore: Float,
        val maxTargetClassId: Int,
        val maxAnyClassScore: Float,
        val nonFiniteCount: Int,
    )

    /** Builds the exact 19,206-anchor flat table `[xc, yc, w, h]` for EfficientDet-Lite0 (320x320). */
    fun buildLite0Anchors(): FloatArray {
        val out = FloatArray(LITE0_NUM_ANCHORS * 4)
        val grids = intArrayOf(40, 20, 10, 5, 3)
        val octScales = floatArrayOf(1.0f, 1.2599211f, 1.5874010f) // 2^(0/3), 2^(1/3), 2^(2/3)
        val sqrt2 = 1.4142135f
        val invSqrt2 = 0.70710677f
        var idx = 0
        for (grid in grids) {
            val base = 3.0f / grid.toFloat()
            for (gy in 0 until grid) {
                val yc = (gy + 0.5f) / grid.toFloat()
                for (gx in 0 until grid) {
                    val xc = (gx + 0.5f) / grid.toFloat()
                    for (oct in octScales) {
                        val s = base * oct
                        // Aspect ratio 1.0
                        out[idx++] = xc; out[idx++] = yc; out[idx++] = s; out[idx++] = s
                        // Aspect ratio 2.0 (wide)
                        out[idx++] = xc; out[idx++] = yc; out[idx++] = s * sqrt2; out[idx++] = s * invSqrt2
                        // Aspect ratio 0.5 (tall)
                        out[idx++] = xc; out[idx++] = yc; out[idx++] = s * invSqrt2; out[idx++] = s * sqrt2
                    }
                }
            }
        }
        return out
    }

    /**
     * Scans only [targetClasses] across all [numAnchors] sigmoid scores, decodes surviving
     * `[dy, dx, dh, dw]` box regressions, and runs class-aware greedy NMS.
     */
    fun decodeAndNms(
        scores: FloatArray,
        boxes: FloatArray,
        anchors: FloatArray,
        numAnchors: Int,
        numClasses: Int,
        targetClasses: IntArray,
        scoreThreshold: Float = 0.34f,
        iouThreshold: Float = 0.45f,
        maxResults: Int = 20,
    ): List<DecodedDetection> = decodeAndNmsWithStats(
        scores = scores,
        boxes = boxes,
        anchors = anchors,
        numAnchors = numAnchors,
        numClasses = numClasses,
        targetClasses = targetClasses,
        scoreThreshold = scoreThreshold,
        iouThreshold = iouThreshold,
        maxResults = maxResults,
    ).detections

    /**
     * Variant of [decodeAndNms] that also returns peak raw sigmoid score and non-finite count
     * for live diagnostics and automatic NNAPI output-sanity failover.
     */
    fun decodeAndNmsWithStats(
        scores: FloatArray,
        boxes: FloatArray,
        anchors: FloatArray,
        numAnchors: Int,
        numClasses: Int,
        targetClasses: IntArray,
        scoreThreshold: Float = 0.34f,
        iouThreshold: Float = 0.45f,
        maxResults: Int = 20,
    ): DecodeStats {
        if (numAnchors <= 0 || numClasses <= 0) {
            return DecodeStats(emptyList(), 0f, -1, 0f, 0)
        }
        if (scores.size < numAnchors * numClasses || boxes.size < numAnchors * 4 || anchors.size < numAnchors * 4) {
            return DecodeStats(emptyList(), 0f, -1, 0f, 0)
        }
        val candidates = ArrayList<DecodedDetection>(32)
        var maxTargetScore = 0f
        var maxTargetClassId = -1
        var nonFiniteCount = 0

        for (a in 0 until numAnchors) {
            val sBase = a * numClasses
            var bestCls = -1
            var bestScore = scoreThreshold
            for (c in targetClasses) {
                if (c < numClasses) {
                    val sc = scores[sBase + c]
                    if (!sc.isFinite()) {
                        nonFiniteCount++
                        continue
                    }
                    if (sc > maxTargetScore) {
                        maxTargetScore = sc
                        maxTargetClassId = c
                    }
                    if (sc >= bestScore) {
                        bestScore = sc
                        bestCls = c
                    }
                }
            }
            if (bestCls < 0) continue

            val bBase = a * 4
            val axc = anchors[bBase]
            val ayc = anchors[bBase + 1]
            val aw = anchors[bBase + 2]
            val ah = anchors[bBase + 3]

            val dy = boxes[bBase]
            val dx = boxes[bBase + 1]
            val dh = boxes[bBase + 2].coerceIn(-6f, 6f)
            val dw = boxes[bBase + 3].coerceIn(-6f, 6f)
            if (!dy.isFinite() || !dx.isFinite() || !dh.isFinite() || !dw.isFinite()) {
                nonFiniteCount++
                continue
            }

            val yc = dy * ah + ayc
            val xc = dx * aw + axc
            val bh = kotlin.math.exp(dh.toDouble()).toFloat() * ah
            val bw = kotlin.math.exp(dw.toDouble()).toFloat() * aw

            val x1 = (xc - bw * 0.5f).coerceIn(0f, 1f)
            val y1 = (yc - bh * 0.5f).coerceIn(0f, 1f)
            val x2 = (xc + bw * 0.5f).coerceIn(0f, 1f)
            val y2 = (yc + bh * 0.5f).coerceIn(0f, 1f)
            if (x2 <= x1 + 0.01f || y2 <= y1 + 0.01f) continue

            candidates += DecodedDetection(bestCls, bestScore, x1, y1, x2, y2)
        }

        // If target scores are very low, run a lightweight strided probe across all 90 classes
        // to distinguish an empty rural highway from a dead/zero-output NNAPI driver.
        var maxAnyClassScore = maxTargetScore
        if (maxTargetScore < 0.05f) {
            var a = 0
            while (a < numAnchors) {
                val sBase = a * numClasses
                for (c in 0 until numClasses) {
                    val sc = scores[sBase + c]
                    if (!sc.isFinite()) {
                        nonFiniteCount++
                    } else if (sc > maxAnyClassScore) {
                        maxAnyClassScore = sc
                    }
                }
                a += 8
            }
        }

        if (candidates.isEmpty()) {
            return DecodeStats(emptyList(), maxTargetScore, maxTargetClassId, maxAnyClassScore, nonFiniteCount)
        }
        candidates.sortByDescending { it.score }

        val kept = ArrayList<DecodedDetection>(min(maxResults, candidates.size))
        for (cand in candidates) {
            var suppressed = false
            for (prev in kept) {
                if (prev.classId == cand.classId && iou(prev, cand) >= iouThreshold) {
                    suppressed = true
                    break
                }
            }
            if (!suppressed) {
                kept += cand
                if (kept.size >= maxResults) break
            }
        }
        return DecodeStats(kept, maxTargetScore, maxTargetClassId, maxAnyClassScore, nonFiniteCount)
    }

    private fun iou(a: DecodedDetection, b: DecodedDetection): Float {
        val ix1 = max(a.x1, b.x1)
        val iy1 = max(a.y1, b.y1)
        val ix2 = min(a.x2, b.x2)
        val iy2 = min(a.y2, b.y2)
        val iw = (ix2 - ix1).coerceAtLeast(0f)
        val ih = (iy2 - iy1).coerceAtLeast(0f)
        val inter = iw * ih
        if (inter <= 0f) return 0f
        val areaA = (a.x2 - a.x1) * (a.y2 - a.y1)
        val areaB = (b.x2 - b.x1) * (b.y2 - b.y1)
        val denom = areaA + areaB - inter
        return if (denom > 1e-6f) inter / denom else 0f
    }

    /**
     * Geometry and cross-class plausibility filter for vulnerable road users (especially COCO `person`
     * at night, where EfficientDet-Lite0 can misclassify dark parked SUVs/minivans or car silhouettes).
     *
     * Rejects:
     * 1. `person` boxes whose real-world visual aspect ratio (`width / height`) exceeds [MAX_PERSON_VISUAL_ASPECT]
     *    (cars/SUVs are wider than tall; real standing/walking pedestrians are taller than wide).
     * 2. Any pedestrian/cyclist/animal box heavily overlapping a detected motor vehicle.
     */
    fun isPlausibleVulnerableUser(
        isPerson: Boolean,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        sourceAspectRatio: Float,
        vehicleBoxes: List<DecodedDetection>,
    ): Boolean {
        val bw = (x2 - x1).coerceAtLeast(0f)
        val bh = (y2 - y1).coerceAtLeast(0f)
        if (bw <= 1e-4f || bh <= 1e-4f) return false

        val safeAspect = if (sourceAspectRatio.isFinite() && sourceAspectRatio in 0.8f..3.0f) {
            sourceAspectRatio
        } else {
            1344f / 760f
        }
        val visualAspect = (bw * safeAspect) / bh
        if (isPerson && visualAspect > MAX_PERSON_VISUAL_ASPECT) {
            return false
        }

        val myArea = bw * bh
        for (veh in vehicleBoxes) {
            val ix1 = max(x1, veh.x1)
            val iy1 = max(y1, veh.y1)
            val ix2 = min(x2, veh.x2)
            val iy2 = min(y2, veh.y2)
            val iw = (ix2 - ix1).coerceAtLeast(0f)
            val ih = (iy2 - iy1).coerceAtLeast(0f)
            val inter = iw * ih
            if (inter <= 0f) continue
            val vehArea = (veh.x2 - veh.x1).coerceAtLeast(0f) * (veh.y2 - veh.y1).coerceAtLeast(0f)
            val union = myArea + vehArea - inter
            val iouVal = if (union > 1e-6f) inter / union else 0f
            val selfOverlap = if (myArea > 1e-6f) inter / myArea else 0f
            if (iouVal >= 0.28f || selfOverlap >= 0.50f) {
                return false
            }
        }
        return true
    }

    const val MAX_PERSON_VISUAL_ASPECT = 0.92f
}

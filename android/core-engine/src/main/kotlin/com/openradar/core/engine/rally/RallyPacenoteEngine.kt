package com.openradar.core.engine.rally

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import com.openradar.core.engine.settings.RallyCopilotSettings
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sqrt

@Serializable
enum class RallySignKind {
    STOP_SIGN,
    YIELD_SIGN,
    TRAFFIC_SIGNAL,
    RAIL_CROSSING,
    ROUNDABOUT,
    INTERSECTION,
    T_JUNCTION,
}

@Serializable
data class RallyRoadSegment(
    val id: Long,
    val name: String? = null,
    val ref: String? = null,
    val highway: String = "unclassified",
    val maxSpeedMps: Double? = null,
    val points: List<GeoPoint>,
)

@Serializable
data class RallyRoadSign(
    val id: String,
    val kind: RallySignKind,
    val position: GeoPoint,
    val label: String? = null,
)

enum class RallyCalloutCategory {
    CURVE,
    SIGN_OR_JUNCTION,
}

enum class RallyTurnDirection {
    LEFT,
    RIGHT,
    NONE,
}

enum class RallyCurveModifier {
    NONE,
    TIGHTENS,
    OPENS,
    LONG,
}

/**
 * Speed-vs-target-entry-speed severity bucket for coloring Rally Co-Pilot turn arrows.
 */
enum class RallyTurnSpeedTier {
    SAFE,      // Comfortably below target entry speed (<= entry - 5 mph)
    OPTIMAL,   // Right at target corner entry speed (<= entry + 3 mph)
    CAUTION,   // Slightly fast for entry (<= entry + 10 mph)
    HOT,       // Fast — firm braking needed (<= entry + 18 mph)
    CRITICAL,  // Way over entry speed (> entry + 18 mph)
}

/**
 * Quantized curve deflection angle used to select the matching curved turn arrow shape.
 */
enum class RallyTurnAngleBucket(val key: String, val angleDeg: Float) {
    GENTLE("25", 25f),
    MODERATE("50", 50f),
    SHARP("85", 85f),
    ACUTE("125", 125f),
    HAIRPIN("165", 165f),
}

data class RallyCallout(
    val id: String,
    val category: RallyCalloutCategory,
    val position: GeoPoint,
    val distanceMeters: Double,
    val badgeCode: String,           // e.g., "L3", "R1", "HP-L", "STOP", "X-RD", "YIELD", "SIG"
    val title: String,               // e.g., "Left 3 Tightens", "Stop Sign", "Crossroads"
    val direction: RallyTurnDirection = RallyTurnDirection.NONE,
    val grade: Int = 0,              // 0=Hairpin, 1..6=WRC scale (for CURVE)
    val signKind: RallySignKind? = null,
    val radiusMeters: Double? = null,
    val sweepAngleDeg: Double = 0.0,
    val curveLengthMeters: Double = 0.0,
    val turnRateDegPerSec: Double = 0.0,
    val advisorySpeedMph: Int? = null,
    val modifier: RallyCurveModifier = RallyCurveModifier.NONE,
    val severityRank: Int = 3,       // 5=Hairpin/Stop/Grade1, 4=Grade2/3/T-Jct, 3=Grade4/X-Rd, 2=Grade5, 1=Grade6
    val entryBearingDeg: Double = 0.0, // Compass approach bearing (0..360) entering the turn
)

data class RallyVoiceCallout(
    val key: String,
    val spokenText: String,
    val urgent: Boolean,
    val chainedKey: String? = null,
)

data class RallyCopilotState(
    val active: Boolean = false,
    val dataSourceLabel: String = "Standby",
    val forwardPath: List<GeoPoint> = emptyList(),
    val upcomingCallouts: List<RallyCallout> = emptyList(),
    val currentCurveRateDegPerSec: Double = 0.0,
    val activeRoadName: String? = null,
)

/**
 * Pure physics-based Rally Co-Pilot Pacenote Engine.
 *
 * 1. Traces the road ahead (either from an active Navigation route polyline or by stitching
 *    contiguous OSM road segments from an offline regional pack / live corridor).
 * 2. Uniformly resamples geometry and computes signed Menger curvature -> WRC grades (Hairpin, 1..6),
 *    turn radius (m), live turn rate (deg/s at current vehicle speed), tightening/opening modifiers,
 *    and lateral-G corner advisory speed.
 * 3. Detects and merges stop signs, yield signs, traffic signals, rail crossings, roundabouts,
 *    and geometric multi-way road intersections along the traced path.
 * 4. Emits speed-adaptive WRC co-driver voice callouts with "into" chaining for linked corners.
 */
class RallyPacenoteEngine {

    private data class AnnouncedRecord(
        val id: String,
        val position: GeoPoint,
        val category: RallyCalloutCategory,
        val direction: RallyTurnDirection,
        val signKind: RallySignKind?,
        val announcedAtMs: Long,
        var closeReminded: Boolean = false,
    )

    private val recentAnnouncements = ArrayList<AnnouncedRecord>()
    private var lastVoiceAtMs: Long = 0L
    private var previousVoiceAtMs: Long = 0L

    fun reset() {
        recentAnnouncements.clear()
        lastVoiceAtMs = 0L
        previousVoiceAtMs = 0L
    }

    /** Reverts announcement tracking if TTS was temporarily unavailable or suppressed by a critical radar alert. */
    fun revertAnnouncement(callout: RallyVoiceCallout) {
        if (callout.key.endsWith(":close")) {
            val baseId = callout.key.removeSuffix(":close")
            recentAnnouncements.firstOrNull { it.id == baseId }?.closeReminded = false
        } else {
            recentAnnouncements.removeAll { it.id == callout.key || (callout.chainedKey != null && it.id == callout.chainedKey) }
            lastVoiceAtMs = previousVoiceAtMs
        }
    }

    data class EvaluationResult(
        val state: RallyCopilotState,
        val voiceCallout: RallyVoiceCallout? = null,
    )

    fun evaluate(
        driverPos: GeoPoint,
        driverBearingDeg: Double,
        speedMps: Double,
        routeAheadPoints: List<GeoPoint>?,
        corridorSegments: List<RallyRoadSegment>,
        corridorSigns: List<RallyRoadSign>,
        settings: RallyCopilotSettings,
        unitMetric: Boolean,
        dataSourceLabel: String,
        nowMs: Long = System.currentTimeMillis(),
    ): EvaluationResult {
        if (!settings.enabled || !driverPos.isValid()) {
            return EvaluationResult(RallyCopilotState(active = false))
        }

        // 1. Acquire forward path (route polyline takes priority when navigating; otherwise trace OSM road ahead)
        val traced: TracedForwardRoad = if (!routeAheadPoints.isNullOrEmpty() && routeAheadPoints.size >= 3) {
            TracedForwardRoad(
                points = trimPolylineFromDriver(driverPos, routeAheadPoints, MAX_LOOKAHEAD_METERS),
                roadName = null,
                geometricIntersections = detectIntersectionsAlongPath(
                    trimPolylineFromDriver(driverPos, routeAheadPoints, MAX_LOOKAHEAD_METERS),
                    corridorSegments,
                    driverPos,
                ),
            )
        } else {
            traceForwardRoad(driverPos, driverBearingDeg, corridorSegments, MAX_LOOKAHEAD_METERS)
        }

        if (traced.points.size < 3) {
            return EvaluationResult(
                RallyCopilotState(
                    active = true,
                    dataSourceLabel = dataSourceLabel,
                    forwardPath = traced.points,
                    upcomingCallouts = emptyList(),
                    activeRoadName = traced.roadName,
                ),
            )
        }

        // 2. Analyze curvature & extract WRC corner callouts
        val curves = analyzeCurves(
            rawPath = traced.points,
            speedMps = max(speedMps, 11.2), // Evaluate turn-rate at current speed (floor 25 mph when creeping so preview stays informative)
            settings = settings,
        )

        // 3. Match stop signs, yield signs, signals, rail crossings, roundabouts, and intersections onto forward path
        val signCallouts = matchSignsOntoPath(
            path = traced.points,
            corridorSigns = corridorSigns + traced.geometricIntersections,
            settings = settings,
        )

        // 4. Merge, sort by distance ahead, and deduplicate overlapping signs
        val combined = (curves + signCallouts)
            .filter { it.distanceMeters in 15.0..MAX_LOOKAHEAD_METERS }
            .sortedBy { it.distanceMeters }

        val peakImmediateRate = combined.firstOrNull { it.category == RallyCalloutCategory.CURVE && it.distanceMeters <= 120.0 }
            ?.turnRateDegPerSec ?: 0.0

        // 5. Speed-adaptive voice callout scheduler (strictly next turn only, or 2 chained if very close)
        val voice = if (settings.voiceCalloutsEnabled && speedMps >= 2.5) {
            scheduleVoiceCallout(combined, speedMps, settings, unitMetric, nowMs)
        } else null

        // Prune stale announcement records older than 60s
        if (recentAnnouncements.size > 40) {
            recentAnnouncements.removeAll { (nowMs - it.announcedAtMs) > 60_000L }
        }

        return EvaluationResult(
            state = RallyCopilotState(
                active = true,
                dataSourceLabel = dataSourceLabel,
                forwardPath = traced.points,
                upcomingCallouts = combined.take(6),
                currentCurveRateDegPerSec = peakImmediateRate,
                activeRoadName = traced.roadName,
            ),
            voiceCallout = voice,
        )
    }

    private fun scheduleVoiceCallout(
        callouts: List<RallyCallout>,
        speedMps: Double,
        settings: RallyCopilotSettings,
        unitMetric: Boolean,
        nowMs: Long,
    ): RallyVoiceCallout? {
        val primary = callouts.firstOrNull() ?: return null
        val leadDistMeters = (speedMps * settings.lookaheadSeconds.coerceIn(3f, 10f)).coerceIn(85.0, 300.0)
        if (primary.distanceMeters > leadDistMeters) return null

        val existing = findMatchingAnnouncement(primary, nowMs)
        if (existing != null) {
            // Stay silent for everything behind `primary` until you pass it;
            // only fire a single close caution reminder for critical Stop Signs / Hairpins / Grade 1–2
            val isCriticalAhead = primary.signKind == RallySignKind.STOP_SIGN ||
                (primary.category == RallyCalloutCategory.CURVE && primary.grade <= 2)
            if (isCriticalAhead &&
                primary.distanceMeters <= 75.0 &&
                (nowMs - existing.announcedAtMs) > 3_500L &&
                !existing.closeReminded
            ) {
                existing.closeReminded = true
                val text = if (primary.signKind == RallySignKind.STOP_SIGN) {
                    "Stop sign ahead"
                } else {
                    "Caution, ${primary.title}"
                }
                return RallyVoiceCallout("${existing.id}:close", text, urgent = true)
            }
            return null
        }

        // Prevent rapid back-to-back chatter unless a critical hazard is immediately ahead
        val isImmediateCritical = primary.severityRank >= 5 && primary.distanceMeters <= 120.0
        if (!isImmediateCritical && lastVoiceAtMs > 0L && (nowMs - lastVoiceAtMs) < MIN_CALLOUT_GAP_MS) {
            return null
        }

        val primaryId = buildAnnouncementId(primary, nowMs)
        recentAnnouncements += AnnouncedRecord(
            id = primaryId,
            position = primary.position,
            category = primary.category,
            direction = primary.direction,
            signKind = primary.signKind,
            announcedAtMs = nowMs,
        )

        // Chain at most ONE immediately following curve into the same phrase if it is very close (<= 75 m gap)
        val chained = callouts.getOrNull(1)?.takeIf { next ->
            next.category == RallyCalloutCategory.CURVE &&
                findMatchingAnnouncement(next, nowMs) == null &&
                (next.distanceMeters - primary.distanceMeters) in 15.0..75.0
        }
        val chainedId = chained?.let { next ->
            val cid = buildAnnouncementId(next, nowMs + 1L)
            recentAnnouncements += AnnouncedRecord(
                id = cid,
                position = next.position,
                category = next.category,
                direction = next.direction,
                signKind = next.signKind,
                announcedAtMs = nowMs,
            )
            cid
        }

        previousVoiceAtMs = lastVoiceAtMs
        lastVoiceAtMs = nowMs
        val spoken = formatRallySpeech(primary, chained, settings, unitMetric)
        val urgent = primary.severityRank >= 5
        return RallyVoiceCallout(key = primaryId, spokenText = spoken, urgent = urgent, chainedKey = chainedId)
    }

    private fun findMatchingAnnouncement(c: RallyCallout, nowMs: Long): AnnouncedRecord? {
        for (i in recentAnnouncements.lastIndex downTo 0) {
            val rec = recentAnnouncements[i]
            if ((nowMs - rec.announcedAtMs) > 60_000L) continue
            if (rec.category != c.category) continue
            val sameType = if (c.category == RallyCalloutCategory.CURVE) {
                rec.direction == c.direction
            } else {
                rec.signKind == c.signKind
            }
            if (sameType && rec.position.distanceMetersTo(c.position) <= DEDUP_SPATIAL_RADIUS_METERS) {
                return rec
            }
        }
        return null
    }

    private fun buildAnnouncementId(c: RallyCallout, nowMs: Long): String =
        "${c.badgeCode}:${(c.position.lat * 10_000.0).roundToInt()}:${(c.position.lon * 10_000.0).roundToInt()}:$nowMs"

    private fun formatRallySpeech(
        primary: RallyCallout,
        chained: RallyCallout?,
        settings: RallyCopilotSettings,
        unitMetric: Boolean,
    ): String {
        val distText = NavigationGuidanceEngine.formatSpokenDistance(primary.distanceMeters, unitMetric)
        val sb = StringBuilder()

        if (primary.category == RallyCalloutCategory.SIGN_OR_JUNCTION) {
            if (primary.signKind == RallySignKind.STOP_SIGN || primary.signKind == RallySignKind.RAIL_CROSSING) {
                sb.append("Caution, ")
            }
            sb.append(primary.title).append(", ").append(distText)
        } else {
            if (primary.grade <= 2) sb.append("Caution, ")
            sb.append(primary.title)
            sb.append(", ").append(distText)
            if (settings.speakTurnRateDegPerSec && primary.turnRateDegPerSec >= 8.0) {
                sb.append(", ").append(primary.turnRateDegPerSec.roundToInt()).append(" degrees per second")
            }
            if (settings.speakAdvisorySpeed && primary.advisorySpeedMph != null) {
                val adv = if (unitMetric) {
                    (primary.advisorySpeedMph * 1.60934).roundToInt()
                } else primary.advisorySpeedMph
                sb.append(", target ").append(adv)
            }
        }

        if (chained != null) {
            sb.append(", into ").append(chained.title)
        }
        return sb.toString()
    }

    companion object {
        private const val MAX_LOOKAHEAD_METERS = 1_100.0
        private const val RESAMPLE_STEP_METERS = 12.0
        private const val DEDUP_SPATIAL_RADIUS_METERS = 75.0
        private const val MIN_CALLOUT_GAP_MS = 3_200L

        data class TracedForwardRoad(
            val points: List<GeoPoint>,
            val roadName: String?,
            val geometricIntersections: List<RallyRoadSign>,
        )

        /**
         * Uniformly resamples a polyline every [stepMeters] so Menger curvature is invariant
         * to uneven OSM node density.
         */
        fun resamplePolyline(points: List<GeoPoint>, stepMeters: Double = RESAMPLE_STEP_METERS): List<GeoPoint> {
            if (points.size < 2) return points
            val out = ArrayList<GeoPoint>()
            out.add(points.first())
            var carry = 0.0
            for (i in 1 until points.size) {
                var a = points[i - 1]
                val b = points[i]
                var segLen = a.distanceMetersTo(b)
                if (segLen < 0.25) continue
                while (carry + segLen >= stepMeters) {
                    val need = stepMeters - carry
                    val frac = (need / segLen).coerceIn(0.0, 1.0)
                    val interp = GeoPoint(
                        lat = a.lat + (b.lat - a.lat) * frac,
                        lon = a.lon + (b.lon - a.lon) * frac,
                    )
                    out.add(interp)
                    a = interp
                    segLen -= need
                    carry = 0.0
                }
                carry += segLen
            }
            if (out.last().distanceMetersTo(points.last()) > 2.0) {
                out.add(points.last())
            }
            return out
        }

        /**
         * Computes signed curvature (rad/m) at vertex B given three consecutive points A->B->C.
         * Positive = RIGHT turn (clockwise bearing increase); Negative = LEFT turn (CCW).
         */
        fun signedCurvatureRadPerMeter(a: GeoPoint, b: GeoPoint, c: GeoPoint): Double {
            val cosLat = cos(b.lat * PI / 180.0).coerceAtLeast(0.1)
            val mLat = 111_320.0
            val mLon = 111_320.0 * cosLat
            val ax = (a.lon - b.lon) * mLon
            val ay = (a.lat - b.lat) * mLat
            val cx = (c.lon - b.lon) * mLon
            val cy = (c.lat - b.lat) * mLat

            val abx = -ax; val aby = -ay // B - A
            val bcx = cx; val bcy = cy   // C - B
            val acx = cx - ax; val acy = cy - ay

            val lenAb = sqrt(abx * abx + aby * aby)
            val lenBc = sqrt(bcx * bcx + bcy * bcy)
            val lenAc = sqrt(acx * acx + acy * acy)
            val denom = lenAb * lenBc * lenAc
            if (denom < 1.0) return 0.0

            // 2D cross product (AB x BC): positive = CCW (LEFT), negative = CW (RIGHT)
            val cross = abx * bcy - aby * bcx
            // Return negative for LEFT, positive for RIGHT
            return -(2.0 * cross) / denom
        }

        /**
         * Analyzes a forward polyline and outputs graded WRC corner pacenotes with
         * turn radius, turn rate (deg/sec), tightening/opening modifiers, and advisory speed.
         */
        fun analyzeCurves(
            rawPath: List<GeoPoint>,
            speedMps: Double,
            settings: RallyCopilotSettings,
        ): List<RallyCallout> {
            val pts = resamplePolyline(rawPath, RESAMPLE_STEP_METERS)
            if (pts.size < 5) return emptyList()

            val n = pts.size
            val rawKappa = DoubleArray(n)
            // Use 2-step stencil (24 m chord) to suppress tiny GPS/OSM micro-jitter
            for (i in 2 until n - 2) {
                rawKappa[i] = signedCurvatureRadPerMeter(pts[i - 2], pts[i], pts[i + 2])
            }
            // 3-point moving average smoothing
            val kappa = DoubleArray(n)
            for (i in 2 until n - 2) {
                kappa[i] = (rawKappa[i - 1] + 2.0 * rawKappa[i] + rawKappa[i + 1]) / 4.0
            }

            // Threshold curvature corresponding to Grade 6 (~460 m radius => |k| >= 0.00215)
            val entryThresh = 1.0 / 460.0
            val out = mutableListOf<RallyCallout>()
            var i = 2
            while (i < n - 2) {
                val k = kappa[i]
                if (abs(k) < entryThresh) {
                    i++
                    continue
                }
                val dirSign = sign(k)
                val startIdx = i
                var endIdx = i
                while (endIdx + 1 < n - 2 && sign(kappa[endIdx + 1]) == dirSign && abs(kappa[endIdx + 1]) >= entryThresh * 0.65) {
                    endIdx++
                }

                val curveLen = (endIdx - startIdx + 1) * RESAMPLE_STEP_METERS
                var peakAbsK = 0.0
                var firstHalfPeak = 0.0
                var secondHalfPeak = 0.0
                var totalSweepRad = 0.0
                val midIdx = (startIdx + endIdx) / 2
                for (j in startIdx..endIdx) {
                    val ak = abs(kappa[j])
                    if (ak > peakAbsK) peakAbsK = ak
                    if (j <= midIdx && ak > firstHalfPeak) firstHalfPeak = ak
                    if (j >= midIdx && ak > secondHalfPeak) secondHalfPeak = ak
                    totalSweepRad += ak * RESAMPLE_STEP_METERS
                }

                val sweepDeg = totalSweepRad * (180.0 / PI)
                if (peakAbsK > 1e-4 && sweepDeg >= 16.0) {
                    val minRadiusM = (1.0 / peakAbsK).coerceIn(8.0, 900.0)
                    val grade = classifyWrcGrade(minRadiusM, sweepDeg)
                    if (grade <= settings.maxCalloutGrade.coerceIn(1, 6)) {
                        val direction = if (dirSign < 0.0) RallyTurnDirection.LEFT else RallyTurnDirection.RIGHT
                        val modifier = when {
                            firstHalfPeak > 1e-4 && secondHalfPeak > firstHalfPeak * 1.38 && curveLen >= 36.0 ->
                                RallyCurveModifier.TIGHTENS
                            secondHalfPeak > 1e-4 && firstHalfPeak > secondHalfPeak * 1.38 && curveLen >= 36.0 ->
                                RallyCurveModifier.OPENS
                            curveLen >= 110.0 -> RallyCurveModifier.LONG
                            else -> RallyCurveModifier.NONE
                        }

                        val distAhead = startIdx * RESAMPLE_STEP_METERS
                        val approachFrom = pts[(startIdx - 1).coerceAtLeast(0)]
                        val approachTo = pts[(startIdx + 1).coerceAtMost(n - 1)]
                        val entryBearing = approachFrom.bearingDegreesTo(approachTo)
                        val turnRateDegPerSec = (speedMps / minRadiusM) * (180.0 / PI)
                        val latAccel = settings.targetLateralG.coerceIn(0.25f, 0.65f) * 9.81
                        val advMph = (sqrt(latAccel * minRadiusM) * MPS_TO_MPH).roundToInt().coerceIn(10, 95)

                        val dirLetter = if (direction == RallyTurnDirection.LEFT) "L" else "R"
                        val dirWord = if (direction == RallyTurnDirection.LEFT) "Left" else "Right"
                        val badge = if (grade == 0) "HP-$dirLetter" else "$dirLetter$grade"
                        val baseTitle = if (grade == 0) "Hairpin $dirWord" else "$dirWord $grade"
                        val modSuffix = when (modifier) {
                            RallyCurveModifier.TIGHTENS -> " Tightens"
                            RallyCurveModifier.OPENS -> " Opens"
                            RallyCurveModifier.LONG -> " Long"
                            RallyCurveModifier.NONE -> ""
                        }
                        val rank = when (grade) {
                            0, 1 -> 5
                            2, 3 -> 4
                            4 -> 3
                            5 -> 2
                            else -> 1
                        }

                        out += RallyCallout(
                            id = "curve_${startIdx}_$badge",
                            category = RallyCalloutCategory.CURVE,
                            position = pts[startIdx],
                            distanceMeters = distAhead,
                            badgeCode = badge,
                            title = baseTitle + modSuffix,
                            direction = direction,
                            grade = grade,
                            radiusMeters = minRadiusM,
                            sweepAngleDeg = sweepDeg,
                            curveLengthMeters = curveLen,
                            turnRateDegPerSec = turnRateDegPerSec,
                            advisorySpeedMph = advMph,
                            modifier = modifier,
                            severityRank = rank,
                            entryBearingDeg = entryBearing,
                        )
                    }
                }
                i = endIdx + 1
            }
            return out
        }

        /** Standard WRC 1–6 corner severity grading (0 = Hairpin). */
        fun classifyWrcGrade(minRadiusMeters: Double, sweepAngleDeg: Double): Int = when {
            minRadiusMeters < 22.0 || (sweepAngleDeg >= 135.0 && minRadiusMeters < 45.0) -> 0
            minRadiusMeters < 42.0 -> 1
            minRadiusMeters < 72.0 -> 2
            minRadiusMeters < 118.0 -> 3
            minRadiusMeters < 190.0 -> 4
            minRadiusMeters < 300.0 -> 5
            else -> 6
        }

        /** Maps curve sweep angle & grade to a discrete visual arrow deflection angle. */
        fun classifyTurnAngleBucket(callout: RallyCallout): RallyTurnAngleBucket = when {
            callout.grade == 0 || callout.sweepAngleDeg >= 145.0 -> RallyTurnAngleBucket.HAIRPIN
            callout.sweepAngleDeg >= 110.0 -> RallyTurnAngleBucket.ACUTE
            callout.sweepAngleDeg >= 70.0 -> RallyTurnAngleBucket.SHARP
            callout.sweepAngleDeg >= 35.0 -> RallyTurnAngleBucket.MODERATE
            else -> RallyTurnAngleBucket.GENTLE
        }

        /**
         * Evaluates turn color tier by comparing live vehicle speed against target corner entry speed.
         */
        fun evaluateTurnSpeedTier(currentSpeedMph: Double, callout: RallyCallout): RallyTurnSpeedTier {
            val entryMph = (callout.advisorySpeedMph ?: when (callout.grade) {
                0 -> 15
                1 -> 22
                2 -> 32
                3 -> 42
                4 -> 52
                5 -> 62
                else -> 72
            }).toDouble()
            val delta = currentSpeedMph - entryMph
            return when {
                delta <= -5.0 -> RallyTurnSpeedTier.SAFE
                delta <= 3.0 -> RallyTurnSpeedTier.OPTIMAL
                delta <= 10.0 -> RallyTurnSpeedTier.CAUTION
                delta <= 18.0 -> RallyTurnSpeedTier.HOT
                else -> RallyTurnSpeedTier.CRITICAL
            }
        }

        /** Stable icon ID used by MapLibre SymbolLayer for pure speed-colored turn-angle arrows. */
        fun buildTurnArrowIconId(
            direction: RallyTurnDirection,
            angleBucket: RallyTurnAngleBucket,
            speedTier: RallyTurnSpeedTier,
        ): String {
            val dir = if (direction == RallyTurnDirection.LEFT) "L" else "R"
            return "rally_arrow_${dir}_${angleBucket.key}_${speedTier.name}"
        }

        /**
         * Traces the road directly ahead of the driver up to [maxDistMeters] by stitching
         * contiguous OSM road segments in the direction of travel, while recording any
         * connecting side roads / crossroads / T-junctions encountered along the way.
         */
        fun traceForwardRoad(
            driverPos: GeoPoint,
            driverBearingDeg: Double,
            segments: List<RallyRoadSegment>,
            maxDistMeters: Double = MAX_LOOKAHEAD_METERS,
        ): TracedForwardRoad {
            if (segments.isEmpty()) return TracedForwardRoad(emptyList(), null, emptyList())

            // Find best initial segment + vertex aligned with driver heading
            var bestSeg: RallyRoadSegment? = null
            var bestIdx = 0
            var bestForward = true
            var bestScore = Double.MAX_VALUE

            for (seg in segments) {
                val pts = seg.points
                if (pts.size < 2) continue
                for (i in 0 until pts.size - 1) {
                    val mid = GeoPoint((pts[i].lat + pts[i + 1].lat) / 2.0, (pts[i].lon + pts[i + 1].lon) / 2.0)
                    val dist = driverPos.distanceMetersTo(mid)
                    if (dist > 60.0) continue
                    val fwdBearing = pts[i].bearingDegreesTo(pts[i + 1])
                    val revBearing = (fwdBearing + 180.0) % 360.0
                    val fwdDiff = angleDiffDeg(driverBearingDeg, fwdBearing)
                    val revDiff = angleDiffDeg(driverBearingDeg, revBearing)
                    val (useFwd, diff) = if (fwdDiff <= revDiff) true to fwdDiff else false to revDiff
                    if (diff > 65.0) continue
                    val score = dist + diff * 0.55
                    if (score < bestScore) {
                        bestScore = score
                        bestSeg = seg
                        bestIdx = if (useFwd) i else i + 1
                        bestForward = useFwd
                    }
                }
            }

            val startSeg = bestSeg ?: return TracedForwardRoad(emptyList(), null, emptyList())
            val outPts = ArrayList<GeoPoint>()
            val visitedSegs = HashSet<Long>()
            outPts.add(driverPos)

            var curSeg = startSeg
            var curIdx = bestIdx
            var curFwd = bestForward
            var totalDist = 0.0
            val activeRoadName = startSeg.name ?: startSeg.ref

            var hops = 0
            while (totalDist < maxDistMeters && hops < 24) {
                visitedSegs.add(curSeg.id)
                val pts = curSeg.points
                if (curFwd) {
                    for (j in (curIdx + 1) until pts.size) {
                        val prev = outPts.last()
                        val d = prev.distanceMetersTo(pts[j])
                        outPts.add(pts[j])
                        totalDist += d
                        if (totalDist >= maxDistMeters) break
                    }
                } else {
                    for (j in (curIdx - 1) downTo 0) {
                        val prev = outPts.last()
                        val d = prev.distanceMetersTo(pts[j])
                        outPts.add(pts[j])
                        totalDist += d
                        if (totalDist >= maxDistMeters) break
                    }
                }
                if (totalDist >= maxDistMeters || outPts.size < 2) break

                val tail = outPts.last()
                val tailHeading = outPts[outPts.size - 2].bearingDegreesTo(tail)
                // Find best continuing segment connected near tail
                var nextChoice: Triple<RallyRoadSegment, Int, Boolean>? = null
                var nextBestScore = Double.MAX_VALUE

                for (cand in segments) {
                    if (cand.id in visitedSegs || cand.points.size < 2) continue
                    val cPts = cand.points
                    val headDist = tail.distanceMetersTo(cPts.first())
                    val endDist = tail.distanceMetersTo(cPts.last())
                    val (useFwd, idx, connDist) = when {
                        headDist <= 22.0 && headDist <= endDist -> Triple(true, 0, headDist)
                        endDist <= 22.0 -> Triple(false, cPts.lastIndex, endDist)
                        else -> continue
                    }
                    val nextPt = if (useFwd) cPts[1] else cPts[cPts.lastIndex - 1]
                    val nextHeading = cPts[idx].bearingDegreesTo(nextPt)
                    val hdgDiff = angleDiffDeg(tailHeading, nextHeading)
                    if (hdgDiff > 65.0) continue
                    val sameNameBonus = if (!activeRoadName.isNullOrBlank() && (cand.name == activeRoadName || cand.ref == activeRoadName)) -25.0 else 0.0
                    val score = connDist + hdgDiff + sameNameBonus
                    if (score < nextBestScore) {
                        nextBestScore = score
                        nextChoice = Triple(cand, idx, useFwd)
                    }
                }

                if (nextChoice == null) break
                curSeg = nextChoice.first
                curIdx = nextChoice.second
                curFwd = nextChoice.third
                hops++
            }

            val intersections = detectIntersectionsAlongPath(outPts, segments, driverPos)
            return TracedForwardRoad(
                points = outPts,
                roadName = activeRoadName,
                geometricIntersections = intersections,
            )
        }

        private fun detectIntersectionsAlongPath(
            path: List<GeoPoint>,
            segments: List<RallyRoadSegment>,
            driverPos: GeoPoint,
        ): List<RallyRoadSign> {
            if (path.size < 2 || segments.isEmpty()) return emptyList()
            val out = mutableListOf<RallyRoadSign>()
            // Count distinct nearby road segments meeting each path vertex (degree >= 3 indicates a junction)
            var lastJunctionPt: GeoPoint? = null
            for (i in 1 until path.size) {
                val v = path[i]
                if (driverPos.distanceMetersTo(v) < 25.0) continue
                if (lastJunctionPt != null && lastJunctionPt.distanceMetersTo(v) < 45.0) continue

                var touchingWays = 0
                var crossingName: String? = null
                for (seg in segments) {
                    val near = seg.points.any { it.distanceMetersTo(v) <= 14.0 }
                    if (near) {
                        touchingWays++
                        if (crossingName == null && !seg.name.isNullOrBlank()) crossingName = seg.name
                    }
                }
                if (touchingWays >= 3) {
                    val isEnd = i == path.lastIndex
                    val kind = if (isEnd) RallySignKind.T_JUNCTION else RallySignKind.INTERSECTION
                    out += RallyRoadSign(
                        id = "jct_${i}_${(v.lat * 1e4).roundToInt()}",
                        kind = kind,
                        position = v,
                        label = crossingName,
                    )
                    lastJunctionPt = v
                }
            }
            return out
        }

        private fun matchSignsOntoPath(
            path: List<GeoPoint>,
            corridorSigns: List<RallyRoadSign>,
            settings: RallyCopilotSettings,
        ): List<RallyCallout> {
            if (path.size < 2 || corridorSigns.isEmpty()) return emptyList()
            val resampled = resamplePolyline(path, 15.0)
            val matched = mutableListOf<RallyCallout>()

            for (sign in corridorSigns) {
                val allowed = when (sign.kind) {
                    RallySignKind.STOP_SIGN -> settings.callStopSigns
                    RallySignKind.YIELD_SIGN, RallySignKind.TRAFFIC_SIGNAL, RallySignKind.RAIL_CROSSING ->
                        settings.callYieldAndSignals
                    RallySignKind.INTERSECTION, RallySignKind.T_JUNCTION, RallySignKind.ROUNDABOUT ->
                        settings.callIntersections
                }
                if (!allowed) continue

                var bestDistToPath = Double.MAX_VALUE
                var bestAlong = 0.0
                for (idx in resampled.indices) {
                    val d = resampled[idx].distanceMetersTo(sign.position)
                    if (d < bestDistToPath) {
                        bestDistToPath = d
                        bestAlong = idx * 15.0
                    }
                }
                if (bestDistToPath > 28.0 || bestAlong < 18.0) continue

                // Deduplicate same sign kind within 45 m along path
                if (matched.any { it.signKind == sign.kind && abs(it.distanceMeters - bestAlong) < 45.0 }) {
                    continue
                }

                val (badge, title, rank) = when (sign.kind) {
                    RallySignKind.STOP_SIGN -> Triple("STOP", "Stop Sign Ahead", 5)
                    RallySignKind.YIELD_SIGN -> Triple("YIELD", "Yield Ahead", 4)
                    RallySignKind.TRAFFIC_SIGNAL -> Triple("SIG", "Traffic Signal", 3)
                    RallySignKind.RAIL_CROSSING -> Triple("RAIL", "Rail Crossing", 5)
                    RallySignKind.ROUNDABOUT -> Triple("RND", "Roundabout Ahead", 4)
                    RallySignKind.T_JUNCTION -> Triple("T-JCT", "T-Junction Ahead", 4)
                    RallySignKind.INTERSECTION -> Triple(
                        "X-RD",
                        if (!sign.label.isNullOrBlank()) "Intersection, ${sign.label}" else "Crossroads Ahead",
                        3,
                    )
                }

                matched += RallyCallout(
                    id = "sign_${sign.id}",
                    category = RallyCalloutCategory.SIGN_OR_JUNCTION,
                    position = sign.position,
                    distanceMeters = bestAlong,
                    badgeCode = badge,
                    title = title,
                    signKind = sign.kind,
                    severityRank = rank,
                )
            }
            return matched
        }

        fun trimPolylineFromDriver(
            driverPos: GeoPoint,
            pts: List<GeoPoint>,
            maxMeters: Double,
        ): List<GeoPoint> {
            if (pts.size < 2) return pts
            var bestIdx = 0
            var bestD = Double.MAX_VALUE
            for (i in pts.indices) {
                val d = driverPos.distanceMetersTo(pts[i])
                if (d < bestD) {
                    bestD = d
                    bestIdx = i
                }
            }
            val out = ArrayList<GeoPoint>()
            out.add(driverPos)
            var acc = 0.0
            for (i in (bestIdx + 1) until pts.size) {
                acc += out.last().distanceMetersTo(pts[i])
                out.add(pts[i])
                if (acc >= maxMeters) break
            }
            return out
        }

        private fun angleDiffDeg(a: Double, b: Double): Double {
            val d = abs((a - b + 540.0) % 360.0 - 180.0)
            return min(d, 180.0)
        }
    }
}

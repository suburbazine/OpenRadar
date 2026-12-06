package com.openradar.core.engine.rally

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.settings.RallyCopilotSettings
import kotlinx.serialization.Serializable
import java.util.Locale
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

    @Synchronized
    fun reset() {
        recentAnnouncements.clear()
        lastVoiceAtMs = 0L
        previousVoiceAtMs = 0L
    }

    /** Reverts announcement tracking if TTS was temporarily unavailable or suppressed by a critical radar alert. */
    @Synchronized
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

    @Synchronized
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
            val trimmedRoute = trimPolylineFromDriver(
                driverPos = driverPos,
                pts = routeAheadPoints,
                maxMeters = MAX_LOOKAHEAD_METERS,
                driverBearingDeg = driverBearingDeg,
            )
            TracedForwardRoad(
                points = trimmedRoute,
                roadName = null,
                geometricIntersections = detectIntersectionsAlongPath(
                    trimmedRoute,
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
            .filter { it.distanceMeters in 10.0..MAX_LOOKAHEAD_METERS }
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
        val leadDistMeters = computeVoiceLeadDistanceMeters(primary, speedMps, settings.lookaheadSeconds)
        if (primary.distanceMeters > leadDistMeters) return null

        val existing = findMatchingAnnouncement(primary, nowMs)
        if (existing != null) {
            // Stay silent for everything behind `primary` until you pass it;
            // only fire a single close reminder for Stop Signs or Grade 1–2 curves when still too fast
            val isCriticalAhead = primary.signKind == RallySignKind.STOP_SIGN ||
                (primary.category == RallyCalloutCategory.CURVE && primary.grade <= 2)
            if (isCriticalAhead &&
                primary.distanceMeters <= 55.0 &&
                (nowMs - existing.announcedAtMs) > 3_500L &&
                !existing.closeReminded
            ) {
                if (primary.signKind == RallySignKind.STOP_SIGN) {
                    existing.closeReminded = true
                    return RallyVoiceCallout("${existing.id}:close", "Stop sign ahead", urgent = true)
                }
                val currentSpeedMph = speedMps.coerceAtLeast(0.0) * MPS_TO_MPH
                val advMph = primary.advisorySpeedMph
                val tooFast = advMph != null &&
                    evaluateTurnSpeedTier(currentSpeedMph, primary) >= RallyTurnSpeedTier.CAUTION
                if (tooFast) {
                    existing.closeReminded = true
                    val adv = if (unitMetric) {
                        (advMph!! * 1.60934).roundToInt()
                    } else {
                        advMph!!
                    }
                    val phrase = formatSpokenCurvePhrase(primary)
                    val text = if (settings.speakAdvisorySpeed) {
                        "$phrase, slow to $adv"
                    } else {
                        phrase
                    }
                    return RallyVoiceCallout("${existing.id}:close", text, urgent = true)
                }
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

        // Chain at most ONE immediately following curve into the same phrase when the straight
        // gap after exiting `primary` is short (<= 55 m / ~180 ft)
        val primaryEndDist = primary.distanceMeters + primary.curveLengthMeters
        val chained = callouts.getOrNull(1)?.takeIf { next ->
            val straightGap = next.distanceMeters - primaryEndDist
            next.category == RallyCalloutCategory.CURVE &&
                findMatchingAnnouncement(next, nowMs) == null &&
                (next.distanceMeters - primary.distanceMeters) >= 15.0 &&
                straightGap <= 55.0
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
        val spoken = formatRallySpeech(primary, chained, speedMps, settings, unitMetric)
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
        speedMps: Double,
        settings: RallyCopilotSettings,
        unitMetric: Boolean,
    ): String {
        val sb = StringBuilder()

        if (primary.category == RallyCalloutCategory.SIGN_OR_JUNCTION) {
            // Compensate lightly for TTS synth + phrase-lead latency (~0.35 s, capped at 10 m)
            // so the spoken sign distance matches where the car actually is when heard.
            val spokenMeters = (primary.distanceMeters - min(10.0, speedMps.coerceAtLeast(0.0) * 0.35)).coerceAtLeast(0.0)
            val distText = formatRallySpokenDistance(spokenMeters, unitMetric)
            sb.append(primary.title).append(", ").append(distText)
        } else {
            // Concise rally pacenote: turn direction + sharpness (+ crisp comma-separated modifier),
            // no degrees, and speed warning ONLY when approaching faster than targetLateralG entry speed.
            sb.append(formatSpokenCurvePhrase(primary))
            val currentSpeedMph = speedMps.coerceAtLeast(0.0) * MPS_TO_MPH
            val advMph = primary.advisorySpeedMph
            if (settings.speakAdvisorySpeed &&
                advMph != null &&
                evaluateTurnSpeedTier(currentSpeedMph, primary) >= RallyTurnSpeedTier.CAUTION
            ) {
                val adv = if (unitMetric) {
                    (advMph * 1.60934).roundToInt()
                } else {
                    advMph
                }
                sb.append(", slow to ").append(adv)
            }
        }

        if (chained != null) {
            sb.append(", into ").append(formatSpokenCurvePhrase(chained))
        }
        return sb.toString()
    }

    companion object {
        const val MIN_TARGET_LATERAL_G = 0.25f
        const val MAX_TARGET_LATERAL_G = 1.10f
        private const val MAX_LOOKAHEAD_METERS = 1_100.0

        /**
         * Formats a curve callout for crisp TTS enunciation: inserts a brief comma pause before
         * curve modifiers ("Left 3, tightens") so TTS articulates initial/medial consonants cleanly
         * instead of slurring "three tightens" together.
         */
        fun formatSpokenCurvePhrase(callout: RallyCallout): String {
            if (callout.category != RallyCalloutCategory.CURVE) return callout.title
            val dirWord = if (callout.direction == RallyTurnDirection.LEFT) "Left" else "Right"
            val base = if (callout.grade == 0) "Hairpin $dirWord" else "$dirWord ${callout.grade}"
            return when (callout.modifier) {
                RallyCurveModifier.TIGHTENS -> "$base, tightens"
                RallyCurveModifier.OPENS -> "$base, opens"
                RallyCurveModifier.LONG -> "$base, long"
                RallyCurveModifier.NONE -> base
            }
        }
        private const val RESAMPLE_STEP_METERS = 8.0
        private const val DEDUP_SPATIAL_RADIUS_METERS = 40.0
        private const val MIN_CALLOUT_GAP_MS = 3_200L

        data class SegmentProjection(
            val point: GeoPoint,
            val crossTrackMeters: Double,
            val t: Double,
            val alongSegMeters: Double,
            val segLenMeters: Double,
        )

        data class TracedForwardRoad(
            val points: List<GeoPoint>,
            val roadName: String?,
            val geometricIntersections: List<RallyRoadSign>,
        )

        /**
         * Severity-aware voice callout lead distance so sharp hazards are announced earlier
         * while gentle bends are never called 700–1,000 ft prematurely.
         */
        fun computeVoiceLeadDistanceMeters(
            callout: RallyCallout,
            speedMps: Double,
            lookaheadSeconds: Float,
        ): Double {
            val effectiveLookahead = lookaheadSeconds.coerceIn(2.5f, 7.0f).toDouble()
            val v = speedMps.coerceAtLeast(0.0)
            val isCritical = callout.severityRank >= 5 ||
                (callout.category == RallyCalloutCategory.CURVE && callout.grade <= 2)
            val isModerate = (callout.category == RallyCalloutCategory.CURVE && callout.grade in 3..4) ||
                callout.signKind == RallySignKind.YIELD_SIGN ||
                callout.signKind == RallySignKind.ROUNDABOUT ||
                callout.signKind == RallySignKind.T_JUNCTION
            return when {
                isCritical -> (v * effectiveLookahead).coerceIn(55.0, 175.0)
                isModerate -> (v * effectiveLookahead * 0.80).coerceIn(45.0, 140.0)
                else -> (v * effectiveLookahead * 0.65).coerceIn(38.0, 110.0)
            }
        }

        /**
         * High-precision spoken distance formatter for Rally Co-Pilot.
         * Avoids coarse 100 ft floor clamping on close calls and avoids the broad
         * "a quarter mile" bucket (0.20–0.40 mi) that can be off by hundreds of feet.
         */
        fun formatRallySpokenDistance(meters: Double, metric: Boolean): String {
            val m = meters.coerceAtLeast(0.0)
            return if (metric) {
                when {
                    m < 12.0 -> "now"
                    m < 95.0 -> "${max(10, (m / 10.0).roundToInt() * 10)} meters"
                    m <= 950.0 -> "${((m / 25.0).roundToInt() * 25)} meters"
                    m <= 1_050.0 -> "1 kilometer"
                    else -> String.format(Locale.US, "%.1f kilometers", m / 1_000.0)
                }
            } else {
                val feet = m * 3.28084
                val miles = m / MILE_TO_METERS
                when {
                    feet < 38.0 -> "now"
                    feet <= 262.0 -> "${max(50, (feet / 25.0).roundToInt() * 25)} feet"
                    feet <= 1_025.0 -> "${((feet / 50.0).roundToInt() * 50)} feet"
                    miles in 0.235..0.265 -> "a quarter mile"
                    miles in 0.475..0.525 -> "half a mile"
                    miles in 0.95..1.05 -> "one mile"
                    else -> String.format(Locale.US, "%.1f miles", miles)
                }
            }
        }

        /**
         * Projects [pos] perpendicularly onto segment [a] -> [b] in local flat-earth meters.
         */
        fun projectOntoSegment(pos: GeoPoint, a: GeoPoint, b: GeoPoint): SegmentProjection {
            val cosLat = cos(pos.lat * PI / 180.0).coerceAtLeast(0.1)
            val mLat = 111_320.0
            val mLon = 111_320.0 * cosLat
            val abx = (b.lon - a.lon) * mLon
            val aby = (b.lat - a.lat) * mLat
            val apx = (pos.lon - a.lon) * mLon
            val apy = (pos.lat - a.lat) * mLat
            val abLenSq = abx * abx + aby * aby
            if (abLenSq < 1e-4) {
                val cross = sqrt(apx * apx + apy * apy)
                return SegmentProjection(a, cross, 0.0, 0.0, 0.0)
            }
            val t = ((apx * abx + apy * aby) / abLenSq).coerceIn(0.0, 1.0)
            val projPt = GeoPoint(
                lat = a.lat + (b.lat - a.lat) * t,
                lon = a.lon + (b.lon - a.lon) * t,
            )
            val dx = apx - abx * t
            val dy = apy - aby * t
            val segLen = sqrt(abLenSq)
            return SegmentProjection(
                point = projPt,
                crossTrackMeters = sqrt(dx * dx + dy * dy),
                t = t,
                alongSegMeters = t * segLen,
                segLenMeters = segLen,
            )
        }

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
            val cumDist = DoubleArray(n)
            for (k in 1 until n) {
                cumDist[k] = cumDist[k - 1] + pts[k - 1].distanceMetersTo(pts[k])
            }

            val rawKappa = DoubleArray(n)
            // 1-step boundary curvature preserves very close turn-ins (10-24 m ahead)
            rawKappa[1] = signedCurvatureRadPerMeter(pts[0], pts[1], pts[2])
            // 2-step stencil (16 m half-chord) suppresses tiny OSM node micro-jitter
            for (i in 2 until n - 2) {
                rawKappa[i] = signedCurvatureRadPerMeter(pts[i - 2], pts[i], pts[i + 2])
            }
            rawKappa[n - 2] = signedCurvatureRadPerMeter(pts[n - 3], pts[n - 2], pts[n - 1])

            // Zero-phase [0.25, 0.5, 0.25] smoothing
            val kappa = DoubleArray(n)
            for (i in 1 until n - 1) {
                kappa[i] = (rawKappa[i - 1] + 2.0 * rawKappa[i] + rawKappa[i + 1]) / 4.0
            }

            // Threshold curvature corresponding to Grade 6 (~460 m radius => |k| >= 0.00217)
            val entryThresh = 1.0 / 460.0
            val out = mutableListOf<RallyCallout>()
            var i = 1
            while (i < n - 1) {
                val k = kappa[i]
                if (abs(k) < entryThresh) {
                    i++
                    continue
                }
                val dirSign = sign(k)
                val startIdx = i
                var endIdx = i
                while (endIdx + 1 < n - 1 && sign(kappa[endIdx + 1]) == dirSign && abs(kappa[endIdx + 1]) >= entryThresh * 0.65) {
                    endIdx++
                }

                var peakAbsK = 0.0
                var peakIdx = startIdx
                var firstHalfPeak = 0.0
                var secondHalfPeak = 0.0
                var totalSweepRad = 0.0
                val midIdx = (startIdx + endIdx) / 2
                for (j in startIdx..endIdx) {
                    val ak = abs(kappa[j])
                    if (ak > peakAbsK) {
                        peakAbsK = ak
                        peakIdx = j
                    }
                    if (j <= midIdx && ak > firstHalfPeak) firstHalfPeak = ak
                    if (j >= midIdx && ak > secondHalfPeak) secondHalfPeak = ak
                    val ds = (cumDist[(j + 1).coerceAtMost(n - 1)] - cumDist[(j - 1).coerceAtLeast(0)]) * 0.5
                    totalSweepRad += ak * ds
                }

                val sweepDeg = totalSweepRad * (180.0 / PI)
                if (peakAbsK > 1e-4 && sweepDeg >= 16.0) {
                    val minRadiusM = (1.0 / peakAbsK).coerceIn(8.0, 900.0)
                    val grade = classifyWrcGrade(minRadiusM, sweepDeg)
                    if (grade <= settings.maxCalloutGrade.coerceIn(1, 6)) {
                        // A symmetric stencil + [0.25, 0.5, 0.25] filter crosses ~45-50% of local
                        // curve curvature right at the true geometric turn-in / turn-exit point.
                        val entryRefPeak = max(firstHalfPeak, peakAbsK * 0.45)
                        val turnInThresh = max(entryThresh, min(entryRefPeak, peakAbsK) * 0.45)
                        var entryIdx = peakIdx
                        for (j in startIdx..peakIdx) {
                            if (abs(kappa[j]) >= turnInThresh) {
                                entryIdx = j
                                break
                            }
                        }

                        val (distAhead, entryPos) = if (entryIdx > 0 && abs(kappa[entryIdx - 1]) < turnInThresh) {
                            val kPrev = abs(kappa[entryIdx - 1])
                            val kCurr = abs(kappa[entryIdx])
                            val frac = if (kCurr > kPrev + 1e-6) {
                                ((turnInThresh - kPrev) / (kCurr - kPrev)).coerceIn(0.0, 1.0)
                            } else 1.0
                            val d = cumDist[entryIdx - 1] + (cumDist[entryIdx] - cumDist[entryIdx - 1]) * frac
                            val aPt = pts[entryIdx - 1]
                            val bPt = pts[entryIdx]
                            val p = GeoPoint(
                                lat = aPt.lat + (bPt.lat - aPt.lat) * frac,
                                lon = aPt.lon + (bPt.lon - aPt.lon) * frac,
                            )
                            d to p
                        } else {
                            cumDist[entryIdx] to pts[entryIdx]
                        }

                        val exitRefPeak = max(secondHalfPeak, peakAbsK * 0.45)
                        val turnExitThresh = max(entryThresh, min(exitRefPeak, peakAbsK) * 0.45)
                        var exitIdx = peakIdx
                        for (j in endIdx downTo peakIdx) {
                            if (abs(kappa[j]) >= turnExitThresh) {
                                exitIdx = j
                                break
                            }
                        }
                        val curveLen = (cumDist[exitIdx] - distAhead).coerceAtLeast(RESAMPLE_STEP_METERS)

                        val direction = if (dirSign < 0.0) RallyTurnDirection.LEFT else RallyTurnDirection.RIGHT
                        val modifier = when {
                            firstHalfPeak > 1e-4 && secondHalfPeak > firstHalfPeak * 1.38 && curveLen >= 36.0 ->
                                RallyCurveModifier.TIGHTENS
                            secondHalfPeak > 1e-4 && firstHalfPeak > secondHalfPeak * 1.38 && curveLen >= 36.0 ->
                                RallyCurveModifier.OPENS
                            curveLen >= 110.0 -> RallyCurveModifier.LONG
                            else -> RallyCurveModifier.NONE
                        }

                        val approachFrom = pts[(entryIdx - 2).coerceAtLeast(0)]
                        val approachTo = if (entryIdx > 0) pts[entryIdx] else pts[1]
                        val entryBearing = approachFrom.bearingDegreesTo(approachTo)
                        val turnRateDegPerSec = (speedMps / minRadiusM) * (180.0 / PI)
                        val latAccel = settings.targetLateralG.coerceIn(MIN_TARGET_LATERAL_G, MAX_TARGET_LATERAL_G) * 9.81
                        val advMph = (sqrt(latAccel * minRadiusM) * MPS_TO_MPH).roundToInt().coerceIn(10, 140)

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
                            id = "curve_${entryIdx}_$badge",
                            category = RallyCalloutCategory.CURVE,
                            position = entryPos,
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

            // Project driver perpendicularly onto every road edge (handles arbitrarily long OSM edges)
            var bestSeg: RallyRoadSegment? = null
            var bestEdgeIdx = 0
            var bestForward = true
            var bestProj: SegmentProjection? = null
            var bestEdgeHeading = driverBearingDeg
            var bestScore = Double.MAX_VALUE

            for (seg in segments) {
                val pts = seg.points
                if (pts.size < 2) continue
                for (i in 0 until pts.size - 1) {
                    val proj = projectOntoSegment(driverPos, pts[i], pts[i + 1])
                    if (proj.crossTrackMeters > 45.0 || proj.segLenMeters < 0.5) continue
                    val fwdBearing = pts[i].bearingDegreesTo(pts[i + 1])
                    val revBearing = (fwdBearing + 180.0) % 360.0
                    val fwdDiff = angleDiffDeg(driverBearingDeg, fwdBearing)
                    val revDiff = angleDiffDeg(driverBearingDeg, revBearing)
                    val (useFwd, diff) = if (fwdDiff <= revDiff) true to fwdDiff else false to revDiff
                    if (diff > 65.0) continue
                    // Slight preference for interior edge over already-passed endpoint at shared vertices
                    val endPenalty = if ((useFwd && proj.t >= 0.999) || (!useFwd && proj.t <= 0.001)) 0.5 else 0.0
                    val score = proj.crossTrackMeters + diff * 0.55 + endPenalty
                    if (score < bestScore) {
                        bestScore = score
                        bestSeg = seg
                        bestEdgeIdx = i
                        bestForward = useFwd
                        bestProj = proj
                        bestEdgeHeading = if (useFwd) fwdBearing else revBearing
                    }
                }
            }

            val startSeg = bestSeg ?: return TracedForwardRoad(emptyList(), null, emptyList())
            val startProj = bestProj ?: return TracedForwardRoad(emptyList(), null, emptyList())
            val outPts = ArrayList<GeoPoint>()
            val visitedSegs = HashSet<Long>()
            // Anchor on the projected road centerline to eliminate artificial GPS lateral kinks
            outPts.add(startProj.point)

            var curSeg = startSeg
            var curNextIdx = if (bestForward) bestEdgeIdx + 1 else bestEdgeIdx
            var curFwd = bestForward
            var tailHeading = bestEdgeHeading
            var totalDist = 0.0
            val activeRoadName = startSeg.name ?: startSeg.ref

            fun appendForwardPoint(pt: GeoPoint): Boolean {
                val prev = outPts.last()
                val d = prev.distanceMetersTo(pt)
                if (d < 0.5) return false
                if (totalDist + d >= maxDistMeters) {
                    val remain = (maxDistMeters - totalDist).coerceAtLeast(0.0)
                    val frac = (remain / d).coerceIn(0.0, 1.0)
                    val cutoff = GeoPoint(
                        lat = prev.lat + (pt.lat - prev.lat) * frac,
                        lon = prev.lon + (pt.lon - prev.lon) * frac,
                    )
                    if (prev.distanceMetersTo(cutoff) >= 0.5) {
                        tailHeading = prev.bearingDegreesTo(cutoff)
                        outPts.add(cutoff)
                    }
                    totalDist = maxDistMeters
                    return true
                }
                tailHeading = prev.bearingDegreesTo(pt)
                outPts.add(pt)
                totalDist += d
                return false
            }

            var hops = 0
            while (totalDist < maxDistMeters && hops < 24) {
                visitedSegs.add(curSeg.id)
                val pts = curSeg.points
                if (curFwd) {
                    for (j in curNextIdx until pts.size) {
                        if (appendForwardPoint(pts[j])) break
                    }
                } else {
                    for (j in curNextIdx downTo 0) {
                        if (appendForwardPoint(pts[j])) break
                    }
                }
                if (totalDist >= maxDistMeters) break

                val tail = outPts.last()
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
                    val anchor = cPts[idx]
                    // Compute heading across at least 4 m so tiny OSM connector nodes don't skew angle
                    val lookPt = if (useFwd) {
                        var k = 1
                        while (k < cPts.lastIndex && anchor.distanceMetersTo(cPts[k]) < 4.0) k++
                        cPts[k]
                    } else {
                        var k = cPts.lastIndex - 1
                        while (k > 0 && anchor.distanceMetersTo(cPts[k]) < 4.0) k--
                        cPts[k]
                    }
                    val nextHeading = anchor.bearingDegreesTo(lookPt)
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
                val (nextSeg, connIdx, nextFwd) = nextChoice
                if (tail.distanceMetersTo(nextSeg.points[connIdx]) > 1.5) {
                    if (appendForwardPoint(nextSeg.points[connIdx])) break
                }
                curSeg = nextSeg
                curFwd = nextFwd
                curNextIdx = if (nextFwd) 1 else nextSeg.points.lastIndex - 1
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
            val cumDist = DoubleArray(path.size)
            for (i in 1 until path.size) {
                cumDist[i] = cumDist[i - 1] + path[i - 1].distanceMetersTo(path[i])
            }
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
                for (i in 0 until path.size - 1) {
                    val proj = projectOntoSegment(sign.position, path[i], path[i + 1])
                    if (proj.crossTrackMeters < bestDistToPath) {
                        bestDistToPath = proj.crossTrackMeters
                        bestAlong = cumDist[i] + proj.alongSegMeters
                    }
                }
                if (bestDistToPath > 25.0 || bestAlong < 10.0) continue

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
            driverBearingDeg: Double = Double.NaN,
        ): List<GeoPoint> {
            if (pts.size < 2) return pts
            var bestEdge = 0
            var bestProj = projectOntoSegment(driverPos, pts[0], pts[1])
            var bestScore = Double.MAX_VALUE

            for (i in 0 until pts.size - 1) {
                val proj = projectOntoSegment(driverPos, pts[i], pts[i + 1])
                val hdgPenalty = if (!driverBearingDeg.isNaN() && proj.segLenMeters >= 1.0) {
                    val segBearing = pts[i].bearingDegreesTo(pts[i + 1])
                    angleDiffDeg(driverBearingDeg, segBearing) * 0.45
                } else 0.0
                val endPenalty = if (proj.t >= 0.999 && i < pts.size - 2) 0.5 else 0.0
                val score = proj.crossTrackMeters + hdgPenalty + endPenalty
                if (score < bestScore) {
                    bestScore = score
                    bestEdge = i
                    bestProj = proj
                }
            }

            val out = ArrayList<GeoPoint>()
            out.add(bestProj.point)
            var acc = 0.0
            for (i in (bestEdge + 1) until pts.size) {
                val prev = out.last()
                val next = pts[i]
                val d = prev.distanceMetersTo(next)
                if (d < 0.5 && i < pts.lastIndex) continue
                if (acc + d >= maxMeters && d > 0.5) {
                    val remain = (maxMeters - acc).coerceAtLeast(0.0)
                    val frac = (remain / d).coerceIn(0.0, 1.0)
                    val cutoff = GeoPoint(
                        lat = prev.lat + (next.lat - prev.lat) * frac,
                        lon = prev.lon + (next.lon - prev.lon) * frac,
                    )
                    if (prev.distanceMetersTo(cutoff) >= 0.5) {
                        out.add(cutoff)
                    }
                    break
                }
                out.add(next)
                acc += d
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

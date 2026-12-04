package com.openradar.core.engine.risk

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.settings.LocalSightingRecord
import java.util.Calendar
import kotlin.math.abs

data class RiskAssessment(
    val score: Double, // 0.0 .. 10.0
    val label: String, // LOW, MODERATE, ELEVATED, HIGH, EXTREME
    val nearbyHistoricalCount: Int,
)

/**
 * Predictive Enforcement Risk Score Estimator (0.0 – 10.0).
 *
 * Combines:
 * 1. Live active threats (RD bogeys, police reports, patrol aircraft, fixed cameras)
 * 2. Local 365-day historical patrol sighting density (privacy-preserving, stored on device)
 * 3. Time-of-day / day-of-week enforcement cadence weighting (commute & weekend peaks)
 */
object RiskScoreEstimator {

    fun estimate(
        driverPos: GeoPoint?,
        activeThreats: List<MapThreat>,
        historicalSightings: List<LocalSightingRecord>,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): RiskAssessment {
        var score = 0.8 // baseline open-road awareness

        // 1. Live threat contribution
        for (t in activeThreats) {
            if (t.muted || t.acknowledged) continue
            score += when (t.kind) {
                ThreatKind.LASER -> 6.5
                ThreatKind.RADAR -> if (t.severity == ThreatSeverity.CRITICAL) 5.5 else 3.2
                ThreatKind.POLICE -> if (t.distanceMeters <= 1.5 * MILE_TO_METERS) 4.2 else 2.2
                ThreatKind.AIRCRAFT -> if (t.severity == ThreatSeverity.HIGH) 3.4 else 1.1
                ThreatKind.CAMERA, ThreatKind.ALPR -> if (t.distanceMeters <= 0.8 * MILE_TO_METERS) 2.1 else 0.9
                else -> 0.35
            }
        }

        // 2. Historical 365-day sighting density within 2.5 miles + time-of-day match
        val cal = Calendar.getInstance().apply { timeInMillis = nowEpochMs }
        val curHour = cal.get(Calendar.HOUR_OF_DAY)
        val curDow = cal.get(Calendar.DAY_OF_WEEK)
        var nearbyCount = 0

        if (driverPos != null && driverPos.isValid()) {
            val maxAgeMs = 365L * 86_400_000L
            for (s in historicalSightings) {
                if (nowEpochMs - s.epochMs > maxAgeMs) continue
                val dist = driverPos.distanceMetersTo(GeoPoint(s.lat, s.lon))
                if (dist > 2.5 * MILE_TO_METERS) continue
                nearbyCount++
                val distWeight = (1.0 - dist / (2.5 * MILE_TO_METERS)).coerceIn(0.2, 1.0)
                val hourDiff = minOf(abs(curHour - s.hourOfDay), 24 - abs(curHour - s.hourOfDay))
                val timeBoost = if (hourDiff <= 2) 1.35 else 0.75
                val dowBoost = if (s.dayOfWeek == curDow) 1.2 else 0.9
                score += 0.65 * distWeight * timeBoost * dowBoost
            }
        }

        // 3. Time-of-day / day-of-week patrol activity baseline
        val rushHour = curHour in 7..9 || curHour in 15..18
        val lateNight = curHour >= 22 || curHour <= 3
        val weekend = curDow == Calendar.FRIDAY || curDow == Calendar.SATURDAY
        if (rushHour) score += 0.7
        if (weekend && (curHour in 10..20 || lateNight)) score += 0.6

        val clamped = score.coerceIn(0.0, 10.0)
        val label = when {
            clamped >= 8.0 -> "EXTREME"
            clamped >= 6.0 -> "HIGH"
            clamped >= 4.0 -> "ELEVATED"
            clamped >= 2.0 -> "MODERATE"
            else -> "LOW"
        }
        return RiskAssessment(clamped, label, nearbyCount)
    }
}

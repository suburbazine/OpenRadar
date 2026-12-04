package com.openradar.core.audio

import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import java.util.Locale

enum class AlertAudioPriority {
    /** Transiently ducks music (Spotify/radio) for urgent alerts: Laser, Ka, Close Police, Patrol Aircraft. */
    CRITICAL_DUCK,

    /** Soft non-ducking mix on navigation guidance channel for low-priority advisories. */
    ADVISORY_MIX,
}

data class ToneSegment(
    val freqHz: Double,
    val durationMs: Int,
    val pauseAfterMs: Int = 40,
    val gain: Float = 0.6f,
)

data class AudioAlertPlan(
    val alertKey: String,
    val priority: AlertAudioPriority,
    val tones: List<ToneSegment>,
    val spokenText: String?,
)

/**
 * Pure-Kotlin priority & cooldown policy deciding whether an alert should duck music,
 * soft-mix a chime, or be suppressed due to mute/cooldown.
 */
class AlertAudioPolicy(
    private val defaultCooldownMs: Long = 15_000L,
    private val criticalCooldownMs: Long = 6_000L,
) {
    private val lastAnnouncedMs = HashMap<String, Long>()

    @Synchronized
    fun reset() {
        lastAnnouncedMs.clear()
    }

    @Synchronized
    fun planForThreat(
        threat: MapThreat,
        muted: Boolean,
        nowMs: Long,
    ): AudioAlertPlan? {
        if (muted || threat.muted || !threat.active) return null

        val isCritical = threat.severity == ThreatSeverity.CRITICAL ||
            threat.kind == ThreatKind.LASER ||
            (threat.kind == ThreatKind.RADAR && threat.severity == ThreatSeverity.HIGH) ||
            (threat.kind == ThreatKind.POLICE && threat.distanceMeters <= 1_609.0) ||
            (threat.kind == ThreatKind.AIRCRAFT && threat.severity == ThreatSeverity.HIGH)

        val priority = if (isCritical) AlertAudioPriority.CRITICAL_DUCK else AlertAudioPriority.ADVISORY_MIX
        val cooldown = if (isCritical) criticalCooldownMs else defaultCooldownMs
        val prev = lastAnnouncedMs[threat.id]
        if (prev != null && (nowMs - prev) < cooldown) {
            return null
        }
        lastAnnouncedMs[threat.id] = nowMs

        val tones = when (threat.kind) {
            ThreatKind.LASER -> listOf(
                ToneSegment(2400.0, 90, 35, 0.85f),
                ToneSegment(1800.0, 90, 35, 0.85f),
                ToneSegment(2400.0, 90, 35, 0.85f),
            )
            ThreatKind.RADAR -> if (isCritical) {
                listOf(ToneSegment(1480.0, 110, 45, 0.75f), ToneSegment(1480.0, 110, 40, 0.75f))
            } else {
                listOf(ToneSegment(920.0, 90, 40, 0.45f))
            }
            ThreatKind.POLICE -> listOf(
                ToneSegment(784.0, 90, 30, 0.65f),
                ToneSegment(1046.5, 130, 40, 0.65f),
            )
            ThreatKind.AIRCRAFT -> listOf(
                ToneSegment(660.0, 100, 35, 0.65f),
                ToneSegment(880.0, 120, 40, 0.65f),
            )
            ThreatKind.CAMERA -> listOf(ToneSegment(880.0, 80, 40, 0.45f))
            ThreatKind.HAZARD -> listOf(ToneSegment(620.0, 80, 40, 0.40f))
        }

        val distMiles = threat.distanceMeters / 1609.344
        val spoken = when {
            threat.kind == ThreatKind.LASER -> "Laser alert! ${threat.title}"
            threat.kind == ThreatKind.RADAR -> threat.title
            distMiles >= 0.25 -> String.format(Locale.US, "%s, %.1f miles ahead", threat.title, distMiles)
            threat.distanceMeters > 0.0 -> "${threat.title} nearby"
            else -> threat.title
        }

        return AudioAlertPlan(
            alertKey = threat.id,
            priority = priority,
            tones = tones,
            spokenText = if (isCritical || threat.kind == ThreatKind.CAMERA) spoken else null,
        )
    }
}

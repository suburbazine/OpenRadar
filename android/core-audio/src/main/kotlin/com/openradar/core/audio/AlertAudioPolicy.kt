package com.openradar.core.audio

import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.engine.settings.AudioSettings
import com.openradar.core.engine.settings.ToneProfile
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
    val triggerVibrate: Boolean = false,
)

/**
 * Pure-Kotlin priority, tone-profile, TTS formatting, and dynamic beeper cadence policy.
 */
class AlertAudioPolicy(
    private val defaultCooldownMs: Long = 15_000L,
    private val criticalCooldownMs: Long = 6_000L,
) {
    private val lastAnnouncedMs = HashMap<String, Long>()
    private var lastBeepMs: Long = 0L

    @Synchronized
    fun reset() {
        lastAnnouncedMs.clear()
        lastBeepMs = 0L
    }

    @Synchronized
    fun planForThreat(
        threat: MapThreat,
        muted: Boolean,
        nowMs: Long,
        audioSettings: AudioSettings = AudioSettings(),
        unitMetric: Boolean = false,
    ): AudioAlertPlan? {
        if (muted || audioSettings.masterMuted || threat.muted || threat.acknowledged || !threat.active || !threat.inPathOfTravel) return null

        val isCritical = threat.severity == ThreatSeverity.CRITICAL ||
            threat.kind == ThreatKind.LASER ||
            (threat.kind == ThreatKind.RADAR && threat.severity == ThreatSeverity.HIGH) ||
            (threat.kind == ThreatKind.POLICE && threat.distanceMeters <= 1_609.0) ||
            (threat.kind == ThreatKind.AIRCRAFT && threat.severity == ThreatSeverity.HIGH)

        val priority = if (isCritical && audioSettings.duckMusicOnCritical) {
            AlertAudioPriority.CRITICAL_DUCK
        } else {
            AlertAudioPriority.ADVISORY_MIX
        }

        val cooldown = if (isCritical) criticalCooldownMs else defaultCooldownMs
        val prev = lastAnnouncedMs[threat.id]
        if (prev != null && (nowMs - prev) < cooldown) {
            return null
        }
        lastAnnouncedMs[threat.id] = nowMs

        val g = audioSettings.volumeGain.coerceIn(0.15f, 2.0f)
        val tones = buildTonesForProfile(threat.kind, isCritical, audioSettings.toneProfile, g)

        val spoken = if (audioSettings.ttsEnabled && (isCritical || threat.kind == ThreatKind.CAMERA || threat.kind == ThreatKind.POLICE)) {
            formatSpokenText(threat, audioSettings, unitMetric)
        } else {
            null
        }

        return AudioAlertPlan(
            alertKey = threat.id,
            priority = priority,
            tones = tones,
            spokenText = spoken,
            triggerVibrate = isCritical && audioSettings.vibrateOnCritical,
        )
    }

    /**
     * Dynamic proximity / signal-strength beeper for active radar detector bogeys.
     * Cadence accelerates from 900 ms (strength 1) down to 160 ms (strength 8).
     */
    @Synchronized
    fun planDynamicBeep(
        strength: Int,
        isCriticalBand: Boolean,
        nowMs: Long,
        audioSettings: AudioSettings,
    ): ToneSegment? {
        if (audioSettings.masterMuted || !audioSettings.dynamicBeeperEnabled || strength <= 0) return null
        val clamped = strength.coerceIn(1, 8)
        val intervalMs = (980L - clamped * 102L).coerceIn(160L, 900L)
        if (nowMs - lastBeepMs < intervalMs) return null
        lastBeepMs = nowMs

        val freq = when (audioSettings.toneProfile) {
            ToneProfile.UNIDEN_CLASSIC -> if (isCriticalBand) 1680.0 + clamped * 45.0 else 960.0 + clamped * 25.0
            ToneProfile.MINIMAL_CHIME -> if (isCriticalBand) 1180.0 else 760.0
            ToneProfile.TACTICAL -> if (isCriticalBand) 1420.0 + clamped * 35.0 else 880.0 + clamped * 20.0
        }
        return ToneSegment(
            freqHz = freq,
            durationMs = if (clamped >= 6) 55 else 70,
            pauseAfterMs = 15,
            gain = (0.65f * audioSettings.volumeGain.coerceIn(0.15f, 2.0f)).coerceIn(0.1f, 0.95f),
        )
    }

    private fun buildTonesForProfile(
        kind: ThreatKind,
        isCritical: Boolean,
        profile: ToneProfile,
        gainScale: Float,
    ): List<ToneSegment> {
        val raw = when (profile) {
            ToneProfile.UNIDEN_CLASSIC -> when (kind) {
                ThreatKind.LASER -> listOf(
                    ToneSegment(2600.0, 80, 25, 0.9f),
                    ToneSegment(2100.0, 80, 25, 0.9f),
                    ToneSegment(2600.0, 80, 25, 0.9f),
                    ToneSegment(2100.0, 80, 25, 0.9f),
                )
                ThreatKind.RADAR -> if (isCritical) {
                    listOf(ToneSegment(1720.0, 95, 35, 0.8f), ToneSegment(1720.0, 95, 35, 0.8f))
                } else {
                    listOf(ToneSegment(1020.0, 100, 40, 0.55f))
                }
                ThreatKind.POLICE -> listOf(ToneSegment(880.0, 85, 25, 0.7f), ToneSegment(1174.0, 120, 35, 0.7f))
                ThreatKind.AIRCRAFT -> listOf(ToneSegment(740.0, 95, 30, 0.65f), ToneSegment(987.0, 115, 35, 0.65f))
                else -> listOf(ToneSegment(820.0, 75, 30, 0.45f))
            }
            ToneProfile.MINIMAL_CHIME -> when {
                kind == ThreatKind.LASER -> listOf(ToneSegment(2000.0, 110, 40, 0.8f), ToneSegment(2000.0, 110, 40, 0.8f))
                isCritical -> listOf(ToneSegment(1046.5, 110, 35, 0.65f))
                else -> listOf(ToneSegment(659.25, 85, 30, 0.4f))
            }
            ToneProfile.TACTICAL -> when (kind) {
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
                ThreatKind.CAMERA, ThreatKind.ALPR -> listOf(ToneSegment(880.0, 80, 40, 0.60f))
                else -> listOf(ToneSegment(620.0, 80, 40, 0.52f))
            }
        }
        return raw.map { it.copy(gain = (it.gain * gainScale).coerceIn(0.08f, 0.95f)) }
    }

    private fun formatSpokenText(threat: MapThreat, settings: AudioSettings, unitMetric: Boolean): String {
        if (threat.kind == ThreatKind.LASER) return "Laser alert! ${threat.title}"
        if (threat.kind == ThreatKind.RADAR) {
            return if (settings.ttsSpeakFrequency) {
                threat.title
            } else {
                threat.title.substringBefore(" ") + " band radar"
            }
        }
        if (!settings.ttsSpeakDistance || threat.distanceMeters <= 0.0) return threat.title
        return if (unitMetric) {
            val km = threat.distanceMeters / 1000.0
            if (km >= 0.3) String.format(Locale.US, "%s, %.1f kilometers ahead", threat.title, km)
            else "${threat.title} nearby"
        } else {
            val mi = threat.distanceMeters / 1609.344
            if (mi >= 0.25) String.format(Locale.US, "%s, %.1f miles ahead", threat.title, mi)
            else "${threat.title} nearby"
        }
    }
}

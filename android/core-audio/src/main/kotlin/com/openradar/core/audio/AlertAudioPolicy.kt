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
    val freqEndHz: Double = freqHz,
    val harmonicFreqHz: Double = 0.0,
    val harmonicGain: Float = 0.0f,
)

data class AudioAlertPlan(
    val alertKey: String,
    val priority: AlertAudioPriority,
    val tones: List<ToneSegment>,
    val spokenText: String?,
    val triggerVibrate: Boolean = false,
    val category: AlertSoundCategory = AlertSoundCategory.WORK_ZONE_HAZARD,
    val forcePreempt: Boolean = false,
)

/**
 * Pure-Kotlin priority classification, distinct per-alert acoustic signatures, TTS formatting,
 * and band-aware dynamic beeper cadence policy.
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

    /** Clears cooldown for an alert key whose playback was suppressed by a higher-priority sound. */
    @Synchronized
    fun revertAnnouncement(alertKey: String, expectedTimestampMs: Long) {
        if (lastAnnouncedMs[alertKey] == expectedTimestampMs) {
            lastAnnouncedMs.remove(alertKey)
        }
    }

    @Synchronized
    fun planForThreat(
        threat: MapThreat,
        muted: Boolean,
        nowMs: Long,
        audioSettings: AudioSettings = AudioSettings(),
        unitMetric: Boolean = false,
    ): AudioAlertPlan? {
        if (muted || audioSettings.masterMuted || threat.muted || threat.audioDucked || threat.acknowledged || !threat.active || !threat.inPathOfTravel) return null

        val category = classifyThreat(threat)
        val isCritical = threat.severity == ThreatSeverity.CRITICAL ||
            category == AlertSoundCategory.LASER ||
            category == AlertSoundCategory.RADAR_KA ||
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
        val tones = buildTonesForCategory(category, audioSettings.toneProfile, g)

        val shouldSpeak = audioSettings.ttsEnabled && (
            isCritical ||
                threat.kind == ThreatKind.CAMERA ||
                threat.kind == ThreatKind.ALPR ||
                threat.kind == ThreatKind.POLICE ||
                threat.kind == ThreatKind.POTHOLE ||
                threat.kind == ThreatKind.ACCIDENT ||
                threat.kind == ThreatKind.STOPPED_VEHICLE ||
                threat.kind == ThreatKind.OBJECT_ON_ROAD ||
                threat.kind == ThreatKind.ANIMAL
            )
        val spoken = if (shouldSpeak) formatSpokenText(threat, audioSettings, unitMetric) else null

        return AudioAlertPlan(
            alertKey = threat.id,
            priority = priority,
            tones = tones,
            spokenText = spoken,
            triggerVibrate = isCritical && audioSettings.vibrateOnCritical,
            category = category,
        )
    }

    /**
     * Dynamic proximity / signal-strength beeper for active radar detector bogeys.
     * Cadence accelerates from 900 ms (strength 1) down to 160 ms (strength 8) with unique band pitches.
     */
    @Synchronized
    fun planDynamicBeep(
        strength: Int,
        isCriticalBand: Boolean,
        nowMs: Long,
        audioSettings: AudioSettings,
    ): ToneSegment? = planDynamicBeep(
        strength = strength,
        band = if (isCriticalBand) RadarBeepBand.KA else RadarBeepBand.K,
        nowMs = nowMs,
        audioSettings = audioSettings,
    )

    @Synchronized
    fun planDynamicBeep(
        strength: Int,
        band: RadarBeepBand,
        nowMs: Long,
        audioSettings: AudioSettings,
    ): ToneSegment? {
        if (audioSettings.masterMuted || !audioSettings.dynamicBeeperEnabled || strength <= 0) return null
        val clamped = strength.coerceIn(1, 8)
        val intervalMs = when (band) {
            RadarBeepBand.LASER -> 150L
            else -> (980L - clamped * 102L).coerceIn(160L, 900L)
        }
        if (nowMs - lastBeepMs < intervalMs) return null
        lastBeepMs = nowMs

        val g = (0.65f * audioSettings.volumeGain.coerceIn(0.15f, 2.0f)).coerceIn(0.1f, 0.95f)
        val dur = if (clamped >= 6) 52 else 68
        return when (audioSettings.toneProfile) {
            ToneProfile.UNIDEN_CLASSIC -> when (band) {
                RadarBeepBand.LASER -> ToneSegment(2550.0, 62, 15, (g * 1.15f).coerceAtMost(0.95f), freqEndHz = 2050.0, harmonicFreqHz = 5100.0, harmonicGain = 0.18f)
                RadarBeepBand.KA -> ToneSegment(1680.0 + clamped * 45.0, dur, 15, g, harmonicFreqHz = (1680.0 + clamped * 45.0) * 2.0, harmonicGain = 0.16f)
                RadarBeepBand.MRCD -> ToneSegment(1340.0 + clamped * 35.0, dur, 15, g, freqEndHz = 1480.0 + clamped * 35.0, harmonicFreqHz = 2010.0, harmonicGain = 0.15f)
                RadarBeepBand.K -> ToneSegment(960.0 + clamped * 25.0, dur, 15, (g * 0.85f).coerceAtLeast(0.1f))
                RadarBeepBand.X -> ToneSegment(660.0 + clamped * 18.0, dur + 8, 15, (g * 0.78f).coerceAtLeast(0.1f))
            }
            ToneProfile.MINIMAL_CHIME -> when (band) {
                RadarBeepBand.LASER -> ToneSegment(2100.0, 58, 15, (g * 1.1f).coerceAtMost(0.92f), freqEndHz = 1760.0)
                RadarBeepBand.KA -> ToneSegment(1240.0 + clamped * 20.0, dur, 15, (g * 0.9f).coerceAtLeast(0.1f))
                RadarBeepBand.MRCD -> ToneSegment(1046.5 + clamped * 15.0, dur, 15, (g * 0.85f).coerceAtLeast(0.1f))
                RadarBeepBand.K -> ToneSegment(760.0, dur, 15, (g * 0.72f).coerceAtLeast(0.1f))
                RadarBeepBand.X -> ToneSegment(587.0, dur, 15, (g * 0.65f).coerceAtLeast(0.1f))
            }
            ToneProfile.TACTICAL -> when (band) {
                RadarBeepBand.LASER -> ToneSegment(2400.0, 62, 15, (g * 1.15f).coerceAtMost(0.95f), freqEndHz = 1920.0, harmonicFreqHz = 3600.0, harmonicGain = 0.2f)
                RadarBeepBand.KA -> ToneSegment(1440.0 + clamped * 38.0, dur, 15, g, harmonicFreqHz = (1440.0 + clamped * 38.0) * 1.5, harmonicGain = 0.15f)
                RadarBeepBand.MRCD -> ToneSegment(1220.0 + clamped * 30.0, dur, 15, g, freqEndHz = 1360.0 + clamped * 30.0)
                RadarBeepBand.K -> ToneSegment(880.0 + clamped * 22.0, dur, 15, (g * 0.82f).coerceAtLeast(0.1f))
                RadarBeepBand.X -> ToneSegment(620.0 + clamped * 15.0, dur + 8, 15, (g * 0.74f).coerceAtLeast(0.1f))
            }
        }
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

    companion object {
        fun classifyThreat(threat: MapThreat): AlertSoundCategory = when (threat.kind) {
            ThreatKind.LASER -> AlertSoundCategory.LASER
            ThreatKind.RADAR -> {
                val t = threat.title.trim().uppercase(Locale.US)
                val isCriticalRadar = threat.severity == ThreatSeverity.CRITICAL ||
                    threat.severity == ThreatSeverity.HIGH ||
                    t.startsWith("KA") ||
                    t.contains("MRCD") ||
                    t.contains("MRCT") ||
                    t.contains("GATSO")
                if (isCriticalRadar) AlertSoundCategory.RADAR_KA else AlertSoundCategory.RADAR_KX
            }
            ThreatKind.POLICE -> AlertSoundCategory.POLICE
            ThreatKind.AIRCRAFT -> AlertSoundCategory.AIRCRAFT
            ThreatKind.ACCIDENT,
            ThreatKind.STOPPED_VEHICLE,
            ThreatKind.OBJECT_ON_ROAD,
            ThreatKind.ANIMAL,
            -> AlertSoundCategory.ROAD_INCIDENT
            ThreatKind.POTHOLE -> AlertSoundCategory.POTHOLE
            ThreatKind.CAMERA,
            ThreatKind.ALPR,
            -> AlertSoundCategory.CAMERA_ALPR
            ThreatKind.HAZARD -> AlertSoundCategory.WORK_ZONE_HAZARD
        }

        /**
         * Builds a distinct, immediately recognizable acoustic signature for every [AlertSoundCategory]
         * using frequency glides, harmonic intervals, and unique rhythmic contours.
         */
        fun buildTonesForCategory(
            category: AlertSoundCategory,
            profile: ToneProfile,
            gainScale: Float = 1.0f,
        ): List<ToneSegment> {
            val raw: List<ToneSegment> = when (category) {
                // 96: Classic rapid staccato 4-pulse high-pitched laser brap
                AlertSoundCategory.LASER -> when (profile) {
                    ToneProfile.MINIMAL_CHIME -> listOf(
                        ToneSegment(2300.0, 85, 30, 0.85f, freqEndHz = 1900.0, harmonicFreqHz = 3450.0, harmonicGain = 0.20f),
                        ToneSegment(2300.0, 95, 30, 0.88f, freqEndHz = 1900.0, harmonicFreqHz = 3450.0, harmonicGain = 0.20f),
                    )
                    ToneProfile.UNIDEN_CLASSIC -> listOf(
                        ToneSegment(2650.0, 68, 20, 0.92f, freqEndHz = 2350.0, harmonicFreqHz = 5300.0, harmonicGain = 0.18f),
                        ToneSegment(1980.0, 68, 20, 0.90f, freqEndHz = 2180.0),
                        ToneSegment(2650.0, 68, 20, 0.92f, freqEndHz = 2350.0, harmonicFreqHz = 5300.0, harmonicGain = 0.18f),
                        ToneSegment(1980.0, 78, 25, 0.90f, freqEndHz = 2180.0),
                    )
                    ToneProfile.TACTICAL -> listOf(
                        ToneSegment(2500.0, 72, 22, 0.88f, freqEndHz = 2100.0, harmonicFreqHz = 3750.0, harmonicGain = 0.22f),
                        ToneSegment(1850.0, 72, 22, 0.86f, freqEndHz = 2050.0),
                        ToneSegment(2500.0, 82, 25, 0.90f, freqEndHz = 2100.0, harmonicFreqHz = 3750.0, harmonicGain = 0.22f),
                    )
                }

                // 88: Crisp high double Geiger ping for Ka / MRCD critical radar
                AlertSoundCategory.RADAR_KA -> when (profile) {
                    ToneProfile.UNIDEN_CLASSIC -> listOf(
                        ToneSegment(1760.0, 88, 30, 0.82f, harmonicFreqHz = 3520.0, harmonicGain = 0.18f),
                        ToneSegment(1760.0, 95, 32, 0.84f, harmonicFreqHz = 3520.0, harmonicGain = 0.18f),
                    )
                    ToneProfile.MINIMAL_CHIME -> listOf(
                        ToneSegment(1480.0, 80, 28, 0.72f, harmonicFreqHz = 2220.0, harmonicGain = 0.16f),
                        ToneSegment(1480.0, 85, 30, 0.74f, harmonicFreqHz = 2220.0, harmonicGain = 0.16f),
                    )
                    ToneProfile.TACTICAL -> listOf(
                        ToneSegment(1568.0, 90, 32, 0.78f, harmonicFreqHz = 3136.0, harmonicGain = 0.18f),
                        ToneSegment(1568.0, 95, 32, 0.80f, harmonicFreqHz = 3136.0, harmonicGain = 0.18f),
                    )
                }

                // 74: Firm low-mid triple caution knock (Accident / Stopped Vehicle / Object on Road)
                AlertSoundCategory.ROAD_INCIDENT -> if (profile == ToneProfile.MINIMAL_CHIME) {
                    listOf(
                        ToneSegment(587.3, 68, 26, 0.65f, harmonicFreqHz = 1174.7, harmonicGain = 0.20f),
                        ToneSegment(740.0, 88, 28, 0.70f, harmonicFreqHz = 1480.0, harmonicGain = 0.20f),
                    )
                } else {
                    listOf(
                        ToneSegment(587.3, 62, 24, 0.70f, harmonicFreqHz = 1174.7, harmonicGain = 0.24f),
                        ToneSegment(587.3, 62, 24, 0.70f, harmonicFreqHz = 1174.7, harmonicGain = 0.24f),
                        ToneSegment(740.0, 92, 28, 0.76f, harmonicFreqHz = 1480.0, harmonicGain = 0.24f),
                    )
                }

                // 70: Classic rising major-fourth enforcement chime (Police Ahead)
                AlertSoundCategory.POLICE -> listOf(
                    ToneSegment(784.0, 82, 26, 0.68f, harmonicFreqHz = 1568.0, harmonicGain = 0.18f),
                    ToneSegment(1046.5, 118, 32, 0.74f, harmonicFreqHz = 2093.0, harmonicGain = 0.18f),
                )

                // 66: Distinctive dual aviation radar upward sweep (Patrol Aircraft)
                AlertSoundCategory.AIRCRAFT -> listOf(
                    ToneSegment(620.0, 95, 28, 0.68f, freqEndHz = 820.0, harmonicFreqHz = 1240.0, harmonicGain = 0.16f),
                    ToneSegment(780.0, 112, 32, 0.72f, freqEndHz = 990.0, harmonicFreqHz = 1560.0, harmonicGain = 0.16f),
                )

                // 60: Warm lower-register sonar ping for K / X band radar (clearly below Ka)
                AlertSoundCategory.RADAR_KX -> when (profile) {
                    ToneProfile.UNIDEN_CLASSIC -> listOf(
                        ToneSegment(988.0, 95, 34, 0.60f, harmonicFreqHz = 1976.0, harmonicGain = 0.12f),
                    )
                    ToneProfile.MINIMAL_CHIME -> listOf(
                        ToneSegment(784.0, 80, 30, 0.52f),
                    )
                    ToneProfile.TACTICAL -> listOf(
                        ToneSegment(900.0, 92, 34, 0.58f, harmonicFreqHz = 1800.0, harmonicGain = 0.12f),
                    )
                }

                // 56: Unmistakable low resonant double-thump downward drop ("ba-dump" pothole!)
                AlertSoundCategory.POTHOLE -> listOf(
                    ToneSegment(440.0, 82, 24, 0.74f, freqEndHz = 235.0, harmonicFreqHz = 880.0, harmonicGain = 0.16f),
                    ToneSegment(370.0, 95, 28, 0.78f, freqEndHz = 196.0, harmonicFreqHz = 740.0, harmonicGain = 0.16f),
                )

                // 52: Crisp bright camera-shutter double-click bell (Speed / Red-Light Camera / ALPR)
                AlertSoundCategory.CAMERA_ALPR -> listOf(
                    ToneSegment(1396.9, 44, 22, 0.62f, harmonicFreqHz = 2793.8, harmonicGain = 0.22f),
                    ToneSegment(1864.7, 62, 28, 0.68f, harmonicFreqHz = 3729.3, harmonicGain = 0.22f),
                )

                // 48: Warm amber descending marimba two-step (Work Zone / General Hazard)
                AlertSoundCategory.WORK_ZONE_HAZARD -> listOf(
                    ToneSegment(659.25, 78, 28, 0.58f, harmonicFreqHz = 1318.5, harmonicGain = 0.15f),
                    ToneSegment(523.25, 96, 30, 0.60f, harmonicFreqHz = 1046.5, harmonicGain = 0.15f),
                )

                // 20: Brief crisp ascending pip (Voice Assistant Ready)
                AlertSoundCategory.UI_FEEDBACK -> listOf(
                    ToneSegment(740.0, 45, 15, 0.55f, harmonicFreqHz = 1480.0, harmonicGain = 0.14f),
                    ToneSegment(1046.5, 65, 8, 0.62f, harmonicFreqHz = 2093.0, harmonicGain = 0.14f),
                )

                // Dynamic beepers & voice-only nav categories rarely invoke motif builder directly
                AlertSoundCategory.RADAR_BEEP_CRITICAL -> listOf(ToneSegment(1680.0, 62, 18, 0.72f))
                AlertSoundCategory.RADAR_BEEP_STANDARD -> listOf(ToneSegment(940.0, 65, 18, 0.56f))
                AlertSoundCategory.NAVIGATION_URGENT -> listOf(
                    ToneSegment(880.0, 55, 18, 0.54f),
                    ToneSegment(1174.7, 70, 20, 0.58f),
                )
                AlertSoundCategory.NAVIGATION_ADVISORY -> listOf(ToneSegment(784.0, 55, 18, 0.48f))
            }

            val clampedScale = gainScale.coerceIn(0.15f, 2.0f)
            return raw.map { it.copy(gain = (it.gain * clampedScale).coerceIn(0.08f, 0.95f)) }
        }
    }
}


package com.openradar.core.radar

import com.openradar.core.engine.settings.DetectorSettings
import com.openradar.core.engine.settings.FrequencyRule
import com.openradar.core.engine.settings.FrequencyRuleAction
import java.util.Locale

/**
 * Software frequency rules & Quiet Ride speed-muting engine applied uniformly
 * across Uniden R8/R4/R9, Valentine V1G2, and any future hardware detector drivers.
 */
object FrequencyRuleEngine {

    fun apply(
        bogeys: List<RadarBogey>,
        settings: DetectorSettings,
        driverSpeedMph: Double,
    ): List<RadarBogey> {
        if (bogeys.isEmpty()) return emptyList()
        return bogeys.map { b -> applySingle(b, settings, driverSpeedMph) }
            .sortedWith(
                compareBy<RadarBogey> { it.muted }
                    .thenByDescending { it.prioritized }
                    .thenByDescending { it.band == RadarBand.LASER }
                    .thenByDescending { it.band == RadarBand.KA || it.band == RadarBand.KA_POP }
                    .thenByDescending { it.signalStrength },
            )
    }

    private fun applySingle(
        bogey: RadarBogey,
        settings: DetectorSettings,
        driverSpeedMph: Double,
    ): RadarBogey {
        // Safety invariant: Laser is NEVER software-muted by Quiet Ride or frequency rules
        if (bogey.band == RadarBand.LASER) return bogey

        var current = bogey
        val freq = bogey.frequencyMhz
        val bandKey = bogey.band.name.uppercase(Locale.US)

        // 1. Evaluate custom frequency rules
        if (freq != null) {
            for (rule in settings.frequencyRules) {
                if (!rule.enabled) continue
                if (!matchesBand(rule, bandKey)) continue
                if (freq in rule.minFreqMhz..rule.maxFreqMhz) {
                    current = when (rule.action) {
                        FrequencyRuleAction.PRIORITIZE -> current.copy(prioritized = true)
                        FrequencyRuleAction.MUTE -> {
                            if (bogey.band == RadarBand.KA && !settings.autoMuteKaLockoutsAllowed) {
                                current
                            } else {
                                current.copy(muteReason = MuteReason.BLOCKED_MUTE)
                            }
                        }
                        FrequencyRuleAction.LOCKOUT -> {
                            if (bogey.band == RadarBand.KA && !settings.autoMuteKaLockoutsAllowed) {
                                current
                            } else {
                                current.copy(lockedOut = true, muteReason = MuteReason.GPS_LOCKOUT)
                            }
                        }
                    }
                }
            }
        }

        // 2. Software Quiet Ride low-speed mute (unless prioritized or strong Ka >= 6)
        val quietThreshold = settings.quietRideSpeedMph
        val strongKa = (current.band == RadarBand.KA || current.band == RadarBand.KA_POP) && current.signalStrength >= 6
        if (quietThreshold > 0 && driverSpeedMph < quietThreshold && !current.prioritized && !strongKa && !current.muted) {
            current = current.copy(muteReason = MuteReason.QUIET_RIDE_MUTE)
        }

        return current
    }

    private fun matchesBand(rule: FrequencyRule, bandKey: String): Boolean {
        val r = rule.bandName.trim().uppercase(Locale.US)
        return r == bandKey || (r == "KA" && bandKey == "KA_POP") || (r == "K" && bandKey == "K_POP")
    }
}

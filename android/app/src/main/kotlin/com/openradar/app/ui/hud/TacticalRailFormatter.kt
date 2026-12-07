package com.openradar.app.ui.hud

import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.radar.DetectorStatus
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarBogey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure, compact formatting helpers for the icon-first [LeftTacticalSideRail].
 * Keeps text concise so radar bogeys, turn-by-turn navigation, alerts, and telemetry
 * fit comfortably inside a 136–176 dp tactical rail without cluttering the map.
 */
object TacticalRailFormatter {

    fun formatCompactGps(health: GpsHealthState, rateHz: Double): String {
        val hz = rateHz.roundToInt()
        return when (health) {
            GpsHealthState.RACEBOX_LOCK -> if (hz >= 2) "${hz}Hz" else "RB"
            GpsHealthState.SYSTEM_LOCK -> if (hz >= 2) "${hz}Hz" else "GPS"
            GpsHealthState.ACQUIRING -> "..."
            GpsHealthState.NO_FIX -> "--"
        }
    }

    fun formatCompactVoltage(detector: DetectorStatus): String? {
        val v = detector.voltageVolts ?: return null
        if (!v.isFinite() || v <= 0.0) return null
        return String.format(Locale.US, "%.1fV", v)
    }

    fun formatCompactRisk(score: Double): String {
        val safe = if (score.isFinite()) score.coerceAtLeast(0.0) else 0.0
        return String.format(Locale.US, "%.1f", safe)
    }

    /**
     * Condenses multi-route OSM road names like "I 20; I 59; US 80" to "I 20 · I 59"
     * so they stay legible in a single narrow rail line.
     */
    fun formatCompactRoad(roadName: String, fallbackInstruction: String = ""): String {
        val primary = roadName.trim().ifBlank { fallbackInstruction.trim() }
        if (primary.isBlank()) return ""
        if (';' !in primary) return primary
        val parts = primary.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(2)
        return parts.joinToString(" · ")
    }

    fun formatCompactDuration(seconds: Double): String {
        if (!seconds.isFinite() || seconds <= 0.0) return "--"
        val totalMin = (seconds / 60.0).roundToInt()
        if (totalMin < 1) return "<1m"
        val h = totalMin / 60
        val m = totalMin % 60
        return when {
            h <= 0 -> "${m}m"
            m == 0 -> "${h}h"
            else -> String.format(Locale.US, "%dh%02d", h, m)
        }
    }

    fun formatCompactEta(epochMs: Long): String {
        if (epochMs <= 0L) return ""
        val fmt = SimpleDateFormat("h:mm", Locale.US)
        return fmt.format(Date(epochMs))
    }

    /**
     * Formats hardware radar bogey band + exact frequency without redundant "GHz" suffix,
     * preserving 3-decimal radar gun precision (e.g. "KA 34.700", "K 24.150", "LASER").
     */
    fun formatCompactBogey(bogey: RadarBogey): String {
        return when {
            bogey.band == RadarBand.LASER -> bogey.laserGunName?.trim()?.ifBlank { null } ?: "LASER"
            bogey.band == RadarBand.GATSO -> "GATSO"
            bogey.frequencyMhz != null && bogey.frequencyMhz!! > 0.0 -> {
                val bandTag = when (bogey.band) {
                    RadarBand.KA_POP -> "KA"
                    RadarBand.K_POP -> "K"
                    else -> bogey.band.name
                }
                String.format(Locale.US, "%s %.3f", bandTag, bogey.frequencyMhz!! / 1000.0)
            }
            else -> bogey.band.name
        }
    }

    fun formatCompactThreatTitle(threat: MapThreat): String {
        val raw = threat.title.substringBefore(" · ").trim()
        if (raw.isNotBlank()) {
            return when {
                raw.equals("Police Ahead", ignoreCase = true) -> "Police"
                raw.equals("Police (Visible)", ignoreCase = true) -> "Police"
                raw.equals("Police (Hidden)", ignoreCase = true) ||
                    raw.equals("Police Hidden", ignoreCase = true) -> "Hidden"
                raw.equals("Police Mobile Cam", ignoreCase = true) -> "Mobile Cam"
                raw.equals("Mobile Speed Cam", ignoreCase = true) -> "Speed Cam"
                raw.equals("Speed Camera", ignoreCase = true) -> "Speed Cam"
                raw.equals("Red Light Camera", ignoreCase = true) -> "Red Light"
                raw.equals("Fixed Camera", ignoreCase = true) -> "Camera"
                raw.equals("Major Accident", ignoreCase = true) -> "Major Crash"
                raw.equals("Minor Accident", ignoreCase = true) -> "Crash"
                raw.equals("Animals on Road", ignoreCase = true) -> "Animals"
                raw.equals("Car on Shoulder", ignoreCase = true) -> "Shoulder"
                raw.equals("Stopped Vehicle", ignoreCase = true) -> "Stopped Car"
                raw.equals("Object on Road", ignoreCase = true) -> "Road Object"
                raw.equals("Road Hazard", ignoreCase = true) -> "Hazard"
                else -> raw.removeSuffix(" Ahead").trim()
            }
        }
        return when (threat.kind) {
            ThreatKind.POLICE -> "Police"
            ThreatKind.CAMERA -> "Camera"
            ThreatKind.ALPR -> "ALPR"
            ThreatKind.AIRCRAFT -> "Aircraft"
            ThreatKind.ACCIDENT -> "Crash"
            ThreatKind.STOPPED_VEHICLE -> "Stopped Car"
            ThreatKind.OBJECT_ON_ROAD -> "Road Object"
            ThreatKind.ANIMAL -> "Animal"
            ThreatKind.POTHOLE -> "Pothole"
            ThreatKind.HAZARD -> "Hazard"
            ThreatKind.RADAR -> "Radar"
            ThreatKind.LASER -> "Laser"
        }
    }

    /**
     * Extracts compact non-distance tags (e.g. "Opp", "3👍") without repeating distance or "Tap to mute".
     */
    fun formatCompactThreatMeta(threat: MapThreat): String {
        val parts = mutableListOf<String>()
        if (threat.subtitle.contains("Opp", ignoreCase = true)) {
            parts.add("Opp")
        }
        if (threat.confirmations > 0) {
            parts.add("${threat.confirmations}👍")
        }
        return parts.joinToString(" · ")
    }
}

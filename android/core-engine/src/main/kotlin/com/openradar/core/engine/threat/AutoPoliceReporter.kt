package com.openradar.core.engine.threat

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.settings.SabreSettings
import java.util.ArrayDeque

sealed interface AutoPoliceAction {
    val position: GeoPoint
    val reason: String
    val isLaser: Boolean
    val testMode: Boolean

    data class SubmitNewPolice(
        override val position: GeoPoint,
        val headingDeg: Double,
        val altitudeMeters: Double,
        val hidden: Boolean,
        override val reason: String,
        override val isLaser: Boolean,
        override val testMode: Boolean,
    ) : AutoPoliceAction

    data class ConfirmExistingPolice(
        val sabreAlertId: String,
        override val position: GeoPoint,
        override val reason: String,
        override val isLaser: Boolean,
        override val testMode: Boolean,
    ) : AutoPoliceAction
}

/**
 * Pure-Kotlin Automatic Police Reporting Engine for two-way SABRE (wzSabre) integration.
 *
 * Trigger rules:
 * 1. **Any Laser detection** (unmuted) -> fires IMMEDIATELY because lidar hits are brief.
 * 2. **Strong Ka detection** (`strength >= settings.autoReportKaMinStrength`, default 6/8, unmuted) ->
 *    fires immediately at full-scale peak (`>= 8/8`) or once sustained for `autoReportKaSustainMs`
 *    (default 1.2 s) to reject single-frame BLE glitches.
 * 3. **Smart confirm vs new report:** If an existing confirmable wzSabre police alert already sits
 *    within 400 m, emits [AutoPoliceAction.ConfirmExistingPolice] instead of creating a duplicate pin.
 * 4. **Spatial + temporal dedup:** Never double-reports within `autoReportCooldownSeconds` and 600 m
 *    (or within 45 s anywhere), and never fires during Demo/Simulation mode.
 */
class AutoPoliceReporter {
    private data class SentRecord(
        val position: GeoPoint,
        val epochMs: Long,
        val alertId: String? = null,
    )

    private var kaStrongSinceMs: Long = 0L
    private var kaLastSeenMs: Long = 0L
    private val recentSent = ArrayDeque<SentRecord>()
    private val confirmedAlertIds = HashSet<String>()

    @Synchronized
    fun reset() {
        kaStrongSinceMs = 0L
        kaLastSeenMs = 0L
        recentSent.clear()
        confirmedAlertIds.clear()
    }

    @Synchronized
    fun recordManualReport(position: GeoPoint, nowMs: Long = System.currentTimeMillis(), alertId: String? = null) {
        if (!position.isValid()) return
        recentSent.addLast(SentRecord(position, nowMs, alertId))
        if (alertId != null) confirmedAlertIds.add(alertId)
        pruneHistory(nowMs, 600_000L)
    }

    @Synchronized
    fun evaluate(
        pose: KinematicPose?,
        bogeys: List<DetectorBogeyInput>,
        crowdsourcedAlerts: List<CrowdsourcedAlertRecord>,
        settings: SabreSettings,
        isSimulation: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): AutoPoliceAction? {
        if (!settings.enabled || !settings.autoReportEnabled || isSimulation) {
            kaStrongSinceMs = 0L
            return null
        }
        val validPose = pose?.takeIf { it.position.isValid() } ?: return null
        val cooldownMs = settings.autoReportCooldownSeconds.coerceIn(30, 900) * 1000L
        pruneHistory(nowMs, cooldownMs.coerceAtLeast(600_000L))

        val activeUnmuted = bogeys.filter { !it.muted }

        // 1. Any Laser detection triggers immediately
        val laserBogey = if (settings.autoReportLaser) {
            activeUnmuted.firstOrNull { it.isLaser }
        } else {
            null
        }

        // 2. Strong Ka detection (with anti-glitch sustain window unless full-scale peak 8/8)
        val minKa = settings.autoReportKaMinStrength.coerceIn(4, 8)
        val strongKaBogey = if (settings.autoReportKa) {
            activeUnmuted
                .filter { it.isKa && it.strength >= minKa }
                .maxByOrNull { it.strength }
        } else {
            null
        }

        val triggeredKa: DetectorBogeyInput? = if (strongKaBogey != null) {
            if (kaStrongSinceMs == 0L || (nowMs - kaLastSeenMs) > KA_GAP_RESET_MS) {
                kaStrongSinceMs = nowMs
            }
            kaLastSeenMs = nowMs
            val sustainedMs = nowMs - kaStrongSinceMs
            val sustainTarget = settings.autoReportKaSustainMs.coerceIn(0L, 5_000L)
            if (strongKaBogey.strength >= 8 || sustainedMs >= sustainTarget) {
                strongKaBogey
            } else {
                null
            }
        } else {
            if (kaLastSeenMs > 0L && (nowMs - kaLastSeenMs) > KA_GAP_RESET_MS) {
                kaStrongSinceMs = 0L
            }
            null
        }

        val (isLaserTrigger, reason) = when {
            laserBogey != null -> true to "Auto Laser"
            triggeredKa != null -> {
                val freq = triggeredKa.frequencyLabel.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
                false to "Auto Ka$freq (${triggeredKa.strength}/8)"
            }
            else -> return null
        }

        // 3. Deduplicate spatially (600 m within cooldown) and rapidly (45 s global guard)
        val pos = validPose.position
        for (sent in recentSent) {
            val ageMs = nowMs - sent.epochMs
            if (ageMs < GLOBAL_MIN_INTERVAL_MS) return null
            if (ageMs < cooldownMs && pos.distanceMetersTo(sent.position) <= SPATIAL_DEDUP_METERS) {
                return null
            }
        }

        // 4. Smart confirm-instead-of-duplicate if a wzSabre police pin is already within 400 m
        if (settings.autoConfirmNearbyPolice) {
            val nearbyPolice = crowdsourcedAlerts
                .asSequence()
                .filter {
                    it.kind == ThreatKind.POLICE &&
                        it.canVote &&
                        !it.sabreAlertId.isNullOrBlank() &&
                        it.sabreAlertId !in confirmedAlertIds &&
                        pos.distanceMetersTo(it.position) <= CONFIRM_NEARBY_METERS
                }
                .minByOrNull { pos.distanceMetersTo(it.position) }

            val existingId = nearbyPolice?.sabreAlertId
            if (existingId != null) {
                confirmedAlertIds.add(existingId)
                recentSent.addLast(SentRecord(pos, nowMs, existingId))
                kaStrongSinceMs = 0L
                return AutoPoliceAction.ConfirmExistingPolice(
                    sabreAlertId = existingId,
                    position = pos,
                    reason = reason,
                    isLaser = isLaserTrigger,
                    testMode = settings.dryRunTestMode,
                )
            }
        }

        recentSent.addLast(SentRecord(pos, nowMs, null))
        kaStrongSinceMs = 0L
        return AutoPoliceAction.SubmitNewPolice(
            position = pos,
            headingDeg = validPose.bearingDeg,
            altitudeMeters = validPose.altitudeM,
            hidden = settings.autoReportPoliceHidden,
            reason = reason,
            isLaser = isLaserTrigger,
            testMode = settings.dryRunTestMode,
        )
    }

    private fun pruneHistory(nowMs: Long, maxKeepMs: Long) {
        while (recentSent.isNotEmpty() && (nowMs - recentSent.first().epochMs) > maxKeepMs) {
            recentSent.removeFirst()
        }
        if (confirmedAlertIds.size > 128) {
            confirmedAlertIds.clear()
        }
    }

    companion object {
        const val CONFIRM_NEARBY_METERS = 400.0
        const val SPATIAL_DEDUP_METERS = 600.0
        const val GLOBAL_MIN_INTERVAL_MS = 45_000L
        const val KA_GAP_RESET_MS = 2_500L
    }
}

package com.openradar.core.engine.threat

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.normalizeBearingDeg
import com.openradar.core.engine.model.normalizeSignedDeltaDeg
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

@Serializable
enum class PotholeSensitivity(
    val triggerVertG: Double,
    val swingVertG: Double,
    val minJerkGps: Double,
) {
    HIGH(triggerVertG = 0.42, swingVertG = 0.68, minJerkGps = 2.8),
    NORMAL(triggerVertG = 0.56, swingVertG = 0.88, minJerkGps = 3.8),
    LOW(triggerVertG = 0.74, swingVertG = 1.15, minJerkGps = 5.0),
}

@Serializable
data class PotholeAutoMapSettings(
    val enabled: Boolean = true,
    val sensitivity: PotholeSensitivity = PotholeSensitivity.NORMAL,
    val minSpeedMph: Int = 12,
    val autoRepairEnabled: Boolean = true,
    val clearPassesToRepair: Int = 3,
    val alertRangeMeters: Double = 650.0,
    val audioAlertsEnabled: Boolean = true,
)

@Serializable
enum class LearnedPotholeStatus {
    ACTIVE,
    REPAIRED,
}

@Serializable
data class LearnedPothole(
    val id: String,
    val lat: Double,
    val lon: Double,
    val headingDeg: Double,
    val status: LearnedPotholeStatus = LearnedPotholeStatus.ACTIVE,
    val hitCount: Int = 1,
    val reopenedCount: Int = 0,
    val passClearCount: Int = 0,
    val peakVertG: Double = 0.60,
    val confidence: Double = 0.72,
    val avgSpeedMps: Double = 0.0,
    val firstSeenMs: Long = 0L,
    val lastHitMs: Long = 0L,
    val lastPassedMs: Long = 0L,
) {
    val position: GeoPoint get() = GeoPoint(lat, lon)
}

@Serializable
data class LearnedPotholeDatabase(
    val schemaVersion: Int = 1,
    val potholes: List<LearnedPothole> = emptyList(),
)

object PotholeMemoryCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun parse(rawJson: String): Result<LearnedPotholeDatabase> = runCatching {
        json.decodeFromString<LearnedPotholeDatabase>(rawJson.removePrefix("\uFEFF").trim())
    }

    fun encode(db: LearnedPotholeDatabase): String = json.encodeToString(db)
}

enum class PotholeEventKind {
    NEW_LEARNED,
    CONFIRMED,
    MARKED_REPAIRED,
    RELEARNED,
}

data class PotholeEvent(
    val kind: PotholeEventKind,
    val pothole: LearnedPothole,
    val measuredVertG: Double,
    val timestampMs: Long,
)

data class PotholeAutoMapTelemetry(
    val imuSource: String = "STANDBY",
    val activeCount: Int = 0,
    val repairedCount: Int = 0,
    val relearnedTotal: Int = 0,
    val liveVertG: Double = 0.0,
    val lastEventLabel: String = "",
    val lastEventAtMs: Long = 0L,
)

/**
 * Pure-Kotlin, orientation-agnostic 3-axis IMU Pothole Auto-Mapping Engine with Permanent Memory,
 * Swerve-Immune Self-Healing ("Fixed"), and Instant Relearning ("Reopened").
 *
 * Designed for 25 Hz RaceBox Mini IMU (via StingerLauncher bridge or direct BLE) as well as
 * onboard Android accelerometers:
 * - Dynamically aligns to the true gravity vector regardless of mounting angle.
 * - Isolates sharp impulsive vertical wheel jolts (front+rear axle merged in a 260 ms window),
 *   rejecting parked door slams, slow speed bumps, hard braking/cornering, and smooth road dips.
 * - Marks active potholes `REPAIRED` only after repeated smooth **direct wheel-track passes**
 *   (cross-track <= 2.2 m on high-precision GPS, so swerving around a warned pothole never erases it).
 * - Retains `REPAIRED` potholes in permanent memory so if a patched pothole breaks open and is hit
 *   again, it is **instantly relearned** (`REPAIRED -> ACTIVE`) with higher stickiness.
 */
class PotholeAutoMapEngine(
    initialPotholes: List<LearnedPothole> = emptyList(),
) {
    private val potholes = LinkedHashMap<String, LearnedPothole>(initialPotholes.size + 16)
    private var nextIdCounter: Long = 1L

    private data class VertSample(val timeMs: Long, val vertG: Double)

    /** Independent orientation-agnostic vertical accelerometer channel (supports arbitrary mounting angles). */
    private class VerticalImuChannel {
        var hasGravity = false
        var gravX = 0.0
        var gravY = 0.0
        var gravZ = 1.0
        var prevSampleNanos: Long = 0L
        var prevVertG: Double = 0.0
        var lastVertG: Double = 0.0
        var lastSampleMs: Long = 0L
        val recentVert = ArrayDeque<VertSample>(16)

        fun reset() {
            hasGravity = false
            prevSampleNanos = 0L
            prevVertG = 0.0
            lastVertG = 0.0
            lastSampleMs = 0L
            recentVert.clear()
        }

        data class SampleOut(
            val vertG: Double,
            val horizG: Double,
            val jerkGps: Double,
            val swingG: Double,
        )

        fun update(
            axG: Double,
            ayG: Double,
            azG: Double,
            sampleNanos: Long,
            nowMs: Long,
            recordSwing: Boolean,
        ): SampleOut? {
            if (!axG.isFinite() || !ayG.isFinite() || !azG.isFinite()) return null
            val mag = sqrt(axG * axG + ayG * ayG + azG * azG)
            if (!mag.isFinite() || mag < 0.05 || mag > 16.0) return null

            val dtSec = if (prevSampleNanos > 0L && sampleNanos > prevSampleNanos) {
                ((sampleNanos - prevSampleNanos) / 1e9).coerceIn(0.005, 0.5)
            } else {
                0.04
            }

            if (!hasGravity) {
                if (mag in 0.55..1.65) {
                    gravX = axG; gravY = ayG; gravZ = azG
                } else {
                    gravX = 0.0; gravY = 0.0; gravZ = 1.0
                }
                hasGravity = true
                prevSampleNanos = sampleNanos
                prevVertG = 0.0
                lastVertG = 0.0
                lastSampleMs = nowMs
                return SampleOut(0.0, 0.0, 0.0, 0.0)
            }

            if (abs(mag - 1.0) <= 0.24) {
                val alpha = (dtSec / GRAVITY_TAU_SEC).coerceIn(0.004, 0.12)
                gravX += (axG - gravX) * alpha
                gravY += (ayG - gravY) * alpha
                gravZ += (azG - gravZ) * alpha
            }

            val gNorm = sqrt(gravX * gravX + gravY * gravY + gravZ * gravZ).coerceAtLeast(0.5)
            val ux = gravX / gNorm
            val uy = gravY / gNorm
            val uz = gravZ / gNorm

            val linX = axG - gravX
            val linY = ayG - gravY
            val linZ = azG - gravZ

            val vertG = linX * ux + linY * uy + linZ * uz
            val hx = linX - vertG * ux
            val hy = linY - vertG * uy
            val hz = linZ - vertG * uz
            val horizG = sqrt(hx * hx + hy * hy + hz * hz)
            val jerkGps = abs(vertG - prevVertG) / dtSec

            prevSampleNanos = sampleNanos
            prevVertG = vertG
            lastVertG = vertG
            lastSampleMs = nowMs

            if (!recordSwing) {
                recentVert.clear()
                return SampleOut(vertG, horizG, jerkGps, 0.0)
            }

            recentVert.addLast(VertSample(nowMs, vertG))
            while (recentVert.isNotEmpty() && (nowMs - recentVert.first().timeMs) > SWING_WINDOW_MS) {
                recentVert.removeFirst()
            }
            var minV = vertG
            var maxV = vertG
            for (s in recentVert) {
                if (s.vertG < minV) minV = s.vertG
                if (s.vertG > maxV) maxV = s.vertG
            }
            return SampleOut(vertG, horizG, jerkGps, maxV - minV)
        }

        fun recentPeakAbsVert(sinceMs: Long): Double {
            var peak = 0.0
            for (s in recentVert) {
                if (s.timeMs >= sinceMs) {
                    val a = abs(s.vertG)
                    if (a > peak) peak = a
                }
            }
            return peak
        }
    }

    private val primaryChannel = VerticalImuChannel()
    private val commaChannel = VerticalImuChannel()
    private var lastPrimarySource: String = "STANDBY"
    private var lastEventLabel: String = ""
    private var lastEventAtMs: Long = 0L

    // Dual-wheel (front + rear axle) impact capture state
    private var pendingImpactActive = false
    private var pendingStartMs: Long = 0L
    private var pendingPos: GeoPoint? = null
    private var pendingHeadingDeg: Double = 0.0
    private var pendingSpeedMps: Double = 0.0
    private var pendingPeakG: Double = 0.0
    private var pendingDualImuRequired = false
    private var cooldownUntilMs: Long = 0L

    // Per-pothole active pass trackers for swerve-immune self-healing
    private data class PassTracker(
        val potholeId: String,
        var minDistM: Double = Double.MAX_VALUE,
        var minCrossTrackM: Double = Double.MAX_VALUE,
        var maxVertGSeen: Double = 0.0,
        var bestAccM: Double = Double.MAX_VALUE,
        var enteredCore: Boolean = false,
        var hitDuringPass: Boolean = false,
        var lastUpdateMs: Long = 0L,
    )

    private val passTrackers = LinkedHashMap<String, PassTracker>()

    init {
        loadDatabase(initialPotholes)
    }

    @Synchronized
    fun loadDatabase(records: List<LearnedPothole>) {
        potholes.clear()
        passTrackers.clear()
        var maxNumeric = 0L
        for (p in records) {
            if (!GeoPoint(p.lat, p.lon).isValid()) continue
            potholes[p.id] = p
            p.id.removePrefix("ph_").toLongOrNull()?.let { if (it > maxNumeric) maxNumeric = it }
        }
        nextIdCounter = max(nextIdCounter, maxNumeric + 1L)
    }

    @Synchronized
    fun exportDatabase(): LearnedPotholeDatabase = LearnedPotholeDatabase(
        schemaVersion = 1,
        potholes = potholes.values.toList(),
    )

    @Synchronized
    fun allPotholes(): List<LearnedPothole> = potholes.values.toList()

    @Synchronized
    fun clearAll() {
        potholes.clear()
        passTrackers.clear()
        resetSignalState()
        lastEventLabel = "Memory cleared"
    }

    @Synchronized
    fun resetSignalState() {
        primaryChannel.reset()
        commaChannel.reset()
        pendingImpactActive = false
        pendingDualImuRequired = false
        passTrackers.clear()
    }

    @Synchronized
    fun telemetrySnapshot(nowMs: Long = System.currentTimeMillis()): PotholeAutoMapTelemetry {
        var active = 0
        var repaired = 0
        var relearned = 0
        for (p in potholes.values) {
            if (p.status == LearnedPotholeStatus.ACTIVE) active++ else repaired++
            relearned += p.reopenedCount
        }
        val primaryFresh = primaryChannel.lastSampleMs > 0L && (nowMs - primaryChannel.lastSampleMs) <= DUAL_IMU_FRESH_MS
        val commaFresh = commaChannel.lastSampleMs > 0L && (nowMs - commaChannel.lastSampleMs) <= DUAL_IMU_FRESH_MS
        val sourceLabel = when {
            primaryFresh && commaFresh -> "DUAL IMU (RB+C4)"
            primaryFresh -> lastPrimarySource
            commaFresh -> "COMMA C4 IMU"
            else -> if (lastPrimarySource != "STANDBY") lastPrimarySource else "STANDBY"
        }
        val liveG = when {
            primaryFresh && commaFresh ->
                if (abs(commaChannel.lastVertG) > abs(primaryChannel.lastVertG)) commaChannel.lastVertG else primaryChannel.lastVertG
            primaryFresh -> primaryChannel.lastVertG
            commaFresh -> commaChannel.lastVertG
            else -> primaryChannel.lastVertG
        }
        return PotholeAutoMapTelemetry(
            imuSource = sourceLabel,
            activeCount = active,
            repairedCount = repaired,
            relearnedTotal = relearned,
            liveVertG = liveG,
            lastEventLabel = lastEventLabel,
            lastEventAtMs = lastEventAtMs,
        )
    }

    /**
     * Feeds a primary 3-axis accelerometer sample (RaceBox 25 Hz or Device IMU, in **g**).
     * Automatically co-utilizes the Comma Four windshield IMU whenever [onCommaImuSample] is
     * also streaming (cross-confirming real chassis jolts and rejecting accidental console bumps).
     */
    @Synchronized
    fun onImuSample(
        accelXG: Double,
        accelYG: Double,
        accelZG: Double,
        sampleNanos: Long,
        nowMs: Long,
        pose: KinematicPose?,
        settings: PotholeAutoMapSettings,
        imuSourceLabel: String = "RACEBOX 25Hz",
    ): List<PotholeEvent> {
        lastPrimarySource = imuSourceLabel
        val minSpeedMps = settings.minSpeedMph.coerceAtLeast(5) * MPH_TO_MPS
        val speedOk = settings.enabled && pose != null && pose.position.isValid() && pose.speedMps >= minSpeedMps
        val out = primaryChannel.update(accelXG, accelYG, accelZG, sampleNanos, nowMs, recordSwing = speedOk)
            ?: return emptyList()
        if (!settings.enabled || pose == null || !pose.position.isValid()) {
            pendingImpactActive = false
            return emptyList()
        }
        val commaFresh = commaChannel.lastSampleMs > 0L && (nowMs - commaChannel.lastSampleMs) <= DUAL_IMU_FRESH_MS
        return evaluateDriverChannelLocked(
            out = out,
            coChannel = if (commaFresh) commaChannel else null,
            nowMs = nowMs,
            pose = pose,
            settings = settings,
            speedOk = speedOk,
        )
    }

    /**
     * Feeds a Comma Four windshield-mounted 3-axis IMU sample (in **g**, i.e., `accelMps2 / 9.80665`).
     * - When RaceBox/Device primary IMU is ALSO streaming (`DUAL IMU (RB+C4)`): updates C4's independent
     *   vertical channel for dual-chassis confirmation and smooth-pass cross-checking.
     * - When no primary IMU is streaming (`COMMA C4 IMU`): drives the full pothole auto-mapping,
     *   self-healing, and relearning pipeline standalone!
     */
    @Synchronized
    fun onCommaImuSample(
        accelXG: Double,
        accelYG: Double,
        accelZG: Double,
        sampleNanos: Long,
        nowMs: Long,
        pose: KinematicPose?,
        settings: PotholeAutoMapSettings,
    ): List<PotholeEvent> {
        val minSpeedMps = settings.minSpeedMph.coerceAtLeast(5) * MPH_TO_MPS
        val speedOk = settings.enabled && pose != null && pose.position.isValid() && pose.speedMps >= minSpeedMps
        val out = commaChannel.update(accelXG, accelYG, accelZG, sampleNanos, nowMs, recordSwing = speedOk)
            ?: return emptyList()

        val primaryFresh = primaryChannel.lastSampleMs > 0L && (nowMs - primaryChannel.lastSampleMs) <= DUAL_IMU_FRESH_MS
        if (primaryFresh) {
            // Dual-IMU co-utilization: primary channel drives impact commits while cross-checking commaChannel
            if (pendingImpactActive) {
                val c4Eff = max(abs(out.vertG), out.swingG * 0.62)
                if (c4Eff > pendingPeakG) pendingPeakG = c4Eff
            }
            return emptyList()
        }
        if (!settings.enabled || pose == null || !pose.position.isValid()) {
            pendingImpactActive = false
            return emptyList()
        }
        return evaluateDriverChannelLocked(
            out = out,
            coChannel = null,
            nowMs = nowMs,
            pose = pose,
            settings = settings,
            speedOk = speedOk,
        )
    }

    private fun evaluateDriverChannelLocked(
        out: VerticalImuChannel.SampleOut,
        coChannel: VerticalImuChannel?,
        nowMs: Long,
        pose: KinematicPose,
        settings: PotholeAutoMapSettings,
        speedOk: Boolean,
    ): List<PotholeEvent> {
        val events = ArrayList<PotholeEvent>(2)
        val gpsOk = pose.accuracyM in 0.05..MAX_LEARNING_GPS_ACC_M

        val sens = settings.sensitivity
        val absVert = abs(out.vertG)
        val effectiveG = max(absVert, out.swingG * 0.62)

        // 1. Dual-wheel impact capture window (merges front + rear axle hit on same pothole into 1 pin)
        if (pendingImpactActive) {
            if (effectiveG > pendingPeakG) pendingPeakG = effectiveG
            if ((nowMs - pendingStartMs) >= DUAL_WHEEL_MERGE_WINDOW_MS) {
                pendingImpactActive = false
                val hitPos = pendingPos
                val coConfirmed = if (pendingDualImuRequired && coChannel != null) {
                    val coPeak = coChannel.recentPeakAbsVert(pendingStartMs - 140L)
                    if (coPeak > pendingPeakG) pendingPeakG = coPeak
                    coPeak >= DUAL_IMU_CONFIRM_MIN_G
                } else {
                    true
                }
                if (hitPos != null && coConfirmed) {
                    cooldownUntilMs = nowMs + HIT_COOLDOWN_MS
                    val ev = recordImpactLocked(
                        pos = hitPos,
                        headingDeg = pendingHeadingDeg,
                        speedMps = pendingSpeedMps,
                        peakVertG = pendingPeakG,
                        nowMs = nowMs,
                        dualImuConfirmed = pendingDualImuRequired && coChannel != null,
                    )
                    events.add(ev)
                    for (tr in passTrackers.values) {
                        val p = potholes[tr.potholeId] ?: continue
                        if (p.position.distanceMetersTo(hitPos) <= MERGE_RADIUS_M) {
                            tr.hitDuringPass = true
                        }
                    }
                }
            }
        } else if (speedOk && gpsOk && nowMs >= cooldownUntilMs) {
            val spikeHit = absVert >= sens.triggerVertG || out.swingG >= sens.swingVertG
            val sharpEdge = out.jerkGps >= sens.minJerkGps
            val vertDominant = effectiveG >= out.horizG * 0.55
            if (spikeHit && sharpEdge && vertDominant) {
                pendingImpactActive = true
                pendingStartMs = nowMs
                pendingPos = pose.position
                pendingHeadingDeg = normalizeBearingDeg(pose.bearingDeg)
                pendingSpeedMps = pose.speedMps
                pendingPeakG = effectiveG
                pendingDualImuRequired = coChannel != null
            }
        }

        // 2. Swerve-immune self-healing monitor over ACTIVE potholes (cross-checks both IMUs when dual!)
        if (settings.autoRepairEnabled && speedOk && pose.accuracyM in 0.05..MAX_REPAIR_GPS_ACC_M) {
            val combinedVert = if (coChannel != null) max(absVert, abs(coChannel.lastVertG)) else absVert
            evaluateDirectPassesLocked(
                pose = pose,
                absVertG = combinedVert,
                smoothMaxG = sens.triggerVertG * 0.52,
                settings = settings,
                nowMs = nowMs,
                outEvents = events,
            )
        }

        return events
    }

    /**
     * Projects nearby `ACTIVE` learned potholes into [CrowdsourcedAlertRecord]s for seamless
     * ingestion into [ThreatFusionEngine], Google Maps, 3D AR, and audio warnings.
     */
    @Synchronized
    fun toActiveAlertRecords(
        driverPos: GeoPoint,
        nowMs: Long,
        maxRangeMeters: Double = 2_500.0,
    ): List<CrowdsourcedAlertRecord> {
        if (potholes.isEmpty() || !driverPos.isValid()) return emptyList()
        val out = ArrayList<CrowdsourcedAlertRecord>()
        for (p in potholes.values) {
            if (p.status != LearnedPotholeStatus.ACTIVE) continue
            val dist = driverPos.distanceMetersTo(p.position)
            if (dist > maxRangeMeters) continue
            val title = if (p.reopenedCount > 0) "Pothole (Reopened)" else "Learned Pothole"
            out.add(
                CrowdsourcedAlertRecord(
                    id = "$LEARNED_POTHOLE_ID_PREFIX${p.id}",
                    kind = ThreatKind.POTHOLE,
                    position = p.position,
                    title = title,
                    headingDeg = p.headingDeg,
                    confidence = if (p.peakVertG >= 0.80 || p.reopenedCount > 0) 3 else 2,
                    confirmations = p.hitCount,
                    timestampMs = nowMs, // Permanent memory: never expired by Waze age filter
                ),
            )
        }
        return out
    }

    private fun recordImpactLocked(
        pos: GeoPoint,
        headingDeg: Double,
        speedMps: Double,
        peakVertG: Double,
        nowMs: Long,
        dualImuConfirmed: Boolean = false,
    ): PotholeEvent {
        // Match nearest existing pothole (ACTIVE or REPAIRED!) in same travel direction
        var bestMatch: LearnedPothole? = null
        var bestDist = MERGE_RADIUS_M
        for (p in potholes.values) {
            val hDelta = abs(normalizeSignedDeltaDeg(p.headingDeg, headingDeg))
            if (hDelta > HEADING_MATCH_DEG) continue
            val d = p.position.distanceMetersTo(pos)
            if (d <= bestDist) {
                bestDist = d
                bestMatch = p
            }
        }

        if (bestMatch == null) {
            enforceCapacityLocked()
            val id = "ph_${nextIdCounter++}"
            val baseConf = if (peakVertG >= 0.78) 0.78 else 0.65
            val created = LearnedPothole(
                id = id,
                lat = pos.lat,
                lon = pos.lon,
                headingDeg = headingDeg,
                status = LearnedPotholeStatus.ACTIVE,
                hitCount = 1,
                reopenedCount = 0,
                passClearCount = 0,
                peakVertG = peakVertG,
                confidence = (baseConf + if (dualImuConfirmed) 0.12 else 0.0).coerceAtMost(0.95),
                avgSpeedMps = speedMps,
                firstSeenMs = nowMs,
                lastHitMs = nowMs,
            )
            potholes[id] = created
            lastEventLabel = if (dualImuConfirmed) {
                "Mapped Dual-IMU ${"%.1f".format(peakVertG)}G"
            } else {
                "Mapped ${"%.1f".format(peakVertG)}G"
            }
            lastEventAtMs = nowMs
            return PotholeEvent(PotholeEventKind.NEW_LEARNED, created, peakVertG, nowMs)
        }

        // Existing pothole hit again: either CONFIRMED (was ACTIVE) or RELEARNED (was REPAIRED!)
        val wasRepaired = bestMatch.status == LearnedPotholeStatus.REPAIRED
        val blendW = if (wasRepaired) 0.35 else 0.25
        val newLat = bestMatch.lat * (1.0 - blendW) + pos.lat * blendW
        val newLon = bestMatch.lon * (1.0 - blendW) + pos.lon * blendW
        val newAvgSpd = if (bestMatch.avgSpeedMps > 0.1) bestMatch.avgSpeedMps * 0.7 + speedMps * 0.3 else speedMps

        val updated = if (wasRepaired) {
            bestMatch.copy(
                lat = newLat,
                lon = newLon,
                headingDeg = headingDeg,
                status = LearnedPotholeStatus.ACTIVE,
                hitCount = bestMatch.hitCount + 1,
                reopenedCount = bestMatch.reopenedCount + 1,
                passClearCount = 0,
                peakVertG = peakVertG,
                confidence = 0.92,
                avgSpeedMps = newAvgSpd,
                lastHitMs = nowMs,
            )
        } else {
            bestMatch.copy(
                lat = newLat,
                lon = newLon,
                hitCount = bestMatch.hitCount + 1,
                passClearCount = 0,
                peakVertG = max(bestMatch.peakVertG * 0.85, peakVertG),
                confidence = (bestMatch.confidence + 0.14).coerceAtMost(0.99),
                avgSpeedMps = newAvgSpd,
                lastHitMs = nowMs,
            )
        }
        potholes[updated.id] = updated

        val kind = if (wasRepaired) PotholeEventKind.RELEARNED else PotholeEventKind.CONFIRMED
        lastEventLabel = if (wasRepaired) {
            "Relearned #${updated.reopenedCount} (${"%.1f".format(peakVertG)}G)"
        } else {
            "Confirmed ${updated.hitCount}× (${"%.1f".format(peakVertG)}G)"
        }
        lastEventAtMs = nowMs
        return PotholeEvent(kind, updated, peakVertG, nowMs)
    }

    private fun evaluateDirectPassesLocked(
        pose: KinematicPose,
        absVertG: Double,
        smoothMaxG: Double,
        settings: PotholeAutoMapSettings,
        nowMs: Long,
        outEvents: MutableList<PotholeEvent>,
    ) {
        val egoPos = pose.position
        val egoHeading = normalizeBearingDeg(pose.bearingDeg)

        // 1. Open or update trackers for nearby ACTIVE potholes in same direction
        for (p in potholes.values) {
            if (p.status != LearnedPotholeStatus.ACTIVE) continue
            // Never self-clear on the same trip within 30 s of logging/hitting it
            if ((nowMs - p.lastHitMs) < SAME_TRIP_PROTECT_MS) continue
            if ((nowMs - p.lastPassedMs) < PASS_REARM_MS) continue

            val distM = p.position.distanceMetersTo(egoPos)
            val existing = passTrackers[p.id]
            if (existing == null && distM > PASS_ENTER_RADIUS_M) continue

            val hDelta = abs(normalizeSignedDeltaDeg(p.headingDeg, egoHeading))
            if (existing == null && hDelta > PASS_HEADING_TOL_DEG) continue

            val tracker = existing ?: PassTracker(potholeId = p.id).also { passTrackers[p.id] = it }
            val (alongM, crossM) = projectRelativeToHeading(p.position, p.headingDeg, egoPos)

            if (distM < tracker.minDistM) tracker.minDistM = distM
            if (crossM < tracker.minCrossTrackM) tracker.minCrossTrackM = crossM
            if (pose.accuracyM < tracker.bestAccM) tracker.bestAccM = pose.accuracyM
            if (distM <= PASS_CORE_RADIUS_M) {
                tracker.enteredCore = true
                if (absVertG > tracker.maxVertGSeen) tracker.maxVertGSeen = absVertG
            }
            tracker.lastUpdateMs = nowMs

            // Finalize crossing once ego moves cleanly past the pothole
            val passedBeyond = tracker.enteredCore && (alongM >= PASS_EXIT_ALONG_M || distM > PASS_EXIT_RADIUS_M)
            if (passedBeyond) {
                finalizePassTrackerLocked(p, tracker, smoothMaxG, settings, nowMs, outEvents)
                passTrackers.remove(p.id)
            }
        }

        // 2. Evict stale pass trackers (e.g. driver turned off before crossing)
        val iter = passTrackers.entries.iterator()
        while (iter.hasNext()) {
            val (_, tr) = iter.next()
            if ((nowMs - tr.lastUpdateMs) > 8_000L) {
                iter.remove()
            }
        }
    }

    private fun finalizePassTrackerLocked(
        p: LearnedPothole,
        tr: PassTracker,
        smoothMaxG: Double,
        settings: PotholeAutoMapSettings,
        nowMs: Long,
        outEvents: MutableList<PotholeEvent>,
    ) {
        if (tr.hitDuringPass) return
        // Re-check live record in case an impact just updated it
        val live = potholes[p.id] ?: return
        if (live.status != LearnedPotholeStatus.ACTIVE) return
        if ((nowMs - live.lastHitMs) < SAME_TRIP_PROTECT_MS) return

        // Swerve-immunity check: with high-precision GPS (RaceBox <= 6m), require direct wheel-track crossing
        // so changing lanes (~3.5 m cross-track) to avoid a warned pothole does NOT mark it repaired!
        val highPrecision = tr.bestAccM <= HIGH_PRECISION_ACC_M
        val directTrack = if (highPrecision) {
            tr.minCrossTrackM <= DIRECT_TRACK_CROSS_MAX_M && tr.minDistM <= 5.5
        } else {
            tr.minDistM <= 7.5 && tr.minCrossTrackM <= 4.5
        }
        if (!directTrack) return
        if (tr.maxVertGSeen >= smoothMaxG) return

        val baseRequired = settings.clearPassesToRepair.coerceIn(1, 10)
        // Relearned potholes require more consecutive smooth passes before archiving again!
        val extraForReopened = live.reopenedCount * 2
        val extraForCoarseGps = if (highPrecision) 0 else 2
        val requiredPasses = (baseRequired + extraForReopened + extraForCoarseGps).coerceAtMost(8)

        val newClear = live.passClearCount + 1
        val newConf = (live.confidence - 0.22).coerceAtLeast(0.15)
        val nowRepaired = newClear >= requiredPasses
        val updated = live.copy(
            passClearCount = newClear,
            confidence = newConf,
            lastPassedMs = nowMs,
            status = if (nowRepaired) LearnedPotholeStatus.REPAIRED else LearnedPotholeStatus.ACTIVE,
        )
        potholes[updated.id] = updated

        if (nowRepaired) {
            lastEventLabel = "Marked fixed (${newClear} smooth)"
            lastEventAtMs = nowMs
            outEvents.add(PotholeEvent(PotholeEventKind.MARKED_REPAIRED, updated, tr.maxVertGSeen, nowMs))
        }
    }

    /** Returns `(alongTrackMeters, absCrossTrackMeters)` of [point] relative to [origin] along [headingDeg]. */
    private fun projectRelativeToHeading(
        origin: GeoPoint,
        headingDeg: Double,
        point: GeoPoint,
    ): Pair<Double, Double> {
        val dLatM = (point.lat - origin.lat) * 111_320.0
        val dLonM = (point.lon - origin.lon) * 111_320.0 * cos(origin.lat * PI / 180.0).coerceAtLeast(0.1)
        val hRad = headingDeg * PI / 180.0
        val fx = sin(hRad) // East component of forward heading
        val fy = cos(hRad) // North component of forward heading
        val along = dLonM * fx + dLatM * fy
        val cross = abs(dLonM * fy - dLatM * fx)
        return along to cross
    }

    private fun enforceCapacityLocked() {
        if (potholes.size < MAX_STORED_POTHOLES) return
        // Prefer evicting oldest REPAIRED entry first; otherwise oldest least-hit ACTIVE entry
        val victim = potholes.values
            .sortedWith(
                compareBy<LearnedPothole> { it.status == LearnedPotholeStatus.ACTIVE }
                    .thenBy { it.reopenedCount }
                    .thenBy { it.hitCount }
                    .thenBy { it.lastHitMs },
            )
            .firstOrNull()
        if (victim != null) {
            potholes.remove(victim.id)
        }
    }

    companion object {
        const val LEARNED_POTHOLE_ID_PREFIX = "learned_pothole_"
        const val MAX_STORED_POTHOLES = 2_500
        private const val MPH_TO_MPS = 0.44704
        private const val GRAVITY_TAU_SEC = 1.5
        private const val SWING_WINDOW_MS = 240L
        private const val DUAL_WHEEL_MERGE_WINDOW_MS = 260L
        private const val DUAL_IMU_FRESH_MS = 1_500L
        private const val DUAL_IMU_CONFIRM_MIN_G = 0.22
        private const val HIT_COOLDOWN_MS = 1_200L
        private const val MERGE_RADIUS_M = 18.0
        private const val HEADING_MATCH_DEG = 50.0
        private const val MAX_LEARNING_GPS_ACC_M = 18.0
        private const val MAX_REPAIR_GPS_ACC_M = 15.0
        private const val HIGH_PRECISION_ACC_M = 6.0
        private const val DIRECT_TRACK_CROSS_MAX_M = 2.2
        private const val PASS_ENTER_RADIUS_M = 16.0
        private const val PASS_CORE_RADIUS_M = 10.0
        private const val PASS_EXIT_ALONG_M = 8.0
        private const val PASS_EXIT_RADIUS_M = 18.0
        private const val PASS_HEADING_TOL_DEG = 45.0
        private const val SAME_TRIP_PROTECT_MS = 30_000L
        private const val PASS_REARM_MS = 25_000L
    }
}

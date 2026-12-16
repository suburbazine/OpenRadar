package com.openradar.core.gps

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import com.openradar.core.engine.model.LocationSample
import com.openradar.core.engine.model.normalizeBearingDeg

data class RawGpsFix(
    val source: GpsSourceKind,
    val lat: Double,
    val lon: Double,
    val hasSpeed: Boolean,
    val speedMps: Double,
    val hasBearing: Boolean,
    val bearingDeg: Double,
    val hasAccuracy: Boolean,
    val accuracyM: Double,
    val altitudeM: Double = 0.0,
    val elapsedRealtimeNanos: Long,
    val fixValid: Boolean = true,
    val hasImu: Boolean = false,
    val accelXG: Double = 0.0,
    val accelYG: Double = 0.0,
    val accelZG: Double = 0.0,
)

data class ArbitrationResult(
    val acceptedSample: LocationSample?,
    val health: GpsHealthState,
    val activeSource: GpsSourceKind,
    val activeRateHz: Double,
    /** True when Android System GPS is already streaming high-rate bridged fixes (e.g., StingerLauncher). */
    val externalBridgeDetected: Boolean,
    /** Non-null diagnostic reason when a GNSS source was rejected/demoted for poor quality or RF jamming. */
    val qualityRejectReason: String? = null,
)

/**
 * Pure-Kotlin hybrid GPS & GPS-denied source arbitrator supporting:
 * 1. Direct RaceBox BLE (up to 25 Hz)
 * 2. High-rate bridged System GPS (e.g., StingerLauncher RaceBox bridge >= 3.5 Hz, <= 12 m accuracy)
 * 3. Standard Android System GPS (<= 22 m crisp satellite lock, CAN-consistency verified)
 * 4. Comma Four windshield GNSS (`COMMA_GNSS`, automatic failover when Tbox GPS is jammed by USB 3.0)
 * 5. Visual-Inertial Roadway Map-Matching (`VISUAL_DR`, when all GNSS receivers are jammed/lost)
 * 6. Coarse Android Network/Cell fallback (22–150 m cold-start seed when no better source is fresh)
 *
 * Includes real-time USB 3.0 RF-jamming / poor-quality rejection (tight accuracy gate, frozen-fix
 * detection vs CAN wheel speed, parked-wander / speed-mismatch detection, multipath heading-jump
 * rejection, and 3-fix clean-recovery hysteresis to prevent ping-pong).
 */
class HybridGpsArbitrator(
    private val raceBoxTimeoutMs: Long = 2_000L,
    private val systemTimeoutMs: Long = 4_000L,
    private val commaGnssTimeoutMs: Long = 2_500L,
    private val visualDrTimeoutMs: Long = 2_000L,
    private val maxPlausibleSpeedMps: Double = 180.0,
    private val goodSystemAccuracyM: Double = 22.0,
) {
    private var activeSource: GpsSourceKind = GpsSourceKind.NONE
    private var bleConnectedOrScanning: Boolean = false

    private var lastBleValidNanos: Long = 0L
    private var lastBleFrameNanos: Long = 0L
    private var bleRateHz: Double = 0.0

    private var lastSysGoodValidNanos: Long = 0L
    private var lastSysCoarseValidNanos: Long = 0L
    private var lastSysFrameNanos: Long = 0L
    private var sysRateHz: Double = 0.0
    private var sysHighRateStreak: Int = 0
    private var externalBridgeDetected: Boolean = false

    // Per-source USB 3.0 RF-jamming & integrity tracking for System GPS and Comma GNSS
    private var canRefSpeedMps: Double = 0.0
    private var canRefSteerDeg: Double = 0.0
    private var canRefNanos: Long = 0L

    private var sysPrevPos: GeoPoint? = null
    private var sysPrevPosNanos: Long = 0L
    private var sysPrevBearingDeg: Double = 0.0
    private var sysHasPrevBearing: Boolean = false
    private var sysStuckStartNanos: Long = 0L
    private var sysMismatchStreak: Int = 0
    private var sysJammed: Boolean = false
    private var sysCleanRecoveryStreak: Int = 0

    private var commaPrevPos: GeoPoint? = null
    private var commaPrevPosNanos: Long = 0L
    private var commaStuckStartNanos: Long = 0L
    private var commaMismatchStreak: Int = 0
    private var commaJammed: Boolean = false
    private var commaCleanRecoveryStreak: Int = 0

    private var lastRejectReason: String? = null

    private var lastCommaValidNanos: Long = 0L
    private var lastCommaFrameNanos: Long = 0L
    private var commaRateHz: Double = 0.0

    private var lastVisualDrValidNanos: Long = 0L
    private var lastVisualDrFrameNanos: Long = 0L
    private var visualDrRateHz: Double = 0.0

    private var lastAcceptedSample: LocationSample? = null
    private var trackAnchorPos: GeoPoint? = null
    private var trackAnchorNanos: Long = 0L
    private var pendingSpikePos: GeoPoint? = null
    private var pendingSpikeNanos: Long = 0L

    fun setBleLinkActive(active: Boolean) {
        bleConnectedOrScanning = active
    }

    /**
     * Supplies live vehicle CAN wheel speed & steering angle so the arbitrator can cross-check
     * incoming GNSS fixes for USB 3.0 RF-jamming artifacts (frozen fixes while driving, parked
     * wander, speed mismatch, and straight-road multipath bearing jumps).
     */
    fun updateCanMotionReference(speedMps: Double, steerDeg: Double, nowNanos: Long) {
        if (!speedMps.isFinite() || speedMps < 0.0) return
        canRefSpeedMps = speedMps
        canRefSteerDeg = if (steerDeg.isFinite()) steerDeg else 0.0
        canRefNanos = nowNanos
    }

    fun reset() {
        activeSource = GpsSourceKind.NONE
        lastBleValidNanos = 0L
        lastBleFrameNanos = 0L
        bleRateHz = 0.0
        lastSysGoodValidNanos = 0L
        lastSysCoarseValidNanos = 0L
        lastSysFrameNanos = 0L
        sysRateHz = 0.0
        sysHighRateStreak = 0
        externalBridgeDetected = false
        canRefSpeedMps = 0.0
        canRefSteerDeg = 0.0
        canRefNanos = 0L
        sysPrevPos = null
        sysPrevPosNanos = 0L
        sysHasPrevBearing = false
        sysStuckStartNanos = 0L
        sysMismatchStreak = 0
        sysJammed = false
        sysCleanRecoveryStreak = 0
        commaPrevPos = null
        commaPrevPosNanos = 0L
        commaStuckStartNanos = 0L
        commaMismatchStreak = 0
        commaJammed = false
        commaCleanRecoveryStreak = 0
        lastRejectReason = null
        lastCommaValidNanos = 0L
        lastCommaFrameNanos = 0L
        commaRateHz = 0.0
        lastVisualDrValidNanos = 0L
        lastVisualDrFrameNanos = 0L
        visualDrRateHz = 0.0
        lastAcceptedSample = null
        trackAnchorPos = null
        trackAnchorNanos = 0L
        pendingSpikePos = null
        pendingSpikeNanos = 0L
    }

    /** True when any genuine, non-jammed satellite GNSS source is fresh. */
    fun hasFreshRealGnss(nowNanos: Long): Boolean {
        val bleFresh = lastBleValidNanos > 0L && (nowNanos - lastBleValidNanos) <= raceBoxTimeoutMs * 1_000_000L
        val sysGoodFresh = !sysJammed && lastSysGoodValidNanos > 0L && (nowNanos - lastSysGoodValidNanos) <= systemTimeoutMs * 1_000_000L
        val commaFresh = !commaJammed && lastCommaValidNanos > 0L && (nowNanos - lastCommaValidNanos) <= commaGnssTimeoutMs * 1_000_000L
        return bleFresh || sysGoodFresh || commaFresh
    }

    /**
     * Checks a GNSS fix against live CAN wheel speed & straight-line kinematics for USB 3.0 RF
     * jamming / multipath degradation. Returns a non-null reject reason if the fix is poor quality.
     */
    private fun checkGnssIntegrity(
        isSystem: Boolean,
        pos: GeoPoint,
        raw: RawGpsFix,
        accM: Double,
        nowNanos: Long,
    ): String? {
        val canFresh = canRefNanos > 0L && (nowNanos - canRefNanos) <= 1_500_000_000L
        val canSpd = canRefSpeedMps
        val canSteer = canRefSteerDeg
        val prevPos = if (isSystem) sysPrevPos else commaPrevPos
        val prevNs = if (isSystem) sysPrevPosNanos else commaPrevPosNanos

        var reject: String? = null

        // 1. Tight accuracy gate: USB 3.0 RF noise degrades HDOP well before total signal drop
        val maxGoodAcc = if (isSystem) goodSystemAccuracyM else 25.0
        if (accM > maxGoodAcc) {
            reject = "POOR_ACC(${accM.toInt()}m)"
        }

        // 2. CAN speed & displacement consistency checks (catches frozen fixes, parked wander, speed lag)
        var segDistM = -1.0
        var segDtSec = 0.0
        if (prevPos != null && prevNs > 0L && raw.elapsedRealtimeNanos > prevNs) {
            segDtSec = (raw.elapsedRealtimeNanos - prevNs) / 1e9
            segDistM = prevPos.distanceMetersTo(pos)
        }

        if (reject == null && canFresh) {
            // 2a. Frozen / stuck fix while driving (>= 4 m/s ~ 9 mph)
            if (canSpd >= 4.0 && segDtSec in 0.2..5.0 && segDistM >= 0.0) {
                val expectedDist = canSpd * segDtSec
                if (segDistM < expectedDist * 0.25 && segDistM < 4.0) {
                    val stuckStart = if (isSystem) sysStuckStartNanos else commaStuckStartNanos
                    if (stuckStart == 0L) {
                        if (isSystem) sysStuckStartNanos = nowNanos else commaStuckStartNanos = nowNanos
                    } else if ((nowNanos - stuckStart) >= 1_800_000_000L) {
                        reject = "FROZEN_FIX"
                    }
                } else {
                    if (isSystem) sysStuckStartNanos = 0L else commaStuckStartNanos = 0L
                }
            } else {
                if (isSystem) sysStuckStartNanos = 0L else commaStuckStartNanos = 0L
            }

            // 2b. Reported speed or displacement speed wildly disagrees with CAN wheel speed (including parked wander!)
            if (reject == null) {
                val speedTol = maxOf(6.5, canSpd * 0.35)
                val repSpdBad = raw.hasSpeed && raw.speedMps.isFinite() &&
                    kotlin.math.abs(raw.speedMps - canSpd) > speedTol
                val dispSpdBad = segDtSec in 0.4..5.0 && segDistM >= 0.0 &&
                    kotlin.math.abs((segDistM / segDtSec) - canSpd) > (speedTol + accM / segDtSec)
                if (repSpdBad || dispSpdBad) {
                    if (isSystem) {
                        sysMismatchStreak++
                        if (sysMismatchStreak >= 2) reject = "SPEED_MISMATCH"
                    } else {
                        commaMismatchStreak++
                        if (commaMismatchStreak >= 2) reject = "SPEED_MISMATCH"
                    }
                } else {
                    if (isSystem) sysMismatchStreak = 0 else commaMismatchStreak = 0
                }
            }

            // 2c. Straight-road multipath bearing zig-zag (System GPS only)
            if (reject == null && isSystem && canSpd >= 6.0 && kotlin.math.abs(canSteer) <= 12.0 &&
                raw.hasBearing && raw.bearingDeg.isFinite() && sysHasPrevBearing && segDtSec in 0.15..2.0
            ) {
                val dBrg = kotlin.math.abs(
                    com.openradar.core.engine.model.normalizeSignedDeltaDeg(
                        sysPrevBearingDeg,
                        normalizeBearingDeg(raw.bearingDeg),
                    ),
                )
                if (dBrg > 35.0) {
                    reject = "MULTIPATH_HEADING(${dBrg.toInt()}deg)"
                }
            }
        }

        // Advance per-source tracking anchor (only when >= 0.25 s elapsed so 20 Hz feeds compute clean displacement)
        if (prevPos == null || segDtSec >= 0.25 || segDtSec <= 0.0) {
            if (isSystem) {
                sysPrevPos = pos
                sysPrevPosNanos = raw.elapsedRealtimeNanos
                if (raw.hasBearing && raw.bearingDeg.isFinite() && reject == null) {
                    sysPrevBearingDeg = normalizeBearingDeg(raw.bearingDeg)
                    sysHasPrevBearing = true
                }
            } else {
                commaPrevPos = pos
                commaPrevPosNanos = raw.elapsedRealtimeNanos
            }
        }

        // Hysteresis: once jammed/degraded, require 3 consecutive clean fixes (<= 18 m) before restoring!
        val wasJammed = if (isSystem) sysJammed else commaJammed
        if (reject != null) {
            if (isSystem) {
                sysJammed = true
                sysCleanRecoveryStreak = 0
            } else {
                commaJammed = true
                commaCleanRecoveryStreak = 0
            }
            lastRejectReason = reject
            return reject
        } else if (wasJammed) {
            if (accM <= 18.0) {
                if (isSystem) {
                    sysCleanRecoveryStreak++
                    if (sysCleanRecoveryStreak >= CLEAN_RECOVERY_FIXES_REQUIRED) {
                        sysJammed = false
                        sysCleanRecoveryStreak = 0
                        lastRejectReason = null
                        return null
                    }
                } else {
                    commaCleanRecoveryStreak++
                    if (commaCleanRecoveryStreak >= CLEAN_RECOVERY_FIXES_REQUIRED) {
                        commaJammed = false
                        commaCleanRecoveryStreak = 0
                        lastRejectReason = null
                        return null
                    }
                }
            } else {
                if (isSystem) sysCleanRecoveryStreak = 0 else commaCleanRecoveryStreak = 0
            }
            return "RECOVERING_GNSS"
        }
        return null
    }

    fun onFix(raw: RawGpsFix, nowNanos: Long = raw.elapsedRealtimeNanos): ArbitrationResult {
        val pos = GeoPoint(raw.lat, raw.lon)
        if (!raw.fixValid || !pos.isValid()) {
            return snapshotHealth(nowNanos, accepted = null)
        }

        val accM = if (raw.hasAccuracy && raw.accuracyM.isFinite() && raw.accuracyM > 0.0) {
            raw.accuracyM
        } else {
            12.0
        }

        // Enforce monotonic timestamps & track update rate per independent source
        when (raw.source) {
            GpsSourceKind.RACEBOX_BLE -> {
                if (lastBleFrameNanos > 0L && raw.elapsedRealtimeNanos <= lastBleFrameNanos) {
                    return snapshotHealth(nowNanos, accepted = null)
                }
                if (lastBleFrameNanos > 0L) {
                    val dtSec = (raw.elapsedRealtimeNanos - lastBleFrameNanos) / 1e9
                    if (dtSec in 0.015..5.0) {
                        val instHz = 1.0 / dtSec
                        bleRateHz = if (bleRateHz <= 0.0) instHz else (bleRateHz * 0.7 + instHz * 0.3)
                    }
                } else {
                    bleRateHz = 10.0
                }
                lastBleFrameNanos = raw.elapsedRealtimeNanos
                if (accM <= 30.0) {
                    lastBleValidNanos = nowNanos
                }
            }

            GpsSourceKind.COMMA_GNSS -> {
                if (lastCommaFrameNanos > 0L && raw.elapsedRealtimeNanos <= lastCommaFrameNanos) {
                    return snapshotHealth(nowNanos, accepted = null)
                }
                if (lastCommaFrameNanos > 0L) {
                    val dtSec = (raw.elapsedRealtimeNanos - lastCommaFrameNanos) / 1e9
                    if (dtSec in 0.015..5.0) {
                        val instHz = 1.0 / dtSec
                        commaRateHz = if (commaRateHz <= 0.0) instHz else (commaRateHz * 0.7 + instHz * 0.3)
                    }
                } else {
                    commaRateHz = 10.0
                }
                lastCommaFrameNanos = raw.elapsedRealtimeNanos
                val rejectReason = checkGnssIntegrity(isSystem = false, pos = pos, raw = raw, accM = accM, nowNanos = nowNanos)
                if (rejectReason == null && accM <= 25.0) {
                    lastCommaValidNanos = nowNanos
                } else if (rejectReason != null) {
                    return snapshotHealth(nowNanos, accepted = null, rejectReason = rejectReason)
                }
            }

            GpsSourceKind.VISUAL_DR -> {
                if (lastVisualDrFrameNanos > 0L && raw.elapsedRealtimeNanos <= lastVisualDrFrameNanos) {
                    return snapshotHealth(nowNanos, accepted = null)
                }
                if (lastVisualDrFrameNanos > 0L) {
                    val dtSec = (raw.elapsedRealtimeNanos - lastVisualDrFrameNanos) / 1e9
                    if (dtSec in 0.015..5.0) {
                        val instHz = 1.0 / dtSec
                        visualDrRateHz = if (visualDrRateHz <= 0.0) instHz else (visualDrRateHz * 0.7 + instHz * 0.3)
                    }
                } else {
                    visualDrRateHz = 10.0
                }
                lastVisualDrFrameNanos = raw.elapsedRealtimeNanos
                lastVisualDrValidNanos = nowNanos
            }

            else -> {
                if (lastSysFrameNanos > 0L && raw.elapsedRealtimeNanos <= lastSysFrameNanos) {
                    return snapshotHealth(nowNanos, accepted = null)
                }
                if (lastSysFrameNanos > 0L) {
                    val dtSec = (raw.elapsedRealtimeNanos - lastSysFrameNanos) / 1e9
                    if (dtSec in 0.015..5.0) {
                        val instHz = 1.0 / dtSec
                        sysRateHz = if (sysRateHz <= 0.0) instHz else (sysRateHz * 0.7 + instHz * 0.3)
                    }
                } else {
                    sysRateHz = 1.0
                }
                lastSysFrameNanos = raw.elapsedRealtimeNanos
                val sysReject = checkGnssIntegrity(isSystem = true, pos = pos, raw = raw, accM = accM, nowNanos = nowNanos)
                if (sysReject == null && accM <= goodSystemAccuracyM) {
                    lastSysGoodValidNanos = nowNanos
                    lastSysCoarseValidNanos = nowNanos
                } else if (accM <= 150.0) {
                    lastSysCoarseValidNanos = nowNanos
                }
                // Detect high-rate system bridge (e.g., StingerLauncher feeding RaceBox into System GPS)
                if (sysReject == null && sysRateHz >= 3.5 && accM <= 12.0) {
                    sysHighRateStreak = (sysHighRateStreak + 1).coerceAtMost(20)
                    if (sysHighRateStreak >= 4) {
                        externalBridgeDetected = true
                    }
                } else if (sysRateHz < 2.2 || sysReject != null) {
                    sysHighRateStreak = 0
                    externalBridgeDetected = false
                }
                if (sysReject != null && (sysReject != "POOR_ACC(${accM.toInt()}m)" || accM > 150.0)) {
                    // Hard jamming rejection (frozen fix / speed mismatch / multipath jump / >150m): ignore completely!
                    return snapshotHealth(nowNanos, accepted = null, rejectReason = sysReject)
                }
            }
        }

        // Strict priority arbitration (zero ping-pong):
        // RaceBox BLE > High-Rate/Good System GPS (<= 22m, non-jammed) > Comma GNSS (<= 25m, non-jammed) > Visual DR > Coarse System (22-150m)
        val bleFresh = lastBleValidNanos > 0L && (nowNanos - lastBleValidNanos) <= raceBoxTimeoutMs * 1_000_000L
        val sysGoodFresh = !sysJammed && lastSysGoodValidNanos > 0L && (nowNanos - lastSysGoodValidNanos) <= systemTimeoutMs * 1_000_000L
        val commaFresh = !commaJammed && lastCommaValidNanos > 0L && (nowNanos - lastCommaValidNanos) <= commaGnssTimeoutMs * 1_000_000L
        val visualDrFresh = lastVisualDrValidNanos > 0L && (nowNanos - lastVisualDrValidNanos) <= visualDrTimeoutMs * 1_000_000L

        val suppress = when (raw.source) {
            GpsSourceKind.RACEBOX_BLE -> accM > 30.0
            GpsSourceKind.COMMA_GNSS -> bleFresh || sysGoodFresh || commaJammed || accM > 25.0
            GpsSourceKind.VISUAL_DR -> bleFresh || sysGoodFresh || commaFresh
            else -> {
                if (bleFresh) {
                    true
                } else if (accM > goodSystemAccuracyM || sysJammed) {
                    // Poor-accuracy / jammed System GPS or Network fix loses immediately to Comma GNSS & Visual DR!
                    sysGoodFresh || commaFresh || visualDrFresh || accM > 150.0
                } else {
                    false
                }
            }
        }
        if (suppress) {
            return snapshotHealth(nowNanos, accepted = null)
        }

        // Single-sample teleport spike guard (2 consistent samples confirm a genuine jump).
        // When real GNSS returns after Visual DR blackout, allow immediate relock up to 1.5 km!
        val prevAccepted = lastAcceptedSample
        if (prevAccepted != null) {
            val dtSec = ((raw.elapsedRealtimeNanos - prevAccepted.elapsedRealtimeNanos) / 1e9).coerceAtLeast(0.05)
            val distM = prevAccepted.position.distanceMetersTo(pos)
            val recoveringFromDr = prevAccepted.source == GpsSourceKind.VISUAL_DR &&
                raw.source != GpsSourceKind.VISUAL_DR &&
                distM <= 1_500.0
            val allowanceM = (maxPlausibleSpeedMps * dtSec) + accM + prevAccepted.accuracyM + 120.0
            if (!recoveringFromDr && distM > allowanceM) {
                val prevSpike = pendingSpikePos
                if (prevSpike != null &&
                    (raw.elapsedRealtimeNanos - pendingSpikeNanos) in 1L..5_000_000_000L &&
                    prevSpike.distanceMetersTo(pos) < 350.0
                ) {
                    // Confirmed 2-sample relocation
                    pendingSpikePos = null
                } else {
                    pendingSpikePos = pos
                    pendingSpikeNanos = raw.elapsedRealtimeNanos
                    return snapshotHealth(nowNanos, accepted = null)
                }
            } else {
                pendingSpikePos = null
            }
        }

        // High-rate-safe derived speed & bearing fallback:
        // Only advance trackAnchor when >= 0.25s elapsed so sub-250ms fixes never break synthesis!
        var derivedSpeedMps: Double? = null
        var derivedBearingDeg: Double? = null
        val anchor = trackAnchorPos
        if (anchor != null) {
            val segDt = (raw.elapsedRealtimeNanos - trackAnchorNanos) / 1e9
            if (segDt >= 0.25) {
                val segDist = anchor.distanceMetersTo(pos)
                val spd = segDist / segDt
                if (spd <= maxPlausibleSpeedMps) {
                    derivedSpeedMps = spd
                    if (segDist >= 2.5) {
                        derivedBearingDeg = anchor.bearingDegreesTo(pos)
                    }
                }
                trackAnchorPos = pos
                trackAnchorNanos = raw.elapsedRealtimeNanos
            }
        } else {
            trackAnchorPos = pos
            trackAnchorNanos = raw.elapsedRealtimeNanos
        }

        val speedMps = when {
            raw.hasSpeed && raw.speedMps.isFinite() && raw.speedMps >= 0.0 -> {
                // Override broken HAL hardcoded-0 speed if position is clearly moving fast
                if (raw.speedMps < 0.1 && (derivedSpeedMps ?: 0.0) > 4.0) derivedSpeedMps!! else raw.speedMps
            }
            derivedSpeedMps != null -> derivedSpeedMps
            prevAccepted != null -> prevAccepted.speedMps
            else -> 0.0
        }

        val (hasBearing, bearingDeg) = when {
            raw.hasBearing && raw.bearingDeg.isFinite() -> {
                val b = normalizeBearingDeg(raw.bearingDeg)
                // Override broken HAL hardcoded 0.0 bearing when driving non-North
                if (raw.bearingDeg == 0.0 && derivedBearingDeg != null && (derivedSpeedMps ?: 0.0) > 4.0) {
                    true to derivedBearingDeg
                } else {
                    true to b
                }
            }
            derivedBearingDeg != null -> true to derivedBearingDeg
            prevAccepted != null && prevAccepted.hasBearing -> true to prevAccepted.bearingDeg
            else -> false to 0.0
        }

        val resolvedSource = when (raw.source) {
            GpsSourceKind.RACEBOX_BLE -> GpsSourceKind.RACEBOX_BLE
            GpsSourceKind.COMMA_GNSS -> GpsSourceKind.COMMA_GNSS
            GpsSourceKind.VISUAL_DR -> GpsSourceKind.VISUAL_DR
            else -> if (externalBridgeDetected && accM <= goodSystemAccuracyM && !sysJammed) GpsSourceKind.SYSTEM_HIGH_RATE else GpsSourceKind.SYSTEM_GPS
        }
        val resolvedRate = when (resolvedSource) {
            GpsSourceKind.RACEBOX_BLE -> bleRateHz.coerceAtLeast(1.0)
            GpsSourceKind.COMMA_GNSS -> commaRateHz.coerceAtLeast(1.0)
            GpsSourceKind.VISUAL_DR -> visualDrRateHz.coerceAtLeast(1.0)
            else -> sysRateHz.coerceAtLeast(1.0)
        }
        activeSource = resolvedSource

        val sample = LocationSample(
            position = pos,
            speedMps = speedMps,
            bearingDeg = bearingDeg,
            hasBearing = hasBearing,
            accuracyM = accM,
            altitudeM = raw.altitudeM,
            elapsedRealtimeNanos = raw.elapsedRealtimeNanos,
            source = resolvedSource,
            updateRateHz = resolvedRate,
        )
        lastAcceptedSample = sample
        return snapshotHealth(nowNanos, accepted = sample)
    }

    fun evaluateHealthAt(nowNanos: Long): ArbitrationResult =
        snapshotHealth(nowNanos, accepted = null)

    private fun snapshotHealth(
        nowNanos: Long,
        accepted: LocationSample?,
        rejectReason: String? = lastRejectReason,
    ): ArbitrationResult {
        val bleFresh = lastBleValidNanos > 0L && (nowNanos - lastBleValidNanos) <= raceBoxTimeoutMs * 1_000_000L
        val sysGoodFresh = !sysJammed && lastSysGoodValidNanos > 0L && (nowNanos - lastSysGoodValidNanos) <= systemTimeoutMs * 1_000_000L
        val sysCoarseFresh = lastSysCoarseValidNanos > 0L && (nowNanos - lastSysCoarseValidNanos) <= systemTimeoutMs * 1_000_000L
        val commaFresh = !commaJammed && lastCommaValidNanos > 0L && (nowNanos - lastCommaValidNanos) <= commaGnssTimeoutMs * 1_000_000L
        val visualDrFresh = lastVisualDrValidNanos > 0L && (nowNanos - lastVisualDrValidNanos) <= visualDrTimeoutMs * 1_000_000L

        val (source, health, rate) = when {
            bleFresh -> Triple(GpsSourceKind.RACEBOX_BLE, GpsHealthState.RACEBOX_LOCK, bleRateHz.coerceAtLeast(1.0))
            sysGoodFresh && externalBridgeDetected -> Triple(GpsSourceKind.SYSTEM_HIGH_RATE, GpsHealthState.RACEBOX_LOCK, sysRateHz.coerceAtLeast(1.0))
            sysGoodFresh -> Triple(GpsSourceKind.SYSTEM_GPS, GpsHealthState.SYSTEM_LOCK, sysRateHz.coerceAtLeast(1.0))
            commaFresh -> Triple(GpsSourceKind.COMMA_GNSS, GpsHealthState.SYSTEM_LOCK, commaRateHz.coerceAtLeast(1.0))
            visualDrFresh -> Triple(GpsSourceKind.VISUAL_DR, GpsHealthState.VISUAL_DR, visualDrRateHz.coerceAtLeast(1.0))
            sysCoarseFresh && !sysJammed -> Triple(GpsSourceKind.SYSTEM_GPS, GpsHealthState.ACQUIRING, sysRateHz.coerceAtLeast(1.0))
            bleConnectedOrScanning -> Triple(GpsSourceKind.NONE, GpsHealthState.ACQUIRING, 0.0)
            else -> Triple(GpsSourceKind.NONE, GpsHealthState.NO_FIX, 0.0)
        }
        activeSource = source

        return ArbitrationResult(
            acceptedSample = accepted,
            health = health,
            activeSource = source,
            activeRateHz = rate,
            externalBridgeDetected = externalBridgeDetected,
            qualityRejectReason = rejectReason,
        )
    }

    companion object {
        private const val CLEAN_RECOVERY_FIXES_REQUIRED = 3
    }
}

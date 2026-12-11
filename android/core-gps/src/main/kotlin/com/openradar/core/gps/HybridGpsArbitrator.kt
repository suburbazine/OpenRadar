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
)

/**
 * Pure-Kotlin hybrid GPS source arbitrator supporting:
 * 1. Direct RaceBox BLE (up to 25 Hz)
 * 2. High-rate bridged System GPS (e.g., StingerLauncher RaceBox bridge >= 3.5 Hz, <= 12 m accuracy)
 * 3. Standard Android System GPS (1 Hz fallback)
 *
 * Includes zero-ping-pong hysteresis, single-sample teleport spike rejection,
 * high-rate-safe derived speed/bearing synthesis, and 4-state health telemetry.
 */
class HybridGpsArbitrator(
    private val raceBoxTimeoutMs: Long = 2_000L,
    private val systemTimeoutMs: Long = 4_000L,
    private val maxPlausibleSpeedMps: Double = 180.0,
) {
    private var activeSource: GpsSourceKind = GpsSourceKind.NONE
    private var bleConnectedOrScanning: Boolean = false

    private var lastBleValidNanos: Long = 0L
    private var lastBleFrameNanos: Long = 0L
    private var bleRateHz: Double = 0.0

    private var lastSysValidNanos: Long = 0L
    private var lastSysFrameNanos: Long = 0L
    private var sysRateHz: Double = 0.0
    private var sysHighRateStreak: Int = 0
    private var externalBridgeDetected: Boolean = false

    private var lastAcceptedSample: LocationSample? = null
    private var trackAnchorPos: GeoPoint? = null
    private var trackAnchorNanos: Long = 0L
    private var pendingSpikePos: GeoPoint? = null
    private var pendingSpikeNanos: Long = 0L

    fun setBleLinkActive(active: Boolean) {
        bleConnectedOrScanning = active
    }

    fun reset() {
        activeSource = GpsSourceKind.NONE
        lastBleValidNanos = 0L
        lastBleFrameNanos = 0L
        bleRateHz = 0.0
        lastSysValidNanos = 0L
        lastSysFrameNanos = 0L
        sysRateHz = 0.0
        sysHighRateStreak = 0
        externalBridgeDetected = false
        lastAcceptedSample = null
        trackAnchorPos = null
        trackAnchorNanos = 0L
        pendingSpikePos = null
        pendingSpikeNanos = 0L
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

        val isBle = raw.source == GpsSourceKind.RACEBOX_BLE

        // Enforce monotonic timestamps per source
        if (isBle) {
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
        } else {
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
            if (accM <= 150.0) {
                lastSysValidNanos = nowNanos
            }
            // Detect high-rate system bridge (e.g., StingerLauncher feeding RaceBox into System GPS)
            if (sysRateHz >= 3.5 && accM <= 12.0) {
                sysHighRateStreak = (sysHighRateStreak + 1).coerceAtMost(20)
                if (sysHighRateStreak >= 4) {
                    externalBridgeDetected = true
                }
            } else if (sysRateHz < 2.2) {
                sysHighRateStreak = 0
                externalBridgeDetected = false
            }
        }

        // Source priority: Direct RaceBox BLE (when fresh & <= 30m) > System GPS (high-rate or standard)
        val bleFresh = lastBleValidNanos > 0L && (nowNanos - lastBleValidNanos) <= raceBoxTimeoutMs * 1_000_000L
        if (!isBle && bleFresh) {
            return snapshotHealth(nowNanos, accepted = null)
        }
        if (isBle && accM > 30.0) {
            return snapshotHealth(nowNanos, accepted = null)
        }

        // Single-sample teleport spike guard (2 consistent samples confirm a genuine jump)
        val prevAccepted = lastAcceptedSample
        if (prevAccepted != null) {
            val dtSec = ((raw.elapsedRealtimeNanos - prevAccepted.elapsedRealtimeNanos) / 1e9).coerceAtLeast(0.05)
            val distM = prevAccepted.position.distanceMetersTo(pos)
            val allowanceM = (maxPlausibleSpeedMps * dtSec) + accM + prevAccepted.accuracyM + 120.0
            if (distM > allowanceM) {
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

        val resolvedSource = when {
            isBle -> GpsSourceKind.RACEBOX_BLE
            externalBridgeDetected -> GpsSourceKind.SYSTEM_HIGH_RATE
            else -> GpsSourceKind.SYSTEM_GPS
        }
        val resolvedRate = if (isBle) bleRateHz.coerceAtLeast(1.0) else sysRateHz.coerceAtLeast(1.0)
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

    private fun snapshotHealth(nowNanos: Long, accepted: LocationSample?): ArbitrationResult {
        val bleFresh = lastBleValidNanos > 0L && (nowNanos - lastBleValidNanos) <= raceBoxTimeoutMs * 1_000_000L
        val sysFresh = lastSysValidNanos > 0L && (nowNanos - lastSysValidNanos) <= systemTimeoutMs * 1_000_000L

        val (source, health, rate) = when {
            bleFresh -> Triple(GpsSourceKind.RACEBOX_BLE, GpsHealthState.RACEBOX_LOCK, bleRateHz.coerceAtLeast(1.0))
            sysFresh && externalBridgeDetected -> Triple(GpsSourceKind.SYSTEM_HIGH_RATE, GpsHealthState.RACEBOX_LOCK, sysRateHz.coerceAtLeast(1.0))
            sysFresh -> {
                val acc = lastAcceptedSample?.accuracyM ?: 25.0
                val h = if (acc <= 35.0) GpsHealthState.SYSTEM_LOCK else GpsHealthState.ACQUIRING
                Triple(GpsSourceKind.SYSTEM_GPS, h, sysRateHz.coerceAtLeast(1.0))
            }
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
        )
    }
}

package com.openradar.core.engine.kinematics

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.LocationSample
import com.openradar.core.engine.model.normalizeBearingDeg
import com.openradar.core.engine.model.normalizeSignedDeltaDeg
import kotlin.math.exp

/**
 * Single-clock 60 FPS kinematic pose interpolator.
 *
 * Driven once per Choreographer vsync so the MapLibre camera, car puck GPU layer,
 * concentric range rings, and screen-space alert overlays all consume the EXACT
 * same [KinematicPose] on every display frame.
 *
 * Automatically adapts smoothing time constants and bounded dead-reckoning horizon
 * across 1 Hz Android System GPS, 5-10 Hz bridged feeds, and 25 Hz RaceBox BLE.
 */
class KinematicInterpolator(
    private val teleportSnapMeters: Double = 250.0,
    private val minBearingSpeedMps: Double = 1.2,
) {
    private var latestSample: LocationSample? = null
    private var latestHealth: GpsHealthState = GpsHealthState.NO_FIX

    private var currentLat: Double = 0.0
    private var currentLon: Double = 0.0
    private var currentBearingDeg: Double = 0.0
    private var currentSpeedMps: Double = 0.0
    private var lastFrameNanos: Long = 0L
    private var initialized: Boolean = false

    fun onSample(sample: LocationSample, health: GpsHealthState) {
        if (!sample.position.isValid()) return
        latestHealth = health
        val prev = latestSample

        // Decide reliable target bearing (hold previous heading when stationary)
        val effectiveBearing = when {
            sample.hasBearing && sample.speedMps >= minBearingSpeedMps ->
                normalizeBearingDeg(sample.bearingDeg)
            prev != null && sample.position.distanceMetersTo(prev.position) >= 2.0 && sample.speedMps >= minBearingSpeedMps ->
                prev.position.bearingDegreesTo(sample.position)
            initialized -> currentBearingDeg
            sample.hasBearing -> normalizeBearingDeg(sample.bearingDeg)
            else -> 0.0
        }

        val normalizedSample = sample.copy(
            bearingDeg = effectiveBearing,
            speedMps = sample.speedMps.coerceAtLeast(0.0),
        )
        latestSample = normalizedSample

        if (!initialized) {
            currentLat = normalizedSample.position.lat
            currentLon = normalizedSample.position.lon
            currentBearingDeg = effectiveBearing
            currentSpeedMps = normalizedSample.speedMps
            lastFrameNanos = normalizedSample.elapsedRealtimeNanos
            initialized = true
            return
        }

        val distFromRendered = GeoPoint(currentLat, currentLon).distanceMetersTo(normalizedSample.position)
        if (distFromRendered >= teleportSnapMeters) {
            currentLat = normalizedSample.position.lat
            currentLon = normalizedSample.position.lon
            currentBearingDeg = effectiveBearing
            currentSpeedMps = normalizedSample.speedMps
            lastFrameNanos = normalizedSample.elapsedRealtimeNanos
        }
    }

    fun updateHealth(health: GpsHealthState) {
        latestHealth = health
    }

    fun reset() {
        latestSample = null
        latestHealth = GpsHealthState.NO_FIX
        initialized = false
        lastFrameNanos = 0L
    }

    /**
     * Advance state to [frameNanos] (typically Choreographer frameTimeNanos or SystemClock.elapsedRealtimeNanos).
     */
    fun sampleAt(frameNanos: Long): KinematicPose? {
        val sample = latestSample ?: return null
        if (!initialized) return null

        val dtFrameSec = if (lastFrameNanos > 0L && frameNanos >= lastFrameNanos) {
            ((frameNanos - lastFrameNanos) / 1_000_000_000.0).coerceIn(0.0, 0.25)
        } else {
            1.0 / 60.0
        }
        lastFrameNanos = frameNanos

        val ageSec = ((frameNanos - sample.elapsedRealtimeNanos) / 1_000_000_000.0).coerceAtLeast(0.0)
        val rateHz = sample.updateRateHz.coerceIn(0.5, 30.0)

        // Bounded dead-reckoning horizon: short and crisp at 25 Hz, smooth across 1 Hz gaps
        val maxExtrapolationSec = (0.95 / rateHz).coerceIn(0.08, 0.85)
        val extrapSec = ageSec.coerceAtMost(maxExtrapolationSec)

        val targetPos = if (sample.speedMps >= minBearingSpeedMps && extrapSec > 0.0) {
            sample.position.offsetBy(sample.speedMps * extrapSec, sample.bearingDeg)
        } else {
            sample.position
        }

        // Exponential critically-damped smoothing time constants tuned to input rate
        val posTauSec = when {
            rateHz >= 18.0 -> 0.045
            rateHz >= 8.0 -> 0.075
            rateHz >= 4.0 -> 0.120
            else -> 0.220
        }
        val headingTauSec = when {
            rateHz >= 18.0 -> 0.065
            rateHz >= 8.0 -> 0.110
            rateHz >= 4.0 -> 0.160
            else -> 0.260
        }

        val posAlpha = 1.0 - exp(-dtFrameSec / posTauSec)
        val headingAlpha = 1.0 - exp(-dtFrameSec / headingTauSec)
        val speedAlpha = 1.0 - exp(-dtFrameSec / 0.12)

        currentLat += (targetPos.lat - currentLat) * posAlpha
        currentLon += (targetPos.lon - currentLon) * posAlpha
        val dBearing = normalizeSignedDeltaDeg(currentBearingDeg, sample.bearingDeg)
        currentBearingDeg = normalizeBearingDeg(currentBearingDeg + dBearing * headingAlpha)
        currentSpeedMps += (sample.speedMps - currentSpeedMps) * speedAlpha

        return KinematicPose(
            position = GeoPoint(currentLat, currentLon),
            bearingDeg = currentBearingDeg,
            speedMps = currentSpeedMps,
            accuracyM = sample.accuracyM,
            frameNanos = frameNanos,
            source = sample.source,
            health = latestHealth,
            updateRateHz = rateHz,
            altitudeM = sample.altitudeM,
        )
    }

    fun currentSource(): GpsSourceKind = latestSample?.source ?: GpsSourceKind.NONE
}

package com.openradar.core.gps

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import com.openradar.core.engine.model.GpsSourceKind

/**
 * Unthrottled Android System GPS / Fused location listener (minTimeMs=0, minDistanceM=0)
 * so high-rate mock bridges (like StingerLauncher's 25 Hz RaceBox bridge) flow at full native speed.
 */
class SystemLocationSource(
    private val context: Context,
    private val onFix: (RawGpsFix) -> Unit,
) {
    private val locationManager: LocationManager? =
        context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    private var started = false

    private val gpsListener = LocationListener { loc -> dispatch(loc) }
    private val fallbackListener = LocationListener { loc -> dispatch(loc) }
    private val networkListener = LocationListener { loc -> dispatch(loc) }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (started) return true
        val lm = locationManager ?: return false
        var anyRegistered = false

        // Warm-seed from best last-known fix (up to 24h old) across GPS, Fused, Network & Passive
        // so parked/indoor startups immediately populate weather, ADS-B, WzSabre, roads & map center.
        val candidates = listOfNotNull(
            runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { lm.getLastKnownLocation(LocationManager.FUSED_PROVIDER) }.getOrNull()
            } else null,
            runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull(),
            runCatching { lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) }.getOrNull(),
        )
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val bestLast = candidates
            .filter { loc ->
                val ageMs = if (loc.elapsedRealtimeNanos > 0L) (nowNanos - loc.elapsedRealtimeNanos) / 1_000_000L else 0L
                ageMs in 0L..LAST_KNOWN_MAX_AGE_MS
            }
            .maxByOrNull { it.elapsedRealtimeNanos }
        if (bestLast != null) {
            // Stamp seed with current monotonic clock so HybridGpsArbitrator accepts it immediately
            // while subsequent live fixes still supersede it cleanly.
            dispatch(bestLast, overrideTimestampNanos = nowNanos)
        }

        runCatching {
            if (lm.allProviders.contains(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    0L, // Unthrottled for 25 Hz RaceBox bridges!
                    0f,
                    gpsListener,
                    Looper.getMainLooper(),
                )
                anyRegistered = true
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                if (lm.allProviders.contains(LocationManager.FUSED_PROVIDER)) {
                    lm.requestLocationUpdates(
                        LocationManager.FUSED_PROVIDER,
                        250L,
                        0f,
                        fallbackListener,
                        Looper.getMainLooper(),
                    )
                    anyRegistered = true
                }
            }
        }

        // Low-rate Network provider fallback keeps parked/indoor vehicles positioned until GPS locks
        runCatching {
            if (lm.allProviders.contains(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    5_000L,
                    0f,
                    networkListener,
                    Looper.getMainLooper(),
                )
                anyRegistered = true
            }
        }

        started = anyRegistered
        return anyRegistered
    }

    fun stop() {
        if (!started) return
        started = false
        val lm = locationManager ?: return
        runCatching { lm.removeUpdates(gpsListener) }
        runCatching { lm.removeUpdates(fallbackListener) }
        runCatching { lm.removeUpdates(networkListener) }
    }

    private fun dispatch(loc: Location, overrideTimestampNanos: Long? = null) {
        val tsNanos = overrideTimestampNanos ?: if (loc.elapsedRealtimeNanos > 0L) {
            loc.elapsedRealtimeNanos
        } else {
            SystemClock.elapsedRealtimeNanos()
        }
        val extras = loc.extras
        val hasImu = extras != null && extras.getBoolean("racebox_imu", false)
        val gx = if (hasImu) extras!!.getFloat("racebox_gx", 0f).toDouble() else 0.0
        val gy = if (hasImu) extras!!.getFloat("racebox_gy", 0f).toDouble() else 0.0
        val gz = if (hasImu) extras!!.getFloat("racebox_gz", 0f).toDouble() else 0.0
        onFix(
            RawGpsFix(
                source = GpsSourceKind.SYSTEM_GPS,
                lat = loc.latitude,
                lon = loc.longitude,
                hasSpeed = loc.hasSpeed(),
                speedMps = loc.speed.toDouble(),
                hasBearing = loc.hasBearing(),
                bearingDeg = loc.bearing.toDouble(),
                hasAccuracy = loc.hasAccuracy(),
                accuracyM = loc.accuracy.toDouble(),
                altitudeM = if (loc.hasAltitude()) loc.altitude else 0.0,
                elapsedRealtimeNanos = tsNanos,
                fixValid = true,
                hasImu = hasImu && gx.isFinite() && gy.isFinite() && gz.isFinite(),
                accelXG = gx,
                accelYG = gy,
                accelZG = gz,
            ),
        )
    }

    companion object {
        private const val LAST_KNOWN_MAX_AGE_MS = 24L * 3_600_000L
    }
}

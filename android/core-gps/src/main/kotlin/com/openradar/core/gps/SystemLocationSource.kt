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

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (started) return true
        val lm = locationManager ?: return false
        var anyRegistered = false

        // Warm-seed from best last-known fix if recent (< 2 min)
        val bestLast = listOfNotNull(
            runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { lm.getLastKnownLocation(LocationManager.FUSED_PROVIDER) }.getOrNull()
            } else null,
        ).maxByOrNull { it.elapsedRealtimeNanos }
        if (bestLast != null) {
            val ageMs = (SystemClock.elapsedRealtimeNanos() - bestLast.elapsedRealtimeNanos) / 1_000_000L
            if (ageMs in 0L..120_000L) {
                dispatch(bestLast)
            }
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

        started = anyRegistered
        return anyRegistered
    }

    fun stop() {
        if (!started) return
        started = false
        val lm = locationManager ?: return
        runCatching { lm.removeUpdates(gpsListener) }
        runCatching { lm.removeUpdates(fallbackListener) }
    }

    private fun dispatch(loc: Location) {
        val tsNanos = if (loc.elapsedRealtimeNanos > 0L) {
            loc.elapsedRealtimeNanos
        } else {
            SystemClock.elapsedRealtimeNanos()
        }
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
            ),
        )
    }
}

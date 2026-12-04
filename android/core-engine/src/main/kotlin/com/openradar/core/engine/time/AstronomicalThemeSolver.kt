package com.openradar.core.engine.time

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-Kotlin astronomical solar elevation calculator (NOAA simplified formula).
 * Powers automatic Day / Night theme switching at civil twilight (-2 deg solar elevation)
 * using only GPS lat/lon + UTC epoch — zero network calls or external libraries.
 */
object AstronomicalThemeSolver {

    /** Returns solar elevation angle in degrees above horizon at ([latDeg], [lonDeg], [epochMs]). */
    fun solarElevationDeg(latDeg: Double, lonDeg: Double, epochMs: Long): Double {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = epochMs }
        val dayOfYear = cal.get(Calendar.DAY_OF_YEAR)
        val utcHours = cal.get(Calendar.HOUR_OF_DAY) +
            cal.get(Calendar.MINUTE) / 60.0 +
            cal.get(Calendar.SECOND) / 3600.0

        // Fractional year in radians
        val gamma = (2.0 * Math.PI / 365.0) * (dayOfYear - 1 + (utcHours - 12.0) / 24.0)

        // Equation of time (minutes)
        val eqTime = 229.18 * (
            0.000075 +
                0.001868 * cos(gamma) -
                0.032077 * sin(gamma) -
                0.014615 * cos(2.0 * gamma) -
                0.040849 * sin(2.0 * gamma)
            )

        // Solar declination (radians)
        val decl = 0.006918 -
            0.399912 * cos(gamma) +
            0.070257 * sin(gamma) -
            0.006758 * cos(2.0 * gamma) +
            0.000907 * sin(2.0 * gamma) -
            0.002697 * cos(3.0 * gamma) +
            0.00148 * sin(3.0 * gamma)

        val trueSolarTimeMinutes = ((utcHours * 60.0 + eqTime + 4.0 * lonDeg) % 1440.0 + 1440.0) % 1440.0
        val hourAngleDeg = (trueSolarTimeMinutes / 4.0) - 180.0
        val haRad = Math.toRadians(hourAngleDeg)
        val latRad = Math.toRadians(latDeg.coerceIn(-89.9, 89.9))

        val sinElev = (sin(latRad) * sin(decl) + cos(latRad) * cos(decl) * cos(haRad)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(asin(sinElev))
    }

    /** Returns true when sun is below civil twilight threshold (-2.0 deg), i.e., Night mode. */
    fun isNightAt(latDeg: Double, lonDeg: Double, epochMs: Long): Boolean =
        solarElevationDeg(latDeg, lonDeg, epochMs) < -2.0
}

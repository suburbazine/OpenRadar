package com.openradar.app.auto

import android.content.pm.ApplicationInfo
import androidx.car.app.CarAppService
import androidx.car.app.R as CarAppR
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator

/**
 * Android Auto Navigation CarAppService.
 *
 * Exposes OpenRadar's shared RadarEngineController directly on the vehicle's Android Auto display
 * using NavigationTemplate + SurfaceCallback hardware-accelerated tactical radar projection.
 */
class OpenRadarCarAppService : CarAppService() {

    override fun createHostValidator(): HostValidator {
        return if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(CarAppR.array.hosts_allowlist_sample)
                .build()
        }
    }

    override fun onCreateSession(): Session = OpenRadarCarSession()
}

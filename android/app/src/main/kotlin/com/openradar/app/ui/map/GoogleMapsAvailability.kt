package com.openradar.app.ui.map

import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.openradar.app.BuildConfig

data class GoogleMapsCapability(
    val apiKeyConfigured: Boolean,
    val playServicesReady: Boolean,
    val statusSummary: String,
) {
    val isReady: Boolean get() = apiKeyConfigured && playServicesReady
}

object GoogleMapsAvailability {

    fun check(context: Context): GoogleMapsCapability {
        val hasKey = BuildConfig.GOOGLE_MAPS_CONFIGURED && BuildConfig.GOOGLE_MAPS_API_KEY.isNotBlank()
        val gmsCode = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
        }.getOrDefault(ConnectionResult.SERVICE_MISSING)
        val gmsReady = gmsCode == ConnectionResult.SUCCESS

        val summary = when {
            !hasKey -> "API key missing — add MAPS_API_KEY in local.properties (or ~/.openradar/google-maps-api-key.txt) & rebuild"
            !gmsReady -> "Google Play Services unavailable on this device (code $gmsCode)"
            else -> "Google Maps SDK + Routes v2 + Live Traffic Ready"
        }
        return GoogleMapsCapability(
            apiKeyConfigured = hasKey,
            playServicesReady = gmsReady,
            statusSummary = summary,
        )
    }
}

package com.openradar.app.ui.map

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.openradar.app.BuildConfig
import java.security.MessageDigest
import java.util.Locale

data class GoogleMapsCapability(
    val apiKeyConfigured: Boolean,
    val playServicesReady: Boolean,
    val statusSummary: String,
    val signingCertSha1Hex: String? = null,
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
        val certSha1 = resolveSigningCertSha1Hex(context)

        val summary = when {
            !hasKey -> "Private build key not embedded (public keyless build — defaults cleanly to MapLibre)"
            !gmsReady -> "Google Play Services unavailable on this device (code $gmsCode)"
            else -> "Google Maps SDK + Routes v2 + Live Traffic Ready"
        }
        return GoogleMapsCapability(
            apiKeyConfigured = hasKey,
            playServicesReady = gmsReady,
            statusSummary = summary,
            signingCertSha1Hex = certSha1,
        )
    }

    @Suppress("DEPRECATION")
    fun resolveSigningCertSha1Hex(context: Context): String? = runCatching {
        val pm = context.packageManager
        val sigBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signingInfo = info.signingInfo
            val sig = if (signingInfo?.hasMultipleSigners() == true) {
                signingInfo.apkContentsSigners.firstOrNull()
            } else {
                signingInfo?.signingCertificateHistory?.firstOrNull()
            }
            sig?.toByteArray()
        } else {
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            info.signatures?.firstOrNull()?.toByteArray()
        }
        val bytes = sigBytes ?: return@runCatching null
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        digest.joinToString("") { String.format(Locale.US, "%02X", it) }
    }.getOrNull()
}

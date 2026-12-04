package com.openradar.app.automation

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.openradar.app.OpenRadarApp
import com.openradar.app.engine.RadarEngineService
import com.openradar.app.overlay.FloatingHudService

/**
 * Automates OpenRadar startup & Settings Pack (Profile) switching when a configured
 * vehicle head unit, RaceBox, or radar detector connects over Bluetooth.
 */
class BluetoothAutoStartReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        val devName = runCatching { device?.name }.getOrNull()?.trim() ?: return
        if (devName.isEmpty()) return

        val app = context.applicationContext as? OpenRadarApp ?: return
        val controller = app.engineController
        val settings = controller.settings.value

        // 1. Check Settings Pack (Profile) Bluetooth triggers
        val matchingProfile = settings.profiles.firstOrNull { p ->
            val trig = p.triggerBluetoothName?.trim()
            !trig.isNullOrEmpty() && devName.contains(trig, ignoreCase = true)
        }
        if (matchingProfile != null) {
            controller.applyProfile(matchingProfile.id)
        }

        // 2. Check Auto-Start trigger
        val autoTarget = settings.automation.autoStartBluetoothDeviceName.trim()
        val shouldStart = settings.automation.autoStartOnBluetooth &&
            (autoTarget.isEmpty() || devName.contains(autoTarget, ignoreCase = true))

        if (shouldStart || matchingProfile != null) {
            RadarEngineService.start(context)
            controller.startSensors()
            if (settings.automation.launchFloatingHudOnBackground) {
                FloatingHudService.start(context)
            }
        }
    }
}

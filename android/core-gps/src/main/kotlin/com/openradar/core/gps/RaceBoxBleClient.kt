package com.openradar.core.gps

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import com.openradar.core.engine.model.GpsSourceKind
import java.util.UUID

/**
 * Direct RaceBox Mini / Mini S BLE GATT client (Nordic UART Service).
 * Supports clean pause/resume when an external system bridge (such as StingerLauncher)
 * is already feeding high-rate fixes, preventing dual-client GATT contention.
 */
class RaceBoxBleClient(
    private val context: Context,
    private val onFix: (RawGpsFix) -> Unit,
    private val onLinkStateChanged: (connectedOrScanning: Boolean, deviceName: String?) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val parser = RaceBoxUbxParser()

    private var running = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var connectedDeviceName: String? = null

    private val nusServiceUuid = UUID.fromString(RaceBoxUbxParser.NUS_SERVICE_UUID)
    private val nusTxUuid = UUID.fromString(RaceBoxUbxParser.NUS_TX_CHAR_UUID)
    private val cccdUuid = UUID.fromString(RaceBoxUbxParser.CCCD_UUID)

    private val restartScanRunnable = Runnable {
        if (running && gatt == null) {
            startScanInternal()
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        parser.reset()
        startScanInternal()
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        running = false
        mainHandler.removeCallbacks(restartScanRunnable)
        stopScanInternal()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Throwable) {
        }
        gatt = null
        connectedDeviceName = null
        parser.reset()
        onLinkStateChanged(false, null)
    }

    @SuppressLint("MissingPermission")
    private fun startScanInternal() {
        if (!running || scanning || gatt != null) return
        val adapter = getBluetoothAdapter() ?: return
        if (!adapter.isEnabled) return
        val scanner = adapter.bluetoothLeScanner ?: return

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(nusServiceUuid))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanning = true
            onLinkStateChanged(true, null)
            scanner.startScan(listOf(filter), settings, scanCallback)
        } catch (_: Throwable) {
            scanning = false
            onLinkStateChanged(false, null)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        if (!scanning) return
        scanning = false
        try {
            getBluetoothAdapter()?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
        }
    }

    private fun getBluetoothAdapter(): BluetoothAdapter? {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!running || gatt != null) return
            val device = result.device ?: return
            val name = device.name ?: result.scanRecord?.deviceName ?: ""
            if (!name.startsWith("RaceBox", ignoreCase = true)) return

            stopScanInternal()
            connectedDeviceName = name
            onLinkStateChanged(true, name)
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            if (running) {
                mainHandler.postDelayed(restartScanRunnable, 4_000L)
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (!running) {
                try { g.close() } catch (_: Throwable) {}
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                parser.reset()
                g.requestMtu(247)
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                try { g.close() } catch (_: Throwable) {}
                if (gatt === g) gatt = null
                connectedDeviceName = null
                onLinkStateChanged(false, null)
                if (running) {
                    mainHandler.postDelayed(restartScanRunnable, 2_500L)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val service = g.getService(nusServiceUuid) ?: return
            val txChar = service.getCharacteristic(nusTxUuid) ?: return
            g.setCharacteristicNotification(txChar, true)
            val cccd = txChar.getDescriptor(cccdUuid) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid == nusTxUuid) {
                dispatchBytes(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && characteristic.uuid == nusTxUuid) {
                characteristic.value?.let { dispatchBytes(it) }
            }
        }
    }

    private fun dispatchBytes(bytes: ByteArray) {
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val fixes = parser.append(bytes)
        for (rb in fixes) {
            onFix(
                RawGpsFix(
                    source = GpsSourceKind.RACEBOX_BLE,
                    lat = rb.latDeg,
                    lon = rb.lonDeg,
                    hasSpeed = true,
                    speedMps = rb.speedMps,
                    hasBearing = true,
                    bearingDeg = rb.headingDeg,
                    hasAccuracy = true,
                    accuracyM = rb.horizontalAccuracyM,
                    altitudeM = rb.mslAltitudeM,
                    elapsedRealtimeNanos = nowNanos,
                    fixValid = rb.hasValidFix,
                    hasImu = rb.gForceX.isFinite() && rb.gForceY.isFinite() && rb.gForceZ.isFinite(),
                    accelXG = rb.gForceX,
                    accelYG = rb.gForceY,
                    accelZG = rb.gForceZ,
                ),
            )
        }
    }
}

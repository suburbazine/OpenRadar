package com.openradar.core.radar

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
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.openradar.core.engine.model.GeoPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.ArrayDeque

/**
 * Direct BLE ESP GATT driver for Valentine One Gen 2 (V1G2) radar detectors.
 */
class ValentineV1G2BleDriver(
    private val context: Context,
    private val lockoutStore: GpsLockoutStore,
    private val currentPositionProvider: () -> GeoPoint?,
    private val darkModeOnConnectProvider: () -> Boolean = { false },
) : RadarDetectorDriver {

    override val driverId: String = "valentine_v1g2_ble"
    override val displayName: String = "Valentine V1G2 BLE"

    private val _status = MutableStateFlow(
        DetectorStatus(
            driverId = driverId,
            displayName = displayName,
            connectionState = DetectorConnectionState.DISCONNECTED,
        ),
    )
    override val status: StateFlow<DetectorStatus> = _status.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gattOpQueue = ArrayDeque<() -> Unit>()
    private val pendingTable = LinkedHashMap<Int, RadarBogey>()
    private var gattOpInFlight = false
    private var running = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null

    private val reconnectRunnable = Runnable {
        if (running && gatt == null) connectOrScan()
    }

    @SuppressLint("MissingPermission")
    override fun start() {
        if (running) return
        running = true
        connectOrScan()
    }

    @SuppressLint("MissingPermission")
    override fun stop() {
        running = false
        mainHandler.removeCallbacks(reconnectRunnable)
        stopScan()
        gattOpQueue.clear()
        pendingTable.clear()
        gattOpInFlight = false
        runCatching {
            gatt?.disconnect()
            gatt?.close()
        }
        gatt = null
        _status.value = DetectorStatus(
            driverId = driverId,
            displayName = displayName,
            connectionState = DetectorConnectionState.DISCONNECTED,
        )
    }

    override fun requestMute(mute: Boolean) {
        sendEsp(ValentineV1G2Protocol.cmdMute(mute))
    }

    override fun setDarkMode(dark: Boolean) {
        sendEsp(ValentineV1G2Protocol.cmdDarkMode(dark))
    }

    @SuppressLint("MissingPermission")
    private fun sendEsp(payload: ByteArray) {
        val g = gatt ?: return
        val svc = g.getService(ValentineV1G2Uuids.ESP_SERVICE) ?: return
        val outChar = svc.getCharacteristic(ValentineV1G2Uuids.CHAR_CLIENT_OUT) ?: return
        enqueueGattOp {
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(outChar, payload, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                outChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                outChar.value = payload
                @Suppress("DEPRECATION")
                g.writeCharacteristic(outChar)
            }
            if (!ok) advanceQueue()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectOrScan() {
        if (!running || gatt != null) return
        val adapter = getBluetoothAdapter() ?: return
        if (!adapter.isEnabled) return

        val bonded = runCatching {
            adapter.bondedDevices?.firstOrNull { isV1DeviceName(it.name) }
        }.getOrNull()
        if (bonded != null) {
            connectDevice(bonded)
            return
        }

        val scanner = adapter.bluetoothLeScanner ?: return
        if (scanning) return
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanning = true
            _status.update { it.copy(connectionState = DetectorConnectionState.SCANNING) }
            scanner.startScan(null, settings, scanCallback)
        } catch (_: Throwable) {
            scanning = false
            _status.update { it.copy(connectionState = DetectorConnectionState.DISCONNECTED) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        scanning = false
        runCatching { getBluetoothAdapter()?.bluetoothLeScanner?.stopScan(scanCallback) }
    }

    @SuppressLint("MissingPermission")
    private fun connectDevice(device: BluetoothDevice) {
        stopScan()
        _status.update {
            it.copy(
                modelName = device.name ?: "V1 Gen 2",
                displayName = "Valentine ${device.name ?: "V1G2"}",
                connectionState = DetectorConnectionState.CONNECTING,
            )
        }
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun getBluetoothAdapter(): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun isV1DeviceName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val u = name.uppercase()
        return u.contains("V1CONNECTION") || u.contains("V1G2") || u.contains("VALENTINE")
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!running || gatt != null) return
            val dev = result.device ?: return
            val name = dev.name ?: result.scanRecord?.deviceName
            if (isV1DeviceName(name)) connectDevice(dev)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            if (running) mainHandler.postDelayed(reconnectRunnable, 4_000L)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            if (!running) {
                runCatching { g.close() }
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && statusCode == BluetoothGatt.GATT_SUCCESS) {
                gattOpQueue.clear()
                gattOpInFlight = false
                if (!g.requestMtu(128)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || statusCode != BluetoothGatt.GATT_SUCCESS) {
                runCatching { g.close() }
                if (gatt === g) gatt = null
                gattOpQueue.clear()
                pendingTable.clear()
                gattOpInFlight = false
                _status.update {
                    it.copy(connectionState = DetectorConnectionState.DISCONNECTED, activeBogeys = emptyList())
                }
                if (running) mainHandler.postDelayed(reconnectRunnable, 3_000L)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            g.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val svc = g.getService(ValentineV1G2Uuids.ESP_SERVICE) ?: return
            _status.update { it.copy(connectionState = DetectorConnectionState.CONNECTED) }

            svc.getCharacteristic(ValentineV1G2Uuids.CHAR_CLIENT_IN)?.let { inChar ->
                enableNotifyQueued(g, inChar)
            }
            // Start streaming alert tables, request battery voltage, and optionally engage V1 Dark Mode
            sendEsp(ValentineV1G2Protocol.cmdStartAlertData())
            sendEsp(ValentineV1G2Protocol.cmdBatteryVoltage())
            if (darkModeOnConnectProvider()) {
                sendEsp(ValentineV1G2Protocol.cmdDarkMode(true))
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            advanceQueue()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            advanceQueue()
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleEspBytes(value)
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                characteristic.value?.let { handleEspBytes(it) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifyQueued(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        enqueueGattOp {
            g.setCharacteristicNotification(ch, true)
            val cccd = ch.getDescriptor(ValentineV1G2Uuids.CCCD)
            if (cccd == null) {
                advanceQueue()
                return@enqueueGattOp
            }
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (!ok) advanceQueue()
        }
    }

    private fun handleEspBytes(raw: ByteArray) {
        val pkt = ValentineV1G2Protocol.decodePacket(raw) ?: return
        when (pkt.packetId) {
            ValentineV1G2Protocol.RESP_ALERT_DATA -> {
                if (pkt.payload.isNotEmpty() && (pkt.payload[0].toInt() and 0x0F) == 0) {
                    pendingTable.clear()
                    _status.update { it.copy(activeBogeys = emptyList(), detectorMuted = false) }
                    return
                }
                val row = ValentineV1G2Protocol.decodeAlertData(pkt.payload) ?: return
                if (row.index <= 1) pendingTable.clear()
                val pos = currentPositionProvider()
                val evaluated = if (pos != null) lockoutStore.evaluateAndLearn(row.bogey, pos) else row.bogey
                pendingTable[row.index] = evaluated
                if (row.index >= row.totalCount) {
                    val list = pendingTable.values.toList()
                    _status.update {
                        it.copy(
                            activeBogeys = list,
                            detectorMuted = list.isNotEmpty() && list.all { b -> b.muted },
                        )
                    }
                }
            }
            ValentineV1G2Protocol.RESP_BATTERY_VOLTAGE -> {
                val v = ValentineV1G2Protocol.decodeBatteryVoltage(pkt.payload) ?: return
                _status.update { it.copy(voltageVolts = v) }
            }
        }
    }

    @Synchronized
    private fun enqueueGattOp(op: () -> Unit) {
        gattOpQueue.addLast(op)
        if (!gattOpInFlight) advanceQueue()
    }

    @Synchronized
    private fun advanceQueue() {
        val next = gattOpQueue.pollFirst()
        if (next == null) {
            gattOpInFlight = false
            return
        }
        gattOpInFlight = true
        mainHandler.post(next)
    }
}

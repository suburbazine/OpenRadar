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
 * Direct BLE GATT driver for Uniden R8 / R8w / R4 / R4w / R9 radar detectors.
 *
 * Uses a strict sequential GATT operation queue (MTU 247 -> Device Info reads ->
 * Alerts CCCD notify -> Telemetry CCCD notify) so Android BLE never drops overlapping callbacks.
 */
class UnidenBleDriver(
    private val context: Context,
    private val lockoutStore: GpsLockoutStore,
    private val currentPositionProvider: () -> GeoPoint?,
) : RadarDetectorDriver {

    override val driverId: String = "uniden_ble"
    override val displayName: String = "Uniden R8/R4/R9 BLE"

    private val _status = MutableStateFlow(
        DetectorStatus(
            driverId = driverId,
            displayName = displayName,
            connectionState = DetectorConnectionState.DISCONNECTED,
        ),
    )
    override val status: StateFlow<DetectorStatus> = _status.asStateFlow()

    private val _hardwareSettings = MutableStateFlow(UnidenHardwareSettingsState())
    override val hardwareSettings: StateFlow<UnidenHardwareSettingsState> = _hardwareSettings.asStateFlow()

    @Volatile private var softwareRevTag: String = ""
    private val pendingSettingsReadback = Runnable { refreshHardwareSettings() }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gattOpQueue = ArrayDeque<() -> Unit>()
    private var gattOpInFlight = false

    private var running = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null

    private val reconnectRunnable = Runnable {
        if (running && gatt == null) {
            connectOrScan()
        }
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
        mainHandler.removeCallbacks(pendingSettingsReadback)
        stopScan()
        gattOpQueue.clear()
        gattOpInFlight = false
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Throwable) {
        }
        gatt = null
        softwareRevTag = ""
        _hardwareSettings.value = UnidenHardwareSettingsState()
        _status.value = DetectorStatus(
            driverId = driverId,
            displayName = displayName,
            connectionState = DetectorConnectionState.DISCONNECTED,
        )
    }

    override fun requestMute(mute: Boolean) {
        sendAsciiCommand(UnidenProtocolParser.cmdMute(mute))
    }

    override fun requestMuteMemory(add: Boolean) {
        sendAsciiCommand(UnidenProtocolParser.cmdMuteMemory(add))
    }

    override fun requestUserMark(add: Boolean) {
        sendAsciiCommand(UnidenProtocolParser.cmdUserMark(add))
    }

    override fun setDarkMode(dark: Boolean) {
        // W=102 (Dim): 1 = Dark, 5 = Auto (or 4 = Bright)
        writeHardwareSetting(UnidenSettingIdx.DIM_LEVEL, if (dark) 1 else 5)
    }

    @SuppressLint("MissingPermission")
    override fun refreshHardwareSettings() {
        val g = gatt ?: return
        val dataSvc = g.getService(UnidenGattUuids.DATA_SERVICE) ?: return
        val settingsCh = dataSvc.getCharacteristic(UnidenGattUuids.CHAR_SETTINGS_1) ?: return
        enqueueGattOp {
            if (!g.readCharacteristic(settingsCh)) advanceQueue()
        }
    }

    override fun writeHardwareSetting(writeIndex: Int, value: Int): Boolean {
        val g = gatt ?: return false
        val cmdService = g.getService(UnidenGattUuids.COMMAND_SERVICE) ?: return false
        if (cmdService.getCharacteristic(UnidenGattUuids.CHAR_CMD_WRITE) == null) return false

        // Optimistically update local snapshot for instant UI feedback (skip danger one-shot actions)
        val def = UnidenSettingsSchema.BY_WRITE_INDEX[writeIndex]
        if (def?.kind != UnidenSettingKind.ACTION_DANGER) {
            _hardwareSettings.update { st ->
                if (!st.loaded) st
                else st.copy(
                    valuesByWriteIndex = st.valuesByWriteIndex + (writeIndex to value),
                    lastUpdatedEpochMs = System.currentTimeMillis(),
                )
            }
        }
        sendAsciiCommand(UnidenSettingsCodec.encodeWriteCommand(writeIndex, value))
        // Schedule read-back verification in case detector FW doesn't push Settings 1 notify
        mainHandler.removeCallbacks(pendingSettingsReadback)
        mainHandler.postDelayed(pendingSettingsReadback, 450L)
        return true
    }

    override fun writeHardwareSettingsBatch(updates: List<Pair<Int, Int>>): Boolean {
        if (updates.isEmpty()) return false
        val g = gatt ?: return false
        val cmdService = g.getService(UnidenGattUuids.COMMAND_SERVICE) ?: return false
        if (cmdService.getCharacteristic(UnidenGattUuids.CHAR_CMD_WRITE) == null) return false

        updates.forEachIndexed { idx, (wIdx, value) ->
            val def = UnidenSettingsSchema.BY_WRITE_INDEX[wIdx]
            if (def?.kind != UnidenSettingKind.ACTION_DANGER) {
                _hardwareSettings.update { st ->
                    if (!st.loaded) st
                    else st.copy(
                        valuesByWriteIndex = st.valuesByWriteIndex + (wIdx to value),
                        lastUpdatedEpochMs = System.currentTimeMillis(),
                    )
                }
            }
            val delayMs = idx * 85L
            if (delayMs == 0L) {
                sendAsciiCommand(UnidenSettingsCodec.encodeWriteCommand(wIdx, value))
            } else {
                mainHandler.postDelayed(
                    { sendAsciiCommand(UnidenSettingsCodec.encodeWriteCommand(wIdx, value)) },
                    delayMs,
                )
            }
        }
        mainHandler.removeCallbacks(pendingSettingsReadback)
        mainHandler.postDelayed(pendingSettingsReadback, updates.size * 85L + 450L)
        return true
    }

    @SuppressLint("MissingPermission")
    private fun sendAsciiCommand(payload: ByteArray) {
        val g = gatt ?: return
        val cmdService = g.getService(UnidenGattUuids.COMMAND_SERVICE) ?: return
        val cmdChar = cmdService.getCharacteristic(UnidenGattUuids.CHAR_CMD_WRITE) ?: return
        enqueueGattOp {
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(cmdChar, payload, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cmdChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                cmdChar.value = payload
                @Suppress("DEPRECATION")
                g.writeCharacteristic(cmdChar)
            }
            if (!ok) advanceQueue()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectOrScan() {
        if (!running || gatt != null) return
        val adapter = getBluetoothAdapter() ?: return
        if (!adapter.isEnabled) return

        // Prefer already-bonded Uniden detectors first (R8/R8w only advertises when unpaired or disconnected)
        val bondedUniden = runCatching {
            adapter.bondedDevices?.firstOrNull { isUnidenDeviceName(it.name) }
        }.getOrNull()

        if (bondedUniden != null) {
            connectDevice(bondedUniden)
            return
        }

        val scanner = adapter.bluetoothLeScanner ?: return
        if (scanning) return
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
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
                modelName = device.name ?: "Uniden RD",
                connectionState = DetectorConnectionState.CONNECTING,
            )
        }
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun getBluetoothAdapter(): BluetoothAdapter? {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter
    }

    private fun isUnidenDeviceName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val u = name.uppercase()
        return u.contains("UNIDEN") || u.startsWith("R8") || u.startsWith("R4") || u.startsWith("R9")
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!running || gatt != null) return
            val dev = result.device ?: return
            val name = dev.name ?: result.scanRecord?.deviceName
            if (isUnidenDeviceName(name)) {
                connectDevice(dev)
            }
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
                // Request 512-byte MTU (matching R/Tach 0x200) so full ~240-byte Settings 1 and alert packets arrive intact
                if (!g.requestMtu(512)) {
                    g.discoverServices()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || statusCode != BluetoothGatt.GATT_SUCCESS) {
                runCatching { g.close() }
                if (gatt === g) gatt = null
                mainHandler.removeCallbacks(pendingSettingsReadback)
                gattOpQueue.clear()
                gattOpInFlight = false
                _hardwareSettings.value = UnidenHardwareSettingsState()
                _status.update {
                    it.copy(
                        connectionState = DetectorConnectionState.DISCONNECTED,
                        activeBogeys = emptyList(),
                    )
                }
                if (running) {
                    mainHandler.postDelayed(reconnectRunnable, 3_000L)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            g.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val dataSvc = g.getService(UnidenGattUuids.DATA_SERVICE) ?: return

            _status.update { it.copy(connectionState = DetectorConnectionState.CONNECTED) }

            // 1. Read Device Info strings (Model, Firmware, Software Rev)
            g.getService(UnidenGattUuids.DEVICE_INFO_SERVICE)?.let { dis ->
                dis.getCharacteristic(UnidenGattUuids.CHAR_MODEL_NUMBER)?.let { ch ->
                    enqueueGattOp { if (!g.readCharacteristic(ch)) advanceQueue() }
                }
                dis.getCharacteristic(UnidenGattUuids.CHAR_FIRMWARE_REV)?.let { ch ->
                    enqueueGattOp { if (!g.readCharacteristic(ch)) advanceQueue() }
                }
                dis.getCharacteristic(UnidenGattUuids.CHAR_SOFTWARE_REV)?.let { ch ->
                    enqueueGattOp { if (!g.readCharacteristic(ch)) advanceQueue() }
                }
            }

            // 2. Subscribe to Alerts, Telemetry, Settings 1 & Command Response sequentially
            dataSvc.getCharacteristic(UnidenGattUuids.CHAR_ALERTS)?.let { enableNotifyQueued(g, it) }
            dataSvc.getCharacteristic(UnidenGattUuids.CHAR_TELEMETRY)?.let { enableNotifyQueued(g, it) }
            dataSvc.getCharacteristic(UnidenGattUuids.CHAR_SETTINGS_1)?.let { settingsCh ->
                enableNotifyQueued(g, settingsCh)
                enqueueGattOp { if (!g.readCharacteristic(settingsCh)) advanceQueue() }
            }
            g.getService(UnidenGattUuids.COMMAND_SERVICE)
                ?.getCharacteristic(UnidenGattUuids.CHAR_CMD_RESPONSE)
                ?.let { enableNotifyQueued(g, it) }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleReadValue(characteristic, value)
            }
            advanceQueue()
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && status == BluetoothGatt.GATT_SUCCESS) {
                characteristic.value?.let { handleReadValue(characteristic, it) }
            }
            advanceQueue()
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
            handleNotifyValue(characteristic, value)
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                characteristic.value?.let { handleNotifyValue(characteristic, it) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifyQueued(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        enqueueGattOp {
            g.setCharacteristicNotification(ch, true)
            val cccd = ch.getDescriptor(UnidenGattUuids.CCCD)
            if (cccd == null) {
                advanceQueue()
                return@enqueueGattOp
            }
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (!ok) advanceQueue()
        }
    }

    private fun handleReadValue(ch: BluetoothGattCharacteristic, value: ByteArray) {
        when (ch.uuid) {
            UnidenGattUuids.CHAR_MODEL_NUMBER -> {
                val str = value.toString(Charsets.UTF_8).trim().trim('\u0000')
                if (str.isNotEmpty()) {
                    _status.update { it.copy(modelName = str, displayName = "Uniden $str") }
                    _hardwareSettings.update { it.copy(modelTag = str) }
                }
            }
            UnidenGattUuids.CHAR_FIRMWARE_REV -> {
                val str = value.toString(Charsets.UTF_8).trim().trim('\u0000')
                if (str.isNotEmpty()) {
                    _status.update { it.copy(firmwareVersion = str) }
                    _hardwareSettings.update { it.copy(firmwareTag = str) }
                }
            }
            UnidenGattUuids.CHAR_SOFTWARE_REV -> {
                val str = value.toString(Charsets.UTF_8).trim().trim('\u0000')
                if (str.isNotEmpty()) {
                    softwareRevTag = str
                    _hardwareSettings.update { it.copy(softwareTag = str) }
                }
            }
            UnidenGattUuids.CHAR_SETTINGS_1 -> {
                handleSettingsBlob(value)
            }
            UnidenGattUuids.CHAR_CMD_RESPONSE -> {
                val ack = value.toString(Charsets.UTF_8).trim().trim('\u0000')
                if (ack.isNotEmpty()) {
                    _hardwareSettings.update { it.copy(lastCommandAck = ack) }
                }
            }
        }
    }

    private fun handleSettingsBlob(value: ByteArray) {
        if (value.isEmpty()) return
        val st = _status.value
        val prevAck = _hardwareSettings.value.lastCommandAck
        val decoded = UnidenSettingsCodec.decodeSettingsBlob(
            blob = value,
            modelTag = st.modelName.orEmpty(),
            firmwareTag = st.firmwareVersion.orEmpty(),
            softwareTag = softwareRevTag,
        ).copy(lastCommandAck = prevAck)
        _hardwareSettings.value = decoded
        android.util.Log.i(
            "UnidenBleDriver",
            "Settings 1 decoded: bytes=${value.size} available=${decoded.valuesByWriteIndex.size} " +
                "model=${decoded.modelTag} sw=${decoded.softwareTag} tsf=${decoded.valueOf(UnidenSettingIdx.TSF)} " +
                "autoMute=${decoded.valueOf(UnidenSettingIdx.AUTO_MUTE)} " +
                "autoMuteLv=${decoded.valueOf(UnidenSettingIdx.AUTO_MUTE_ALERT_LEVEL)} " +
                "autoMuteVol=${decoded.valueOf(UnidenSettingIdx.AUTO_MUTE_VOL)} " +
                "vol=${decoded.valueOf(UnidenSettingIdx.MASTER_VOLUME)}",
        )
    }

    private fun handleNotifyValue(ch: BluetoothGattCharacteristic, value: ByteArray) {
        when (ch.uuid) {
            UnidenGattUuids.CHAR_ALERTS -> {
                val text = value.toString(Charsets.UTF_8)
                val pos = currentPositionProvider()
                val rawBogeys = UnidenProtocolParser.parseAlerts(text)
                val evaluated = if (pos != null) {
                    rawBogeys.map { lockoutStore.evaluateAndLearn(it, pos) }
                } else {
                    rawBogeys
                }
                val anyMuted = evaluated.isNotEmpty() && evaluated.all { it.muted }
                _status.update { it.copy(activeBogeys = evaluated, detectorMuted = anyMuted) }
            }
            UnidenGattUuids.CHAR_TELEMETRY -> {
                val text = value.toString(Charsets.UTF_8)
                val tel = UnidenProtocolParser.parseTelemetry(text) ?: return
                _status.update { it.copy(voltageVolts = tel.voltageVolts ?: it.voltageVolts) }
            }
            UnidenGattUuids.CHAR_SETTINGS_1 -> {
                mainHandler.removeCallbacks(pendingSettingsReadback)
                handleSettingsBlob(value)
            }
            UnidenGattUuids.CHAR_CMD_RESPONSE -> {
                val ack = value.toString(Charsets.UTF_8).trim().trim('\u0000')
                if (ack.isNotEmpty()) {
                    _hardwareSettings.update { it.copy(lastCommandAck = ack) }
                    android.util.Log.d("UnidenBleDriver", "CMD_RESPONSE: $ack")
                }
            }
        }
    }

    @Synchronized
    private fun enqueueGattOp(op: () -> Unit) {
        gattOpQueue.addLast(op)
        if (!gattOpInFlight) {
            advanceQueue()
        }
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

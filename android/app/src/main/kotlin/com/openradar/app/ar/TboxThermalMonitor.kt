package com.openradar.app.ar

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.openradar.core.engine.ar.TboxThermalGovernor
import com.openradar.core.engine.ar.TboxThermalState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale

/**
 * Hardware thermal sensor reader for Android ThermalHAL 2.0 (`PowerManager.currentThermalStatus`)
 * + Qualcomm sysfs thermal zones (`npu-usr`, `cpuss-0-usr`, `cpuss-1-usr`, `gpuss-0-usr`, `sdm-skin-therm-usr`).
 */
class TboxThermalMonitor(
    context: Context,
) {
    private val powerManager = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val governor = TboxThermalGovernor()

    private val _state = MutableStateFlow(TboxThermalState())
    val state: StateFlow<TboxThermalState> = _state.asStateFlow()

    private var zonesScanned = false
    private val socZoneFiles = mutableListOf<File>()
    private val npuZoneFiles = mutableListOf<File>()
    private val skinZoneFiles = mutableListOf<File>()
    private var lastLoggedTier = _state.value.tier
    private var lastLogMs = 0L

    fun sample(governorEnabled: Boolean = true, nowMs: Long = System.currentTimeMillis()): TboxThermalState {
        ensureZonesScanned()
        val socC = readPeakTempC(socZoneFiles)
        val npuC = readPeakTempC(npuZoneFiles)
        val skinC = readPeakTempC(skinZoneFiles)
        val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { powerManager?.currentThermalStatus ?: 0 }.getOrDefault(0)
        } else {
            0
        }

        val next = governor.update(
            socTempC = socC,
            npuTempC = npuC,
            skinTempC = skinC,
            androidThermalStatus = status,
            governorEnabled = governorEnabled,
            nowMs = nowMs,
        )
        _state.value = next

        if (next.tier != lastLoggedTier || (nowMs - lastLogMs) >= 60_000L) {
            lastLoggedTier = next.tier
            lastLogMs = nowMs
            Log.i(
                TAG,
                "Thermal tier=${next.tier.name} soc=${fmtTemp(next.socTempC)} npu=${fmtTemp(next.npuTempC)} " +
                    "skin=${fmtTemp(next.skinTempC)} halStatus=${next.androidThermalStatus} " +
                    "targetVision=${next.targetVisionIntervalMs}ms ocr=${next.targetOcrIntervalMs}ms maxEnt=${next.maxTrackedEntities}",
            )
        }
        return next
    }

    @Synchronized
    private fun ensureZonesScanned() {
        if (zonesScanned) return
        zonesScanned = true
        val root = File("/sys/class/thermal")
        val zones = runCatching { root.listFiles { f -> f.name.startsWith("thermal_zone") } }.getOrNull() ?: return
        for (z in zones) {
            val typeStr = runCatching { File(z, "type").readText().trim().lowercase(Locale.US) }.getOrNull() ?: continue
            val tempFile = File(z, "temp")
            if (!tempFile.canRead()) continue
            when {
                typeStr.contains("npu") || typeStr.contains("q6-hvx") -> npuZoneFiles.add(tempFile)
                typeStr.startsWith("cpuss") || typeStr.startsWith("cpu-1-") || typeStr.startsWith("gpuss") || typeStr.contains("soc") -> socZoneFiles.add(tempFile)
                typeStr.contains("skin-therm") || typeStr.contains("quiet-therm") || typeStr == "xo-therm-usr" -> skinZoneFiles.add(tempFile)
            }
        }
        Log.i(TAG, "Discovered thermal zones: soc=${socZoneFiles.size} npu=${npuZoneFiles.size} skin=${skinZoneFiles.size}")
    }

    private fun readPeakTempC(files: List<File>): Float {
        var peak = Float.NaN
        for (f in files) {
            val raw = runCatching { f.readText() }.getOrNull() ?: continue
            val c = TboxThermalGovernor.parseRawSysfsTempC(raw)
            if (c.isFinite() && (peak.isNaN() || c > peak)) {
                peak = c
            }
        }
        return peak
    }

    private fun fmtTemp(c: Float): String =
        if (c.isFinite()) String.format(Locale.US, "%.1fC", c) else "N/A"

    companion object {
        private const val TAG = "TboxThermalMonitor"
    }
}

package com.openradar.core.data.storage

import android.content.Context
import android.util.Log
import com.openradar.core.engine.threat.LearnedPothole
import com.openradar.core.engine.threat.LearnedPotholeDatabase
import com.openradar.core.engine.threat.PotholeMemoryCodec
import java.io.File

/**
 * Permanent atomic JSON store for IMU-learned potholes (both `ACTIVE` and `REPAIRED` entries
 * are preserved across reboots & app updates so patched potholes can be instantly relearned if
 * they break open again).
 */
class LearnedPotholeStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, FILE_NAME)
    private val tmpFile = File(context.applicationContext.filesDir, "$FILE_NAME.tmp")
    private val ioLock = Any()

    fun load(): List<LearnedPothole> = synchronized(ioLock) {
        if (!file.exists()) return emptyList()
        return runCatching {
            val raw = file.readText(Charsets.UTF_8)
            PotholeMemoryCodec.parse(raw).getOrNull()?.potholes.orEmpty()
        }.onFailure { err ->
            Log.w(TAG, "Failed to read learned potholes: ${err.message}")
        }.getOrDefault(emptyList())
    }

    fun save(database: LearnedPotholeDatabase): Boolean = synchronized(ioLock) {
        return runCatching {
            val encoded = PotholeMemoryCodec.encode(database)
            file.parentFile?.mkdirs()
            tmpFile.writeText(encoded, Charsets.UTF_8)
            if (file.exists() && !tmpFile.renameTo(file)) {
                file.writeText(encoded, Charsets.UTF_8)
                tmpFile.delete()
            } else if (!file.exists()) {
                tmpFile.renameTo(file)
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "Failed to persist learned potholes: ${err.message}")
        }.getOrDefault(false)
    }

    fun clear() = synchronized(ioLock) {
        runCatching { file.delete() }
        runCatching { tmpFile.delete() }
    }

    companion object {
        private const val TAG = "LearnedPotholeStore"
        private const val FILE_NAME = "learned_potholes.json"
    }
}

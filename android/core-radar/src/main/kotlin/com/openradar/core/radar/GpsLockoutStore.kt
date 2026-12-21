package com.openradar.core.radar

import com.openradar.core.engine.model.GeoPoint
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import kotlin.math.abs

@Serializable
enum class LockoutCategory {
    STATIONARY,
    TRAFFIC_SENSOR,
    MANUAL,
}

@Serializable
data class LockoutEntry(
    val id: String,
    val lat: Double,
    val lon: Double,
    val band: RadarBand,
    val frequencyMhz: Double,
    val radiusMeters: Double = 250.0,
    val hitCount: Int = 1,
    val manual: Boolean = false,
    val autoLocked: Boolean = false,
    val lastSeenEpochMs: Long = 0L,
    val category: LockoutCategory = LockoutCategory.STATIONARY,
    val label: String = "",
) {
    val isLockedActive: Boolean get() = manual || autoLocked
    fun center(): GeoPoint = GeoPoint(lat, lon)
}

/**
 * GPS Auto-Lockout Engine with atomic JSON file persistence.
 *
 * - Safety-first: NEVER auto-locks Ka band or Laser (real enforcement threats).
 * - Auto-learns repeating stationary false alerts (X, K, MRCD, MRCT) across >= [autoLockThreshold]
 *   distinct passes separated by >= [minPassSeparationMs].
 * - Supports instant manual lockout / unlock at the driver's current GPS position.
 */
class GpsLockoutStore(
    private val storageFile: File? = null,
    defaultRadiusMeters: Double = 250.0,
    private val frequencyToleranceMhz: Double = 18.0,
    autoLockThreshold: Int = 3,
    private val minPassSeparationMs: Long = 60_000L,
) {
    @Volatile var defaultRadiusMeters: Double = defaultRadiusMeters
    @Volatile var autoLockThreshold: Int = autoLockThreshold
    @Volatile var autoLockEnabled: Boolean = true

    @Synchronized
    fun updateConfig(radiusMeters: Double, passes: Int, enabled: Boolean) {
        defaultRadiusMeters = radiusMeters.coerceIn(50.0, 1_000.0)
        autoLockThreshold = passes.coerceIn(1, 10)
        autoLockEnabled = enabled
    }
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val entries = mutableListOf<LockoutEntry>()

    init {
        loadFromDisk()
    }

    @Synchronized
    fun allEntries(): List<LockoutEntry> = entries.toList()

    @Synchronized
    fun activeLockouts(): List<LockoutEntry> = entries.filter { it.isLockedActive }

    /**
     * Evaluates a live [bogey] at [driverPos], records learning hits for auto-lockable bands,
     * and returns the bogey annotated with `lockedOut = true` if inside an active lockout zone.
     */
    @Synchronized
    fun evaluateAndLearn(
        bogey: RadarBogey,
        driverPos: GeoPoint,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): RadarBogey {
        if (!driverPos.isValid()) return bogey
        if (!autoLockEnabled) return bogey
        if (!isAutoLockableBand(bogey.band)) return bogey
        val freq = bogey.frequencyMhz ?: return bogey

        val matchIdx = findMatchingIndex(driverPos, bogey.band, freq)
        if (matchIdx >= 0) {
            val existing = entries[matchIdx]
            var updated = existing
            if (nowEpochMs - existing.lastSeenEpochMs >= minPassSeparationMs) {
                val nextHits = existing.hitCount + 1
                // Blend center gently toward observed position
                val blendedLat = (existing.lat * existing.hitCount + driverPos.lat) / nextHits
                val blendedLon = (existing.lon * existing.hitCount + driverPos.lon) / nextHits
                updated = existing.copy(
                    lat = blendedLat,
                    lon = blendedLon,
                    hitCount = nextHits,
                    autoLocked = existing.autoLocked || nextHits >= autoLockThreshold,
                    lastSeenEpochMs = nowEpochMs,
                )
                entries[matchIdx] = updated
                saveToDisk()
            }
            return if (updated.isLockedActive) {
                val reason = if (updated.category == LockoutCategory.TRAFFIC_SENSOR) {
                    MuteReason.TRAFFIC_SENSOR_LOCKOUT
                } else {
                    MuteReason.GPS_LOCKOUT
                }
                val detail = updated.label.ifBlank {
                    if (updated.category == LockoutCategory.TRAFFIC_SENSOR) "Traffic Signal K" else "GPS Lockout"
                }
                bogey.copy(lockedOut = true, muteReason = reason, muteDetail = detail)
            } else {
                bogey
            }
        }

        // First sighting at this spot: seed learning candidate (not locked yet)
        entries.add(
            LockoutEntry(
                id = UUID.randomUUID().toString(),
                lat = driverPos.lat,
                lon = driverPos.lon,
                band = bogey.band,
                frequencyMhz = freq,
                radiusMeters = defaultRadiusMeters,
                hitCount = 1,
                manual = false,
                autoLocked = false,
                lastSeenEpochMs = nowEpochMs,
            ),
        )
        saveToDisk()
        return bogey
    }

    /**
     * Permanently records and optionally 1-pass fast-locks a confirmed K-band Traffic Signal Sensor
     * (Wavetronix / SmartSensor / radar-actuated intersection) so future passes stay silent.
     * Strictly refuses Ka, Ka POP, and Laser.
     */
    @Synchronized
    fun learnTrafficSignalSensor(
        band: RadarBand,
        frequencyMhz: Double,
        driverPos: GeoPoint,
        label: String = "Traffic Signal Sensor",
        fastLearn: Boolean = true,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): LockoutEntry? {
        if (!driverPos.isValid()) return null
        if (band != RadarBand.K && band != RadarBand.X) return null
        val sensorRadius = defaultRadiusMeters.coerceAtLeast(220.0)
        val matchIdx = findMatchingIndex(driverPos, band, frequencyMhz)
        val entry = if (matchIdx >= 0) {
            val existing = entries[matchIdx]
            val nextHits = if (nowEpochMs - existing.lastSeenEpochMs >= minPassSeparationMs) {
                existing.hitCount + 1
            } else {
                existing.hitCount
            }
            val shouldLock = fastLearn || existing.autoLocked || nextHits >= autoLockThreshold
            existing.copy(
                radiusMeters = maxOf(existing.radiusMeters, sensorRadius),
                hitCount = if (fastLearn) maxOf(nextHits, autoLockThreshold) else nextHits,
                autoLocked = shouldLock,
                lastSeenEpochMs = nowEpochMs,
                category = LockoutCategory.TRAFFIC_SENSOR,
                label = label.ifBlank { existing.label.ifBlank { "Traffic Signal Sensor" } },
            ).also { entries[matchIdx] = it }
        } else {
            LockoutEntry(
                id = UUID.randomUUID().toString(),
                lat = driverPos.lat,
                lon = driverPos.lon,
                band = band,
                frequencyMhz = frequencyMhz,
                radiusMeters = sensorRadius,
                hitCount = if (fastLearn) autoLockThreshold else 1,
                manual = false,
                autoLocked = fastLearn,
                lastSeenEpochMs = nowEpochMs,
                category = LockoutCategory.TRAFFIC_SENSOR,
                label = label.ifBlank { "Traffic Signal Sensor" },
            ).also { entries.add(it) }
        }
        saveToDisk()
        return entry
    }

    /** Manually locks out a signal immediately at [driverPos] (still refuses Laser for safety). */
    @Synchronized
    fun addManualLockout(
        band: RadarBand,
        frequencyMhz: Double,
        driverPos: GeoPoint,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): LockoutEntry? {
        if (!driverPos.isValid() || band == RadarBand.LASER) return null
        val matchIdx = findMatchingIndex(driverPos, band, frequencyMhz)
        val entry = if (matchIdx >= 0) {
            entries[matchIdx].copy(
                manual = true,
                autoLocked = true,
                lastSeenEpochMs = nowEpochMs,
                category = LockoutCategory.MANUAL,
            ).also { entries[matchIdx] = it }
        } else {
            LockoutEntry(
                id = UUID.randomUUID().toString(),
                lat = driverPos.lat,
                lon = driverPos.lon,
                band = band,
                frequencyMhz = frequencyMhz,
                radiusMeters = defaultRadiusMeters,
                hitCount = autoLockThreshold,
                manual = true,
                autoLocked = true,
                lastSeenEpochMs = nowEpochMs,
                category = LockoutCategory.MANUAL,
                label = "Manual Lockout",
            ).also { entries.add(it) }
        }
        saveToDisk()
        return entry
    }

    @Synchronized
    fun clearByCategory(category: LockoutCategory): Int {
        val before = entries.size
        entries.removeAll { it.category == category }
        val removed = before - entries.size
        if (removed > 0) saveToDisk()
        return removed
    }

    @Synchronized
    fun removeLockout(id: String): Boolean {
        val removed = entries.removeAll { it.id == id }
        if (removed) saveToDisk()
        return removed
    }

    @Synchronized
    fun clearAll() {
        entries.clear()
        saveToDisk()
    }

    private fun findMatchingIndex(pos: GeoPoint, band: RadarBand, freqMhz: Double): Int {
        for (i in entries.indices) {
            val e = entries[i]
            if (e.band != band) continue
            if (abs(e.frequencyMhz - freqMhz) > frequencyToleranceMhz) continue
            if (e.center().distanceMetersTo(pos) <= e.radiusMeters) return i
        }
        return -1
    }

    private fun isAutoLockableBand(band: RadarBand): Boolean = when (band) {
        RadarBand.X, RadarBand.K, RadarBand.MRCD, RadarBand.MRCT -> true
        RadarBand.KA, RadarBand.KA_POP, RadarBand.LASER, RadarBand.GATSO, RadarBand.K_POP, RadarBand.UNKNOWN -> false
    }

    private fun loadFromDisk() {
        val f = storageFile ?: return
        if (!f.exists()) return
        runCatching {
            val loaded = json.decodeFromString<List<LockoutEntry>>(f.readText(Charsets.UTF_8))
            entries.clear()
            entries.addAll(loaded)
        }
    }

    private fun saveToDisk() {
        val f = storageFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val payload = json.encodeToString(entries).toByteArray(Charsets.UTF_8)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.outputStream().use { fos ->
                fos.write(payload)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(f)) {
                f.outputStream().use { fos ->
                    fos.write(payload)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                tmp.delete()
            }
        }
    }
}

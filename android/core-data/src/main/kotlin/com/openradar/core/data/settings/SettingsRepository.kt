package com.openradar.core.data.settings

import android.content.Context
import android.content.SharedPreferences
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.settings.AlertHistoryEntry
import com.openradar.core.engine.settings.LocalSightingRecord
import com.openradar.core.engine.settings.OpenRadarSettings
import com.openradar.core.engine.settings.SettingsCodec
import com.openradar.core.engine.settings.SettingsProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Calendar
import java.util.UUID

/**
 * Atomic on-device persistence for OpenRadarSettings, Settings Packs (Profiles),
 * 365-day local enforcement sighting history (for predictive Risk Score), and Alert Session Logs.
 */
class SettingsRepository(
    private val storageDir: File,
    private val backupPrefs: SharedPreferences? = null,
) {
    constructor(context: Context) : this(
        storageDir = context.filesDir,
        backupPrefs = context.applicationContext.getSharedPreferences(PREFS_BACKUP, Context.MODE_PRIVATE),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val settingsFile = File(storageDir, "openradar_settings.json")
    private val sightingsFile = File(storageDir, "sighting_history.json")
    private val alertLogFile = File(storageDir, "alert_session_log.json")

    private val _settings = MutableStateFlow(loadSettingsFromDisk())
    val settings: StateFlow<OpenRadarSettings> = _settings.asStateFlow()

    private val _sightings = MutableStateFlow(loadSightingsFromDisk())
    val sightings: StateFlow<List<LocalSightingRecord>> = _sightings.asStateFlow()

    private val _alertLog = MutableStateFlow(loadAlertLogFromDisk())
    val alertLog: StateFlow<List<AlertHistoryEntry>> = _alertLog.asStateFlow()

    @Synchronized
    fun update(transform: (OpenRadarSettings) -> OpenRadarSettings): OpenRadarSettings {
        val next = transform(_settings.value)
        _settings.value = next
        persistSettings(next)
        return next
    }

    @Synchronized
    fun resetToDefaults(): OpenRadarSettings {
        val def = OpenRadarSettings()
        _settings.value = def
        persistSettings(def)
        return def
    }

    @Synchronized
    fun applyProfile(profileId: String): Boolean {
        val cur = _settings.value
        val prof = cur.profiles.firstOrNull { it.id == profileId } ?: return false
        update {
            it.copy(
                activeProfileId = prof.id,
                display = prof.display,
                alerts = prof.alerts,
                detector = prof.detector,
                audio = prof.audio,
            )
        }
        return true
    }

    @Synchronized
    fun saveCurrentAsProfile(
        name: String,
        triggerBluetoothName: String? = null,
        triggerAndroidAuto: Boolean = false,
    ): SettingsProfile {
        val cur = _settings.value
        val prof = SettingsProfile(
            id = "prof_${UUID.randomUUID().toString().take(8)}",
            name = name.trim().ifEmpty { "Custom Pack" },
            triggerBluetoothName = triggerBluetoothName?.trim()?.takeIf { it.isNotEmpty() },
            triggerAndroidAuto = triggerAndroidAuto,
            display = cur.display,
            alerts = cur.alerts,
            detector = cur.detector,
            audio = cur.audio,
        )
        update {
            it.copy(
                activeProfileId = prof.id,
                profiles = it.profiles + prof,
            )
        }
        return prof
    }

    @Synchronized
    fun deleteProfile(profileId: String) {
        update { cur ->
            cur.copy(
                activeProfileId = if (cur.activeProfileId == profileId) "default" else cur.activeProfileId,
                profiles = cur.profiles.filterNot { it.id == profileId },
            )
        }
    }

    fun exportSettingsJson(): String = SettingsCodec.encode(_settings.value)

    @Synchronized
    fun importSettingsJson(rawJson: String): Result<OpenRadarSettings> {
        val parsed = SettingsCodec.parse(rawJson)
        parsed.onSuccess { next ->
            _settings.value = next
            persistSettings(next)
        }
        return parsed
    }

    /** Records an enforcement sighting into the 365-day local history (deduplicated within 300m & 20 min). */
    @Synchronized
    fun recordSighting(pos: GeoPoint, kind: String, nowMs: Long = System.currentTimeMillis()) {
        if (!pos.isValid()) return
        val current = _sightings.value
        val dup = current.any { s ->
            (nowMs - s.epochMs) < 20 * 60_000L &&
                s.kind == kind &&
                pos.distanceMetersTo(GeoPoint(s.lat, s.lon)) < 300.0
        }
        if (dup) return

        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val cutoff = nowMs - 365L * 86_400_000L
        val next = (current.filter { it.epochMs >= cutoff } + LocalSightingRecord(
            lat = pos.lat,
            lon = pos.lon,
            kind = kind,
            epochMs = nowMs,
            hourOfDay = cal.get(Calendar.HOUR_OF_DAY),
            dayOfWeek = cal.get(Calendar.DAY_OF_WEEK),
        )).takeLast(4_000)

        _sightings.value = next
        writeAtomic(sightingsFile, json.encodeToString(next))
    }

    /** Appends an alert event to the rolling on-device Alert Session Log (last 300 entries). */
    @Synchronized
    fun recordAlertLog(entry: AlertHistoryEntry) {
        val cur = _alertLog.value
        val recentDup = cur.lastOrNull()?.let { last ->
            last.title == entry.title && (entry.timestampMs - last.timestampMs) < 15_000L
        } == true
        if (recentDup) return

        val next = (cur + entry).takeLast(300)
        _alertLog.value = next
        writeAtomic(alertLogFile, json.encodeToString(next))
    }

    @Synchronized
    fun clearAlertLog() {
        _alertLog.value = emptyList()
        writeAtomic(alertLogFile, "[]")
    }

    fun exportAlertLogJson(): String = json.encodeToString(_alertLog.value)

    private fun persistSettings(settings: OpenRadarSettings) {
        val encoded = SettingsCodec.encode(settings)
        writeAtomic(settingsFile, encoded)
        runCatching {
            backupPrefs?.edit()?.putString(KEY_SETTINGS_JSON, encoded)?.commit()
        }
    }

    private fun loadSettingsFromDisk(): OpenRadarSettings {
        if (settingsFile.exists()) {
            val parsed = runCatching {
                SettingsCodec.parse(settingsFile.readText(Charsets.UTF_8)).getOrThrow()
            }.getOrNull()
            if (parsed != null) return parsed
        }
        val fromPrefs = runCatching { backupPrefs?.getString(KEY_SETTINGS_JSON, null) }.getOrNull()
        if (!fromPrefs.isNullOrBlank()) {
            val parsed = SettingsCodec.parse(fromPrefs).getOrNull()
            if (parsed != null) return parsed
        }
        return OpenRadarSettings()
    }

    private fun loadSightingsFromDisk(): List<LocalSightingRecord> {
        if (!sightingsFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<LocalSightingRecord>>(SettingsCodec.stripBom(sightingsFile.readText(Charsets.UTF_8)))
        }.getOrElse { emptyList() }
    }

    private fun loadAlertLogFromDisk(): List<AlertHistoryEntry> {
        if (!alertLogFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<List<AlertHistoryEntry>>(SettingsCodec.stripBom(alertLogFile.readText(Charsets.UTF_8)))
        }.getOrElse { emptyList() }
    }

    private fun writeAtomic(target: File, content: String) {
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.outputStream().use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(target)) {
                target.outputStream().use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                tmp.delete()
            }
        }
    }

    companion object {
        private const val PREFS_BACKUP = "openradar_settings_backup"
        private const val KEY_SETTINGS_JSON = "settings_json"
    }
}

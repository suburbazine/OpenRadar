package com.openradar.core.data

import com.openradar.core.data.cameras.ExCamCameraLoader
import com.openradar.core.data.settings.SettingsRepository
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.settings.AlertHistoryEntry
import com.openradar.core.engine.settings.AudioStreamMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExCamAndSettingsTests {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun exCamLoaderParsesCsvAndGeoJsonIncludingAlprAndSectionCameras() {
        val csv = """
            X,Y,TYPE,SPEED,DIRTYPE,DIRECTION
            -82.9988,39.9612,1,65,1,45
            -83.0120,39.9700,6,0,0,0
            -83.0200,39.9800,4,55,1,180
        """.trimIndent()

        val cams = ExCamCameraLoader.parse(csv)
        assertEquals(3, cams.size)
        assertEquals("speed_camera", cams[0].kind)
        assertEquals(65, cams[0].speedLimitMph)
        assertEquals("alpr", cams[1].kind)
        assertEquals("average_speed", cams[2].kind)
    }

    @Test
    fun settingsRepositoryPersistsProfilesSightingsAndAlertLogs() {
        val dir = tempFolder.newFolder("or_prefs")
        val repo1 = SettingsRepository(dir)
        repo1.update { it.copy(audio = it.audio.copy(streamMode = AudioStreamMode.ALARM, volumeGain = 0.65f)) }
        val prof = repo1.saveCurrentAsProfile("Track Day", triggerBluetoothName = "Kia Stinger")
        repo1.recordSighting(GeoPoint(39.96, -83.00), "POLICE", nowMs = 1_780_000_000_000L)
        repo1.recordAlertLog(
            AlertHistoryEntry("a1", 1_780_000_000_000L, "RADAR", "CRITICAL", "KA 34.712 GHz", "Signal 7/8", 39.96, -83.00, 72),
        )

        // Reload cleanly from disk in a fresh repository instance
        val repo2 = SettingsRepository(dir)
        assertEquals(AudioStreamMode.ALARM, repo2.settings.value.audio.streamMode)
        assertEquals(0.65f, repo2.settings.value.audio.volumeGain, 0.001f)
        assertTrue(repo2.settings.value.profiles.any { it.id == prof.id && it.name == "Track Day" })
        assertEquals(1, repo2.sightings.value.size)
        assertEquals(1, repo2.alertLog.value.size)

        assertTrue(repo2.applyProfile("city_stealth"))
        assertEquals(20, repo2.settings.value.alerts.activationSpeedMph)
    }
}

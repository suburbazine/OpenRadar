package com.openradar.core.radar

import com.openradar.core.engine.model.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnidenProtocolAndLockoutTests {

    @Test
    fun parseAlerts_decodesMultiBogeyKaAndKAndLaser() {
        val pkt = "1,00,K,3,25,24.1500,F,1&1,00,KA,6,55,35.5000,R,2&1,00,LASER,8,0,5,F,1&0"
        val bogeys = UnidenProtocolParser.parseAlerts(pkt)
        assertEquals(3, bogeys.size)

        assertEquals(RadarBand.K, bogeys[0].band)
        assertEquals(3, bogeys[0].signalStrength)
        assertEquals(24150.0, bogeys[0].frequencyMhz!!, 0.1)
        assertEquals(RadarDirection.FRONT, bogeys[0].direction)
        assertFalse(bogeys[0].muted)

        assertEquals(RadarBand.KA, bogeys[1].band)
        assertEquals(6, bogeys[1].signalStrength)
        assertEquals(35500.0, bogeys[1].frequencyMhz!!, 0.1)
        assertEquals(RadarDirection.REAR, bogeys[1].direction)
        assertTrue(bogeys[1].muted)
        assertEquals(MuteReason.USER_MUTED, bogeys[1].muteReason)

        assertEquals(RadarBand.LASER, bogeys[2].band)
        assertEquals("Kustom", bogeys[2].laserGunName)
    }

    @Test
    fun parseAlerts_allClearReturnsEmptyList() {
        assertTrue(UnidenProtocolParser.parseAlerts("0&0&0&0").isEmpty())
    }

    @Test
    fun parseTelemetry_extractsVoltagePoiAndGpsStatus() {
        val tel = UnidenProtocolParser.parseTelemetry("14.1&SPEEDCAM,500,35&NW,45,312,C&0&5&D&D")
        assertNotNull(tel)
        assertEquals(14.1, tel!!.voltageVolts!!, 0.01)
        assertEquals("SPEEDCAM", tel.poiWarning!!.kind)
        assertEquals(500, tel.poiWarning!!.distanceFeet)
        assertEquals(35, tel.poiWarning!!.speedLimitMph)
        assertEquals("NW", tel.gpsCompass)
        assertTrue(tel.gpsConnected)
    }

    @Test
    fun unsignedSettingsRead_handlesHighValuesAndDeprecated0xFF() {
        val blob = byteArrayOf(140.toByte(), 0xFF.toByte(), 0x5E, 0x85.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertEquals(140, UnidenProtocolParser.readSettingUnsigned(blob, 0))
        assertEquals(-1, UnidenProtocolParser.readSettingUnsigned(blob, 1))
        assertEquals(24197, UnidenProtocolParser.readSettingUnsigned(blob, 2, twoByteBigEndian = true))
        assertEquals(-1, UnidenProtocolParser.readSettingUnsigned(blob, 4, twoByteBigEndian = true))
    }

    @Test
    fun gpsAutoLockout_learnsRepeatingKBandAfter3PassesAndNeverAutoLocksKaOrLaser() {
        val store = GpsLockoutStore(storageFile = null, autoLockThreshold = 3, minPassSeparationMs = 60_000L)
        val spot = GeoPoint(39.9612, -82.9988)
        val kFalse = RadarBogey("k1", RadarBand.K, 24150.0, 4, direction = RadarDirection.FRONT)
        val kaReal = RadarBogey("ka1", RadarBand.KA, 34700.0, 5, direction = RadarDirection.FRONT)

        // Pass 1 & 2: learning, not locked yet
        assertFalse(store.evaluateAndLearn(kFalse, spot, 100_000L).lockedOut)
        assertFalse(store.evaluateAndLearn(kFalse, spot, 200_000L).lockedOut)
        // Pass 3: auto-locked!
        val pass3 = store.evaluateAndLearn(kFalse, spot, 300_000L)
        assertTrue(pass3.lockedOut)
        assertEquals(MuteReason.GPS_LOCKOUT, pass3.muteReason)

        // Ka band MUST NEVER auto-lock even after 5 passes at the same spot!
        for (i in 1..5) {
            assertFalse(store.evaluateAndLearn(kaReal, spot, i * 100_000L).lockedOut)
        }
    }
}

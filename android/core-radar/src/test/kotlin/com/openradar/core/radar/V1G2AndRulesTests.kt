package com.openradar.core.radar

import com.openradar.core.engine.settings.DetectorSettings
import com.openradar.core.engine.settings.FrequencyRule
import com.openradar.core.engine.settings.FrequencyRuleAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V1G2AndRulesTests {

    @Test
    fun v1g2EspFrameRoundTripAndAlertDataDecoding() {
        // Build a synthetic V1G2 respAlertData packet: 1 of 1 bogey, Ka 34712 MHz, Front arrow, strong signal
        val freq = 34_712
        val payload = byteArrayOf(
            0x11, // index=1, total=1
            ((freq ushr 8) and 0xFF).toByte(),
            (freq and 0xFF).toByte(),
            220.toByte(), // front raw signal
            0x00,
            (0x02 or 0x20).toByte(), // Ka band + Front arrow
            0x80.toByte(), // prioritized flag
        )
        val frame = ValentineV1G2Protocol.buildCommand(ValentineV1G2Protocol.RESP_ALERT_DATA, payload)
        val decodedPkt = ValentineV1G2Protocol.decodePacket(frame)
        assertNotNull(decodedPkt)
        assertEquals(ValentineV1G2Protocol.RESP_ALERT_DATA, decodedPkt!!.packetId)

        val row = ValentineV1G2Protocol.decodeAlertData(decodedPkt.payload)
        assertNotNull(row)
        assertEquals(RadarBand.KA, row!!.bogey.band)
        assertEquals(34_712.0, row.bogey.frequencyMhz!!, 0.1)
        assertEquals(RadarDirection.FRONT, row.bogey.direction)
        assertTrue(row.bogey.prioritized)
        assertTrue(row.bogey.signalStrength >= 6)

        val volts = ValentineV1G2Protocol.decodeBatteryVoltage(byteArrayOf(14, 25))
        assertEquals(14.25, volts!!, 0.001)
    }

    @Test
    fun frequencyRulesAndQuietRideNeverMuteLaser() {
        val settings = DetectorSettings(
            quietRideSpeedMph = 30,
            frequencyRules = listOf(
                FrequencyRule("k-bsm", "K BSM", "K", 24_195.0, 24_205.0, FrequencyRuleAction.MUTE, enabled = true),
                FrequencyRule("ka-pri", "Ka 34.7", "KA", 34_650.0, 34_750.0, FrequencyRuleAction.PRIORITIZE, enabled = true),
            ),
        )
        val kBsm = RadarBogey("b1", RadarBand.K, 24_200.0, 5, direction = RadarDirection.REAR)
        val kaStalker = RadarBogey("b2", RadarBand.KA, 34_712.0, 3, direction = RadarDirection.FRONT)
        val laser = RadarBogey("b3", RadarBand.LASER, null, 8, direction = RadarDirection.FRONT, laserGunName = "DragonEye")

        val out = FrequencyRuleEngine.apply(listOf(kBsm, kaStalker, laser), settings, driverSpeedMph = 15.0)
        val outLaser = out.first { it.id == "b3" }
        val outKa = out.first { it.id == "b2" }
        val outK = out.first { it.id == "b1" }

        assertFalse("Laser must never be muted by Quiet Ride", outLaser.muted)
        assertTrue("Prioritized Ka rule must survive Quiet Ride", outKa.prioritized && !outKa.muted)
        assertTrue("K-band BSM in range must be muted by custom rule", outK.muted)
        assertEquals(MuteReason.BLOCKED_MUTE, outK.muteReason)
    }
}

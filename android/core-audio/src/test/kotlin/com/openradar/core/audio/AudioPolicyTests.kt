package com.openradar.core.audio

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPolicyTests {

    @Test
    fun criticalAlertsDuckMusic_andAdvisoryAlertsSoftMix() {
        val policy = AlertAudioPolicy()
        val laser = MapThreat("l1", ThreatKind.LASER, ThreatSeverity.CRITICAL, GeoPoint(40.0, -83.0), "Kustom Laser")
        val cam = MapThreat("c1", ThreatKind.CAMERA, ThreatSeverity.ADVISORY, GeoPoint(40.01, -83.0), "Speed Camera", distanceMeters = 900.0)

        val laserPlan = policy.planForThreat(laser, muted = false, nowMs = 1_000L)
        assertNotNull(laserPlan)
        assertEquals(AlertAudioPriority.CRITICAL_DUCK, laserPlan!!.priority)
        assertTrue(laserPlan.spokenText!!.contains("Laser"))

        val camPlan = policy.planForThreat(cam, muted = false, nowMs = 1_000L)
        assertNotNull(camPlan)
        assertEquals(AlertAudioPriority.ADVISORY_MIX, camPlan!!.priority)

        // Cooldown prevents spamming the same alert within 6 seconds
        assertNull(policy.planForThreat(laser, muted = false, nowMs = 3_000L))
        // After cooldown expires, re-announces cleanly
        assertNotNull(policy.planForThreat(laser, muted = false, nowMs = 8_000L))
    }

    @Test
    fun mutedStateOrLockedOutThreat_producesNoAudio() {
        val policy = AlertAudioPolicy()
        val police = MapThreat("p1", ThreatKind.POLICE, ThreatSeverity.HIGH, GeoPoint(40.0, -83.0), "Police Ahead", distanceMeters = 800.0)
        assertNull(policy.planForThreat(police, muted = true, nowMs = 1_000L))
        assertNull(policy.planForThreat(police.copy(muted = true), muted = false, nowMs = 1_000L))
    }

    @Test
    fun pcmToneSynth_generatesNonZeroSamples() {
        val pcm = PriorityAudioRouter.synthesizePcm(listOf(ToneSegment(1480.0, 100, 20, 0.7f)), 22_050)
        assertTrue(pcm.size > 2_000)
        assertTrue(pcm.any { it > 5_000 })
    }

    @Test
    fun dynamicBeeperAcceleratesWithSignalStrengthAndRespectsToneProfiles() {
        val policy = AlertAudioPolicy()
        val cfg = com.openradar.core.engine.settings.AudioSettings(
            dynamicBeeperEnabled = true,
            toneProfile = com.openradar.core.engine.settings.ToneProfile.UNIDEN_CLASSIC,
        )
        val weak = policy.planDynamicBeep(strength = 2, isCriticalBand = true, nowMs = 1_000L, audioSettings = cfg)
        assertNotNull(weak)
        // Too soon for strength=2 (~776ms cadence)
        assertNull(policy.planDynamicBeep(strength = 2, isCriticalBand = true, nowMs = 1_300L, audioSettings = cfg))
        // Strength=8 (~164ms cadence) triggers immediately at +220ms
        val strong = policy.planDynamicBeep(strength = 8, isCriticalBand = true, nowMs = 1_250L, audioSettings = cfg)
        assertNotNull(strong)
        assertTrue(strong!!.freqHz > weak!!.freqHz)
    }
}

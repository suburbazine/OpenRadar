package com.openradar.core.radar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnidenSettingsCodecTest {

    @Test
    fun schemaMatchesExactRtachReadWriteOffsets() {
        assertEquals(216, UnidenSettingsSchema.ALL.size)
        // Verify exact R.json boundaries before/after 2-byte K/Ka block frequency slots
        assertEquals(0, UnidenSettingsSchema.BY_WRITE_INDEX[0]?.readIndex)
        assertEquals(34, UnidenSettingsSchema.BY_WRITE_INDEX[UnidenSettingIdx.TSF]?.readIndex)
        assertEquals(141, UnidenSettingsSchema.BY_WRITE_INDEX[141]?.readIndex)
        assertEquals(143, UnidenSettingsSchema.BY_WRITE_INDEX[143]?.readIndex)
        assertEquals(2, UnidenSettingsSchema.BY_WRITE_INDEX[143]?.byteSize)
        assertEquals(145, UnidenSettingsSchema.BY_WRITE_INDEX[144]?.readIndex)
        assertEquals(147, UnidenSettingsSchema.BY_WRITE_INDEX[145]?.readIndex)
        assertEquals(159, UnidenSettingsSchema.BY_WRITE_INDEX[153]?.readIndex)
        assertEquals(187, UnidenSettingsSchema.BY_WRITE_INDEX[172]?.readIndex)
        assertEquals(189, UnidenSettingsSchema.BY_WRITE_INDEX[173]?.readIndex)
        assertEquals(196, UnidenSettingsSchema.BY_WRITE_INDEX[UnidenSettingIdx.AUTO_MUTE_ALERT_LEVEL]?.readIndex)
        assertEquals(216, UnidenSettingsSchema.BY_WRITE_INDEX[200]?.readIndex)
        assertEquals(238, UnidenSettingsSchema.BY_WRITE_INDEX[215]?.readIndex)
        assertEquals(2, UnidenSettingsSchema.BY_WRITE_INDEX[215]?.byteSize)
    }

    @Test
    fun decodeSettingsBlobParses1ByteAnd2ByteAndMasks0xFF() {
        val blob = ByteArray(240) { 0xFF.toByte() }
        blob[1] = 2 // City Mode = Auto
        blob[34] = 1 // TSF = On
        blob[77] = 1 // Auto Mute = On
        blob[101] = 6 // Master Volume = 6
        // User K Block 1 (W=153 Mode @ R=159, W=154 Dir @ R=160, W=155 Min @ R=161..162, W=156 Max @ R=163..164)
        blob[159] = 3 // Mute
        blob[160] = 0 // Front
        // 24195 MHz = 0x5E83
        blob[161] = 0x5E
        blob[162] = 0x83.toByte()
        // 24205 MHz = 0x5E8D
        blob[163] = 0x5E
        blob[164] = 0x8D.toByte()
        // User K Block 2 (W=157 Mode @ R=165) = Off (free slot!)
        blob[165] = 0
        // Auto Mute Alert Level (W=180 @ R=196) = 5
        blob[196] = 5

        val state = UnidenSettingsCodec.decodeSettingsBlob(
            blob = blob,
            modelTag = "R8W",
            softwareTag = "R8W/127/109",
        )

        assertTrue(state.loaded)
        assertEquals(2, state.valueOf(UnidenSettingIdx.CITY_MODE))
        assertEquals(1, state.valueOf(UnidenSettingIdx.TSF))
        assertEquals(1, state.valueOf(UnidenSettingIdx.AUTO_MUTE))
        assertEquals(6, state.valueOf(UnidenSettingIdx.MASTER_VOLUME))
        assertEquals(3, state.valueOf(153))
        assertEquals(24_195, state.valueOf(155))
        assertEquals(24_205, state.valueOf(156))
        assertEquals(5, state.valueOf(UnidenSettingIdx.AUTO_MUTE_ALERT_LEVEL))
        val amDef = UnidenSettingsSchema.BY_WRITE_INDEX[UnidenSettingIdx.AUTO_MUTE_ALERT_LEVEL]!!
        assertEquals("Off", UnidenSettingsCodec.formatValue(amDef, 0, metric = false, isR4 = false))
        assertEquals("≤ Bar 1", UnidenSettingsCodec.formatValue(amDef, 1, metric = false, isR4 = false))
        assertEquals("≤ Bar 5", UnidenSettingsCodec.formatValue(amDef, 5, metric = false, isR4 = false))
        assertEquals("All (On)", UnidenSettingsCodec.formatValue(amDef, 8, metric = false, isR4 = false))
        assertEquals("All (On)", UnidenSettingsCodec.formatValue(amDef, 5, metric = false, isR4 = true))
        // 0xFF indices must be absent (unsupported)
        assertNull(state.valueOf(UnidenSettingIdx.LASER_GUN_ID))
        assertFalse(state.isAvailable(UnidenSettingIdx.LASER_GUN_ID))
        // Slot 1 is active covering 24199; slot 2 is the first free slot
        assertTrue(state.hasActiveHardwareKBlockCovering(24_199))
        assertFalse(state.hasActiveHardwareKBlockCovering(24_168))
        assertEquals(2, state.findFreeUserKBlockSlot())
    }

    @Test
    fun encodeWriteCommandAndUserKBlockBatchMatchRtachProtocol() {
        val cmd = UnidenSettingsCodec.encodeWriteCommand(UnidenSettingIdx.TSF, 1)
        assertEquals("BTreqSETC:34=1", cmd.toString(Charsets.US_ASCII))

        val batch = UnidenSettingsCodec.buildUserKBlockUpdates(
            slot1To5 = 2,
            minFreqMhz = 24_165,
            maxFreqMhz = 24_172,
            direction = 1,
            mode = 3,
        )
        assertEquals(listOf(159 to 24_165, 160 to 24_172, 158 to 1, 157 to 3), batch)
    }
}

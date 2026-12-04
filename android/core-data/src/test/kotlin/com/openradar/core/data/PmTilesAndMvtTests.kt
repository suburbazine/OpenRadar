package com.openradar.core.data

import com.openradar.core.data.pmtiles.ByteRangeFetcher
import com.openradar.core.data.pmtiles.MvtTileDecoder
import com.openradar.core.data.pmtiles.PmTilesV3Reader
import com.openradar.core.engine.model.MPS_TO_MPH
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PmTilesAndMvtTests {

    @Test
    fun hilbertZxyToTileId_matchesOfficialPmTilesV3Spec() {
        assertEquals(0L, PmTilesV3Reader.zxyToTileId(0, 0, 0))
        assertEquals(1L, PmTilesV3Reader.zxyToTileId(1, 0, 0))
        assertEquals(2L, PmTilesV3Reader.zxyToTileId(1, 0, 1))
        assertEquals(3L, PmTilesV3Reader.zxyToTileId(1, 1, 1))
        assertEquals(4L, PmTilesV3Reader.zxyToTileId(1, 1, 0))
        assertEquals(5L, PmTilesV3Reader.zxyToTileId(2, 0, 0))
    }

    @Test
    fun pmTilesV3Reader_parsesHeaderAndReadsSyntheticTileViaRangeFetcher() {
        // Build a minimal valid PMTiles v3 binary archive in memory containing 1 tile at (z=1, x=0, y=1) -> tileId=2
        val payload = "OPENRADAR_TILE_BYTES".toByteArray(Charsets.UTF_8)
        val dir = ByteArrayOutputStream().apply {
            write(1)               // 1 entry
            write(2)               // tileId delta = 2
            write(1)               // runLength = 1
            write(payload.size)    // length
            write(1)               // offset = (raw 1) - 1 = 0
        }.toByteArray()

        val rootDirOff = 127L
        val tileDataOff = rootDirOff + dir.size
        val archive = ByteArray(tileDataOff.toInt() + payload.size)
        val bb = ByteBuffer.wrap(archive).order(ByteOrder.LITTLE_ENDIAN)
        "PMTiles".toByteArray(Charsets.US_ASCII).copyInto(archive, 0)
        archive[7] = 3 // v3
        bb.putLong(8, rootDirOff)
        bb.putLong(16, dir.size.toLong())
        bb.putLong(56, tileDataOff)
        bb.putLong(64, payload.size.toLong())
        archive[97] = PmTilesV3Reader.COMP_NONE.toByte()
        archive[98] = PmTilesV3Reader.COMP_NONE.toByte()
        archive[99] = PmTilesV3Reader.TYPE_MVT.toByte()
        archive[100] = 0 // minZoom
        archive[101] = 14 // maxZoom
        dir.copyInto(archive, rootDirOff.toInt())
        payload.copyInto(archive, tileDataOff.toInt())

        val reader = PmTilesV3Reader(object : ByteRangeFetcher {
            override fun fetchRange(offset: Long, length: Int): ByteArray =
                archive.copyOfRange(offset.toInt(), offset.toInt() + length)
        })

        val hdr = reader.getHeader()
        assertEquals(3, hdr.specVersion)
        val hit = reader.getTile(1, 0, 1)
        assertNotNull(hit)
        assertArrayEquals(payload, hit)
        assertNull("Missing tile returns null", reader.getTile(1, 1, 1))
    }

    @Test
    fun osmMaxSpeedParser_handlesMphAndKph() {
        assertEquals(65.0, MvtTileDecoder.parseOsmMaxSpeedMps("65 mph")!! * MPS_TO_MPH, 0.05)
        assertEquals(100.0 / 3.6, MvtTileDecoder.parseOsmMaxSpeedMps("100")!!, 0.05)
        assertNull(MvtTileDecoder.parseOsmMaxSpeedMps("signals"))
    }
}

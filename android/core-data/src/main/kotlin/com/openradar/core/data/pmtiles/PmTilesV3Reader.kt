package com.openradar.core.data.pmtiles

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.LinkedHashMap
import java.util.zip.GZIPInputStream

/**
 * Clean-room PMTiles v3 reader supporting BOTH:
 * - Remote HTTP Range requests (e.g., WHM/cPanel static .pmtiles hosting)
 * - Local offline file:// .pmtiles packs via RandomAccessFile
 */
data class PmTilesV3Header(
    val specVersion: Int,
    val rootDirOffset: Long,
    val rootDirLength: Long,
    val jsonMetadataOffset: Long,
    val jsonMetadataLength: Long,
    val leafDirsOffset: Long,
    val leafDirsLength: Long,
    val tileDataOffset: Long,
    val tileDataLength: Long,
    val internalCompression: Int, // 1=NONE, 2=GZIP
    val tileCompression: Int,     // 1=NONE, 2=GZIP
    val tileType: Int,            // 1=MVT, 2=PNG, 3=JPEG, 4=WEBP
    val minZoom: Int,
    val maxZoom: Int,
)

data class PmTilesDirEntry(
    val tileId: Long,
    val offset: Long,
    val length: Int,
    val runLength: Int,
)

interface ByteRangeFetcher {
    fun fetchRange(offset: Long, length: Int): ByteArray
}

class LocalFileByteRangeFetcher(private val file: File) : ByteRangeFetcher {
    override fun fetchRange(offset: Long, length: Int): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            val buf = ByteArray(length)
            var total = 0
            while (total < length) {
                val read = raf.read(buf, total, length - total)
                if (read <= 0) break
                total += read
            }
            return if (total == length) buf else buf.copyOf(total)
        }
    }
}

class HttpByteRangeFetcher(
    private val url: String,
    private val client: OkHttpClient,
) : ByteRangeFetcher {
    override fun fetchRange(offset: Long, length: Int): ByteArray {
        val end = offset + length - 1
        val req = Request.Builder()
            .url(url)
            .header("Range", "bytes=$offset-$end")
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code != 206 && resp.code != 200) {
                error("HTTP ${resp.code} fetching PMTiles range bytes=$offset-$end")
            }
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }
}

class PmTilesV3Reader(
    private val fetcher: ByteRangeFetcher,
    private val maxCachedTiles: Int = 64,
) {
    @Volatile
    private var header: PmTilesV3Header? = null

    @Volatile
    private var rootEntries: List<PmTilesDirEntry>? = null

    private val tileCache = object : LinkedHashMap<Long, ByteArray?>(maxCachedTiles + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray?>?): Boolean =
            size > maxCachedTiles
    }

    @Synchronized
    fun getHeader(): PmTilesV3Header {
        header?.let { return it }
        val raw = fetcher.fetchRange(0L, HEADER_SIZE)
        val parsed = parseHeader(raw)
        header = parsed
        return parsed
    }

    /** Returns decompressed tile bytes for (z, x, y), or null if the tile does not exist in the archive. */
    fun getTile(z: Int, x: Int, y: Int): ByteArray? {
        val hdr = getHeader()
        if (z < hdr.minZoom || z > hdr.maxZoom) return null
        val tileId = zxyToTileId(z, x, y)

        synchronized(tileCache) {
            if (tileCache.containsKey(tileId)) return tileCache[tileId]
        }

        val root = getRootDirectory(hdr)
        val entry = findTileEntry(hdr, root, tileId, depth = 0)
        val bytes = if (entry == null || entry.length <= 0) {
            null
        } else {
            val rawTile = fetcher.fetchRange(hdr.tileDataOffset + entry.offset, entry.length)
            maybeDecompress(rawTile, hdr.tileCompression)
        }

        synchronized(tileCache) {
            tileCache[tileId] = bytes
        }
        return bytes
    }

    @Synchronized
    private fun getRootDirectory(hdr: PmTilesV3Header): List<PmTilesDirEntry> {
        rootEntries?.let { return it }
        val raw = fetcher.fetchRange(hdr.rootDirOffset, hdr.rootDirLength.toInt())
        val unpacked = maybeDecompress(raw, hdr.internalCompression)
        val parsed = decodeDirectory(unpacked)
        rootEntries = parsed
        return parsed
    }

    private fun findTileEntry(
        hdr: PmTilesV3Header,
        dir: List<PmTilesDirEntry>,
        tileId: Long,
        depth: Int,
    ): PmTilesDirEntry? {
        if (dir.isEmpty() || depth > 3) return null
        var lo = 0
        var hi = dir.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = tileId.compareTo(dir[mid].tileId)
            when {
                cmp < 0 -> hi = mid - 1
                cmp > 0 -> lo = mid + 1
                else -> {
                    val e = dir[mid]
                    return if (e.runLength > 0) e else fetchLeafAndSearch(hdr, e, tileId, depth + 1)
                }
            }
        }
        if (hi < 0) return null
        val candidate = dir[hi]
        if (candidate.runLength == 0) {
            return fetchLeafAndSearch(hdr, candidate, tileId, depth + 1)
        }
        return if (tileId < candidate.tileId + candidate.runLength) candidate else null
    }

    private fun fetchLeafAndSearch(
        hdr: PmTilesV3Header,
        leafEntry: PmTilesDirEntry,
        tileId: Long,
        nextDepth: Int,
    ): PmTilesDirEntry? {
        val raw = fetcher.fetchRange(hdr.leafDirsOffset + leafEntry.offset, leafEntry.length)
        val unpacked = maybeDecompress(raw, hdr.internalCompression)
        val leafDir = decodeDirectory(unpacked)
        return findTileEntry(hdr, leafDir, tileId, nextDepth)
    }

    companion object {
        const val HEADER_SIZE = 127
        const val COMP_NONE = 1
        const val COMP_GZIP = 2
        const val TYPE_MVT = 1

        fun parseHeader(bytes: ByteArray): PmTilesV3Header {
            require(bytes.size >= HEADER_SIZE) { "PMTiles header truncated (${bytes.size} bytes)" }
            val magic = String(bytes, 0, 7, Charsets.US_ASCII)
            require(magic == "PMTiles") { "Invalid PMTiles magic: $magic" }
            val version = bytes[7].toInt() and 0xFF
            require(version == 3) { "Unsupported PMTiles version $version (expected 3)" }

            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return PmTilesV3Header(
                specVersion = version,
                rootDirOffset = bb.getLong(8),
                rootDirLength = bb.getLong(16),
                jsonMetadataOffset = bb.getLong(24),
                jsonMetadataLength = bb.getLong(32),
                leafDirsOffset = bb.getLong(40),
                leafDirsLength = bb.getLong(48),
                tileDataOffset = bb.getLong(56),
                tileDataLength = bb.getLong(64),
                internalCompression = bytes[97].toInt() and 0xFF,
                tileCompression = bytes[98].toInt() and 0xFF,
                tileType = bytes[99].toInt() and 0xFF,
                minZoom = bytes[100].toInt() and 0xFF,
                maxZoom = bytes[101].toInt() and 0xFF,
            )
        }

        /** Decodes a PMTiles v3 varint-encoded directory buffer. */
        fun decodeDirectory(data: ByteArray): List<PmTilesDirEntry> {
            val pos = IntArray(1)
            val numEntries = readVarint(data, pos).toInt()
            if (numEntries <= 0) return emptyList()

            val tileIds = LongArray(numEntries)
            var lastId = 0L
            for (i in 0 until numEntries) {
                lastId += readVarint(data, pos)
                tileIds[i] = lastId
            }
            val runLengths = IntArray(numEntries) { readVarint(data, pos).toInt() }
            val lengths = IntArray(numEntries) { readVarint(data, pos).toInt() }
            val offsets = LongArray(numEntries)
            for (i in 0 until numEntries) {
                val rawOff = readVarint(data, pos)
                offsets[i] = if (rawOff == 0L && i > 0) {
                    offsets[i - 1] + lengths[i - 1]
                } else {
                    rawOff - 1L
                }
            }
            return List(numEntries) { i ->
                PmTilesDirEntry(tileIds[i], offsets[i], lengths[i], runLengths[i])
            }
        }

        /** Official PMTiles v3 Hilbert curve (z, x, y) -> tileId conversion. */
        fun zxyToTileId(z: Int, x: Int, y: Int): Long {
            if (z == 0) return 0L
            var baseId = 0L
            for (zoom in 0 until z) {
                baseId += (1L shl (2 * zoom))
            }
            val n = 1L shl z
            var rx: Long
            var ry: Long
            var d = 0L
            var tx = x.toLong()
            var ty = y.toLong()
            var s = n / 2L
            while (s > 0L) {
                rx = if ((tx and s) > 0L) 1L else 0L
                ry = if ((ty and s) > 0L) 1L else 0L
                d += s * s * ((3L * rx) xor ry)
                if (ry == 0L) {
                    if (rx == 1L) {
                        tx = (s - 1L) - tx
                        ty = (s - 1L) - ty
                    }
                    val tmp = tx
                    tx = ty
                    ty = tmp
                }
                s /= 2L
            }
            return baseId + d
        }

        /** Converts WGS84 lat/lon to Web Mercator slippy tile (x, y) at zoom [z]. */
        fun latLonToTileXY(latDeg: Double, lonDeg: Double, z: Int): Pair<Int, Int> {
            val n = (1 shl z).toDouble()
            val x = (((lonDeg + 180.0) / 360.0) * n).toInt().coerceIn(0, (1 shl z) - 1)
            val latRad = Math.toRadians(latDeg.coerceIn(-85.0511, 85.0511))
            val y = ((1.0 - kotlin.math.ln(kotlin.math.tan(latRad) + 1.0 / kotlin.math.cos(latRad)) / kotlin.math.PI) / 2.0 * n)
                .toInt().coerceIn(0, (1 shl z) - 1)
            return x to y
        }

        private fun maybeDecompress(bytes: ByteArray, compression: Int): ByteArray = when (compression) {
            COMP_GZIP -> GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            else -> bytes
        }

        private fun readVarint(buf: ByteArray, pos: IntArray): Long {
            var result = 0L
            var shift = 0
            while (pos[0] < buf.size) {
                val b = buf[pos[0]++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return result
        }
    }
}

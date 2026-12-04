package com.openradar.core.data.pmtiles

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MPS_TO_KPH
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.threat.FixedCameraRecord
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.sinh

data class RoadMatchResult(
    val streetName: String?,
    val postedSpeedLimitMps: Double?,
    val distanceMeters: Double,
)

/**
 * Lightweight zero-dependency Mapbox Vector Tile (MVT protobuf v2) decoder
 * for OpenRadar's PMTiles `roads_psl` and `cameras` layers.
 */
object MvtTileDecoder {

    data class MvtFeature(
        val geomType: Int, // 1=Point, 2=LineString, 3=Polygon
        val tags: Map<String, String>,
        val points: List<GeoPoint>,
    )

    fun decodeLayer(
        mvtBytes: ByteArray,
        targetLayerName: String,
        z: Int,
        x: Int,
        y: Int,
    ): List<MvtFeature> {
        val layers = parseTileLayers(mvtBytes)
        val layer = layers.firstOrNull { it.name == targetLayerName } ?: layers.firstOrNull() ?: return emptyList()
        return layer.rawFeatures.mapNotNull { rf ->
            val tagMap = HashMap<String, String>()
            var i = 0
            while (i + 1 < rf.tagIndices.size) {
                val k = layer.keys.getOrNull(rf.tagIndices[i])
                val v = layer.values.getOrNull(rf.tagIndices[i + 1])
                if (k != null && v != null) tagMap[k] = v
                i += 2
            }
            val pts = decodeGeometry(rf.geometryInts, layer.extent, z, x, y)
            if (pts.isEmpty()) null else MvtFeature(rf.geomType, tagMap, pts)
        }
    }

    fun findNearestRoad(
        mvtBytes: ByteArray,
        z: Int,
        x: Int,
        y: Int,
        driverPos: GeoPoint,
        maxSnapMeters: Double = 60.0,
    ): RoadMatchResult? {
        val features = decodeLayer(mvtBytes, "roads_psl", z, x, y)
        var bestDist = maxSnapMeters
        var bestName: String? = null
        var bestSpeedMps: Double? = null

        for (f in features) {
            if (f.points.isEmpty()) continue
            var minDist = Double.MAX_VALUE
            for (pt in f.points) {
                val d = driverPos.distanceMetersTo(pt)
                if (d < minDist) minDist = d
            }
            if (minDist < bestDist) {
                bestDist = minDist
                bestName = f.tags["name"]?.takeIf { it.isNotBlank() }
                    ?: f.tags["ref"]?.takeIf { it.isNotBlank() }
                bestSpeedMps = parseOsmMaxSpeedMps(f.tags["maxspeed"])
            }
        }
        return if (bestName != null || bestSpeedMps != null) {
            RoadMatchResult(bestName, bestSpeedMps, bestDist)
        } else null
    }

    fun decodeCameras(mvtBytes: ByteArray, z: Int, x: Int, y: Int): List<FixedCameraRecord> {
        val features = decodeLayer(mvtBytes, "cameras", z, x, y)
        return features.mapIndexedNotNull { idx, f ->
            val pos = f.points.firstOrNull() ?: return@mapIndexedNotNull null
            val kind = f.tags["enforcement"] ?: f.tags["highway"] ?: "speed_camera"
            val pslMps = parseOsmMaxSpeedMps(f.tags["maxspeed"])
            val pslMph = pslMps?.times(MPS_TO_MPH)?.toInt()
            val dir = f.tags["direction"]?.toDoubleOrNull()
            FixedCameraRecord(
                id = "${z}_${x}_${y}_$idx",
                position = pos,
                kind = kind,
                speedLimitMph = pslMph,
                bearingDeg = dir,
            )
        }
    }

    /** Parses OSM `maxspeed` strings (`"65 mph"`, `"55"`, `"100 km/h"`, `"US:interstate"`) to m/s. */
    fun parseOsmMaxSpeedMps(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val s = raw.trim().lowercase()
        val match = Regex("""(\d+(?:\.\d+)?)""").find(s) ?: return null
        val value = match.groupValues[1].toDoubleOrNull() ?: return null
        if (value <= 0.0 || value > 250.0) return null
        return if (s.contains("mph")) {
            value / MPS_TO_MPH
        } else {
            // OSM default numeric unit without suffix is km/h
            value / MPS_TO_KPH
        }
    }

    private data class RawFeature(
        val geomType: Int,
        val tagIndices: List<Int>,
        val geometryInts: List<Int>,
    )

    private data class RawLayer(
        val name: String,
        val extent: Int,
        val keys: List<String>,
        val values: List<String>,
        val rawFeatures: List<RawFeature>,
    )

    private fun parseTileLayers(data: ByteArray): List<RawLayer> {
        val out = mutableListOf<RawLayer>()
        val pos = IntArray(1)
        while (pos[0] < data.size) {
            val tag = readVarint(data, pos).toInt()
            val fieldNum = tag ushr 3
            val wireType = tag and 0x7
            if (fieldNum == 3 && wireType == 2) {
                val len = readVarint(data, pos).toInt()
                val slice = data.copyOfRange(pos[0], (pos[0] + len).coerceAtMost(data.size))
                pos[0] += len
                parseLayer(slice)?.let { out.add(it) }
            } else {
                skipField(data, pos, wireType)
            }
        }
        return out
    }

    private fun parseLayer(data: ByteArray): RawLayer? {
        val pos = IntArray(1)
        var name = ""
        var extent = 4096
        val keys = mutableListOf<String>()
        val values = mutableListOf<String>()
        val features = mutableListOf<RawFeature>()

        while (pos[0] < data.size) {
            val tag = readVarint(data, pos).toInt()
            val fieldNum = tag ushr 3
            val wireType = tag and 0x7
            when {
                fieldNum == 1 && wireType == 2 -> name = readString(data, pos)
                fieldNum == 2 && wireType == 2 -> {
                    val len = readVarint(data, pos).toInt()
                    val slice = data.copyOfRange(pos[0], (pos[0] + len).coerceAtMost(data.size))
                    pos[0] += len
                    features.add(parseFeature(slice))
                }
                fieldNum == 3 && wireType == 2 -> keys.add(readString(data, pos))
                fieldNum == 4 && wireType == 2 -> {
                    val len = readVarint(data, pos).toInt()
                    val slice = data.copyOfRange(pos[0], (pos[0] + len).coerceAtMost(data.size))
                    pos[0] += len
                    values.add(parseValue(slice))
                }
                fieldNum == 5 && wireType == 0 -> extent = readVarint(data, pos).toInt().coerceAtLeast(256)
                else -> skipField(data, pos, wireType)
            }
        }
        return RawLayer(name, extent, keys, values, features)
    }

    private fun parseFeature(data: ByteArray): RawFeature {
        val pos = IntArray(1)
        var geomType = 0
        val tags = mutableListOf<Int>()
        val geom = mutableListOf<Int>()
        while (pos[0] < data.size) {
            val tag = readVarint(data, pos).toInt()
            val fieldNum = tag ushr 3
            val wireType = tag and 0x7
            when {
                fieldNum == 2 && wireType == 2 -> readPackedInts(data, pos, tags)
                fieldNum == 3 && wireType == 0 -> geomType = readVarint(data, pos).toInt()
                fieldNum == 4 && wireType == 2 -> readPackedInts(data, pos, geom)
                else -> skipField(data, pos, wireType)
            }
        }
        return RawFeature(geomType, tags, geom)
    }

    private fun parseValue(data: ByteArray): String {
        val pos = IntArray(1)
        while (pos[0] < data.size) {
            val tag = readVarint(data, pos).toInt()
            val fieldNum = tag ushr 3
            val wireType = tag and 0x7
            return when {
                fieldNum == 1 && wireType == 2 -> readString(data, pos)
                fieldNum == 4 && wireType == 0 -> readVarint(data, pos).toString()
                fieldNum == 5 && wireType == 0 -> readVarint(data, pos).toString()
                fieldNum == 6 && wireType == 0 -> zigZagDecode(readVarint(data, pos)).toString()
                fieldNum == 7 && wireType == 0 -> (readVarint(data, pos) != 0L).toString()
                else -> {
                    skipField(data, pos, wireType)
                    continue
                }
            }
        }
        return ""
    }

    private fun decodeGeometry(cmds: List<Int>, extent: Int, z: Int, tileX: Int, tileY: Int): List<GeoPoint> {
        val pts = mutableListOf<GeoPoint>()
        var idx = 0
        var cx = 0
        var cy = 0
        val n = (1 shl z).toDouble()

        while (idx < cmds.size) {
            val cmdInt = cmds[idx++]
            val cmdId = cmdInt and 0x7
            val count = cmdInt ushr 3
            if (cmdId == 1 || cmdId == 2) { // MoveTo or LineTo
                repeat(count) {
                    if (idx + 1 >= cmds.size) return pts
                    cx += zigZagDecode(cmds[idx++].toLong()).toInt()
                    cy += zigZagDecode(cmds[idx++].toLong()).toInt()
                    val lon = ((tileX + cx.toDouble() / extent) / n) * 360.0 - 180.0
                    val latRad = atan(sinh(PI * (1.0 - 2.0 * (tileY + cy.toDouble() / extent) / n)))
                    pts.add(GeoPoint(Math.toDegrees(latRad), lon))
                }
            }
        }
        return pts
    }

    private fun readPackedInts(data: ByteArray, pos: IntArray, dest: MutableList<Int>) {
        val len = readVarint(data, pos).toInt()
        val end = (pos[0] + len).coerceAtMost(data.size)
        while (pos[0] < end) {
            dest.add(readVarint(data, pos).toInt())
        }
    }

    private fun readString(data: ByteArray, pos: IntArray): String {
        val len = readVarint(data, pos).toInt()
        val end = (pos[0] + len).coerceAtMost(data.size)
        val s = String(data, pos[0], end - pos[0], Charsets.UTF_8)
        pos[0] = end
        return s
    }

    private fun skipField(data: ByteArray, pos: IntArray, wireType: Int) {
        when (wireType) {
            0 -> readVarint(data, pos)
            1 -> pos[0] += 8
            2 -> pos[0] += readVarint(data, pos).toInt()
            5 -> pos[0] += 4
            else -> pos[0] = data.size
        }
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

    private fun zigZagDecode(n: Long): Long = (n ushr 1) xor -(n and 1L)
}

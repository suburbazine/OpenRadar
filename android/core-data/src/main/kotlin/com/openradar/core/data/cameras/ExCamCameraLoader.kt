package com.openradar.core.data.cameras

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.threat.FixedCameraRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Locale

/**
 * Open `ExCam` / CSV / GeoJSON custom camera database loader.
 *
 * Supports all 13 enforcement camera categories:
 * speed_camera, red_light, combined, average_speed (section_start/end), alpr/flock,
 * lane_control, bus_lane, pedestrian, weight, height, overtaking, distance, multipurpose.
 */
object ExCamCameraLoader {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun loadFromFile(path: String): List<FixedCameraRecord> {
        val cleanedPath = path.trim().removePrefix("file://")
        if (cleanedPath.isEmpty()) return emptyList()
        val f = File(cleanedPath)
        if (!f.exists() || !f.isFile) return emptyList()
        return runCatching { parse(f.readText(Charsets.UTF_8)) }.getOrElse { emptyList() }
    }

    fun parse(rawText: String): List<FixedCameraRecord> {
        val cleaned = rawText.removePrefix("\uFEFF").trim()
        if (cleaned.isEmpty()) return emptyList()
        return if (cleaned.startsWith("{") || cleaned.startsWith("[")) {
            parseJsonOrGeoJson(cleaned)
        } else {
            parseCsv(cleaned)
        }
    }

    /**
     * Parses CSV / ExCam-style rows:
     *   - Header-aware (`lat,lon,type,speed,bearing` or `X,Y,TYPE,SPEED,DIRTYPE,DIRECTION`)
     *   - Headerless iGO / SpeedCam / ExCam format: `lon,lat,type,speed,dirType,bearing`
     */
    private fun parseCsv(text: String): List<FixedCameraRecord> {
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
        if (lines.isEmpty()) return emptyList()

        val firstCols = lines.first().split(',', ';', '\t').map { it.trim().lowercase(Locale.US) }
        val hasHeader = firstCols.any { it.contains("lat") || it == "x" || it == "y" || it.contains("type") }

        var latIdx = 1
        var lonIdx = 0
        var typeIdx = 2
        var speedIdx = 3
        var bearingIdx = 5

        if (hasHeader) {
            firstCols.forEachIndexed { idx, col ->
                when {
                    col == "lat" || col == "latitude" || col == "y" -> latIdx = idx
                    col == "lon" || col == "lng" || col == "longitude" || col == "x" -> lonIdx = idx
                    col == "type" || col == "camtype" || col == "kind" || col == "category" -> typeIdx = idx
                    col.contains("speed") || col == "limit" || col == "maxspeed" -> speedIdx = idx
                    (col == "direction" || col == "dir" || col == "bearing" || col == "angle") -> bearingIdx = idx
                }
            }
        }

        val startRow = if (hasHeader) 1 else 0
        val out = mutableListOf<FixedCameraRecord>()
        for (i in startRow until lines.size) {
            val cols = lines[i].split(',', ';', '\t').map { it.trim().trim('"') }
            val lat = cols.getOrNull(latIdx)?.toDoubleOrNull() ?: continue
            val lon = cols.getOrNull(lonIdx)?.toDoubleOrNull() ?: continue
            val pos = GeoPoint(lat, lon)
            if (!pos.isValid()) continue

            val rawKind = cols.getOrNull(typeIdx) ?: "1"
            val kind = normalizeCameraKind(rawKind)
            val spd = cols.getOrNull(speedIdx)?.toIntOrNull()?.takeIf { it in 5..140 }
            val bearing = cols.getOrNull(bearingIdx)?.toDoubleOrNull()?.takeIf { it in 0.0..360.0 }
            out.add(FixedCameraRecord("excam_$i", pos, kind, spd, bearing))
        }
        return out
    }

    private fun parseJsonOrGeoJson(raw: String): List<FixedCameraRecord> {
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
        val out = mutableListOf<FixedCameraRecord>()

        // GeoJSON FeatureCollection
        root["features"]?.jsonArray?.forEachIndexed { idx, el ->
            val feat = el as? JsonObject ?: return@forEachIndexed
            val coords = (feat["geometry"] as? JsonObject)?.get("coordinates")?.jsonArray ?: return@forEachIndexed
            if (coords.size < 2) return@forEachIndexed
            val lon = coords[0].jsonPrimitive.doubleOrNull ?: return@forEachIndexed
            val lat = coords[1].jsonPrimitive.doubleOrNull ?: return@forEachIndexed
            val props = feat["properties"] as? JsonObject ?: JsonObject(emptyMap())
            val kind = normalizeCameraKind(
                props["kind"]?.jsonPrimitive?.contentOrNull
                    ?: props["type"]?.jsonPrimitive?.contentOrNull
                    ?: "speed_camera",
            )
            val spd = props["speedLimitMph"]?.jsonPrimitive?.intOrNull
                ?: props["speed"]?.jsonPrimitive?.intOrNull
            val bearing = props["bearing"]?.jsonPrimitive?.doubleOrNull
            val pos = GeoPoint(lat, lon)
            if (pos.isValid()) out.add(FixedCameraRecord("excam_geo_$idx", pos, kind, spd, bearing))
        }

        // Plain `cameras[]` JSON array
        root["cameras"]?.jsonArray?.forEachIndexed { idx, el ->
            val obj = el as? JsonObject ?: return@forEachIndexed
            val lat = obj["lat"]?.jsonPrimitive?.doubleOrNull ?: return@forEachIndexed
            val lon = obj["lon"]?.jsonPrimitive?.doubleOrNull ?: return@forEachIndexed
            val pos = GeoPoint(lat, lon)
            if (!pos.isValid()) return@forEachIndexed
            val kind = normalizeCameraKind(obj["kind"]?.jsonPrimitive?.contentOrNull ?: obj["type"]?.jsonPrimitive?.contentOrNull ?: "speed_camera")
            val spd = obj["speedLimitMph"]?.jsonPrimitive?.intOrNull ?: obj["speed"]?.jsonPrimitive?.intOrNull
            val bearing = obj["bearing"]?.jsonPrimitive?.doubleOrNull
            out.add(FixedCameraRecord(obj["id"]?.jsonPrimitive?.contentOrNull ?: "excam_j_$idx", pos, kind, spd, bearing))
        }
        return out
    }

    /** Maps standard ExCam / iGO numeric codes or text identifiers to OpenRadar camera kinds. */
    fun normalizeCameraKind(raw: String): String {
        val s = raw.trim().lowercase(Locale.US)
        return when (s) {
            "1", "speed", "speed_camera", "fixed_speed" -> "speed_camera"
            "2", "combined", "red_light_speed", "speed_red_light" -> "combined"
            "3", "red_light", "traffic_signals", "rlc" -> "red_light"
            "4", "average_speed", "section", "section_start", "section_end" -> "average_speed"
            "5", "mobile", "mobile_speed" -> "speed_camera"
            "6", "alpr", "flock", "plate_reader", "anpr" -> "alpr"
            "7", "bus_lane", "bus" -> "bus_lane"
            "8", "pedestrian", "crosswalk" -> "pedestrian"
            "9", "lane_control", "lane" -> "lane_control"
            "10", "weight", "height", "weight_height" -> "weight"
            "11", "overtaking", "no_overtaking" -> "overtaking"
            "12", "distance", "tailgating" -> "distance"
            "13", "dummy" -> "speed_camera"
            else -> if (s.contains("alpr") || s.contains("flock")) "alpr"
            else if (s.contains("red")) "red_light"
            else if (s.contains("avg") || s.contains("section")) "average_speed"
            else "speed_camera"
        }
    }
}

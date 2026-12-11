package com.openradar.core.engine.geojson

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.rally.RallyCallout
import com.openradar.core.engine.rally.RallyCalloutCategory
import com.openradar.core.engine.rally.RallyPacenoteEngine
import java.util.Locale

/**
 * Fast, allocation-light GeoJSON builders for MapLibre GPU sources.
 * Updated directly inside the 60 FPS Choreographer frame pass so car puck,
 * range rings, and threat markers stay in 100% visual lockstep with the camera.
 */
object HudGeoJsonBuilder {

    fun buildDriverPuckFeature(pose: KinematicPose): String =
        String.format(
            Locale.US,
            """{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"Point","coordinates":[%.7f,%.7f]},"properties":{"bearing":%.2f,"speedMph":%.1f,"health":"%s"}}]}""",
            pose.position.lon,
            pose.position.lat,
            pose.bearingDeg,
            pose.speedMph,
            pose.health.name,
        )

    /**
     * Generates concentric geodesic rings around [center] as a single GPU LineString FeatureCollection.
     * Replaces expensive Google Maps remove()+addCircle() Binder IPC with zero-flicker GPU updates.
     */
    fun buildRangeRingsGeoJson(
        center: GeoPoint,
        radiiMeters: List<Double>,
        segments: Int = 64,
    ): String {
        val segCount = segments.coerceIn(16, 128)
        val sb = StringBuilder(radiiMeters.size * segCount * 24 + 128)
        sb.append("""{"type":"FeatureCollection","features":[""")
        radiiMeters.forEachIndexed { ringIdx, radiusM ->
            if (radiusM <= 0.0) return@forEachIndexed
            if (ringIdx > 0) sb.append(',')
            sb.append("""{"type":"Feature","properties":{"ringIndex":""")
            sb.append(ringIdx)
            sb.append(""","radiusM":""")
            sb.append(String.format(Locale.US, "%.1f", radiusM))
            sb.append("""},"geometry":{"type":"LineString","coordinates":[""")
            for (i in 0..segCount) {
                if (i > 0) sb.append(',')
                val angleDeg = (i % segCount) * (360.0 / segCount)
                val pt = center.offsetBy(radiusM, angleDeg)
                sb.append('[')
                sb.append(String.format(Locale.US, "%.6f", pt.lon))
                sb.append(',')
                sb.append(String.format(Locale.US, "%.6f", pt.lat))
                sb.append(']')
            }
            sb.append("]}}")
        }
        sb.append("]}")
        return sb.toString()
    }

    fun buildThreatsGeoJson(threats: List<MapThreat>): String {
        val spatialThreats = threats.filter { it.isSpatialMapThreat }
        val sb = StringBuilder(spatialThreats.size * 140 + 64)
        sb.append("""{"type":"FeatureCollection","features":[""")
        spatialThreats.forEachIndexed { idx, threat ->
            if (idx > 0) sb.append(',')
            sb.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":[""")
            sb.append(String.format(Locale.US, "%.6f,%.6f", threat.position.lon, threat.position.lat))
            sb.append("""]},"properties":{"id":""")
            sb.append(jsonQuote(threat.id))
            sb.append(""","kind":""")
            sb.append(jsonQuote(threat.kind.name))
            sb.append(""","severity":""")
            sb.append(jsonQuote(threat.severity.name))
            sb.append(""","title":""")
            sb.append(jsonQuote(threat.title))
            sb.append("}}")
        }
        sb.append("]}")
        return sb.toString()
    }

    fun buildLineStringGeoJson(points: List<GeoPoint>): String {
        if (points.size < 2) return """{"type":"FeatureCollection","features":[]}"""
        val sb = StringBuilder(points.size * 24 + 96)
        sb.append("""{"type":"FeatureCollection","features":[{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[""")
        points.forEachIndexed { idx, pt ->
            if (idx > 0) sb.append(',')
            sb.append('[')
            sb.append(String.format(Locale.US, "%.6f,%.6f", pt.lon, pt.lat))
            sb.append(']')
        }
        sb.append("]}}]}")
        return sb.toString()
    }

    fun buildDestinationPinGeoJson(dest: GeoPoint?, label: String = ""): String {
        if (dest == null || !dest.isValid()) return """{"type":"FeatureCollection","features":[]}"""
        return String.format(
            Locale.US,
            """{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"Point","coordinates":[%.6f,%.6f]},"properties":{"label":%s}}]}""",
            dest.lon,
            dest.lat,
            jsonQuote(label),
        )
    }

    fun buildRallyCalloutsGeoJson(
        callouts: List<RallyCallout>,
        currentSpeedMph: Double = 0.0,
    ): String {
        if (callouts.isEmpty()) return """{"type":"FeatureCollection","features":[]}"""
        val sb = StringBuilder(callouts.size * 180 + 64)
        sb.append("""{"type":"FeatureCollection","features":[""")
        callouts.forEachIndexed { idx, c ->
            if (idx > 0) sb.append(',')
            val isCurve = c.category == RallyCalloutCategory.CURVE
            val kind = if (isCurve) "CURVE" else "SIGN"
            val speedTier = if (isCurve) {
                RallyPacenoteEngine.evaluateTurnSpeedTier(currentSpeedMph, c)
            } else null
            val angleBucket = if (isCurve) {
                RallyPacenoteEngine.classifyTurnAngleBucket(c)
            } else null
            val iconId = if (isCurve && speedTier != null && angleBucket != null) {
                RallyPacenoteEngine.buildTurnArrowIconId(c.direction, angleBucket, speedTier)
            } else ""
            val tier = when {
                !isCurve && c.severityRank >= 5 -> "STOP"
                speedTier != null -> speedTier.name
                c.severityRank >= 4 -> "HIGH"
                c.severityRank >= 3 -> "MEDIUM"
                else -> "LOW"
            }
            sb.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":[""")
            sb.append(String.format(Locale.US, "%.6f,%.6f", c.position.lon, c.position.lat))
            sb.append("""]},"properties":{"kind":""")
            sb.append(jsonQuote(kind))
            sb.append(""","icon":""")
            sb.append(jsonQuote(iconId))
            sb.append(""","bearing":""")
            sb.append(String.format(Locale.US, "%.1f", c.entryBearingDeg))
            sb.append(""","tier":""")
            sb.append(jsonQuote(tier))
            sb.append("}}")
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun jsonQuote(value: String): String {
        val escaped = value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", " ")
        return "\"$escaped\""
    }
}

package com.openradar.core.engine.geojson

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.KinematicPose
import com.openradar.core.engine.model.MapThreat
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
        val sb = StringBuilder(threats.size * 140 + 64)
        sb.append("""{"type":"FeatureCollection","features":[""")
        threats.forEachIndexed { idx, threat ->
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

    private fun jsonQuote(value: String): String {
        val escaped = value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", " ")
        return "\"$escaped\""
    }
}

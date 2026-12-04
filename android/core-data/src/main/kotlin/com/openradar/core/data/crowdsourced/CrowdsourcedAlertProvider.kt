package com.openradar.core.data.crowdsourced

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.openradar.core.engine.manifest.CrowdsourcedSource
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.threat.CrowdsourcedAlertRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Pluggable Crowdsourced Police & Road Hazard Provider.
 *
 * Zero hardcoded proprietary endpoints:
 * 1. Polls user-supplied `manifest.crowdsourced.endpointUrl` (GeoJSON or alerts JSON) if configured.
 * 2. Listens for optional external plugin broadcasts (`com.openradar.action.CROWDSOURCED_ALERTS`
 *    — Sabre-compatible plugin pattern) when `allowExternalPlugins == true`.
 */
class CrowdsourcedAlertProvider(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build(),
) {
    private val pluginAlerts = LinkedHashMap<String, Pair<Long, CrowdsourcedAlertRecord>>()
    private var receiverRegistered = false
    private var registeredContext: Context? = null

    private val pluginReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val payload = intent?.getStringExtra(EXTRA_PAYLOAD_JSON) ?: return
            ingestExternalPluginJson(payload)
        }
    }

    @Synchronized
    fun registerExternalPluginReceiver(context: Context) {
        if (receiverRegistered) return
        val appCtx = context.applicationContext
        val filter = IntentFilter(ACTION_EXTERNAL_ALERTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appCtx.registerReceiver(pluginReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            appCtx.registerReceiver(pluginReceiver, filter)
        }
        registeredContext = appCtx
        receiverRegistered = true
    }

    @Synchronized
    fun unregisterExternalPluginReceiver() {
        if (!receiverRegistered) return
        runCatching { registeredContext?.unregisterReceiver(pluginReceiver) }
        registeredContext = null
        receiverRegistered = false
    }

    @Synchronized
    fun ingestExternalPluginJson(rawJson: String, nowMs: Long = System.currentTimeMillis()): Int {
        val parsed = parseCrowdsourcedJson(rawJson, nowMs)
        for (rec in parsed) {
            pluginAlerts[rec.id] = nowMs to rec
        }
        prunePluginAlerts(nowMs)
        return parsed.size
    }

    fun fetchAlerts(
        source: CrowdsourcedSource,
        driverPos: GeoPoint,
        radiusDeg: Double = 0.12,
        nowMs: Long = System.currentTimeMillis(),
    ): List<CrowdsourcedAlertRecord> {
        val merged = LinkedHashMap<String, CrowdsourcedAlertRecord>()

        // 1. User-supplied HTTP endpoint (if configured in manifest)
        val endpoint = source.endpointUrl?.takeIf { it.isNotBlank() }
        if (endpoint != null && driverPos.isValid()) {
            val url = endpoint
                .replace("{lat}", String.format(Locale.US, "%.5f", driverPos.lat))
                .replace("{lon}", String.format(Locale.US, "%.5f", driverPos.lon))
                .replace("{minLat}", String.format(Locale.US, "%.5f", driverPos.lat - radiusDeg))
                .replace("{maxLat}", String.format(Locale.US, "%.5f", driverPos.lat + radiusDeg))
                .replace("{minLon}", String.format(Locale.US, "%.5f", driverPos.lon - radiusDeg))
                .replace("{maxLon}", String.format(Locale.US, "%.5f", driverPos.lon + radiusDeg))

            runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "OpenRadar-Android/1.0")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string()
                        if (!body.isNullOrBlank()) {
                            parseCrowdsourcedJson(body, nowMs).forEach { merged[it.id] = it }
                        }
                    }
                }
            }
        }

        // 2. External plugin alerts (if enabled in manifest)
        if (source.allowExternalPlugins) {
            synchronized(this) {
                prunePluginAlerts(nowMs)
                pluginAlerts.values.forEach { (_, rec) -> merged[rec.id] = rec }
            }
        }
        return merged.values.toList()
    }

    private fun prunePluginAlerts(nowMs: Long, ttlMs: Long = 15 * 60_000L) {
        val it = pluginAlerts.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.first > ttlMs) it.remove()
        }
    }

    companion object {
        const val ACTION_EXTERNAL_ALERTS = "com.openradar.action.CROWDSOURCED_ALERTS"
        const val EXTRA_PAYLOAD_JSON = "payload_json"

        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * Parses BOTH:
         * - OpenRadar GeoJSON FeatureCollection (`features[]` with Point geometry + properties)
         * - Waze / Sabre-style JSON (`alerts[]` with `location.{x,y}` or `lat`/`lon`)
         */
        fun parseCrowdsourcedJson(
            rawJson: String,
            nowMs: Long = System.currentTimeMillis(),
        ): List<CrowdsourcedAlertRecord> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
            val out = mutableListOf<CrowdsourcedAlertRecord>()

            // Format A: GeoJSON FeatureCollection
            root["features"]?.jsonArray?.forEachIndexed { idx, el ->
                val feat = el as? JsonObject ?: return@forEachIndexed
                val geom = feat["geometry"] as? JsonObject ?: return@forEachIndexed
                val coords = geom["coordinates"]?.jsonArray ?: return@forEachIndexed
                if (coords.size < 2) return@forEachIndexed
                val lon = coords[0].jsonPrimitive.doubleOrNull ?: return@forEachIndexed
                val lat = coords[1].jsonPrimitive.doubleOrNull ?: return@forEachIndexed
                val props = feat["properties"] as? JsonObject ?: JsonObject(emptyMap())
                val rawType = props["kind"]?.jsonPrimitive?.contentOrNull
                    ?: props["type"]?.jsonPrimitive?.contentOrNull
                    ?: "HAZARD"
                val subtype = props["subtype"]?.jsonPrimitive?.contentOrNull
                val id = props["id"]?.jsonPrimitive?.contentOrNull
                    ?: feat["id"]?.jsonPrimitive?.contentOrNull
                    ?: "geo_$idx"
                val kind = mapThreatKind(rawType, subtype)
                val opposite = subtype?.contains("OTHER_SIDE", ignoreCase = true) == true ||
                    subtype?.contains("OPPOSITE", ignoreCase = true) == true
                val title = props["title"]?.jsonPrimitive?.contentOrNull
                    ?: formatTitle(kind, subtype, props["street"]?.jsonPrimitive?.contentOrNull)
                out.add(
                    CrowdsourcedAlertRecord(
                        id = id,
                        kind = kind,
                        position = GeoPoint(lat, lon),
                        title = title,
                        confidence = props["confidence"]?.jsonPrimitive?.intOrNull ?: 1,
                        reliability = props["reliability"]?.jsonPrimitive?.intOrNull ?: 5,
                        timestampMs = props["timestampMs"]?.jsonPrimitive?.longOrNull ?: nowMs,
                        oppositeSide = opposite,
                    ),
                )
            }

            // Format B: Alerts array (`alerts[]`)
            root["alerts"]?.jsonArray?.forEachIndexed { idx, el ->
                val obj = el as? JsonObject ?: return@forEachIndexed
                val loc = obj["location"] as? JsonObject
                val lat = obj["lat"]?.jsonPrimitive?.doubleOrNull
                    ?: loc?.get("y")?.jsonPrimitive?.doubleOrNull
                    ?: return@forEachIndexed
                val lon = obj["lon"]?.jsonPrimitive?.doubleOrNull
                    ?: loc?.get("x")?.jsonPrimitive?.doubleOrNull
                    ?: return@forEachIndexed
                val rawType = obj["type"]?.jsonPrimitive?.contentOrNull
                    ?: obj["kind"]?.jsonPrimitive?.contentOrNull
                    ?: "HAZARD"
                val subtype = obj["subtype"]?.jsonPrimitive?.contentOrNull
                val street = obj["street"]?.jsonPrimitive?.contentOrNull
                val kind = mapThreatKind(rawType, subtype)
                val opposite = subtype?.contains("OTHER_SIDE", ignoreCase = true) == true ||
                    subtype?.contains("OPPOSITE", ignoreCase = true) == true
                val id = obj["uuid"]?.jsonPrimitive?.contentOrNull
                    ?: obj["id"]?.jsonPrimitive?.contentOrNull
                    ?: "alert_$idx"
                val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: formatTitle(kind, subtype, street)
                out.add(
                    CrowdsourcedAlertRecord(
                        id = id,
                        kind = kind,
                        position = GeoPoint(lat, lon),
                        title = title,
                        confidence = obj["confidence"]?.jsonPrimitive?.intOrNull ?: 1,
                        reliability = obj["reliability"]?.jsonPrimitive?.intOrNull ?: 5,
                        timestampMs = obj["pubMillis"]?.jsonPrimitive?.longOrNull
                            ?: obj["timestampMs"]?.jsonPrimitive?.longOrNull
                            ?: nowMs,
                        oppositeSide = opposite,
                    ),
                )
            }
            return out
        }

        private fun mapThreatKind(raw: String, subtype: String? = null): ThreatKind {
            val u = raw.uppercase(Locale.US)
            val sub = (subtype ?: "").uppercase(Locale.US)
            return when {
                u in setOf("POLICE", "COP", "PATROL") -> ThreatKind.POLICE
                u in setOf("CAMERA", "SPEED_CAMERA", "RED_LIGHT") -> ThreatKind.CAMERA
                u == "ALPR" || u == "FLOCK" -> ThreatKind.ALPR
                u == "ACCIDENT" || sub.contains("ACCIDENT") -> ThreatKind.ACCIDENT
                sub.contains("POTHOLE") || u == "POTHOLE" -> ThreatKind.POTHOLE
                sub.contains("ROADKILL") || sub.contains("ANIMAL") || u == "ANIMAL" -> ThreatKind.ANIMAL
                sub.contains("STOPPED") || sub.contains("SHOULDER") -> ThreatKind.STOPPED_VEHICLE
                sub.contains("OBJECT") -> ThreatKind.OBJECT_ON_ROAD
                else -> ThreatKind.HAZARD
            }
        }

        private fun formatTitle(kind: ThreatKind, subtype: String?, street: String?): String {
            val base = when {
                kind == ThreatKind.POLICE && subtype?.contains("HIDING", ignoreCase = true) == true -> "Police Hidden"
                kind == ThreatKind.POLICE && subtype?.contains("OTHER_SIDE", ignoreCase = true) == true -> "Police (Opposite)"
                kind == ThreatKind.POLICE -> "Police Reported"
                kind == ThreatKind.ACCIDENT -> "Accident"
                kind == ThreatKind.ANIMAL -> "Animal / Roadkill"
                kind == ThreatKind.POTHOLE -> "Pothole"
                kind == ThreatKind.STOPPED_VEHICLE -> "Stopped Vehicle"
                kind == ThreatKind.OBJECT_ON_ROAD -> "Object on Road"
                else -> "Road Hazard"
            }
            return if (!street.isNullOrBlank()) "$base · $street" else base
        }
    }
}

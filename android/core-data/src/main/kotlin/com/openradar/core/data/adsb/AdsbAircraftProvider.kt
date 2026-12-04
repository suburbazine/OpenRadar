package com.openradar.core.data.adsb

import com.openradar.core.engine.manifest.AircraftSource
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.normalizeSignedDeltaDeg
import com.openradar.core.engine.threat.AircraftTrack
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Tracks rolling heading history per aircraft ICAO hex to detect orbiting / circling
 * surveillance aircraft (e.g., cumulative >= 210 deg turn over the last 90 seconds).
 */
class AircraftOrbitTracker(
    private val windowMs: Long = 90_000L,
    private val orbitTurnThresholdDeg: Double = 210.0,
) {
    private data class HeadingSample(val timeMs: Long, val trackDeg: Double)

    private val history = HashMap<String, ArrayDeque<HeadingSample>>()

    @Synchronized
    fun recordAndEvaluate(hex: String, trackDeg: Double?, nowMs: Long): Pair<Boolean, Double> {
        if (trackDeg == null || !trackDeg.isFinite()) return false to 0.0
        val q = history.getOrPut(hex) { ArrayDeque() }

        // Prune expired samples
        while (true) {
            val first = q.peekFirst() ?: break
            if ((nowMs - first.timeMs) <= windowMs) break
            q.pollFirst()
        }
        val last = q.peekLast()
        if (last == null || (nowMs - last.timeMs) >= 1_000L) {
            q.addLast(HeadingSample(nowMs, trackDeg))
        }

        // Periodically prune stale aircraft
        if (history.size > 400) {
            val it = history.entries.iterator()
            while (it.hasNext()) {
                val deque = it.next().value
                val newest = deque.peekLast()
                if (newest == null || (nowMs - newest.timeMs) > windowMs * 2) {
                    it.remove()
                }
            }
        }

        val firstSample = q.peekFirst()
        val lastSample = q.peekLast()
        if (q.size < 3 || firstSample == null || lastSample == null) return false to 0.0
        val spanMs = lastSample.timeMs - firstSample.timeMs
        var signedTurn = 0.0
        var prev: HeadingSample? = null
        for (s in q) {
            if (prev != null) {
                signedTurn += normalizeSignedDeltaDeg(prev.trackDeg, s.trackDeg)
            }
            prev = s
        }
        val orbiting = spanMs >= 12_000L && abs(signedTurn) >= orbitTurnThresholdDeg
        return orbiting to signedTurn
    }

    @Synchronized
    fun clear() {
        history.clear()
    }
}

/**
 * Live ADS-B Aircraft Provider supporting both open HTTP v2 polling (adsb.lol, airplanes.live,
 * or OpenRadar's Go relay) and optional low-latency WebSocket streaming.
 */
class AdsbAircraftProvider(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build(),
) {
    val orbitTracker = AircraftOrbitTracker()

    @Volatile
    private var activeWs: WebSocket? = null
    @Volatile
    private var activeWsUrl: String? = null

    fun fetchSnapshot(
        source: AircraftSource,
        driverPos: GeoPoint,
        distNm: Int = 25,
        nowMs: Long = System.currentTimeMillis(),
    ): List<AircraftTrack> {
        if (!driverPos.isValid()) return emptyList()
        val template = source.urlTemplate?.takeIf { it.isNotBlank() } ?: return emptyList()
        val url = template
            .replace("{lat}", String.format(Locale.US, "%.4f", driverPos.lat))
            .replace("{lon}", String.format(Locale.US, "%.4f", driverPos.lon))
            .replace("{distNm}", distNm.toString())
            .replace("{dist}", distNm.toString())

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "OpenRadar-Android/1.0")
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val body = resp.body?.string() ?: return@use emptyList()
                parseAdsbV2Json(body, nowMs, orbitTracker)
            }
        }.getOrElse { emptyList() }
    }

    @Synchronized
    fun ensureWebSocket(
        wsRelayUrl: String,
        driverPos: GeoPoint,
        distNm: Int = 25,
        onTracks: (List<AircraftTrack>) -> Unit,
    ) {
        if (activeWs != null && activeWsUrl == wsRelayUrl) {
            // Push updated coordinates to the Go relay over the existing socket
            val msg = String.format(Locale.US, """{"lat":%.4f,"lon":%.4f,"dist":%d}""", driverPos.lat, driverPos.lon, distNm)
            activeWs?.send(msg)
            return
        }
        disconnectWebSocket()
        val sep = if (wsRelayUrl.contains("?")) "&" else "?"
        val fullUrl = String.format(
            Locale.US,
            "%s%slat=%.4f&lon=%.4f&dist=%d",
            wsRelayUrl,
            sep,
            driverPos.lat,
            driverPos.lon,
            distNm,
        )
        activeWsUrl = wsRelayUrl
        val req = Request.Builder().url(fullUrl).build()
        activeWs = client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val tracks = runCatching {
                        parseAdsbV2Json(text, System.currentTimeMillis(), orbitTracker)
                    }.getOrNull() ?: return
                    onTracks(tracks)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (activeWs === webSocket) {
                        activeWs = null
                        activeWsUrl = null
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (activeWs === webSocket) {
                        activeWs = null
                        activeWsUrl = null
                    }
                }
            },
        )
    }

    @Synchronized
    fun disconnectWebSocket() {
        runCatching { activeWs?.close(1000, "closed") }
        activeWs = null
        activeWsUrl = null
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /** Parses adsb.lol / airplanes.live / readsb / OpenRadar relay v2 JSON payload. */
        fun parseAdsbV2Json(
            rawJson: String,
            nowMs: Long = System.currentTimeMillis(),
            orbitTracker: AircraftOrbitTracker? = null,
        ): List<AircraftTrack> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
            val arr = root["ac"]?.jsonArray ?: root["aircraft"]?.jsonArray ?: return emptyList()
            val out = ArrayList<AircraftTrack>(arr.size)

            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val hex = obj["hex"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val lat = obj["lat"]?.jsonPrimitive?.doubleOrNull ?: continue
                val lon = obj["lon"]?.jsonPrimitive?.doubleOrNull ?: continue
                val pos = GeoPoint(lat, lon)
                if (!pos.isValid()) continue

                val altBaroPrim = obj["alt_baro"]?.jsonPrimitive
                val altFeet = when {
                    altBaroPrim == null -> obj["alt_geom"]?.jsonPrimitive?.intOrNull
                    altBaroPrim.contentOrNull.equals("ground", ignoreCase = true) -> 0
                    else -> altBaroPrim.intOrNull ?: altBaroPrim.doubleOrNull?.toInt()
                        ?: obj["alt_geom"]?.jsonPrimitive?.intOrNull
                }
                val gs = obj["gs"]?.jsonPrimitive?.doubleOrNull
                val track = obj["track"]?.jsonPrimitive?.doubleOrNull
                val flight = obj["flight"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                val reg = obj["r"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                val cat = obj["category"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

                val (orbiting, turnDeg) = orbitTracker?.recordAndEvaluate(hex, track, nowMs) ?: (false to 0.0)
                out.add(
                    AircraftTrack(
                        hex = hex,
                        callsign = flight,
                        registration = reg,
                        position = pos,
                        altitudeFeet = altFeet,
                        groundSpeedKnots = gs,
                        trackDeg = track,
                        category = cat,
                        isOrbiting = orbiting,
                        cumulativeTurnDeg = turnDeg,
                    ),
                )
            }
            return out
        }
    }
}

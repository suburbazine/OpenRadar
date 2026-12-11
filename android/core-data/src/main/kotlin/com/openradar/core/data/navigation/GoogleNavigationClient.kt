package com.openradar.core.data.navigation

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.navigation.NavRoute
import com.openradar.core.engine.navigation.NavStep
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import com.openradar.core.engine.navigation.RouteTrafficInterval
import com.openradar.core.engine.navigation.RouteTrafficSpeed
import com.openradar.core.engine.navigation.SearchPlaceResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.UUID

/**
 * Pure OkHttp client & JSON parser for Google Maps Platform:
 *  - Routes API v2 (`computeRoutes`) with `TRAFFIC_AWARE_OPTIMAL` + `TRAFFIC_ON_POLYLINE`
 *  - Places API (New) (`places:searchText`) with proximity bias & minimal billing field mask
 *
 * IMPORTANT (Google Maps Platform Terms of Service §15.2):
 * Results from this client are strictly used when the Google Maps SDK surface is active.
 */
class GoogleNavigationClient(
    private val client: OkHttpClient,
    private val routesUrl: String = ROUTES_V2_ENDPOINT,
    private val placesUrl: String = PLACES_V1_SEARCH_ENDPOINT,
) {
    fun searchPlaces(
        query: String,
        near: GeoPoint?,
        apiKey: String,
        androidPackage: String? = null,
        androidCertSha1: String? = null,
    ): Result<List<SearchPlaceResult>> = runCatching {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@runCatching emptyList()
        val key = apiKey.trim()
        require(key.isNotEmpty()) { "Google Maps API key not configured" }

        val payload = buildJsonObject {
            put("textQuery", trimmed)
            put("maxResultCount", 6)
            put("languageCode", "en")
            if (near != null && near.isValid()) {
                put(
                    "locationBias",
                    buildJsonObject {
                        put(
                            "circle",
                            buildJsonObject {
                                put(
                                    "center",
                                    buildJsonObject {
                                        put("latitude", near.lat)
                                        put("longitude", near.lon)
                                    },
                                )
                                put("radius", 50_000.0)
                            },
                        )
                    },
                )
            }
        }

        val reqBuilder = Request.Builder()
            .url(placesUrl)
            .header("Content-Type", "application/json")
            .header("X-Goog-Api-Key", key)
            .header("X-Goog-FieldMask", PLACES_FIELD_MASK)
        androidPackage?.trim()?.takeIf { it.isNotEmpty() }?.let { reqBuilder.header("X-Android-Package", it) }
        androidCertSha1?.replace(":", "")?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }?.let {
            reqBuilder.header("X-Android-Cert", it)
        }
        val req = reqBuilder
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Google Places HTTP ${resp.code}${extractApiErrorMessage(body)}")
            }
            parsePlacesResponseJson(body, near)
        }
    }

    fun fetchDrivingRoute(
        origin: GeoPoint,
        destination: GeoPoint,
        destinationName: String,
        destinationSubtitle: String,
        apiKey: String,
        unitMetric: Boolean,
        androidPackage: String? = null,
        androidCertSha1: String? = null,
    ): Result<NavRoute> = runCatching {
        require(origin.isValid() && destination.isValid()) { "Origin or destination coordinates invalid" }
        val key = apiKey.trim()
        require(key.isNotEmpty()) { "Google Maps API key not configured" }

        val payload = buildJsonObject {
            put(
                "origin",
                buildJsonObject {
                    put(
                        "location",
                        buildJsonObject {
                            put(
                                "latLng",
                                buildJsonObject {
                                    put("latitude", origin.lat)
                                    put("longitude", origin.lon)
                                },
                            )
                        },
                    )
                },
            )
            put(
                "destination",
                buildJsonObject {
                    put(
                        "location",
                        buildJsonObject {
                            put(
                                "latLng",
                                buildJsonObject {
                                    put("latitude", destination.lat)
                                    put("longitude", destination.lon)
                                },
                            )
                        },
                    )
                },
            )
            put("travelMode", "DRIVE")
            put("routingPreference", "TRAFFIC_AWARE_OPTIMAL")
            put("polylineQuality", "HIGH_QUALITY")
            put("computeAlternativeRoutes", false)
            put("languageCode", "en-US")
            put("units", if (unitMetric) "METRIC" else "IMPERIAL")
            put(
                "extraComputations",
                buildJsonArray { add(JsonPrimitive("TRAFFIC_ON_POLYLINE")) },
            )
        }

        val reqBuilder = Request.Builder()
            .url(routesUrl)
            .header("Content-Type", "application/json")
            .header("X-Goog-Api-Key", key)
            .header("X-Goog-FieldMask", ROUTES_FIELD_MASK)
        androidPackage?.trim()?.takeIf { it.isNotEmpty() }?.let { reqBuilder.header("X-Android-Package", it) }
        androidCertSha1?.replace(":", "")?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }?.let {
            reqBuilder.header("X-Android-Cert", it)
        }
        val req = reqBuilder
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Google Routes HTTP ${resp.code}${extractApiErrorMessage(body)}")
            }
            parseGoogleRoutesJson(
                rawJson = body,
                fallbackDestination = destination,
                destinationName = destinationName,
                destinationSubtitle = destinationSubtitle,
            ) ?: error("No Google driving route found")
        }
    }

    companion object {
        const val ROUTES_V2_ENDPOINT = "https://routes.googleapis.com/directions/v2:computeRoutes"
        const val PLACES_V1_SEARCH_ENDPOINT = "https://places.googleapis.com/v1/places:searchText"

        // Minimal field masks to avoid unnecessary Enterprise/Atmosphere SKU billing
        private const val PLACES_FIELD_MASK =
            "places.id,places.displayName,places.formattedAddress,places.location"
        private const val ROUTES_FIELD_MASK =
            "routes.distanceMeters,routes.duration,routes.staticDuration," +
                "routes.polyline.encodedPolyline," +
                "routes.travelAdvisory.speedReadingIntervals," +
                "routes.legs.steps.distanceMeters,routes.legs.steps.staticDuration," +
                "routes.legs.steps.startLocation,routes.legs.steps.endLocation," +
                "routes.legs.steps.navigationInstruction"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        fun parsePlacesResponseJson(rawJson: String, near: GeoPoint?): List<SearchPlaceResult> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
            val arr = root["places"] as? JsonArray ?: return emptyList()
            val out = mutableListOf<SearchPlaceResult>()
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val loc = obj["location"] as? JsonObject ?: continue
                val lat = loc["latitude"]?.jsonPrimitive?.doubleOrNull ?: continue
                val lon = loc["longitude"]?.jsonPrimitive?.doubleOrNull ?: continue
                val displayObj = obj["displayName"] as? JsonObject
                val name = displayObj?.get("text")?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotBlank() } ?: "Destination"
                val addr = obj["formattedAddress"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val pt = GeoPoint(lat, lon)
                out += SearchPlaceResult(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString().take(8),
                    name = name,
                    subtitle = addr,
                    lat = lat,
                    lon = lon,
                    distanceMeters = near?.takeIf { it.isValid() }?.distanceMetersTo(pt),
                )
            }
            return out
        }

        fun parseGoogleRoutesJson(
            rawJson: String,
            fallbackDestination: GeoPoint,
            destinationName: String,
            destinationSubtitle: String = "",
        ): NavRoute? {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
            val routes = root["routes"] as? JsonArray ?: return null
            val firstRoute = routes.firstOrNull() as? JsonObject ?: return null

            val encoded = (firstRoute["polyline"] as? JsonObject)
                ?.get("encodedPolyline")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() } ?: return null
            val geometry = decodeEncodedPolyline(encoded)
            if (geometry.size < 2) return null

            val totalDist = firstRoute["distanceMeters"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val totalDur = parseProtobufDurationSeconds(firstRoute["duration"]?.jsonPrimitive?.contentOrNull)
            val staticDur = parseProtobufDurationSeconds(firstRoute["staticDuration"]?.jsonPrimitive?.contentOrNull)
                .takeIf { it > 0.0 } ?: totalDur

            val trafficIntervals = parseTrafficIntervals(
                (firstRoute["travelAdvisory"] as? JsonObject)?.get("speedReadingIntervals") as? JsonArray,
                geometry.lastIndex,
            )

            val legs = firstRoute["legs"] as? JsonArray ?: return null
            val steps = mutableListOf<NavStep>()
            var searchCursor = 0

            for (legEl in legs) {
                val legObj = legEl as? JsonObject ?: continue
                val legSteps = legObj["steps"] as? JsonArray ?: continue
                for (stepEl in legSteps) {
                    val stepObj = stepEl as? JsonObject ?: continue
                    val startPt = parseLatLng(stepObj["startLocation"] as? JsonObject) ?: geometry.getOrElse(searchCursor) { geometry.first() }
                    val navInstr = stepObj["navigationInstruction"] as? JsonObject
                    val rawManeuver = navInstr?.get("maneuver")?.jsonPrimitive?.contentOrNull
                    val rawInstructions = navInstr?.get("instructions")?.jsonPrimitive?.contentOrNull
                        ?.replace('\n', ' ')
                        ?.replace(Regex("\\s+"), " ")
                        ?.trim()
                        .orEmpty()

                    val maneuver = if (steps.isEmpty() && rawManeuver.isNullOrBlank()) {
                        NavManeuverType.DEPART
                    } else {
                        NavigationGuidanceEngine.mapGoogleManeuver(rawManeuver)
                    }
                    val roadName = extractRoadNameFromInstruction(rawInstructions)
                    val instruction = rawInstructions.ifBlank {
                        NavigationGuidanceEngine.buildHumanInstruction(maneuver, roadName)
                    }
                    val stepDist = stepObj["distanceMeters"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                    val stepDur = parseProtobufDurationSeconds(stepObj["staticDuration"]?.jsonPrimitive?.contentOrNull)

                    val matchedIdx = matchPointMonotonic(geometry, startPt, searchCursor)
                    searchCursor = matchedIdx

                    steps += NavStep(
                        index = steps.size,
                        maneuver = maneuver,
                        instruction = instruction,
                        roadName = roadName,
                        distanceMeters = stepDist,
                        durationSeconds = stepDur,
                        maneuverLocation = startPt,
                        routePointIndex = matchedIdx,
                    )
                }
            }

            if (steps.isEmpty()) return null

            // Append terminal ARRIVE step anchored to route end so final approach guidance triggers cleanly
            if (steps.last().maneuver != NavManeuverType.ARRIVE) {
                val endPt = geometry.last()
                steps += NavStep(
                    index = steps.size,
                    maneuver = NavManeuverType.ARRIVE,
                    instruction = "Arrive at ${destinationName.ifBlank { "destination" }}",
                    roadName = destinationName.ifBlank { "Destination" },
                    distanceMeters = 0.0,
                    durationSeconds = 0.0,
                    maneuverLocation = endPt,
                    routePointIndex = geometry.lastIndex,
                )
            }

            return NavRoute(
                id = UUID.randomUUID().toString().take(8),
                destinationName = destinationName.ifBlank { "Destination" },
                destinationSubtitle = destinationSubtitle,
                destination = geometry.lastOrNull() ?: fallbackDestination,
                geometry = geometry,
                steps = steps,
                totalDistanceMeters = totalDist.coerceAtLeast(1.0),
                totalDurationSeconds = totalDur.coerceAtLeast(1.0),
                provider = NavRoute.PROVIDER_GOOGLE,
                staticDurationSeconds = staticDur.coerceAtLeast(1.0),
                trafficIntervals = trafficIntervals,
            )
        }

        /** Standard Google Encoded Polyline Algorithm (precision 1e-5). */
        fun decodeEncodedPolyline(encoded: String): List<GeoPoint> {
            val len = encoded.length
            if (len == 0) return emptyList()
            val out = ArrayList<GeoPoint>(len / 4)
            var index = 0
            var lat = 0
            var lon = 0

            while (index < len) {
                var shift = 0
                var result = 0
                while (index < len) {
                    val b = encoded[index++].code - 63
                    result = result or ((b and 0x1F) shl shift)
                    shift += 5
                    if (b < 0x20) break
                }
                lat += if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)

                shift = 0
                result = 0
                while (index < len) {
                    val b = encoded[index++].code - 63
                    result = result or ((b and 0x1F) shl shift)
                    shift += 5
                    if (b < 0x20) break
                }
                lon += if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)

                out.add(GeoPoint(lat / 1e5, lon / 1e5))
            }
            return out
        }

        fun parseProtobufDurationSeconds(raw: String?): Double {
            if (raw.isNullOrBlank()) return 0.0
            val clean = raw.trim().removeSuffix("s").trim()
            return clean.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
        }

        internal fun extractRoadNameFromInstruction(instruction: String): String {
            if (instruction.isBlank()) return ""
            val primaryClause = instruction
                .substringBefore(" toward ")
                .substringBefore(" Pass by ")
                .substringBefore(" Destination ")
                .trim()
            val patterns = listOf(" onto ", " on ", " to stay on ", " via ", " to merge onto ")
            for (p in patterns) {
                val idx = primaryClause.indexOf(p, ignoreCase = true)
                if (idx >= 0) {
                    val after = primaryClause.substring(idx + p.length).trim().trimEnd('.', ',')
                    if (after.isNotBlank()) return after
                }
            }
            return primaryClause.take(44)
        }

        private fun parseLatLng(wrapper: JsonObject?): GeoPoint? {
            val latLng = (wrapper?.get("latLng") as? JsonObject) ?: wrapper ?: return null
            val lat = latLng["latitude"]?.jsonPrimitive?.doubleOrNull ?: return null
            val lon = latLng["longitude"]?.jsonPrimitive?.doubleOrNull ?: return null
            return GeoPoint(lat, lon)
        }

        private fun parseTrafficIntervals(arr: JsonArray?, maxIndex: Int): List<RouteTrafficInterval> {
            if (arr == null || maxIndex <= 0) return emptyList()
            val out = ArrayList<RouteTrafficInterval>(arr.size)
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val start = (obj["startPolylinePointIndex"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, maxIndex)
                val end = (obj["endPolylinePointIndex"]?.jsonPrimitive?.intOrNull ?: maxIndex).coerceIn(start, maxIndex)
                if (end <= start) continue
                val speed = when (obj["speed"]?.jsonPrimitive?.contentOrNull?.uppercase(Locale.US)) {
                    "SLOW" -> RouteTrafficSpeed.SLOW
                    "TRAFFIC_JAM" -> RouteTrafficSpeed.TRAFFIC_JAM
                    else -> RouteTrafficSpeed.NORMAL
                }
                out.add(RouteTrafficInterval(startPointIndex = start, endPointIndex = end, speed = speed))
            }
            return out
        }

        private fun matchPointMonotonic(geometry: List<GeoPoint>, target: GeoPoint, startIdx: Int): Int {
            var bestIdx = startIdx.coerceIn(0, geometry.lastIndex)
            var bestDist = Double.MAX_VALUE
            for (i in bestIdx until geometry.size) {
                val d = geometry[i].distanceMetersTo(target)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                } else if (bestDist < 18.0 && d > 90.0) {
                    break
                }
            }
            return bestIdx
        }

        private fun extractApiErrorMessage(body: String): String {
            val msg = runCatching {
                val root = json.parseToJsonElement(body).jsonObject
                (root["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
            }.getOrNull()
            return if (!msg.isNullOrBlank()) ": ${msg.take(80)}" else ""
        }
    }
}

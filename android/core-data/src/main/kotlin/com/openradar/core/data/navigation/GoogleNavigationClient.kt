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
    private val autocompleteUrl: String = PLACES_V1_AUTOCOMPLETE_ENDPOINT,
    private val placeDetailsBaseUrl: String = PLACES_V1_DETAILS_BASE,
) {
    fun searchPlaces(
        query: String,
        near: GeoPoint?,
        apiKey: String,
        androidPackage: String? = null,
        androidCertSha1: String? = null,
    ): Result<List<SearchPlaceResult>> = runCatching {
        val (cleanQuery, preferNearest) = normalizeSearchQuery(query)
        if (cleanQuery.length < 2) return@runCatching emptyList()
        val key = apiKey.trim()
        require(key.isNotEmpty()) { "Google Maps API key not configured" }

        val isAddress = looksLikeStreetAddress(cleanQuery)
        val useDistanceRank = !isAddress && near != null && near.isValid() &&
            (preferNearest || looksLikeGenericCategory(cleanQuery))

        if (isAddress) {
            // Hybrid rooftop address resolution:
            // Google `places:autocomplete` + Place Details resolves exact `premise` rooftops for
            // full addresses ("619 Oakwood Dr Starkville MS") where `places:searchText` can return
            // inaccurate interpolated `street_address` pins miles away, while `places:searchText`
            // provides strong local proximity matching when no city/state is spoken ("619 Oakwood Dr").
            val acRes = runCatching {
                searchPlacesAutocomplete(cleanQuery, near, key, androidPackage, androidCertSha1, maxPredictions = 3)
            }
            val textRes = runCatching {
                searchPlacesText(cleanQuery, near, key, androidPackage, androidCertSha1, rankByDistance = false)
            }
            val combined = buildList {
                acRes.getOrNull()?.let { addAll(it) }
                textRes.getOrNull()?.let { addAll(it) }
            }
            if (combined.isEmpty()) {
                textRes.exceptionOrNull()?.let { throw it }
                acRes.exceptionOrNull()?.let { throw it }
                return@runCatching emptyList()
            }
            return@runCatching mergeAndRankPlaceResults(cleanQuery, near, combined).take(6)
        }

        val textRes = runCatching {
            searchPlacesText(cleanQuery, near, key, androidPackage, androidCertSha1, rankByDistance = useDistanceRank)
        }
        val textList = textRes.getOrNull().orEmpty()
        if (textList.isNotEmpty()) {
            return@runCatching if (useDistanceRank) {
                deduplicatePlaces(textList).sortedBy { it.distanceMeters ?: Double.MAX_VALUE }.take(6)
            } else {
                mergeAndRankPlaceResults(cleanQuery, near, textList).take(6)
            }
        }
        val acList = runCatching {
            searchPlacesAutocomplete(cleanQuery, near, key, androidPackage, androidCertSha1, maxPredictions = 4)
        }.getOrNull().orEmpty()
        if (acList.isNotEmpty()) {
            return@runCatching mergeAndRankPlaceResults(cleanQuery, near, acList).take(6)
        }
        textRes.exceptionOrNull()?.let { throw it }
        emptyList()
    }

    private fun searchPlacesText(
        query: String,
        near: GeoPoint?,
        apiKey: String,
        androidPackage: String?,
        androidCertSha1: String?,
        rankByDistance: Boolean,
    ): List<SearchPlaceResult> {
        val payload = buildJsonObject {
            put("textQuery", query)
            put("maxResultCount", 6)
            put("languageCode", "en")
            if (rankByDistance && near != null && near.isValid()) {
                put("rankPreference", "DISTANCE")
            }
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
                                put("radius", if (rankByDistance) 25_000.0 else 50_000.0)
                            },
                        )
                    },
                )
            }
        }

        val req = buildGoogleRequest(
            url = placesUrl,
            apiKey = apiKey,
            fieldMask = PLACES_FIELD_MASK,
            androidPackage = androidPackage,
            androidCertSha1 = androidCertSha1,
        )
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Google Places HTTP ${resp.code}${extractApiErrorMessage(body)}")
            }
            return parsePlacesResponseJson(body, near)
        }
    }

    private fun searchPlacesAutocomplete(
        query: String,
        near: GeoPoint?,
        apiKey: String,
        androidPackage: String?,
        androidCertSha1: String?,
        maxPredictions: Int = 3,
    ): List<SearchPlaceResult> {
        val payload = buildJsonObject {
            put("input", query)
            put("languageCode", "en")
            if (near != null && near.isValid()) {
                put(
                    "origin",
                    buildJsonObject {
                        put("latitude", near.lat)
                        put("longitude", near.lon)
                    },
                )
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

        val acReq = buildGoogleRequest(
            url = autocompleteUrl,
            apiKey = apiKey,
            fieldMask = null,
            androidPackage = androidPackage,
            androidCertSha1 = androidCertSha1,
        )
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val placeIds = client.newCall(acReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Google Autocomplete HTTP ${resp.code}${extractApiErrorMessage(body)}")
            }
            parseAutocompletePlaceIds(body).take(maxPredictions)
        }
        if (placeIds.isEmpty()) return emptyList()

        val out = ArrayList<SearchPlaceResult>(placeIds.size)
        for (pid in placeIds) {
            val detailUrl = "${placeDetailsBaseUrl.trimEnd('/')}/$pid"
            val detReq = buildGoogleRequest(
                url = detailUrl,
                apiKey = apiKey,
                fieldMask = PLACE_DETAILS_FIELD_MASK,
                androidPackage = androidPackage,
                androidCertSha1 = androidCertSha1,
            )
                .get()
                .build()
            runCatching {
                client.newCall(detReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    parseSinglePlaceDetailsJson(resp.body?.string().orEmpty(), near)
                }
            }.getOrNull()?.let { out.add(it) }
        }
        return out
    }

    private fun buildGoogleRequest(
        url: String,
        apiKey: String,
        fieldMask: String?,
        androidPackage: String?,
        androidCertSha1: String?,
    ): Request.Builder {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("X-Goog-Api-Key", apiKey)
        if (!fieldMask.isNullOrBlank()) {
            reqBuilder.header("X-Goog-FieldMask", fieldMask)
        }
        androidPackage?.trim()?.takeIf { it.isNotEmpty() }?.let { reqBuilder.header("X-Android-Package", it) }
        androidCertSha1?.replace(":", "")?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }?.let {
            reqBuilder.header("X-Android-Cert", it)
        }
        return reqBuilder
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
        destinationPlaceId: String? = null,
    ): Result<NavRoute> = runCatching {
        require(origin.isValid() && destination.isValid()) { "Origin or destination coordinates invalid" }
        val key = apiKey.trim()
        require(key.isNotEmpty()) { "Google Maps API key not configured" }

        val cleanPlaceId = destinationPlaceId?.trim()?.takeIf { it.isNotEmpty() }
        val route = if (cleanPlaceId != null) {
            runCatching {
                executeRouteRequest(
                    origin = origin,
                    destination = destination,
                    destinationName = destinationName,
                    destinationSubtitle = destinationSubtitle,
                    destinationPlaceId = cleanPlaceId,
                    apiKey = key,
                    unitMetric = unitMetric,
                    androidPackage = androidPackage,
                    androidCertSha1 = androidCertSha1,
                )
            }.getOrElse {
                // Gracefully fall back to latLng if an older/cached placeId is rejected
                executeRouteRequest(
                    origin = origin,
                    destination = destination,
                    destinationName = destinationName,
                    destinationSubtitle = destinationSubtitle,
                    destinationPlaceId = null,
                    apiKey = key,
                    unitMetric = unitMetric,
                    androidPackage = androidPackage,
                    androidCertSha1 = androidCertSha1,
                )
            }
        } else {
            executeRouteRequest(
                origin = origin,
                destination = destination,
                destinationName = destinationName,
                destinationSubtitle = destinationSubtitle,
                destinationPlaceId = null,
                apiKey = key,
                unitMetric = unitMetric,
                androidPackage = androidPackage,
                androidCertSha1 = androidCertSha1,
            )
        }
        route
    }

    private fun executeRouteRequest(
        origin: GeoPoint,
        destination: GeoPoint,
        destinationName: String,
        destinationSubtitle: String,
        destinationPlaceId: String?,
        apiKey: String,
        unitMetric: Boolean,
        androidPackage: String?,
        androidCertSha1: String?,
    ): NavRoute {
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
            if (!destinationPlaceId.isNullOrBlank()) {
                put(
                    "destination",
                    buildJsonObject {
                        put("placeId", destinationPlaceId)
                    },
                )
            } else {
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
            }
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

        val req = buildGoogleRequest(
            url = routesUrl,
            apiKey = apiKey,
            fieldMask = ROUTES_FIELD_MASK,
            androidPackage = androidPackage,
            androidCertSha1 = androidCertSha1,
        )
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Google Routes HTTP ${resp.code}${extractApiErrorMessage(body)}")
            }
            return parseGoogleRoutesJson(
                rawJson = body,
                fallbackDestination = destination,
                destinationName = destinationName,
                destinationSubtitle = destinationSubtitle,
                destinationPlaceId = destinationPlaceId,
            ) ?: error("No Google driving route found")
        }
    }

    companion object {
        const val ROUTES_V2_ENDPOINT = "https://routes.googleapis.com/directions/v2:computeRoutes"
        const val PLACES_V1_SEARCH_ENDPOINT = "https://places.googleapis.com/v1/places:searchText"
        const val PLACES_V1_AUTOCOMPLETE_ENDPOINT = "https://places.googleapis.com/v1/places:autocomplete"
        const val PLACES_V1_DETAILS_BASE = "https://places.googleapis.com/v1/places"

        // Minimal Essentials SKU field masks (avoiding Enterprise/Atmosphere SKU billing)
        private const val PLACES_FIELD_MASK =
            "places.id,places.displayName,places.formattedAddress,places.location,places.types"
        private const val PLACE_DETAILS_FIELD_MASK =
            "id,displayName,formattedAddress,location,types"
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

        private val EXACT_PREMISE_TYPES = setOf(
            "premise",
            "subpremise",
            "establishment",
            "point_of_interest",
        )

        private val GENERIC_CATEGORY_HINTS = setOf(
            "gas", "gas station", "fuel", "coffee", "coffee shop", "rest area", "rest stop",
            "restaurant", "food", "fast food", "hotel", "motel", "pharmacy", "drugstore",
            "grocery", "supermarket", "hospital", "urgent care", "atm", "bank", "parking",
            "ev charger", "charger", "supercharger", "charging station", "car wash", "tire",
            "auto parts", "hardware", "convenience store", "truck stop", "travel center",
            "waffle house", "starbucks", "mcdonalds", "mcdonald's", "walmart", "target",
            "buc-ee's", "bucees", "love's", "loves", "pilot", "flying j", "chick-fil-a",
            "wendy's", "wendys", "taco bell", "subway", "shell", "chevron", "exxon", "bp",
        )

        private val STREET_ABBREV_MAP = mapOf(
            "drive" to "dr", "dr" to "dr",
            "street" to "st", "st" to "st",
            "road" to "rd", "rd" to "rd",
            "avenue" to "ave", "ave" to "ave",
            "boulevard" to "blvd", "blvd" to "blvd",
            "lane" to "ln", "ln" to "ln",
            "court" to "ct", "ct" to "ct",
            "circle" to "cir", "cir" to "cir",
            "parkway" to "pkwy", "pkwy" to "pkwy",
            "highway" to "hwy", "hwy" to "hwy",
            "trail" to "trl", "trl" to "trl",
            "place" to "pl", "pl" to "pl",
            "terrace" to "ter", "ter" to "ter",
            "north" to "n", "south" to "s", "east" to "e", "west" to "w",
            "northeast" to "ne", "northwest" to "nw", "southeast" to "se", "southwest" to "sw",
        )

        internal fun normalizeSearchQuery(raw: String): Pair<String, Boolean> {
            var q = raw.trim().replace(Regex("\\s+"), " ")
            var preferNearest = false
            val nearestPrefixes = listOf(
                "the nearest ",
                "the closest ",
                "nearest ",
                "closest ",
                "nearby ",
                "a nearby ",
                "find the nearest ",
                "find the closest ",
                "find nearest ",
                "find closest ",
                "find a ",
                "find ",
            )
            var changed = true
            while (changed) {
                changed = false
                val lower = q.lowercase(Locale.US)
                for (prefix in nearestPrefixes) {
                    if (lower.startsWith(prefix)) {
                        if (prefix.contains("near") || prefix.contains("clos")) {
                            preferNearest = true
                        }
                        q = q.substring(prefix.length).trim()
                        changed = true
                        break
                    }
                }
            }
            val lowerTail = q.lowercase(Locale.US)
            if (lowerTail.endsWith(" near me") || lowerTail.endsWith(" nearby")) {
                preferNearest = true
                q = q.replace(Regex("\\s+(near me|nearby)$", RegexOption.IGNORE_CASE), "").trim()
            }
            return q to preferNearest
        }

        internal fun looksLikeStreetAddress(query: String): Boolean =
            Regex("^\\d+[A-Za-z]?\\s+[A-Za-z0-9].*").matches(query.trim())

        internal fun looksLikeGenericCategory(query: String): Boolean {
            val lower = query.trim().lowercase(Locale.US)
            return lower in GENERIC_CATEGORY_HINTS
        }

        internal fun parseAutocompletePlaceIds(rawJson: String): List<String> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
            val suggestions = root["suggestions"] as? JsonArray ?: return emptyList()
            val ids = ArrayList<String>(suggestions.size)
            for (el in suggestions) {
                val obj = el as? JsonObject ?: continue
                val pred = obj["placePrediction"] as? JsonObject ?: continue
                val pid = pred["placeId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                if (pid !in ids) ids.add(pid)
            }
            return ids
        }

        internal fun parseSinglePlaceDetailsJson(rawJson: String, near: GeoPoint?): SearchPlaceResult? {
            val obj = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
            return parsePlaceObject(obj, near)
        }

        private fun parsePlaceObject(obj: JsonObject, near: GeoPoint?): SearchPlaceResult? {
            val loc = obj["location"] as? JsonObject ?: return null
            val lat = loc["latitude"]?.jsonPrimitive?.doubleOrNull ?: return null
            val lon = loc["longitude"]?.jsonPrimitive?.doubleOrNull ?: return null
            val displayObj = obj["displayName"] as? JsonObject
            val name = displayObj?.get("text")?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotBlank() } ?: "Destination"
            val addr = obj["formattedAddress"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val placeId = obj["id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val types = (obj["types"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase(Locale.US) }.orEmpty()
            val isPremise = types.any { it in EXACT_PREMISE_TYPES }
            val pt = GeoPoint(lat, lon)
            return SearchPlaceResult(
                id = placeId ?: UUID.randomUUID().toString().take(8),
                name = name,
                subtitle = addr,
                lat = lat,
                lon = lon,
                distanceMeters = near?.takeIf { it.isValid() }?.distanceMetersTo(pt),
                googlePlaceId = placeId,
                isExactPremise = isPremise,
            )
        }

        fun parsePlacesResponseJson(rawJson: String, near: GeoPoint?): List<SearchPlaceResult> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
            val arr = root["places"] as? JsonArray ?: return emptyList()
            val out = mutableListOf<SearchPlaceResult>()
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                parsePlaceObject(obj, near)?.let { out += it }
            }
            return out
        }

        /**
         * Merges and ranks Google Places results, deduplicating identical formatted addresses so an
         * exact rooftop `premise` pin ALWAYS replaces an interpolated `street_address` duplicate
         * (which Google `places:searchText` can misplace miles away on rural/suburban streets).
         */
        internal fun mergeAndRankPlaceResults(
            query: String,
            near: GeoPoint?,
            candidates: List<SearchPlaceResult>,
        ): List<SearchPlaceResult> {
            if (candidates.isEmpty()) return emptyList()
            val deduped = deduplicatePlaces(candidates)
            val isAddress = looksLikeStreetAddress(query)
            val queryTokens = tokenizeNormalized(query)
            val queryHouseNum = if (isAddress) queryTokens.firstOrNull { it.all(Char::isDigit) } else null
            // Tokens beyond house number & street suffix hint whether the user explicitly named a city/state
            val nonStreetTokens = queryTokens.filter { it != queryHouseNum && it !in STREET_ABBREV_MAP.values }

            return deduped.sortedWith(
                compareByDescending<SearchPlaceResult> { c ->
                    scorePlaceCandidate(c, isAddress, queryHouseNum, queryTokens, nonStreetTokens, near)
                }.thenBy { it.distanceMeters ?: Double.MAX_VALUE },
            )
        }

        private fun deduplicatePlaces(candidates: List<SearchPlaceResult>): List<SearchPlaceResult> {
            val kept = ArrayList<SearchPlaceResult>(candidates.size)
            for (cand in candidates) {
                val candAddrKey = normalizeAddressKey(cand.subtitle.ifBlank { cand.name })
                val existingIdx = kept.indexOfFirst { prev ->
                    val sameId = !cand.googlePlaceId.isNullOrBlank() && cand.googlePlaceId == prev.googlePlaceId
                    val sameAddr = candAddrKey.length >= 8 && candAddrKey == normalizeAddressKey(prev.subtitle.ifBlank { prev.name })
                    val nearSameName = prev.name.equals(cand.name, ignoreCase = true) &&
                        GeoPoint(prev.lat, prev.lon).distanceMetersTo(GeoPoint(cand.lat, cand.lon)) < 80.0
                    sameId || sameAddr || nearSameName
                }
                if (existingIdx < 0) {
                    kept.add(cand)
                } else {
                    val prev = kept[existingIdx]
                    val candBetter = when {
                        cand.isExactPremise && !prev.isExactPremise -> true
                        !cand.isExactPremise && prev.isExactPremise -> false
                        cand.googlePlaceId != null && prev.googlePlaceId == null -> true
                        else -> (cand.distanceMeters ?: Double.MAX_VALUE) < (prev.distanceMeters ?: Double.MAX_VALUE)
                    }
                    if (candBetter) {
                        kept[existingIdx] = cand
                    }
                }
            }
            return kept
        }

        private fun scorePlaceCandidate(
            cand: SearchPlaceResult,
            isAddress: Boolean,
            queryHouseNum: String?,
            queryTokens: List<String>,
            nonStreetTokens: List<String>,
            near: GeoPoint?,
        ): Int {
            var score = 0
            val candText = "${cand.name} ${cand.subtitle}"
            val candTokens = tokenizeNormalized(candText)
            val candTokenSet = candTokens.toSet()

            if (cand.isExactPremise) {
                score += 280
            }

            if (isAddress && queryHouseNum != null) {
                val candFirstNum = candTokens.firstOrNull { it.all(Char::isDigit) }
                score += when {
                    candFirstNum == queryHouseNum -> 500
                    queryHouseNum in candTokenSet -> 260
                    else -> -360
                }
            }

            var matchedTokens = 0
            for (tok in queryTokens) {
                if (tok.length >= 2 && tok in candTokenSet) {
                    score += 95
                    matchedTokens++
                }
            }

            val distKm = cand.distanceMeters?.div(1000.0)
            if (near != null && distKm != null && distKm.isFinite()) {
                // If user matched >= 3 distinct non-street words (e.g. "oakwood" + "starkville" + "ms"),
                // keep locality moderate so long road-trip cities still rank #1; otherwise strongly prefer local.
                val hasExplicitCityMatch = nonStreetTokens.size >= 3 && matchedTokens >= 3
                score += if (hasExplicitCityMatch) {
                    when {
                        distKm <= 80.0 -> 80
                        distKm <= 300.0 -> 35
                        else -> 0
                    }
                } else {
                    when {
                        distKm <= 25.0 -> 360
                        distKm <= 80.0 -> 240
                        distKm <= 200.0 -> 120
                        distKm <= 500.0 -> 20
                        else -> -260
                    }
                }
            }
            return score
        }

        private fun normalizeAddressKey(raw: String): String =
            raw.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()

        private fun tokenizeNormalized(raw: String): List<String> =
            normalizeAddressKey(raw)
                .split(" ")
                .filter { it.isNotEmpty() }
                .map { STREET_ABBREV_MAP[it] ?: it }

        fun parseGoogleRoutesJson(
            rawJson: String,
            fallbackDestination: GeoPoint,
            destinationName: String,
            destinationSubtitle: String = "",
            destinationPlaceId: String? = null,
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
                destination = if (fallbackDestination.isValid()) fallbackDestination else geometry.last(),
                geometry = geometry,
                steps = steps,
                totalDistanceMeters = totalDist.coerceAtLeast(1.0),
                totalDurationSeconds = totalDur.coerceAtLeast(1.0),
                provider = NavRoute.PROVIDER_GOOGLE,
                staticDurationSeconds = staticDur.coerceAtLeast(1.0),
                trafficIntervals = trafficIntervals,
                destinationPlaceId = destinationPlaceId,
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

package com.openradar.core.data.navigation

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.navigation.NavRoute
import com.openradar.core.engine.navigation.NavStep
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import com.openradar.core.engine.navigation.SearchPlaceResult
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
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.cos

/**
 * Provides destination geocoding (Nominatim + Photon fallback), turn-by-turn driving routing
 * via OSRM (configurable self-hosted or public endpoint), and local route caching for
 * zero-signal resilience.
 */
class NavigationDataRepository(
    private val cacheFile: File? = null,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build(),
) {
    private val googleClient = GoogleNavigationClient(client)

    fun searchPlacesGoogle(
        query: String,
        near: GeoPoint? = null,
        apiKey: String,
        androidPackage: String? = null,
        androidCertSha1: String? = null,
    ): Result<List<SearchPlaceResult>> = googleClient.searchPlaces(
        query = query,
        near = near,
        apiKey = apiKey,
        androidPackage = androidPackage,
        androidCertSha1 = androidCertSha1,
    )

    fun fetchGoogleDrivingRoute(
        origin: GeoPoint,
        destination: GeoPoint,
        destinationName: String,
        destinationSubtitle: String = "",
        apiKey: String,
        unitMetric: Boolean = false,
        androidPackage: String? = null,
        androidCertSha1: String? = null,
        destinationPlaceId: String? = null,
    ): Result<NavRoute> {
        val result = googleClient.fetchDrivingRoute(
            origin = origin,
            destination = destination,
            destinationName = destinationName,
            destinationSubtitle = destinationSubtitle,
            apiKey = apiKey,
            unitMetric = unitMetric,
            androidPackage = androidPackage,
            androidCertSha1 = androidCertSha1,
            destinationPlaceId = destinationPlaceId,
        )
        result.getOrNull()?.let { saveCachedRoute(it) }
        return result
    }

    fun searchPlaces(query: String, near: GeoPoint? = null): Result<List<SearchPlaceResult>> {
        val trimmed = query.trim()
        if (trimmed.length < 2) return Result.success(emptyList())

        // 1. Primary: OpenStreetMap Nominatim (proximity-biased when GPS is available)
        val nomResult = runCatching {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            val viewboxPart = if (near != null && near.isValid()) {
                val dLat = 0.65
                val dLon = (0.65 / cos(Math.toRadians(near.lat)).coerceAtLeast(0.2))
                String.format(
                    Locale.US,
                    "&viewbox=%.4f,%.4f,%.4f,%.4f",
                    near.lon - dLon,
                    near.lat + dLat,
                    near.lon + dLon,
                    near.lat - dLat,
                )
            } else ""
            val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&addressdetails=1&limit=6&q=$encoded$viewboxPart"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "OpenRadar-Android/1.1 (https://github.com/suburbazine/OpenRadar)")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Nominatim HTTP ${resp.code}")
                val body = resp.body?.string().orEmpty()
                parseNominatimJson(body, near)
            }
        }
        if (nomResult.isSuccess && nomResult.getOrNull()?.isNotEmpty() == true) {
            val filtered = rankAndFilterOsmResults(trimmed, near, nomResult.getOrNull().orEmpty())
            if (filtered.isNotEmpty()) return Result.success(filtered)
        }

        // 2. Fallback: Komoot Photon geocoder
        return runCatching {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            val bias = if (near != null && near.isValid()) {
                String.format(Locale.US, "&lat=%.5f&lon=%.5f", near.lat, near.lon)
            } else ""
            val url = "https://photon.komoot.io/api/?q=$encoded&limit=6$bias"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "OpenRadar-Android/1.1")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Search failed (HTTP ${resp.code})")
                val body = resp.body?.string().orEmpty()
                rankAndFilterOsmResults(trimmed, near, parsePhotonJson(body, near))
            }
        }
    }

    fun fetchDrivingRoute(
        origin: GeoPoint,
        destination: GeoPoint,
        destinationName: String,
        destinationSubtitle: String = "",
        osrmBaseUrl: String = DEFAULT_OSRM_BASE_URL,
    ): Result<NavRoute> = runCatching {
        require(origin.isValid() && destination.isValid()) { "Origin or destination coordinates invalid" }
        val base = osrmBaseUrl.trim().trimEnd('/').ifBlank { DEFAULT_OSRM_BASE_URL }
        val url = String.format(
            Locale.US,
            "%s/route/v1/driving/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson&steps=true",
            base,
            origin.lon,
            origin.lat,
            destination.lon,
            destination.lat,
        )
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "OpenRadar-Android/1.1")
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Routing failed (HTTP ${resp.code})")
            val body = resp.body?.string().orEmpty()
            val route = parseOsrmRouteJson(body, destination, destinationName, destinationSubtitle)
                ?: error("No drivable route found")
            saveCachedRoute(route)
            route
        }
    }

    fun saveCachedRoute(route: NavRoute?) {
        val file = cacheFile ?: return
        runCatching {
            if (route == null) {
                if (file.exists()) file.delete()
                return
            }
            file.parentFile?.mkdirs()
            val bytes = json.encodeToString(route).toByteArray(Charsets.UTF_8)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                FileOutputStream(file).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    fos.fd.sync()
                }
                tmp.delete()
            }
        }
    }

    fun loadCachedRoute(): NavRoute? {
        val file = cacheFile ?: return null
        if (!file.exists()) return null
        return runCatching {
            val raw = file.readText(Charsets.UTF_8).removePrefix("\uFEFF").trim()
            if (raw.isBlank()) null else json.decodeFromString<NavRoute>(raw)
        }.getOrNull()
    }

    companion object {
        const val DEFAULT_OSRM_BASE_URL = "https://router.project-osrm.org"

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

        /**
         * Guards OSM Nominatim/Photon fallback results against unrelated cross-country matches
         * (e.g. returning a hiking trail numbered "16" in New Hampshire for a local query).
         */
        internal fun rankAndFilterOsmResults(
            query: String,
            near: GeoPoint?,
            results: List<SearchPlaceResult>,
        ): List<SearchPlaceResult> {
            if (results.isEmpty()) return emptyList()
            val qTokens = query.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .split(Regex("\\s+"))
                .filter { it.length >= 2 }
            val hasMultiWord = qTokens.size >= 2
            val scored = results.mapNotNull { r ->
                val text = "${r.name} ${r.subtitle}".lowercase(Locale.US)
                val hits = qTokens.count { text.contains(it) }
                if (qTokens.isNotEmpty() && hits == 0) return@mapNotNull null
                // Reject bare numeric trail/milepost hits ("16") when user spoke a multi-word place
                if (hasMultiWord && r.name.all(Char::isDigit) && hits < 2) return@mapNotNull null
                val distKm = r.distanceMeters?.div(1000.0)
                val distBonus = when {
                    near == null || distKm == null || !distKm.isFinite() -> 0
                    distKm <= 50.0 -> 220
                    distKm <= 200.0 -> 120
                    distKm <= 500.0 -> 20
                    else -> -180
                }
                r to (hits * 120 + distBonus)
            }
            return scored
                .sortedWith(compareByDescending<Pair<SearchPlaceResult, Int>> { it.second }.thenBy { it.first.distanceMeters ?: Double.MAX_VALUE })
                .map { it.first }
        }

        fun parseNominatimJson(rawJson: String, near: GeoPoint?): List<SearchPlaceResult> {
            val arr = runCatching { json.parseToJsonElement(rawJson).jsonArray }.getOrNull() ?: return emptyList()
            val out = mutableListOf<SearchPlaceResult>()
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val lat = obj["lat"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: continue
                val lon = obj["lon"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: continue
                val displayName = obj["display_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val rawName = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val parts = displayName.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val primary = rawName.ifBlank { parts.firstOrNull() ?: "Destination" }
                val subtitle = parts.drop(if (parts.firstOrNull().equals(primary, ignoreCase = true)) 1 else 0)
                    .take(3)
                    .joinToString(", ")
                val pt = GeoPoint(lat, lon)
                out += SearchPlaceResult(
                    id = obj["place_id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString().take(8),
                    name = primary,
                    subtitle = subtitle,
                    lat = lat,
                    lon = lon,
                    distanceMeters = near?.takeIf { it.isValid() }?.distanceMetersTo(pt),
                )
            }
            return out
        }

        fun parsePhotonJson(rawJson: String, near: GeoPoint?): List<SearchPlaceResult> {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
            val features = root["features"]?.jsonArray ?: return emptyList()
            val out = mutableListOf<SearchPlaceResult>()
            for (el in features) {
                val feat = el as? JsonObject ?: continue
                val geom = feat["geometry"] as? JsonObject ?: continue
                val coords = geom["coordinates"]?.jsonArray ?: continue
                if (coords.size < 2) continue
                val lon = coords[0].jsonPrimitive.doubleOrNull ?: continue
                val lat = coords[1].jsonPrimitive.doubleOrNull ?: continue
                val props = feat["properties"] as? JsonObject ?: continue
                val name = props["name"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: listOfNotNull(
                        props["housenumber"]?.jsonPrimitive?.contentOrNull,
                        props["street"]?.jsonPrimitive?.contentOrNull,
                    ).joinToString(" ").ifBlank { "Destination" }
                val subtitle = listOfNotNull(
                    props["street"]?.jsonPrimitive?.contentOrNull?.takeIf { it != name },
                    props["city"]?.jsonPrimitive?.contentOrNull,
                    props["state"]?.jsonPrimitive?.contentOrNull,
                ).distinct().joinToString(", ")
                val pt = GeoPoint(lat, lon)
                out += SearchPlaceResult(
                    id = props["osm_id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString().take(8),
                    name = name,
                    subtitle = subtitle,
                    lat = lat,
                    lon = lon,
                    distanceMeters = near?.takeIf { it.isValid() }?.distanceMetersTo(pt),
                )
            }
            return out
        }

        fun parseOsrmRouteJson(
            rawJson: String,
            fallbackDestination: GeoPoint,
            destinationName: String,
            destinationSubtitle: String = "",
        ): NavRoute? {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
            val routes = root["routes"]?.jsonArray ?: return null
            val firstRoute = routes.firstOrNull() as? JsonObject ?: return null

            val totalDist = firstRoute["distance"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val totalDur = firstRoute["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val geomObj = firstRoute["geometry"] as? JsonObject
            val coordArr = geomObj?.get("coordinates")?.jsonArray ?: return null
            val geometry = ArrayList<GeoPoint>(coordArr.size)
            for (c in coordArr) {
                val pair = c.jsonArray
                if (pair.size >= 2) {
                    val lon = pair[0].jsonPrimitive.doubleOrNull ?: continue
                    val lat = pair[1].jsonPrimitive.doubleOrNull ?: continue
                    geometry.add(GeoPoint(lat, lon))
                }
            }
            if (geometry.size < 2) return null

            val legs = firstRoute["legs"]?.jsonArray ?: return null
            val steps = mutableListOf<NavStep>()
            var searchCursor = 0

            for (legEl in legs) {
                val legObj = legEl as? JsonObject ?: continue
                val legSteps = legObj["steps"]?.jsonArray ?: continue
                for (stepEl in legSteps) {
                    val stepObj = stepEl as? JsonObject ?: continue
                    val maneuverObj = stepObj["maneuver"] as? JsonObject ?: continue
                    val locArr = maneuverObj["location"]?.jsonArray
                    val mPt = if (locArr != null && locArr.size >= 2) {
                        GeoPoint(
                            lat = locArr[1].jsonPrimitive.doubleOrNull ?: geometry.last().lat,
                            lon = locArr[0].jsonPrimitive.doubleOrNull ?: geometry.last().lon,
                        )
                    } else geometry.last()

                    val mType = maneuverObj["type"]?.jsonPrimitive?.contentOrNull
                    val mMod = maneuverObj["modifier"]?.jsonPrimitive?.contentOrNull
                    val exitNum = maneuverObj["exit"]?.jsonPrimitive?.intOrNull
                    val navManeuver = NavigationGuidanceEngine.mapOsrmManeuver(mType, mMod)

                    val roadName = stepObj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        .ifBlank { stepObj["ref"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }
                    val stepDist = stepObj["distance"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                    val stepDur = stepObj["duration"]?.jsonPrimitive?.doubleOrNull ?: 0.0

                    // Find closest matching point monotonically along full geometry
                    var bestIdx = searchCursor
                    var bestD = Double.MAX_VALUE
                    for (i in searchCursor until geometry.size) {
                        val d = geometry[i].distanceMetersTo(mPt)
                        if (d < bestD) {
                            bestD = d
                            bestIdx = i
                        } else if (bestD < 15.0 && d > 80.0) {
                            break
                        }
                    }
                    searchCursor = bestIdx

                    steps += NavStep(
                        index = steps.size,
                        maneuver = navManeuver,
                        instruction = NavigationGuidanceEngine.buildHumanInstruction(navManeuver, roadName, exitNum),
                        roadName = roadName,
                        distanceMeters = stepDist,
                        durationSeconds = stepDur,
                        maneuverLocation = mPt,
                        routePointIndex = bestIdx,
                        roundaboutExit = exitNum,
                    )
                }
            }

            if (steps.isEmpty()) return null
            return NavRoute(
                id = UUID.randomUUID().toString().take(8),
                destinationName = destinationName.ifBlank { "Destination" },
                destinationSubtitle = destinationSubtitle,
                destination = geometry.lastOrNull() ?: fallbackDestination,
                geometry = geometry,
                steps = steps,
                totalDistanceMeters = totalDist.coerceAtLeast(1.0),
                totalDurationSeconds = totalDur.coerceAtLeast(1.0),
            )
        }
    }
}

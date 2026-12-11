package com.openradar.core.data

import com.openradar.core.data.navigation.GoogleNavigationClient
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.navigation.NavRoute
import com.openradar.core.engine.navigation.NavigationGuidanceEngine
import com.openradar.core.engine.navigation.RouteTrafficSpeed
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleNavigationClientTests {

    @Test
    fun decodeEncodedPolyline_matchesOfficialGoogleReferenceVector() {
        val pts = GoogleNavigationClient.decodeEncodedPolyline("_p~iF~ps|U_ulLnnqC_mqNvxq`@")
        assertEquals(3, pts.size)
        assertEquals(38.5, pts[0].lat, 1e-4)
        assertEquals(-120.2, pts[0].lon, 1e-4)
        assertEquals(40.7, pts[1].lat, 1e-4)
        assertEquals(-120.95, pts[1].lon, 1e-4)
        assertEquals(43.252, pts[2].lat, 1e-4)
        assertEquals(-126.453, pts[2].lon, 1e-4)
    }

    @Test
    fun parseGoogleRoutesJson_extractsTrafficIntervalsStepsAndDelay() {
        val raw = """
            {
              "routes": [
                {
                  "distanceMeters": 4825,
                  "duration": "660s",
                  "staticDuration": "420s",
                  "polyline": {
                    "encodedPolyline": "_p~iF~ps|U_ulLnnqC_mqNvxq`@"
                  },
                  "travelAdvisory": {
                    "speedReadingIntervals": [
                      { "startPolylinePointIndex": 0, "endPolylinePointIndex": 1, "speed": "SLOW" },
                      { "startPolylinePointIndex": 1, "endPolylinePointIndex": 2, "speed": "TRAFFIC_JAM" }
                    ]
                  },
                  "legs": [
                    {
                      "steps": [
                        {
                          "distanceMeters": 2200,
                          "staticDuration": "200s",
                          "startLocation": { "latLng": { "latitude": 38.5, "longitude": -120.2 } },
                          "endLocation": { "latLng": { "latitude": 40.7, "longitude": -120.95 } },
                          "navigationInstruction": {
                            "maneuver": "DEPART",
                            "instructions": "Head north on US-50 W"
                          }
                        },
                        {
                          "distanceMeters": 2625,
                          "staticDuration": "220s",
                          "startLocation": { "latLng": { "latitude": 40.7, "longitude": -120.95 } },
                          "endLocation": { "latLng": { "latitude": 43.252, "longitude": -126.453 } },
                          "navigationInstruction": {
                            "maneuver": "TURN_RIGHT",
                            "instructions": "Turn right onto I-80 E toward Reno"
                          }
                        }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val route = GoogleNavigationClient.parseGoogleRoutesJson(
            rawJson = raw,
            fallbackDestination = GeoPoint(43.252, -126.453),
            destinationName = "Reno",
        )
        assertNotNull(route)
        route!!
        assertEquals(NavRoute.PROVIDER_GOOGLE, route.provider)
        assertEquals(3, route.geometry.size)
        assertEquals(660.0, route.totalDurationSeconds, 0.01)
        assertEquals(420.0, route.staticDurationSeconds, 0.01)
        assertEquals(2, route.trafficIntervals.size)
        assertEquals(RouteTrafficSpeed.SLOW, route.trafficIntervals[0].speed)
        assertEquals(RouteTrafficSpeed.TRAFFIC_JAM, route.trafficIntervals[1].speed)

        // 2 driving steps + appended terminal ARRIVE step
        assertEquals(3, route.steps.size)
        assertEquals(NavManeuverType.DEPART, route.steps[0].maneuver)
        assertEquals(NavManeuverType.RIGHT, route.steps[1].maneuver)
        assertEquals("I-80 E", route.steps[1].roadName)
        assertEquals(NavManeuverType.ARRIVE, route.steps[2].maneuver)

        // Verify NavigationGuidanceEngine propagates live trafficDelaySeconds (660 - 420 = 240s at start)
        val guidance = NavigationGuidanceEngine()
        guidance.startRoute(route)
        val update = guidance.onPositionUpdate(
            pos = GeoPoint(38.5, -120.2),
            speedMps = 25.0,
            unitMetric = false,
            nowMs = 1_000_000L,
        )
        assertTrue("Expected >= 200s live traffic delay, got ${update.state.trafficDelaySeconds}", update.state.trafficDelaySeconds >= 200.0)
    }

    @Test
    fun parsePlacesResponseJson_andHttpHeadersVerified() {
        var capturedApiKey: String? = null
        var capturedFieldMask: String? = null
        var capturedAndroidPkg: String? = null
        var capturedAndroidCert: String? = null
        var capturedBody: String? = null

        val mockResponseJson = """
            {
              "places": [
                {
                  "id": "ChIJ123",
                  "displayName": { "text": "Hocking Hills State Park", "languageCode": "en" },
                  "formattedAddress": "19852 State Rte 664 S, Logan, OH 43138, USA",
                  "location": { "latitude": 39.4270, "longitude": -82.5356 }
                }
              ]
            }
        """.trimIndent()

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                capturedApiKey = req.header("X-Goog-Api-Key")
                capturedFieldMask = req.header("X-Goog-FieldMask")
                capturedAndroidPkg = req.header("X-Android-Package")
                capturedAndroidCert = req.header("X-Android-Cert")
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody = buf.readUtf8()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(mockResponseJson.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val gClient = GoogleNavigationClient(client)
        val res = gClient.searchPlaces(
            query = "Hocking Hills",
            near = GeoPoint(39.9612, -82.9988),
            apiKey = "TEST_KEY_123",
            androidPackage = "com.openradar.app",
            androidCertSha1 = "ce:db:e2:9d:09:49:d9:a4:94:1e:67:a8:2b:9c:05:c8:18:bf:c8:31",
        )
        assertTrue(res.isSuccess)
        val places = res.getOrThrow()
        assertEquals(1, places.size)
        assertEquals("Hocking Hills State Park", places[0].name)
        assertTrue(places[0].subtitle.contains("Logan, OH"))
        assertTrue((places[0].distanceMeters ?: 0.0) > 40_000.0)

        assertEquals("TEST_KEY_123", capturedApiKey)
        assertEquals("com.openradar.app", capturedAndroidPkg)
        assertEquals("CEDBE29D0949D9A4941E67A82B9C05C818BFC831", capturedAndroidCert)
        assertTrue(capturedFieldMask.orEmpty().contains("places.displayName"))
        assertTrue(capturedBody.orEmpty().contains("\"locationBias\""))
    }
}

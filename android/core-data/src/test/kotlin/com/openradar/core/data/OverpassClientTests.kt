package com.openradar.core.data

import com.openradar.core.data.offline.OfflineRegionPackStore
import com.openradar.core.data.overpass.OverpassClient
import com.openradar.core.data.rally.RallyCorridorProvider
import com.openradar.core.engine.model.GeoPoint
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class OverpassClientTests {

    @Test
    fun resolvesRegionalMirrorsByContinent() {
        assertEquals(OverpassClient.DRESEL_NA, OverpassClient.resolveRegionalMirror(GeoPoint(39.9612, -82.9988)))
        assertEquals(OverpassClient.DRESEL_EU, OverpassClient.resolveRegionalMirror(GeoPoint(48.8566, 2.3522)))
        assertEquals(OverpassClient.DRESEL_SA, OverpassClient.resolveRegionalMirror(GeoPoint(-23.5505, -46.6333)))
        assertEquals(OverpassClient.DRESEL_OC, OverpassClient.resolveRegionalMirror(GeoPoint(-33.8688, 151.2093)))
        assertEquals(OverpassClient.DRESEL_AS, OverpassClient.resolveRegionalMirror(GeoPoint(35.6762, 139.6503)))
        assertEquals(OverpassClient.DRESEL_AF, OverpassClient.resolveRegionalMirror(GeoPoint(-1.2921, 36.8219)))
    }

    @Test
    fun failsOverPastHttp502AndHttp200XmlRuntimeErrorThenSticksToHealthyMirror() {
        val requestedUrls = mutableListOf<String>()
        var capturedUserAgent: String? = null
        var capturedAccept: String? = null
        var capturedBody: String? = null

        val validJson = """
            {
              "version": 0.6,
              "elements": [
                {
                  "type": "way",
                  "id": 101,
                  "tags": { "highway": "primary", "name": "US 33", "maxspeed": "65 mph" },
                  "center": { "lat": 39.5, "lon": -82.5 }
                }
              ]
            }
        """.trimIndent()

        val xmlError200 = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html><head><title>OSM3S Response</title></head><body>
            <p><strong style="color:#FF0000">Error</strong>: runtime error: open64: 2 No such file or directory /opt/osm/db//osm3s_osm_base</p>
            </body></html>
        """.trimIndent()

        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                requestedUrls += url
                capturedUserAgent = req.header("User-Agent")
                capturedAccept = req.header("Accept")
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody = buf.readUtf8()

                when {
                    url.contains("mirror1") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(502).message("Bad Gateway")
                        .body("502 Gateway Timeout - server at capacity".toResponseBody("text/plain".toMediaType()))
                        .build()

                    url.contains("mirror2") -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(xmlError200.toResponseBody("text/html".toMediaType()))
                        .build()

                    else -> Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(validJson.toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        var now = 1_000_000L
        val client = OverpassClient(
            baseClient = fakeHttp,
            mirrorsOverride = listOf(
                "https://mirror1.example/api/interpreter",
                "https://mirror2.example/api/interpreter",
                "https://mirror3.example/api/interpreter",
            ),
            clockMs = { now },
        )

        val first = client.query("[out:json];node(1);out;", anchor = GeoPoint(39.5, -82.5)).getOrThrow()
        assertEquals("mirror3.example", first.mirrorHost)
        assertEquals(1, first.response.elements.size)
        assertEquals(3, requestedUrls.size)
        assertEquals(OverpassClient.USER_AGENT, capturedUserAgent)
        assertEquals("application/json", capturedAccept)
        assertTrue("Expected URL-encoded form body", capturedBody!!.startsWith("data=%5Bout%3Ajson%5D"))

        // Second call should go straight to sticky healthy mirror3 without retrying cooled-down mirror1/2
        requestedUrls.clear()
        now += 5_000L
        val second = client.query("[out:json];node(1);out;", anchor = GeoPoint(39.5, -82.5)).getOrThrow()
        assertEquals("mirror3.example", second.mirrorHost)
        assertEquals(listOf("https://mirror3.example/api/interpreter"), requestedUrls)
    }

    @Test
    fun rejectsOverpassJsonTimeoutRemarkAndHandlesUtf8BomOnFallbackMirror() {
        val remarkTimeout = """{"version":0.6,"remark":"runtime error: Query timed out in \"query\" at line 3 after 35 seconds.","elements":[]}"""
        val bomValidJson = "\uFEFF" + """{"version":0.6,"elements":[{"type":"node","id":7,"lat":39.5,"lon":-82.5,"tags":{"highway":"stop"}}]}"""

        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val body = if (req.url.toString().contains("slow")) remarkTimeout else bomValidJson
                Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val client = OverpassClient(
            baseClient = fakeHttp,
            mirrorsOverride = listOf(
                "https://slow.example/api/interpreter",
                "https://fast.example/api/interpreter",
            ),
        )

        val res = client.query("[out:json];node(1);out;").getOrThrow()
        assertEquals("fast.example", res.mirrorHost)
        assertEquals(1, res.response.elements.size)
        assertEquals(7L, res.response.elements.first().id)
    }

    @Test
    fun offlineRegionPackExcludesResidentialAbove10MiAndRetriesCompactArterialPackOnTimeout() {
        val capturedQueries = mutableListOf<String>()
        val attemptCounter = AtomicInteger(0)

        val arterialPayload = """
            {
              "elements": [
                {
                  "type": "way",
                  "id": 77,
                  "tags": { "highway": "secondary", "name": "SR 664", "maxspeed": "55 mph" },
                  "geometry": [
                    { "lat": 39.46, "lon": -82.53 },
                    { "lat": 39.47, "lon": -82.53 }
                  ]
                }
              ]
            }
        """.trimIndent()

        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedQueries += java.net.URLDecoder.decode(buf.readUtf8(), "UTF-8")

                if (attemptCounter.incrementAndGet() == 1) {
                    Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(504).message("Gateway Timeout")
                        .body("timeout".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(arterialPayload.toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        val overpass = OverpassClient(
            baseClient = fakeHttp,
            mirrorsOverride = listOf("https://only-mirror.example/api/interpreter"),
        )
        val tmpDir = Files.createTempDirectory("openradar_overpass_retry").toFile()
        try {
            val store = OfflineRegionPackStore(tmpDir, overpass)
            val pack = store.downloadRoadAndRallyPack(
                regionId = "r20",
                regionName = "Metro 20mi",
                center = GeoPoint(39.4614, -82.5356),
                radiusMiles = 20.0,
            ).getOrThrow()

            assertEquals(1, pack.roads.size)
            assertEquals(2, capturedQueries.size)
            // First 20-mile attempt should NOT include residential streets and should use compact `out tags geom qt;`
            assertFalse(capturedQueries[0].contains("residential"))
            assertTrue(capturedQueries[0].contains("unclassified"))
            assertTrue(capturedQueries[0].contains("out tags geom qt;"))
            // Fallback attempt drops `unclassified` to arterial/highways only
            assertFalse(capturedQueries[1].contains("unclassified"))
            assertTrue(capturedQueries[1].contains("tertiary"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun rallyCorridorProviderFailsOverToLiveMirrorAndBacksOffOnOutageUnlessForced() {
        val calls = AtomicInteger(0)
        val liveJson = """
            {
              "elements": [
                {
                  "type": "way",
                  "id": 202,
                  "tags": { "highway": "secondary", "name": "SR 374" },
                  "geometry": [
                    { "lat": 39.461, "lon": -82.535 },
                    { "lat": 39.462, "lon": -82.536 }
                  ]
                }
              ]
            }
        """.trimIndent()

        var failAll = true
        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                calls.incrementAndGet()
                val req = chain.request()
                if (failAll) {
                    Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(502).message("Bad Gateway")
                        .body("at capacity".toResponseBody("text/plain".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(liveJson.toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        val overpass = OverpassClient(
            baseClient = fakeHttp,
            mirrorsOverride = listOf("https://m1.example/api/interpreter"),
        )
        val provider = RallyCorridorProvider(offlineStore = null, overpassClient = overpass)
        val pos = GeoPoint(39.4614, -82.5356)

        // First failed call returns Offline (No Pack)
        val r1 = provider.fetchCorridor(pos, nowMs = 10_000L)
        assertEquals("Offline (No Pack)", r1.sourceLabel)
        assertEquals(1, calls.get())

        // Second call 5s later respects 20s failure backoff (0 extra network calls)
        val r2 = provider.fetchCorridor(pos, nowMs = 15_000L)
        assertEquals("Offline (No Pack)", r2.sourceLabel)
        assertEquals(1, calls.get())

        // Forced refresh (e.g. user toggles Rally or retries) bypasses backoff and loads live OSM corridor
        failAll = false
        val r3 = provider.fetchCorridor(pos, nowMs = 16_000L, forceRefresh = true)
        assertEquals("Live OSM Corridor", r3.sourceLabel)
        assertEquals(1, r3.segments.size)
        assertEquals(2, calls.get())
    }
}

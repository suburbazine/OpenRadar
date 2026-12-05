package com.openradar.core.data

import com.openradar.core.data.weather.WeatherTileResolver
import com.openradar.core.engine.manifest.WeatherSource
import com.openradar.core.engine.settings.RainbowWeatherLayer
import com.openradar.core.engine.settings.WeatherProviderMode
import com.openradar.core.engine.settings.WeatherSettings
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class RainbowWeatherTests {

    @Test
    fun parseRainbowSnapshot_handlesIntegerStringAndMalformedPayloads() {
        assertEquals(1791889800L, WeatherTileResolver.parseRainbowSnapshot("""{"snapshot":1791889800}"""))
        assertEquals(1791889800L, WeatherTileResolver.parseRainbowSnapshot("""{"snapshot":"1791889800"}"""))
        assertNull(WeatherTileResolver.parseRainbowSnapshot("""{"snapshot":0}"""))
        assertNull(WeatherTileResolver.parseRainbowSnapshot("""{"other":123}"""))
        assertNull(WeatherTileResolver.parseRainbowSnapshot("""not-json"""))
    }

    @Test
    fun buildRainbowTileUrl_formatsAllFourLayersForecastStepsAndColorSchemes() {
        val precip = WeatherTileResolver.buildRainbowTileUrl(
            snapshotSec = 1791889800L,
            layer = RainbowWeatherLayer.PRECIP,
            apiKey = "key+with/chars",
            colorScheme = 4,
            forecastOffsetSec = 1250, // rounds down to 1200 (20 min step)
        )
        assertEquals(
            "https://api.rainbow.ai/tiles/v1/precip/1791889800/1200/{z}/{x}/{y}?color=4&token=key%2Bwith%2Fchars",
            precip,
        )

        val global = WeatherTileResolver.buildRainbowTileUrl(
            snapshotSec = 1791889800L,
            layer = RainbowWeatherLayer.PRECIP_GLOBAL,
            apiKey = "abc123",
            colorScheme = 2,
            forecastOffsetSec = 99_999, // clamps to 14400
        )
        assertEquals(
            "https://api.rainbow.ai/tiles/v1/precip-global/1791889800/14400/{z}/{x}/{y}?color=2&token=abc123",
            global,
        )

        val radars = WeatherTileResolver.buildRainbowTileUrl(
            snapshotSec = 1791889800L,
            layer = RainbowWeatherLayer.RADARS,
            apiKey = "abc123",
            colorScheme = 1,
        )
        assertEquals(
            "https://api.rainbow.ai/tiles/v1/radars/1791889800/{z}/{x}/{y}?color=1&token=abc123",
            radars,
        )

        val clouds = WeatherTileResolver.buildRainbowTileUrl(
            snapshotSec = 1791889800L,
            layer = RainbowWeatherLayer.CLOUDS,
            apiKey = "abc123",
            colorScheme = 9,
        )
        assertEquals(
            "https://api.rainbow.ai/tiles/v1/clouds/1791889800/{z}/{x}/{y}?token=abc123",
            clouds,
        )
    }

    @Test
    fun resolveRainbow_fetchesSnapshotCachesForFiveMinutesAndHonorsForceRefresh() {
        val calls = AtomicInteger(0)
        val seenUrls = mutableListOf<String>()
        val fakeClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val idx = calls.incrementAndGet()
                seenUrls += req.url.toString()
                val snap = 1791889800L + (idx - 1) * 600L
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"snapshot":$snap}""".toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val resolver = WeatherTileResolver(client = fakeClient)
        val cfg = WeatherSettings(
            provider = WeatherProviderMode.RAINBOW_AI,
            rainbowApiKey = "my-rainbow-key",
            rainbowLayer = RainbowWeatherLayer.PRECIP,
            rainbowColorScheme = 2,
            rainbowForecastMinutes = 10,
        )

        val t0 = 1_700_000_000_000L
        val first = resolver.resolve(manifestSource = null, weatherSettings = cfg, nowMs = t0)
        assertTrue(first.isReady)
        assertEquals(9, first.maxZoom)
        assertEquals(1791889800L, first.snapshotEpochSec)
        assertEquals(
            "https://api.rainbow.ai/tiles/v1/precip/1791889800/600/{z}/{x}/{y}?color=2&token=my-rainbow-key",
            first.tileUrl,
        )
        assertEquals(1, calls.get())
        assertEquals(
            "https://api.rainbow.ai/tiles/v1/snapshot?layer=precip&token=my-rainbow-key",
            seenUrls.first(),
        )

        // Within 90s TTL: uses cached snapshot, zero extra HTTP calls
        val second = resolver.resolve(manifestSource = null, weatherSettings = cfg, nowMs = t0 + 45_000L)
        assertEquals(1, calls.get())
        assertEquals(1791889800L, second.snapshotEpochSec)

        // After 90s TTL (e.g. 2-min poll): automatically re-checks /snapshot for new 10-min frame
        val polled = resolver.resolve(manifestSource = null, weatherSettings = cfg, nowMs = t0 + 120_000L)
        assertEquals(2, calls.get())
        assertEquals(1791890400L, polled.snapshotEpochSec)
        assertTrue(polled.tileUrl!!.contains("/1791890400/600/"))

        // Force refresh bypasses cache immediately
        val forced = resolver.resolve(manifestSource = null, weatherSettings = cfg, nowMs = t0 + 125_000L, forceRefresh = true)
        assertEquals(3, calls.get())
        assertEquals(1791891000L, forced.snapshotEpochSec)
    }

    @Test
    fun verifyTileProbe_detectsHttp429QuotaExhaustionEvenWhenSnapshotReturns200() {
        val quotaClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url.toString()
                if (url.contains("/snapshot")) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"snapshot":1791889800}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(429)
                        .message("Too Many Requests")
                        .body("""{"error":"quota_exceeded"}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            })
            .build()

        val resolver = WeatherTileResolver(client = quotaClient)
        val cfg = WeatherSettings(
            provider = WeatherProviderMode.RAINBOW_AI,
            rainbowApiKey = "spent-quota-key",
            rainbowMaxZoom = 12,
        )
        val probed = resolver.resolve(null, cfg, forceRefresh = true, verifyTile = true)
        assertFalse(probed.isReady)
        assertNull(probed.tileUrl)
        assertNotNull(probed.errorMessage)
        assertTrue(probed.errorMessage!!.contains("429"))
        assertEquals(12, probed.maxZoom)
    }

    @Test
    fun resolveRainbow_surfacesMissingKeyAndAuthErrorsCleanly() {
        val calls = AtomicInteger(0)
        val authFailClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                calls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(401)
                    .message("Unauthorized")
                    .body("""{"statusCode":401,"message":"Access denied"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val resolver = WeatherTileResolver(client = authFailClient)

        // Blank API key returns immediately without making an HTTP request
        val missing = resolver.resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(provider = WeatherProviderMode.RAINBOW_AI, rainbowApiKey = "   "),
        )
        assertFalse(missing.isReady)
        assertNull(missing.tileUrl)
        assertTrue(missing.errorMessage!!.contains("API key required", ignoreCase = true))
        assertEquals(0, calls.get())

        // Invalid API key surfaces HTTP 401 message clearly
        val rejected = resolver.resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(provider = WeatherProviderMode.RAINBOW_AI, rainbowApiKey = "bad-key"),
        )
        assertFalse(rejected.isReady)
        assertNull(rejected.tileUrl)
        assertTrue(rejected.errorMessage!!.contains("401"))
        assertEquals(1, calls.get())
    }

    @Test
    fun resolveRainbow_manifestSourceInheritsPrivateSettingsKeyAndSurvivesTransientOutage() {
        val calls = AtomicInteger(0)
        val flakyClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                if (calls.incrementAndGet() == 1) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"snapshot":1791891000}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    throw IOException("Tunnel dropout")
                }
            })
            .build()

        val resolver = WeatherTileResolver(client = flakyClient)
        val sharedManifestWeather = WeatherSource(
            type = WeatherTileResolver.TYPE_RAINBOW_AI,
            urlTemplate = "",
            metadataUrl = "https://api.rainbow.ai/tiles/v1/snapshot?layer=radars",
            maxZoom = 7,
            apiKey = null, // Shared public manifest omits private key
            layer = "radars",
            colorScheme = 4,
        )
        val userSettings = WeatherSettings(
            provider = WeatherProviderMode.MANIFEST,
            rainbowApiKey = "private-user-key",
        )

        val t0 = 1_700_000_000_000L
        val ok = resolver.resolve(sharedManifestWeather, userSettings, nowMs = t0)
        assertTrue(ok.isReady)
        assertEquals(7, ok.maxZoom)
        assertEquals(
            "https://api.rainbow.ai/tiles/v1/radars/1791891000/{z}/{x}/{y}?color=4&token=private-user-key",
            ok.tileUrl,
        )

        // After 6 minutes (past 5-min TTL), transient network error falls back to recent valid snapshot
        val staleFallback = resolver.resolve(sharedManifestWeather, userSettings, nowMs = t0 + 6 * 60_000L)
        assertTrue(staleFallback.isReady)
        assertEquals(1791891000L, staleFallback.snapshotEpochSec)

        // Explicit manual refresh reports the network error directly
        val forcedErr = resolver.resolve(sharedManifestWeather, userSettings, nowMs = t0 + 6 * 60_000L, forceRefresh = true)
        assertFalse(forcedErr.isReady)
        assertNotNull(forcedErr.errorMessage)
        assertTrue(forcedErr.errorMessage!!.contains("Tunnel dropout"))
    }

    @Test
    fun providerModeIemNexrad_returnsHighZoomUsDopplerWithRotating5MinCacheBuster() {
        val resolver = WeatherTileResolver()
        val t0 = 1_760_000_000_000L
        val res1 = resolver.resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(provider = WeatherProviderMode.IEM_NEXRAD),
            nowMs = t0,
        )
        val res2 = resolver.resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(provider = WeatherProviderMode.IEM_NEXRAD),
            nowMs = t0 + 300_000L,
        )
        assertTrue(res1.isReady)
        assertEquals(12, res1.maxZoom)
        assertTrue(res1.tileUrl!!.startsWith("${WeatherTileResolver.IEM_NEXRAD_URL}?t="))
        assertTrue("NEXRAD tile URL must rotate every 5 min so parked tiles refresh", res1.tileUrl != res2.tileUrl)
    }
}

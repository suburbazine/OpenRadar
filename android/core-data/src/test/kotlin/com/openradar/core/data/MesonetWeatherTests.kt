package com.openradar.core.data

import com.openradar.core.data.weather.RadarSmoothingInterceptor
import com.openradar.core.data.weather.RadarTileSmoother
import com.openradar.core.data.weather.WeatherTileResolver
import com.openradar.core.engine.manifest.WeatherSource
import com.openradar.core.engine.settings.MesonetNexradLayer
import com.openradar.core.engine.settings.RadarSmoothingMode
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

class MesonetWeatherTests {

    @Test
    fun normalizeNexradSiteCode_stripsLeadingKAndRejectsInvalidInput() {
        assertEquals("ILN", WeatherTileResolver.normalizeNexradSiteCode("KILN"))
        assertEquals("ILN", WeatherTileResolver.normalizeNexradSiteCode(" iln "))
        assertEquals("CLE", WeatherTileResolver.normalizeNexradSiteCode("kcle"))
        assertNull(WeatherTileResolver.normalizeNexradSiteCode(""))
        assertNull(WeatherTileResolver.normalizeNexradSiteCode("   "))
        assertNull(WeatherTileResolver.normalizeNexradSiteCode("INVALID"))
        assertNull(WeatherTileResolver.normalizeNexradSiteCode("I-N"))
    }

    @Test
    fun resolveMesonetNexrad_buildsAllLayersWithRollingCacheBustersAndOptionalSingleSite() {
        val resolver = WeatherTileResolver()
        val t0 = 1_700_000_040_000L // 14166667 * 120s

        val mrms = resolver.resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(
                provider = WeatherProviderMode.IEM_NEXRAD,
                nexradLayer = MesonetNexradLayer.MRMS_L2_HSR,
                smoothingMode = RadarSmoothingMode.SMOOTH_4X,
            ),
            nowMs = t0,
        )
        assertTrue(mrms.isReady)
        assertEquals(10, mrms.maxZoom)
        assertTrue(mrms.tileUrl!!.startsWith("https://mesonet.agron.iastate.edu/cache/tile.py/1.0.0/q2-hsr-900913/{z}/{x}/{y}.png?t="))
        assertTrue(mrms.tileUrl!!.endsWith("&smooth=4x"))
        assertTrue(mrms.providerLabel.contains("MRMS L2 HSR"))
        assertTrue(mrms.providerLabel.contains("4x Smooth"))

        val mrmsRaw = resolver.resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(
                provider = WeatherProviderMode.IEM_NEXRAD,
                nexradLayer = MesonetNexradLayer.MRMS_L2_HSR,
                smoothingMode = RadarSmoothingMode.OFF,
            ),
            nowMs = t0,
        )
        assertEquals(12, mrmsRaw.maxZoom)
        assertFalse(mrmsRaw.tileUrl!!.contains("smooth="))

        val mrms8x = resolver.resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(
                provider = WeatherProviderMode.IEM_NEXRAD,
                nexradLayer = MesonetNexradLayer.MRMS_L2_HSR,
                smoothingMode = RadarSmoothingMode.SMOOTH_8X,
            ),
            nowMs = t0,
        )
        assertEquals(10, mrms8x.maxZoom)
        assertTrue(mrms8x.tileUrl!!.endsWith("&smooth=8x"))

        // 2 minutes later: cache-buster advances for MRMS L2 HSR
        val mrmsNext = resolver.resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(
                provider = WeatherProviderMode.IEM_NEXRAD,
                nexradLayer = MesonetNexradLayer.MRMS_L2_HSR,
            ),
            nowMs = t0 + 120_000L,
        )
        assertTrue(mrmsNext.tileUrl != mrms.tileUrl)

        val n0q = resolver.resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(
                provider = WeatherProviderMode.IEM_NEXRAD,
                nexradLayer = MesonetNexradLayer.NEXRAD_N0Q,
            ),
            nowMs = t0,
        )
        assertTrue(n0q.isReady)
        assertTrue(n0q.tileUrl!!.contains("/nexrad-n0q-900913/{z}/{x}/{y}.png?t="))

        val singleSite = resolver.resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(
                provider = WeatherProviderMode.IEM_NEXRAD,
                nexradLayer = MesonetNexradLayer.MRMS_L2_HSR,
                nexradSiteCode = "KILN",
            ),
            nowMs = t0,
        )
        assertTrue(singleSite.isReady)
        assertTrue(singleSite.tileUrl!!.contains("/ridge::ILN-N0B-0/{z}/{x}/{y}.png?t="))
        assertTrue(singleSite.providerLabel.contains("KILN"))
    }

    @Test
    fun legacyRainbowManifest_fallsBackCleanlyToMesonetL2Nexrad() {
        val resolver = WeatherTileResolver()
        val legacySource = WeatherSource(
            type = "rainbow_ai",
            urlTemplate = "https://api.rainbow.ai/tiles/v1/precip/{snapshot}/0/{z}/{x}/{y}",
            maxZoom = 12,
        )
        val res = resolver.resolve(
            manifestSource = legacySource,
            weatherSettings = WeatherSettings(provider = WeatherProviderMode.MANIFEST),
            nowMs = 1_700_000_000_000L,
        )
        assertTrue(res.isReady)
        assertTrue(res.tileUrl!!.contains("mesonet.agron.iastate.edu"))
        assertTrue(res.tileUrl!!.contains("q2-hsr-900913"))
    }

    @Test
    fun verifyTileProbe_validatesLivePngAndSurfacesHttpErrors() {
        val okClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "image/png")
                    .body(byteArrayOf(1, 2, 3).toResponseBody("image/png".toMediaType()))
                    .build()
            })
            .build()

        val okRes = WeatherTileResolver(client = okClient).resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(provider = WeatherProviderMode.IEM_NEXRAD),
            verifyTile = true,
        )
        assertTrue(okRes.isReady)
        assertNull(okRes.errorMessage)

        val errClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(503)
                    .message("Service Unavailable")
                    .body("busy".toResponseBody("text/plain".toMediaType()))
                    .build()
            })
            .build()

        val errRes = WeatherTileResolver(client = errClient).resolve(
            manifestSource = null,
            weatherSettings = WeatherSettings(provider = WeatherProviderMode.IEM_NEXRAD),
            verifyTile = true,
        )
        assertFalse(errRes.isReady)
        assertNotNull(errRes.errorMessage)
        assertTrue(errRes.errorMessage!!.contains("503"))
    }

    @Test
    fun radarTileSmoother_softensStepEdgeWithoutDarkAlphaFringingAndStripsUpstreamQueryParam() {
        // 32x32 image: left half solid bright green storm (#FF00FF00), right half transparent (#00000000)
        val w = 32
        val h = 32
        val raw = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                raw[y * w + x] = if (x < 16) 0xFF00FF00.toInt() else 0x00000000
            }
        }

        val smooth4 = RadarTileSmoother.smoothArgbPixels(raw, w, h, radiusPx = 4, passes = 2)
        val smooth8 = RadarTileSmoother.smoothArgbPixels(raw, w, h, radiusPx = 8, passes = 2)

        // Premultiplied alpha keeps feathered edge pixels pure green (G >= 245, R == 0, B == 0) — zero black halo!
        val edgePx4 = smooth4[16 * w + 17]
        val edgeA4 = (edgePx4 ushr 24) and 0xFF
        val edgeG4 = (edgePx4 ushr 8) and 0xFF
        val edgeR4 = (edgePx4 ushr 16) and 0xFF
        assertTrue("Expected semi-transparent smooth edge alpha, got $edgeA4", edgeA4 in 20..220)
        assertTrue("Expected pure green without dark fringing, got G=$edgeG4", edgeG4 >= 245)
        assertEquals(0, edgeR4)

        // 8x smoothing spreads feathering wider across the boundary than 4x
        val farAlpha4 = (smooth4[16 * w + 22] ushr 24) and 0xFF
        val farAlpha8 = (smooth8[16 * w + 22] ushr 24) and 0xFF
        assertTrue("8x smoothing should feather wider than 4x (8x=$farAlpha8, 4x=$farAlpha4)", farAlpha8 > farAlpha4)

        // Interceptor strips `smooth=8x` before sending upstream to CDN/tile server
        var upstreamUrlSeen = ""
        val client = OkHttpClient.Builder()
            .addInterceptor(RadarSmoothingInterceptor())
            .addInterceptor(Interceptor { chain ->
                upstreamUrlSeen = chain.request().url.toString()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "image/png")
                    .body(byteArrayOf(1, 2, 3).toResponseBody("image/png".toMediaType()))
                    .build()
            })
            .build()
        client.newCall(
            okhttp3.Request.Builder()
                .url("https://mesonet.agron.iastate.edu/cache/tile.py/1.0.0/q2-hsr-900913/10/275/387.png?t=100&smooth=8x")
                .build(),
        ).execute().close()
        assertFalse("Upstream URL must not contain smooth param", upstreamUrlSeen.contains("smooth="))
        assertTrue("Upstream URL must preserve cache bucket t=100", upstreamUrlSeen.contains("t=100"))
    }
}

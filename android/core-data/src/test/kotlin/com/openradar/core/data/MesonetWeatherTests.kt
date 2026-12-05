package com.openradar.core.data

import com.openradar.core.data.weather.WeatherTileResolver
import com.openradar.core.engine.manifest.WeatherSource
import com.openradar.core.engine.settings.MesonetNexradLayer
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
            ),
            nowMs = t0,
        )
        assertTrue(mrms.isReady)
        assertEquals(12, mrms.maxZoom)
        assertTrue(mrms.tileUrl!!.startsWith("https://mesonet.agron.iastate.edu/cache/tile.py/1.0.0/q2-hsr-900913/{z}/{x}/{y}.png?t="))
        assertTrue(mrms.providerLabel.contains("MRMS L2 HSR"))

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
}

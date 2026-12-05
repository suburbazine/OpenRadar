package com.openradar.core.data.weather

import com.openradar.core.engine.settings.RadarSmoothingMode
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.TimeUnit

/**
 * OkHttp Interceptor attached to MapLibre's HTTP stack (`HttpRequestUtil.setOkHttpClient`).
 *
 * Detects OpenRadar's `smooth=4x` / `smooth=8x` query parameter on weather radar tile URLs:
 * 1. Strips the `smooth` parameter before forwarding upstream so CDN/tile servers see clean URLs
 *    while MapLibre's local tile cache keys separately per smoothing level.
 * 2. Applies fast premultiplied-alpha Gaussian smoothing to returned PNG radar tiles.
 * 3. Leaves all non-radar requests (vector basemaps, DEM terrain, fonts, sprites) completely untouched.
 */
class RadarSmoothingInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalReq = chain.request()
        val smoothParam = originalReq.url.queryParameter(QUERY_PARAM_SMOOTH)
            ?: return chain.proceed(originalReq)

        val radiusPx = radiusForParam(smoothParam)

        // Strip `smooth` param upstream so third-party tile servers & CDNs stay cache-friendly
        val cleanUrl = originalReq.url.newBuilder()
            .removeAllQueryParameters(QUERY_PARAM_SMOOTH)
            .build()
        val cleanReq = originalReq.newBuilder().url(cleanUrl).build()

        val response = chain.proceed(cleanReq)
        if (radiusPx <= 0 || !response.isSuccessful) return response

        val contentType = response.header("Content-Type").orEmpty()
        if (contentType.isNotBlank() && !contentType.contains("image", ignoreCase = true)) {
            return response
        }

        val rawBytes = response.body?.bytes() ?: return response
        val smoothedBytes = runCatching {
            RadarTileSmoother.smoothPngBytes(rawBytes, radiusPx)
        }.getOrDefault(rawBytes)

        return response.newBuilder()
            .body(smoothedBytes.toResponseBody("image/png".toMediaType()))
            .removeHeader("Content-Length")
            .header("Content-Length", smoothedBytes.size.toString())
            .build()
    }

    companion object {
        const val QUERY_PARAM_SMOOTH = "smooth"

        fun radiusForParam(raw: String?): Int = when (raw?.trim()?.lowercase()) {
            RadarSmoothingMode.SMOOTH_4X.queryTag -> RadarSmoothingMode.SMOOTH_4X.blurRadiusPx
            RadarSmoothingMode.SMOOTH_8X.queryTag -> RadarSmoothingMode.SMOOTH_8X.blurRadiusPx
            else -> 0
        }

        /** Builds a MapLibre-ready OkHttpClient with high tile concurrency + radar smoothing interceptor. */
        fun createMapLibreClient(): OkHttpClient {
            val dispatcher = Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 20
            }
            return OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .addInterceptor(RadarSmoothingInterceptor())
                .build()
        }
    }
}

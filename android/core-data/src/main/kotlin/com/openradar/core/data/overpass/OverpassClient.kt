package com.openradar.core.data.overpass

import com.openradar.core.engine.model.GeoPoint
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@Serializable
data class OverpassResponseDto(
    val remark: String? = null,
    val elements: List<OverpassElementDto> = emptyList(),
)

@Serializable
data class OverpassElementDto(
    val type: String = "",
    val id: Long = 0L,
    val lat: Double? = null,
    val lon: Double? = null,
    val center: OverpassGeomPtDto? = null,
    val tags: Map<String, String>? = null,
    val geometry: List<OverpassGeomPtDto>? = null,
)

@Serializable
data class OverpassGeomPtDto(
    val lat: Double = Double.NaN,
    val lon: Double = Double.NaN,
)

data class OverpassQueryResult(
    val mirrorUrl: String,
    val mirrorHost: String,
    val response: OverpassResponseDto,
)

/**
 * Resilient multi-mirror Overpass API client shared across offline road/rally pack downloads,
 * live Rally Co-Pilot corridors, and live road/Posted Speed Limit fallback lookups.
 *
 * Key reliability guarantees:
 * 1. Never relies on a single overloaded endpoint (`overpass-api.de` regularly returns HTTP 502
 *    "at capacity" or drops connections). Automatically routes to continent-matched mirrors
 *    (`ovp.dresel.systems`) plus global public mirrors (`private.coffee`, `overpass-api.de`, `maps.vk.com`).
 * 2. Properly URL-encodes Overpass QL via [FormBody] with a descriptive `User-Agent` and `Accept: application/json`.
 * 3. Detects silent HTTP-200 XML/HTML `OSM3S Response` runtime error pages and JSON `"remark"`
 *    server errors, puts unhealthy mirrors on temporary cooldown, and fails over immediately.
 * 4. Streams JSON directly from OkHttp's byte stream into compact DTOs without allocating huge
 *    intermediate strings or DOM trees.
 */
class OverpassClient(
    private val baseClient: OkHttpClient = defaultOkHttpClient(),
    private val mirrorsOverride: List<String>? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastHealthyMirror: String? = null

    @Volatile
    var customEndpointUrl: String? = null

    fun candidateMirrorsFor(anchor: GeoPoint?): List<String> {
        val raw = LinkedHashSet<String>()
        customEndpointUrl?.trim()
            ?.takeIf { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
            ?.let { raw.add(it) }

        if (!mirrorsOverride.isNullOrEmpty()) {
            mirrorsOverride.forEach { raw.add(it) }
        } else {
            resolveRegionalMirror(anchor)?.let { raw.add(it) }
            GLOBAL_MIRRORS.forEach { raw.add(it) }
        }

        val now = clockMs()
        val ordered = raw.toList()
        val healthy = ordered.filter { (cooldownUntilMs[it] ?: 0L) <= now }.toMutableList()
        val cooling = ordered
            .filter { (cooldownUntilMs[it] ?: 0L) > now }
            .sortedBy { cooldownUntilMs[it] ?: Long.MAX_VALUE }

        // Promote sticky last-healthy mirror to the front so subsequent queries succeed on the first try
        val sticky = lastHealthyMirror
        if (sticky != null && healthy.remove(sticky)) {
            healthy.add(0, sticky)
        }
        return healthy + cooling
    }

    @OptIn(ExperimentalSerializationApi::class)
    fun query(
        overpassQl: String,
        anchor: GeoPoint? = null,
        connectTimeoutSec: Int = 10,
        readTimeoutSec: Int = 30,
        onMirrorAttempt: ((mirrorHost: String) -> Unit)? = null,
    ): Result<OverpassQueryResult> {
        val candidates = candidateMirrorsFor(anchor)
        if (candidates.isEmpty()) {
            return Result.failure(IllegalStateException("No Overpass API endpoints configured"))
        }

        val callClient = baseClient.newBuilder()
            .connectTimeout(connectTimeoutSec.toLong().coerceAtLeast(3L), TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec.toLong().coerceAtLeast(5L), TimeUnit.SECONDS)
            .callTimeout((connectTimeoutSec + readTimeoutSec + 5).toLong(), TimeUnit.SECONDS)
            .build()

        val formBody = FormBody.Builder()
            .add("data", overpassQl)
            .build()

        val errors = mutableListOf<String>()

        for (url in candidates) {
            val host = hostOf(url)
            onMirrorAttempt?.invoke(host)

            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .post(formBody)
                .build()

            val attempt = runCatching {
                callClient.newCall(req).execute().use { resp ->
                    val code = resp.code
                    if (!resp.isSuccessful) {
                        val cooldown = when (code) {
                            429 -> COOLDOWN_RATE_LIMIT_MS
                            403, 406 -> COOLDOWN_FORBIDDEN_MS
                            else -> COOLDOWN_UNAVAILABLE_MS
                        }
                        markCooldown(url, cooldown)
                        throw MirrorAttemptException("HTTP $code")
                    }

                    val body = resp.body ?: run {
                        markCooldown(url, COOLDOWN_UNAVAILABLE_MS)
                        throw MirrorAttemptException("empty response")
                    }

                    val buffered = BufferedInputStream(body.byteStream(), 16 * 1024)
                    val firstNonWs = peekFirstNonWhitespaceByte(buffered)
                    if (firstNonWs != '{'.code) {
                        val preview = readSnippet(buffered, 600)
                        val detail = extractHtmlOrXmlError(preview) ?: "non-JSON response"
                        markCooldown(url, COOLDOWN_UNAVAILABLE_MS)
                        throw MirrorAttemptException(detail)
                    }

                    val parsed = json.decodeFromStream<OverpassResponseDto>(buffered)
                    val remark = parsed.remark?.trim().orEmpty()
                    if (remark.isNotEmpty() && isFatalOverpassRemark(remark)) {
                        markCooldown(url, COOLDOWN_REMARK_ERROR_MS)
                        throw MirrorAttemptException(remark.take(100))
                    }

                    lastHealthyMirror = url
                    cooldownUntilMs.remove(url)
                    OverpassQueryResult(
                        mirrorUrl = url,
                        mirrorHost = host,
                        response = parsed,
                    )
                }
            }

            if (attempt.isSuccess) {
                return attempt
            } else {
                val err = attempt.exceptionOrNull()
                if (err !is MirrorAttemptException) {
                    markCooldown(url, COOLDOWN_UNAVAILABLE_MS)
                }
                val brief = err?.message?.take(80) ?: err?.javaClass?.simpleName ?: "error"
                errors += "$host: $brief"
            }
        }

        val summary = errors.joinToString("; ")
        return Result.failure(IllegalStateException("All Overpass servers unavailable ($summary)"))
    }

    fun clearHealthState() {
        cooldownUntilMs.clear()
        lastHealthyMirror = null
    }

    private fun markCooldown(url: String, durationMs: Long) {
        cooldownUntilMs[url] = clockMs() + durationMs
        if (lastHealthyMirror == url) {
            lastHealthyMirror = null
        }
    }

    private class MirrorAttemptException(message: String) : RuntimeException(message)

    companion object {
        const val USER_AGENT = "OpenRadar/1.2 (Android; https://github.com/suburbazine/OpenRadar)"

        const val DRESEL_NA = "https://ovp.dresel.systems/api-na/interpreter"
        const val DRESEL_EU = "https://ovp.dresel.systems/api/interpreter"
        const val DRESEL_CA = "https://ovp.dresel.systems/api-ca/interpreter"
        const val DRESEL_SA = "https://ovp.dresel.systems/api-sa/interpreter"
        const val DRESEL_AS = "https://ovp.dresel.systems/api-as/interpreter"
        const val DRESEL_AF = "https://ovp.dresel.systems/api-af/interpreter"
        const val DRESEL_OC = "https://ovp.dresel.systems/api-oc/interpreter"

        const val PRIVATE_COFFEE = "https://overpass.private.coffee/api/interpreter"
        const val OVERPASS_DE = "https://overpass-api.de/api/interpreter"
        const val VK_MAPS = "https://maps.vk.com/osm/tools/overpass/api/interpreter"

        val GLOBAL_MIRRORS: List<String> = listOf(
            PRIVATE_COFFEE,
            OVERPASS_DE,
            VK_MAPS,
        )

        private const val COOLDOWN_RATE_LIMIT_MS = 60_000L
        private const val COOLDOWN_REMARK_ERROR_MS = 90_000L
        private const val COOLDOWN_UNAVAILABLE_MS = 180_000L
        private const val COOLDOWN_FORBIDDEN_MS = 600_000L

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        fun resolveRegionalMirror(anchor: GeoPoint?): String? {
            if (anchor == null || !anchor.isValid()) return null
            val lat = anchor.lat
            val lon = anchor.lon
            return when {
                lat >= 14.5 && lon in -170.0..-50.0 -> DRESEL_NA
                lat in 6.0..<14.5 && lon in -100.0..-58.0 -> DRESEL_CA
                lat in -60.0..13.5 && lon in -92.0..-32.0 -> DRESEL_SA
                lat in 35.0..72.0 && lon in -25.0..45.0 -> DRESEL_EU
                lat in -36.0..<35.0 && lon in -20.0..52.0 -> DRESEL_AF
                lat in -50.0..0.0 && lon in 110.0..180.0 -> DRESEL_OC
                lat in -11.0..78.0 && lon in 25.0..180.0 -> DRESEL_AS
                else -> null
            }
        }

        fun hostOf(url: String): String =
            runCatching { URI(url).host?.takeIf { it.isNotBlank() } }.getOrNull() ?: url

        private fun peekFirstNonWhitespaceByte(stream: BufferedInputStream): Int {
            stream.mark(512)
            var count = 0
            // Skip optional UTF-8 BOM (EF BB BF) and ASCII whitespace
            val first3 = ByteArray(3)
            var matchedBom = 0
            while (count < 512) {
                val b = stream.read()
                if (b == -1) {
                    stream.reset()
                    return -1
                }
                if (count == 0 && b == 0xEF) {
                    first3[0] = b.toByte()
                    matchedBom = 1
                    count++
                    continue
                }
                if (matchedBom == 1 && count == 1 && b == 0xBB) {
                    matchedBom = 2
                    count++
                    continue
                }
                if (matchedBom == 2 && count == 2 && b == 0xBF) {
                    matchedBom = 3
                    count++
                    continue
                }
                if (b == ' '.code || b == '\n'.code || b == '\r'.code || b == '\t'.code) {
                    count++
                    continue
                }
                stream.reset()
                if (matchedBom == 3) {
                    stream.skip(3)
                }
                return b
            }
            stream.reset()
            return -1
        }

        private fun readSnippet(stream: BufferedInputStream, maxBytes: Int): String {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(256)
            var remaining = maxBytes
            while (remaining > 0) {
                val n = stream.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            return out.toString(Charsets.UTF_8.name())
        }

        internal fun extractHtmlOrXmlError(snippet: String): String? {
            val cleaned = snippet.replace(Regex("<[^>]+>"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            val idx = cleaned.indexOf("Error:", ignoreCase = true)
            if (idx >= 0) {
                return cleaned.substring(idx).take(90)
            }
            val rtIdx = cleaned.indexOf("runtime error", ignoreCase = true)
            if (rtIdx >= 0) {
                return cleaned.substring(rtIdx).take(90)
            }
            return cleaned.takeIf { it.isNotBlank() }?.take(80)
        }

        internal fun isFatalOverpassRemark(remark: String): Boolean {
            val lower = remark.lowercase()
            return lower.contains("runtime error") ||
                lower.contains("timed out") ||
                lower.contains("out of memory") ||
                lower.contains("no such file") ||
                lower.contains("dispatcher")
        }
    }
}

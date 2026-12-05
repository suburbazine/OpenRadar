package com.openradar.core.data.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

data class GitHubReleaseInfo(
    val tagName: String,
    val versionName: String,
    val releaseTitle: String,
    val notes: String,
    val htmlUrl: String,
    val apkName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val sha256SumsUrl: String? = null,
)

sealed class UpdateState {
    data object Idle : UpdateState()
    data object Checking : UpdateState()
    data class UpToDate(val currentVersion: String, val checkedAtMs: Long) : UpdateState()
    data class Available(val release: GitHubReleaseInfo) : UpdateState()
    data class Downloading(val release: GitHubReleaseInfo, val downloadedBytes: Long, val totalBytes: Long) : UpdateState() {
        val progressFraction: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }
    data class ReadyToInstall(val release: GitHubReleaseInfo, val apkFile: File, val sha256Verified: Boolean) : UpdateState()
    data class Failed(val message: String) : UpdateState()
}

/**
 * Checks GitHub Releases API for newer OpenRadar versions, streams the APK download
 * with progress callbacks, and verifies SHA-256 against `SHA256SUMS.txt` when present.
 */
class GitHubReleaseUpdater(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build(),
) {
    fun fetchLatestRelease(repoSlug: String = DEFAULT_REPO_SLUG): Result<GitHubReleaseInfo> = runCatching {
        val slug = repoSlug.trim().ifEmpty { DEFAULT_REPO_SLUG }
        val req = Request.Builder()
            .url("https://api.github.com/repos/$slug/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "OpenRadar-Android-Updater/1.0")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("GitHub API HTTP ${resp.code}")
            val body = resp.body?.string() ?: error("Empty GitHub release response")
            parseReleaseJson(body) ?: error("No installable APK asset found in latest release")
        }
    }

    /** Downloads [release] APK atomically into [destDir] and verifies SHA-256 if `SHA256SUMS.txt` is published. */
    fun downloadAndVerifyApk(
        release: GitHubReleaseInfo,
        destDir: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<Pair<File, Boolean>> = runCatching {
        destDir.mkdirs()
        val safeName = release.apkName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val targetFile = File(destDir, safeName)
        val partFile = File(destDir, "$safeName.part")

        // Fetch expected SHA-256 first (tiny ~400 byte file) if published alongside the APK
        val expectedSha256 = release.sha256SumsUrl?.let { sumsUrl ->
            runCatching {
                val r = Request.Builder().url(sumsUrl).header("User-Agent", "OpenRadar-Android-Updater/1.0").build()
                client.newCall(r).execute().use { resp ->
                    if (resp.isSuccessful) {
                        resp.body?.string()?.let { parseSha256ForFile(it, release.apkName) }
                    } else null
                }
            }.getOrNull()
        }

        // Reuse already-downloaded APK if exact SHA-256 already matches!
        if (targetFile.exists() && expectedSha256 != null) {
            val existingHash = computeSha256Hex(targetFile)
            if (existingHash.equals(expectedSha256, ignoreCase = true)) {
                onProgress(targetFile.length(), targetFile.length())
                return@runCatching targetFile to true
            }
        }

        val req = Request.Builder()
            .url(release.apkDownloadUrl)
            .header("User-Agent", "OpenRadar-Android-Updater/1.0")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("APK download failed: HTTP ${resp.code}")
            val body = resp.body ?: error("Empty APK body")
            val total = body.contentLength().takeIf { it > 0L } ?: release.apkSizeBytes
            val md = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            var lastEmit = 0L

            body.byteStream().use { input ->
                partFile.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        copied += n
                        if (copied - lastEmit >= 128 * 1024 || copied == total) {
                            lastEmit = copied
                            onProgress(copied, total)
                        }
                    }
                    out.flush()
                }
            }

            val actualSha = md.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256 != null && !actualSha.equals(expectedSha256, ignoreCase = true)) {
                partFile.delete()
                error("SHA-256 mismatch (expected ${expectedSha256.take(12)}…, got ${actualSha.take(12)}…)")
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
            onProgress(copied, copied)
            targetFile to (expectedSha256 != null)
        }
    }

    companion object {
        const val DEFAULT_REPO_SLUG = "suburbazine/OpenRadar"
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun parseReleaseJson(rawJson: String): GitHubReleaseInfo? {
            val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
            val tag = root["tag_name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val title = root["name"]?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { tag } ?: tag
            val notes = root["body"]?.jsonPrimitive?.contentOrNull ?: ""
            val htmlUrl = root["html_url"]?.jsonPrimitive?.contentOrNull ?: ""
            val assets = root["assets"]?.jsonArray ?: return null

            var apkAsset: JsonObject? = null
            var shaSumsUrl: String? = null
            for (el in assets) {
                val a = el as? JsonObject ?: continue
                val name = a["name"]?.jsonPrimitive?.contentOrNull ?: continue
                val dl = a["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: continue
                if (name.endsWith(".apk", ignoreCase = true) && apkAsset == null) {
                    apkAsset = a
                } else if (name.equals("SHA256SUMS.txt", ignoreCase = true)) {
                    shaSumsUrl = dl
                }
            }
            val apk = apkAsset ?: return null
            return GitHubReleaseInfo(
                tagName = tag,
                versionName = normalizeVersion(tag),
                releaseTitle = title,
                notes = notes,
                htmlUrl = htmlUrl,
                apkName = apk["name"]?.jsonPrimitive?.contentOrNull ?: "OpenRadar.apk",
                apkDownloadUrl = apk["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return null,
                apkSizeBytes = apk["size"]?.jsonPrimitive?.longOrNull ?: 0L,
                sha256SumsUrl = shaSumsUrl,
            )
        }

        fun normalizeVersion(raw: String): String =
            raw.trim().removePrefix("v").removePrefix("V").substringBefore("-")

        /** Returns true strictly when [remoteTag] is a newer semantic version than [currentVersion]. */
        fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
            val rParts = normalizeVersion(remoteTag).split('.').map { it.toIntOrNull() ?: 0 }
            val cParts = normalizeVersion(currentVersion).split('.').map { it.toIntOrNull() ?: 0 }
            val maxLen = maxOf(rParts.size, cParts.size)
            for (i in 0 until maxLen) {
                val r = rParts.getOrElse(i) { 0 }
                val c = cParts.getOrElse(i) { 0 }
                if (r != c) return r > c
            }
            return false
        }

        fun parseSha256ForFile(sumsContent: String, targetFileName: String): String? {
            for (line in sumsContent.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val parts = trimmed.split(Regex("\\s+"), limit = 2)
                if (parts.size == 2) {
                    val hash = parts[0].lowercase(Locale.US)
                    val file = parts[1].trim().removePrefix("*")
                    if (file.equals(targetFileName, ignoreCase = true) && hash.matches(Regex("[0-9a-f]{64}"))) {
                        return hash
                    }
                }
            }
            return null
        }

        fun computeSha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

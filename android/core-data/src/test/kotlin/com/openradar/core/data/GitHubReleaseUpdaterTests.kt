package com.openradar.core.data

import com.openradar.core.data.update.GitHubReleaseUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseUpdaterTests {

    @Test
    fun semVerComparisonHandlesPrefixesAndMultiDigitMinorVersions() {
        assertTrue(GitHubReleaseUpdater.isNewerVersion("v1.1.0", "1.0.1"))
        assertTrue(GitHubReleaseUpdater.isNewerVersion("v1.0.10", "1.0.2"))
        assertTrue(GitHubReleaseUpdater.isNewerVersion("2.0.0", "1.9.9"))
        assertFalse(GitHubReleaseUpdater.isNewerVersion("v1.0.1", "1.0.1"))
        assertFalse(GitHubReleaseUpdater.isNewerVersion("v1.0.0", "1.0.1"))
    }

    @Test
    fun parsesGitHubReleaseJsonAndSha256SumsCorrectly() {
        val releaseJson = """
            {
              "tag_name": "v1.1.0",
              "name": "OpenRadar v1.1.0",
              "html_url": "https://github.com/suburbazine/OpenRadar/releases/tag/v1.1.0",
              "body": "Obsidian Settings Studio + 3D buildings",
              "assets": [
                {
                  "name": "OpenRadar-v1.1.0.apk",
                  "size": 56401663,
                  "browser_download_url": "https://github.com/suburbazine/OpenRadar/releases/download/v1.1.0/OpenRadar-v1.1.0.apk"
                },
                {
                  "name": "SHA256SUMS.txt",
                  "size": 391,
                  "browser_download_url": "https://github.com/suburbazine/OpenRadar/releases/download/v1.1.0/SHA256SUMS.txt"
                }
              ]
            }
        """.trimIndent()

        val info = GitHubReleaseUpdater.parseReleaseJson(releaseJson)
        assertNotNull(info)
        assertEquals("1.1.0", info!!.versionName)
        assertEquals("OpenRadar-v1.1.0.apk", info.apkName)
        assertNotNull(info.sha256SumsUrl)

        val sums = """
            68f08e5a3d162cc94984d79f2235699dff62d202c89806ef38308d8eee4fd994  OpenRadar-v1.1.0.apk
            a196e29098ff4aa5888af1864b9a5c769b3bf061f4371af5926f33c3f71f52d4  openradar-adsb-relay-linux-amd64
        """.trimIndent()
        val parsedSha = GitHubReleaseUpdater.parseSha256ForFile(sums, "OpenRadar-v1.1.0.apk")
        assertEquals("68f08e5a3d162cc94984d79f2235699dff62d202c89806ef38308d8eee4fd994", parsedSha)
    }
}

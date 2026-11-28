package com.onetv.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateManagerTest {

    @Test
    fun testSemanticVersionComparisons() {
        assertTrue(AppUpdateParser.isNewerVersion("v2.3.0", "2.2.4"))
        assertTrue(AppUpdateParser.isNewerVersion("v2.10.0", "2.3.0"))
        assertTrue(AppUpdateParser.isNewerVersion("3.0.0", "2.9.9"))
        assertTrue(AppUpdateParser.isNewerVersion("v2.3.1", "v2.3.0"))
        assertTrue(AppUpdateParser.isNewerVersion("v2.3.0", "2.3.0-rc1"))

        assertFalse(AppUpdateParser.isNewerVersion("v2.3.0", "2.3.0"))
        assertFalse(AppUpdateParser.isNewerVersion("v2.2.4", "2.3.0"))
        assertFalse(AppUpdateParser.isNewerVersion("2.3.0-beta1", "2.3.0"))
        assertEquals(0, AppUpdateParser.compareVersions("V2.3.0", "2.3.0"))
    }

    @Test
    fun testParseGitHubReleasePrefersOneTvReleaseApk() {
        val sampleJson = """
            {
              "tag_name": "v2.3.0",
              "name": "OneTV v2.3.0",
              "draft": false,
              "prerelease": false,
              "published_at": "2026-11-28T02:15:00Z",
              "html_url": "https://github.com/lhp462/OneTV/releases/tag/v2.3.0",
              "body": "## 更新内容\n- 新增开机自动检查 GitHub Release 更新",
              "assets": [
                {
                  "name": "app-debug.apk",
                  "size": 18000000,
                  "browser_download_url": "https://github.com/lhp462/OneTV/releases/download/v2.3.0/app-debug.apk"
                },
                {
                  "name": "OneTV-v2.3.0-release.apk",
                  "size": 12700000,
                  "browser_download_url": "https://github.com/lhp462/OneTV/releases/download/v2.3.0/OneTV-v2.3.0-release.apk"
                }
              ]
            }
        """.trimIndent()

        val info = AppUpdateParser.parseLatestReleaseJson(sampleJson)
        assertNotNull(info)
        assertEquals("v2.3.0", info!!.tagName)
        assertEquals("2.3.0", info.versionName)
        assertEquals("OneTV-v2.3.0-release.apk", info.apkName)
        assertEquals(12_700_000L, info.apkSizeBytes)
        assertTrue(info.apkDownloadUrl.endsWith("/OneTV-v2.3.0-release.apk"))
    }

    @Test
    fun testDraftOrPrereleaseIsIgnored() {
        val draftJson = """
            {
              "tag_name": "v2.4.0-beta1",
              "draft": false,
              "prerelease": true,
              "assets": [
                { "name": "OneTV-v2.4.0-release.apk", "size": 12000000, "browser_download_url": "https://example.com/a.apk" }
              ]
            }
        """.trimIndent()
        assertNull(AppUpdateParser.parseLatestReleaseJson(draftJson))
    }
}

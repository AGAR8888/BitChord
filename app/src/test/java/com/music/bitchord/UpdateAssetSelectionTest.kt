package com.music.bitchord

import com.music.bitchord.data.AppUpdateChecker
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateAssetSelectionTest {

    private val release = Json.parseToJsonElement(
        """
        {"assets":[
          {"name":"app-prod-release.apk","browser_download_url":"https://x/prod","state":"uploaded","digest":"sha256:${"a".repeat(64)}","size":100},
          {"name":"app-dev-release.apk","browser_download_url":"https://x/dev","state":"uploaded","digest":"sha256:${"b".repeat(64)}","size":70}
        ]}
        """.trimIndent(),
    ).jsonObject

    @Test
    fun `the production release APK is selected instead of the dev APK`() {
        val asset = AppUpdateChecker.selectUpdateApk(release, listOf("arm64-v8a"), "app-prod-release")
        assertEquals("app-prod-release.apk", asset?.name)
        assertEquals("https://x/prod", asset?.url)
        assertEquals("a".repeat(64), asset?.sha256)
        assertEquals(100L, asset?.size)
        assertNull(AppUpdateChecker.selectUpdateApk(release, emptyList(), "NoSuchPrefix-"))
    }

    @Test
    fun `a different or unreadable package is refused, never thrown`() {
        assertEquals(true, AppUpdateChecker.isExpectedPackage("com.agar8888.applemusic", "com.agar8888.applemusic"))
        // A dev build offered the release APK.
        assertEquals(false, AppUpdateChecker.isExpectedPackage("com.agar8888.applemusic", "com.agar8888.applemusic.dev"))
        assertEquals(false, AppUpdateChecker.isExpectedPackage(null, "com.agar8888.applemusic"))
    }

    @Test
    fun `release tags expose the GitHub run number used as the app version code`() {
        assertEquals(48, AppUpdateChecker.releaseRunNumber("v1.0.48"))
        assertEquals(null, AppUpdateChecker.releaseRunNumber("v1.0.latest"))
        assertEquals(null, AppUpdateChecker.releaseRunNumber("v1.1.48"))
        assertEquals(true, AppUpdateChecker.isNewerRelease("v1.0.49", 48))
        assertEquals(false, AppUpdateChecker.isNewerRelease("v1.0.48", 48))
        assertEquals(false, AppUpdateChecker.isNewerRelease("v1.0.latest", 48))
    }
}

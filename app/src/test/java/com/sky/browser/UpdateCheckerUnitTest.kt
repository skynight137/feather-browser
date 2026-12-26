package com.sky.browser

import com.sky.browser.update.UpdateChecker
import com.sky.browser.update.UpdateInfo
import com.sky.browser.update.UpdateSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateCheckerUnitTest {

    private fun release(tag: String, vararg assets: Pair<String, String>): JSONObject {
        val array = org.json.JSONArray()
        assets.forEach { (name, url) ->
            array.put(JSONObject().put("name", name).put("browser_download_url", url))
        }
        return JSONObject().put("tag_name", tag).put("assets", array)
    }

    @Test
    fun beta_parsesUpdateJsonMetadata() {
        val info = UpdateChecker.parseRelease(
            release(
                "dev",
                "Sky-Browser-dev.apk" to "https://example.test/Sky-Browser-dev.apk",
                "update.json" to "https://example.test/update.json"
            ),
            UpdateSource.BETA
        ) {
            JSONObject(
                """{"versionCode":1798290000,"versionName":"dev-9","sha256":"abc123"}"""
            )
        }
        assertEquals(1798290000, info?.versionCode)
        assertEquals("dev-9", info?.versionName)
        assertEquals("abc123", info?.sha256)
        assertEquals("https://example.test/Sky-Browser-dev.apk", info?.apkUrl)
    }

    @Test
    fun beta_withoutMetadata_isNotOffered() {
        val info = UpdateChecker.parseRelease(
            release("dev", "Sky-Browser-dev.apk" to "https://example.test/dev.apk"),
            UpdateSource.BETA
        ) { null }
        assertNull(info)
    }

    @Test
    fun stable_withoutMetadata_fallsBackToTagSemver() {
        val info = UpdateChecker.parseRelease(
            release("v1.1.39", "Sky-Browser-v1.1.39.apk" to "https://example.test/a.apk"),
            UpdateSource.STABLE
        ) { null }
        assertEquals("1.1.39", info?.versionName)
        assertEquals(0, info?.versionCode)
    }

    @Test
    fun isNewer_versionCodeDecides() {
        val candidate = UpdateInfo("dev-9", 2000, "https://x", null, UpdateSource.BETA)
        assertTrue(UpdateChecker.isNewer(candidate, 1999, "dev-8"))
        assertFalse(UpdateChecker.isNewer(candidate, 2000, "dev-9"))
        assertFalse(UpdateChecker.isNewer(candidate, 2001, "dev-10"))
    }

    @Test
    fun isNewer_stableSemverFallback_neverDowngradesDev() {
        val candidate = UpdateInfo("1.1.39", 0, "https://x", null, UpdateSource.STABLE)
        assertTrue(UpdateChecker.isNewer(candidate, 238, "1.1.38"))
        assertFalse(UpdateChecker.isNewer(candidate, 239, "1.1.39"))
        // Dev-installed build is ahead of a pre-update.json stable.
        assertFalse(UpdateChecker.isNewer(candidate, 1798287887, "dev-7"))
    }

    @Test
    fun releaseApiUrl_perSource() {
        assertTrue(
            UpdateChecker.releaseApiUrl(UpdateSource.STABLE)
                .endsWith("/releases/latest")
        )
        assertTrue(
            UpdateChecker.releaseApiUrl(UpdateSource.BETA)
                .endsWith("/releases/tags/dev")
        )
    }
}

package com.sky.browser.diagnostics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DiagnosticsUnitTest {

    @Test
    fun exportJsonHasFramesSectionsStalls() {
        Diagnostics.recordSection("PRIVACY & SECURITY", 12, 900)
        val root = JSONObject(Diagnostics.exportJson(org.robolectric.RuntimeEnvironment.getApplication(), JSONObject().put("mcpAuditEntries", 3)))
        assertEquals("sky-browser", root.getString("app"))
        assertTrue(root.has("settingsFrames"))
        assertTrue(root.getJSONArray("settingsSections").length() >= 1)
        assertTrue(root.has("mainThreadStallsOver1s"))
        assertEquals(3, root.getInt("mcpAuditEntries"))
        // No secrets/browsing data keys by construction.
        val text = root.toString()
        assertTrue(!text.contains("token", ignoreCase = true))
        assertTrue(!text.contains("cookie", ignoreCase = true))
    }
}

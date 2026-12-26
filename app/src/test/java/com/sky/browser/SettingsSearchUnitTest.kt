package com.sky.browser

import com.sky.browser.ui.components.settingsCategoryChildrenVisible
import com.sky.browser.ui.components.settingsQueryMatches
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings clean look: search filters sections by keyword tokens. */
class SettingsSearchUnitTest {

    private val mcp = "mcp server pairing token qr evaluate_js cookies audit log"
    private val privacy = "privacy security ad tracker blocker block third party cookies"

    @Test
    fun blankQuery_matchesEverything() {
        assertTrue(settingsQueryMatches("", mcp))
        assertTrue(settingsQueryMatches("   ", privacy))
    }

    @Test
    fun singleToken_caseInsensitiveSubstring() {
        assertTrue(settingsQueryMatches("MCP", mcp))
        assertTrue(settingsQueryMatches("cook", privacy))
        assertFalse(settingsQueryMatches("mcp", privacy))
    }

    @Test
    fun categoryChildren_collapsedByDefault_searchForcesOpen() {
        assertFalse(settingsCategoryChildrenVisible(expanded = false, searching = false))
        assertTrue(settingsCategoryChildrenVisible(expanded = true, searching = false))
        assertTrue(settingsCategoryChildrenVisible(expanded = false, searching = true))
        assertTrue(settingsCategoryChildrenVisible(expanded = true, searching = true))
    }

    @Test
    fun multipleTokens_allMustMatch() {
        assertTrue(settingsQueryMatches("mcp token", mcp))
        assertTrue(settingsQueryMatches("block cookies", privacy))
        assertFalse(settingsQueryMatches("mcp cookies audit missing", mcp))
    }
}

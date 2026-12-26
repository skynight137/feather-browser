package com.sky.browser.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Robolectric provides a real org.json implementation (android.jar stubs throw).
@RunWith(RobolectricTestRunner::class)
class McpUnitTest {

    @Test
    fun catalogueHasAllTools() {
        val names = McpServer.toolNames()
        assertEquals(
            listOf(
                "list_tabs", "open_tab", "close_tab", "navigate", "reload", "back", "forward",
                "get_page_text", "get_html", "screenshot", "evaluate_js",
                "list_profiles", "switch_profile", "get_cookies", "set_cookies",
                "activate_tab", "click", "type_text", "scroll", "wait_for",
                "query_selector", "find_in_page", "download", "list_downloads",
                "upload_file", "list_history", "delete_history",
                "list_bookmarks", "add_bookmark", "delete_bookmark",
                "network_log", "console_log",
                "press_key", "hover", "drag", "select_option", "set_checked",
                "get_attribute", "set_attribute", "get_storage", "set_storage",
                "remove_storage", "clear_storage", "pdf_print", "reader_mode",
                "translate", "block_domain", "unblock_domain",
                "list_blocked_domains", "set_proxy", "set_user_agent", "clear_data"
            ),
            names
        )
    }

    @Test
    fun initializeNegotiatesProtocolAndIssuesSession() {
        val (status, body, session) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","clientInfo":{"name":"test"}}}""",
            null
        ) { _, _ -> JSONObject() }
        assertEquals(200, status)
        assertNotNull(session)
        val result = JSONObject(body!!).getJSONObject("result")
        assertEquals("2025-03-26", result.getString("protocolVersion"))
        assertEquals("sky-browser", result.getJSONObject("serverInfo").getString("name"))
    }

    @Test
    fun initializeFallsBackForUnknownProtocol() {
        val (_, body, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"1999-01-01"}}""",
            null
        ) { _, _ -> JSONObject() }
        assertEquals(
            "2025-06-18",
            JSONObject(body!!).getJSONObject("result").getString("protocolVersion")
        )
    }

    @Test
    fun notificationGets202NoBody() {
        val (status, body, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""", "sess"
        ) { _, _ -> JSONObject() }
        assertEquals(202, status)
        assertNull(body)
    }

    private fun newSession(): String {
        val (_, _, session) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""",
            null
        ) { _, _ -> JSONObject() }
        return session!!
    }

    @Test
    fun toolsRequireIssuedSession() {
        val (noSessionStatus, _, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":3,"method":"tools/list"}""", null
        ) { _, _ -> JSONObject() }
        assertEquals(404, noSessionStatus)

        val (forgedStatus, _, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":4,"method":"tools/list"}""", "forged-session"
        ) { _, _ -> JSONObject() }
        assertEquals(404, forgedStatus)

        val (okStatus, _, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":5,"method":"tools/list"}""", newSession()
        ) { _, _ -> JSONObject() }
        assertEquals(200, okStatus)
    }

    @Test
    fun toolsCallRoutesNameAndArguments() {
        var seenName: String? = null
        var seenUrl: String? = null
        val (_, body, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"navigate","arguments":{"url":"https://example.com"}}}""",
            newSession()
        ) { name, args ->
            seenName = name
            seenUrl = args.optString("url")
            JSONObject().put("content", org.json.JSONArray()).put("isError", false)
        }
        assertEquals("navigate", seenName)
        assertEquals("https://example.com", seenUrl)
        assertEquals(7, JSONObject(body!!).getInt("id"))
    }

    @Test
    fun unknownMethodAndParseError() {
        val (_, body, _) = McpServer.dispatch(
            """{"jsonrpc":"2.0","id":2,"method":"nope"}""", newSession()
        ) { _, _ -> JSONObject() }
        assertEquals(-32601, JSONObject(body!!).getJSONObject("error").getInt("code"))

        val (status, parseBody, _) = McpServer.dispatch("not json", null) { _, _ -> JSONObject() }
        assertEquals(400, status)
        assertTrue(parseBody!!.contains("-32700"))
    }

    @Test
    fun logWritesAreCoalescedOffCallerThread() {
        // Hammer: 50 log calls must not synchronously emit state/prefs
        // per call; one debounced flush lands them newest-first.
        val marker = "coalesce-probe-${System.nanoTime()}"
        repeat(50) {
            McpSettings.log(McpLogEntry(System.currentTimeMillis(), "$marker-$it", true, 1))
        }
        assertTrue(
            "log must not flush synchronously on caller thread",
            McpSettings.state.value.log.none { it.tool.contains(marker) }
        )
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline &&
            McpSettings.state.value.log.count { it.tool.contains(marker) } < 50
        ) Thread.sleep(50)
        val landed = McpSettings.state.value.log.filter { it.tool.contains(marker) }
        assertEquals(50, landed.size)
        assertTrue(landed.first().tool.endsWith("$marker-49"))
        assertTrue(landed.last().tool.endsWith("$marker-0"))
    }

    @Test
    fun logKeepsDomainOnlyAndSanitizesErrors() {
        assertEquals("google.com", McpLog.domainOf("https://www.google.com/search?q=secret#x"))
        assertEquals("example.com", McpLog.domainOf("https://user:pw@example.com:8443/a?b=c"))
        assertNull(McpLog.domainOf("about:blank"))
        assertNull(McpLog.domainOf(""))
        val err = McpLog.sanitizeError("failed https://www.google.com/search?q=token123 badly")
        assertEquals("failed google.com badly", err)
        assertEquals("A B", McpLog.cleanTitle("  A\n  B  "))
    }

    @Test
    fun logEntryJsonRoundTripHasNoUrlFields() {
        val entry = McpLogEntry(123L, "screenshot", false, 42, "google.com", "Google",
            "Tab WebView is not loaded", foreground = false)
        val json = McpLog.entriesToJson(listOf(entry)).toString()
        assertTrue(!json.contains("http"))
        val back = McpLog.entriesFromJson(json).single()
        assertEquals(entry, back)
        assertTrue(entry.toLine().contains("screenshot FAIL 42ms bg google.com"))
    }

    @Test
    fun pageLogStripsQueryAndCaps() {
        assertEquals(
            "https://example.com/a",
            McpPageLog.stripQuery("https://example.com/a?token=secret#frag")
        )
        McpPageLog.clear("tab-test")
        // Recording is gated on MCP enabled; disabled by default in tests,
        // so buffers stay empty and never leak page activity.
        McpPageLog.recordNetwork("tab-test", "GET", "https://example.com/?q=1", true, false)
        McpPageLog.recordConsole("tab-test", "ERROR", "boom", "https://example.com/x", 3)
        assertEquals(0, McpPageLog.networkJson("tab-test", 10).length())
        assertEquals(0, McpPageLog.consoleJson("tab-test", 10).length())
    }

    @Test
    fun registryTracksActivityResumedForBackgroundErrors() {
        McpRegistry.setActivityResumed(false)
        assertEquals(false, McpRegistry.activityResumed)
        McpRegistry.setActivityResumed(true)
        assertEquals(true, McpRegistry.activityResumed)
        McpRegistry.setActivityResumed(false)
    }
}

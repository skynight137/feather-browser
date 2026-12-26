package com.sky.browser.mcp

import androidx.core.graphics.withScale
import androidx.core.graphics.get
import android.annotation.SuppressLint
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.sky.browser.browser.BrowserViewModel
import com.sky.browser.privacy.WebViewProfileManager
import com.sky.browser.userscripts.UserScriptCookies
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.core.net.toUri

class McpToolException(message: String) : Exception(message)

/**
 * MCP tool implementations. Runs on server threads; every WebView/ViewModel
 * touch is marshalled to the main thread. Security gates (profile scope,
 * private tabs, evaluate_js / cookies opt-ins) are enforced here, not in
 * the transport, so no caller path can skip them.
 */
object McpTools {

    private const val MAIN_TIMEOUT_MS = 10_000L
    private const val JS_TIMEOUT_MS = 15_000L
    private const val WEBVIEW_WAIT_MS = 6_000L
    private const val NAVIGATE_WAIT_MS = 15_000L
    private const val MAX_TEXT_CHARS = 200_000
    private const val MAX_HTML_CHARS = 500_000
    private const val MAX_SCREENSHOT_BYTES = 1_500_000

    // ---- Tool catalogue (tools/list) ----

    private fun tool(name: String, description: String, props: JSONObject, required: List<String> = emptyList()): JSONObject {
        val schema = JSONObject()
            .put("type", "object")
            .put("properties", props)
        if (required.isNotEmpty()) schema.put("required", JSONArray(required))
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("inputSchema", schema)
    }

    private fun prop(type: String, description: String) =
        JSONObject().put("type", type).put("description", description)

    fun catalogue(): JSONArray {
        val tabId = prop("string", "Tab id from list_tabs. Omit for the active tab.")
        return JSONArray()
            .put(tool("list_tabs", "List open tabs in MCP-scoped profiles (private tabs excluded unless opted in).", JSONObject()))
            .put(tool("open_tab", "Open a new tab in the current profile and make it active.",
                JSONObject().put("url", prop("string", "URL to open (blank = new tab page)."))))
            .put(tool("close_tab", "Close a tab by id.",
                JSONObject().put("tabId", prop("string", "Tab id from list_tabs.")), listOf("tabId")))
            .put(tool("navigate", "Navigate a tab to a URL (or search query).",
                JSONObject().put("url", prop("string", "URL or search query.")).put("tabId", tabId), listOf("url")))
            .put(tool("reload", "Reload a tab.", JSONObject().put("tabId", tabId)))
            .put(tool("back", "Go back in a tab.", JSONObject().put("tabId", tabId)))
            .put(tool("forward", "Go forward in a tab.", JSONObject().put("tabId", tabId)))
            .put(tool("get_page_text", "Extract visible text (document.body.innerText) from a tab.",
                JSONObject().put("tabId", tabId).put("maxChars", prop("integer", "Cap, default 200000."))))
            .put(tool("get_html", "Get outerHTML of a tab's document.",
                JSONObject().put("tabId", tabId).put("maxChars", prop("integer", "Cap, default 500000."))))
            .put(tool("screenshot", "PNG screenshot of a tab (downscaled, base64). Activates the tab first.",
                JSONObject().put("tabId", tabId)))
            .put(tool("evaluate_js", "Evaluate JavaScript in a tab and return the JSON-serialised result. Requires the evaluate_js opt-in in Settings.",
                JSONObject().put("script", prop("string", "JS expression or async function body returning a value."))
                    .put("tabId", tabId), listOf("script")))
            .put(tool("list_profiles", "List browser profiles and which are in MCP scope.", JSONObject()))
            .put(tool("switch_profile", "Switch the active profile (must be in MCP scope; device-auth locked profiles are refused).",
                JSONObject().put("profileId", prop("string", "Profile id from list_profiles.")), listOf("profileId")))
            .put(tool("get_cookies", "Get cookies for a URL from a profile's native jar, including HttpOnly name=value pairs. Android does not expose attributes (domain/path/secure/HttpOnly/SameSite/expiry are null). Requires the cookies opt-in.",
                JSONObject().put("url", prop("string", "URL; omit for the active tab's URL."))
                    .put("profileId", prop("string", "Profile id; omit for current profile."))))
            .put(tool("set_cookies", "Set cookies in a profile's native jar. Requires the cookies opt-in.",
                JSONObject().put("url", prop("string", "URL the cookies belong to."))
                    .put("profileId", prop("string", "Profile id; omit for current profile."))
                    .put("cookies", JSONObject().put("type", "array").put("description",
                        "Array of {name, value, domain?, path?, secure?, httpOnly?, sameSite?, expirationDate? (epoch seconds)}.")),
                listOf("url", "cookies")))
            .put(tool("activate_tab", "Make a tab the active tab.",
                JSONObject().put("tabId", prop("string", "Tab id from list_tabs.")), listOf("tabId")))
            .put(tool("click", "Click an element by CSS selector, visible text, or x/y point. Requires the evaluate_js opt-in (interaction power class).",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("text", prop("string", "Visible text to match (contains, case-insensitive)."))
                    .put("x", prop("integer", "Viewport x (with y).")).put("y", prop("integer", "Viewport y (with x)."))
                    .put("tabId", tabId)))
            .put(tool("type_text", "Type/fill text into an input, textarea, or contentEditable by CSS selector. Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("text", prop("string", "Text to enter."))
                    .put("submit", prop("boolean", "Submit the form / press Enter after typing."))
                    .put("clear", prop("boolean", "Clear existing value first (default true)."))
                    .put("tabId", tabId), listOf("selector", "text")))
            .put(tool("scroll", "Scroll a tab by dx/dy pixels, to a selector, or to top/bottom.",
                JSONObject().put("dx", prop("integer", "Horizontal pixels.")).put("dy", prop("integer", "Vertical pixels."))
                    .put("selector", prop("string", "Scroll element into view."))
                    .put("to", prop("string", "'top' or 'bottom'.")).put("tabId", tabId)))
            .put(tool("wait_for", "Wait until a CSS selector and/or visible text appears (timeoutMs cap 30000).",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("text", prop("string", "Visible text (contains)."))
                    .put("timeoutMs", prop("integer", "Default 10000.")).put("tabId", tabId)))
            .put(tool("query_selector", "Query DOM elements by CSS selector: tag, text, href, value, rect, visibility.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("limit", prop("integer", "Max elements, default 20, cap 50."))
                    .put("tabId", tabId), listOf("selector")))
            .put(tool("find_in_page", "Find text in the page: occurrence count and context snippets.",
                JSONObject().put("query", prop("string", "Text to find.")).put("tabId", tabId), listOf("query")))
            .put(tool("download", "Download an http(s) URL through the browser download manager (current profile).",
                JSONObject().put("url", prop("string", "http(s) URL.")).put("tabId", tabId), listOf("url")))
            .put(tool("list_downloads", "List downloads for the current profile.", JSONObject()))
            .put(tool("upload_file", "Set a file input's file from base64 content (cap ~3MB). Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector of input[type=file]."))
                    .put("name", prop("string", "File name."))
                    .put("mimeType", prop("string", "MIME type, default application/octet-stream."))
                    .put("base64", prop("string", "Base64 file content."))
                    .put("tabId", tabId), listOf("selector", "name", "base64")))
            .put(tool("list_history", "List/search history for the current profile (loaded window).",
                JSONObject().put("query", prop("string", "Filter substring."))
                    .put("limit", prop("integer", "Default 50, cap 200."))))
            .put(tool("delete_history", "Delete one history entry by id, or all with all=true.",
                JSONObject().put("id", prop("integer", "History entry id."))
                    .put("all", prop("boolean", "Clear all history for the current profile."))))
            .put(tool("list_bookmarks", "List/search bookmarks for the current profile.",
                JSONObject().put("query", prop("string", "Filter substring."))
                    .put("limit", prop("integer", "Default 50, cap 200."))))
            .put(tool("add_bookmark", "Add a bookmark (http(s) URL) to the current profile.",
                JSONObject().put("url", prop("string", "http(s) URL."))
                    .put("title", prop("string", "Title; defaults to URL.")), listOf("url")))
            .put(tool("delete_bookmark", "Delete a bookmark by id.",
                JSONObject().put("id", prop("integer", "Bookmark id.")), listOf("id")))
            .put(tool("network_log", "Recent network requests for a tab (in-memory, query strings stripped, recorded while MCP enabled).",
                JSONObject().put("limit", prop("integer", "Default 50, cap 200."))
                    .put("clear", prop("boolean", "Clear after reading.")).put("tabId", tabId)))
            .put(tool("console_log", "Recent page console messages for a tab (in-memory, recorded while MCP enabled).",
                JSONObject().put("limit", prop("integer", "Default 50, cap 200."))
                    .put("clear", prop("boolean", "Clear after reading.")).put("tabId", tabId)))
            .put(tool("press_key", "Press a key (Enter, Tab, Escape, ArrowDown, ...) on the focused element or a selector. Requires the evaluate_js opt-in.",
                JSONObject().put("key", prop("string", "Key name, e.g. Enter, Tab, Escape, ArrowDown, a."))
                    .put("selector", prop("string", "Focus this element first.")).put("tabId", tabId), listOf("key")))
            .put(tool("hover", "Hover an element by CSS selector (mouseenter/mouseover/mousemove). Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector.")).put("tabId", tabId), listOf("selector")))
            .put(tool("drag", "Drag from one selector/point to another selector/point (HTML5 drag events + mouse events). Requires the evaluate_js opt-in.",
                JSONObject().put("fromSelector", prop("string", "Source CSS selector."))
                    .put("toSelector", prop("string", "Target CSS selector."))
                    .put("fromX", prop("integer", "Source x.")).put("fromY", prop("integer", "Source y."))
                    .put("toX", prop("integer", "Target x.")).put("toY", prop("integer", "Target y."))
                    .put("tabId", tabId)))
            .put(tool("select_option", "Select a dropdown option by value, visible text, or index. Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector of <select>."))
                    .put("value", prop("string", "Option value."))
                    .put("text", prop("string", "Option visible text (contains)."))
                    .put("index", prop("integer", "Option index.")).put("tabId", tabId), listOf("selector")))
            .put(tool("set_checked", "Check or uncheck a checkbox/radio by CSS selector. Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("checked", prop("boolean", "Desired state, default true.")).put("tabId", tabId), listOf("selector")))
            .put(tool("get_attribute", "Get an element attribute (and all attributes when name omitted).",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("name", prop("string", "Attribute name.")).put("tabId", tabId), listOf("selector")))
            .put(tool("set_attribute", "Set or remove (value null/omitted with remove=true) an element attribute. Requires the evaluate_js opt-in.",
                JSONObject().put("selector", prop("string", "CSS selector."))
                    .put("name", prop("string", "Attribute name."))
                    .put("value", prop("string", "New value."))
                    .put("remove", prop("boolean", "Remove the attribute.")).put("tabId", tabId), listOf("selector", "name")))
            .put(tool("get_storage", "Read local/session storage: one key, or all keys (values capped). Requires the cookies opt-in (session data).",
                JSONObject().put("area", prop("string", "'local' (default) or 'session'."))
                    .put("key", prop("string", "Key; omit for all.")).put("tabId", tabId)))
            .put(tool("set_storage", "Write a local/session storage key. Requires the cookies opt-in.",
                JSONObject().put("area", prop("string", "'local' (default) or 'session'."))
                    .put("key", prop("string", "Key.")).put("value", prop("string", "Value."))
                    .put("tabId", tabId), listOf("key", "value")))
            .put(tool("remove_storage", "Remove a local/session storage key. Requires the cookies opt-in.",
                JSONObject().put("area", prop("string", "'local' (default) or 'session'."))
                    .put("key", prop("string", "Key.")).put("tabId", tabId), listOf("key")))
            .put(tool("clear_storage", "Clear all local/session storage for the tab origin. Requires the cookies opt-in.",
                JSONObject().put("area", prop("string", "'local', 'session', or 'both' (default)."))
                    .put("tabId", tabId)))
            .put(tool("pdf_print", "Open the system print dialog for a tab (Save as PDF there). Needs Sky foreground for the dialog.",
                JSONObject().put("tabId", tabId)))
            .put(tool("reader_mode", "Extract reader-mode article text (title, byline, text, word count) without opening the reader UI.",
                JSONObject().put("maxChars", prop("integer", "Cap, default 50000.")).put("tabId", tabId)))
            .put(tool("translate", "Translate the tab page via Google Translate proxy (page URL is sent to Google). targetLang e.g. 'id', 'en'.",
                JSONObject().put("targetLang", prop("string", "Target language code."))
                    .put("sourceLang", prop("string", "Source language, default auto."))
                    .put("tabId", tabId), listOf("targetLang")))
            .put(tool("block_domain", "Block a domain (and subdomains) for the current profile: all requests refused.",
                JSONObject().put("domain", prop("string", "Domain, e.g. example.com.")), listOf("domain")))
            .put(tool("unblock_domain", "Remove a domain block for the current profile.",
                JSONObject().put("domain", prop("string", "Domain.")), listOf("domain")))
            .put(tool("list_blocked_domains", "List blocked domains for the current profile.", JSONObject()))
            .put(tool("set_proxy", "Set/clear the current profile proxy (http/https/socks5 URL; blank = direct). Credentials are never echoed back.",
                JSONObject().put("proxyUrl", prop("string", "Proxy URL, blank to clear.")), listOf("proxyUrl")))
            .put(tool("set_user_agent", "Set/clear the current profile custom user agent (blank = profile default). WebViews recreate.",
                JSONObject().put("userAgent", prop("string", "User agent string, blank to clear.")), listOf("userAgent")))
            .put(tool("clear_data", "Clear cookies + site storage for one domain in the current profile.",
                JSONObject().put("domain", prop("string", "Domain, e.g. example.com.")), listOf("domain")))
    }

    // ---- Execution ----

    /** Returns the MCP result object ({content:[...], isError?}). */
    fun call(name: String, args: JSONObject): JSONObject {
        // Track MCP activity in the McpService notification + MCP log so
        // use is visible/diagnosable while Sky is backgrounded. Recorded:
        // tool, result, duration, page domain + title, failure reason.
        // Never recorded/shown: full URLs, scripts, cookies, arguments.
        val startedAt = System.currentTimeMillis()
        fun record(ok: Boolean, error: String?) {
            val (domain, title) = pageContext(name, args)
            val cleanError = McpLog.sanitizeError(error)
            McpSettings.log(
                McpLogEntry(
                    atMs = startedAt, tool = name, ok = ok,
                    durationMs = System.currentTimeMillis() - startedAt,
                    domain = domain, title = title, error = cleanError,
                    foreground = McpRegistry.activityResumed
                )
            )
            McpService.reportToolCall(name, ok, cleanError, domain, title)
        }
        return try {
            val result = dispatch(name, args)
            record(ok = true, error = null)
            result
        } catch (e: McpToolException) {
            record(ok = false, error = e.message)
            errorResult(e.message ?: "refused")
        } catch (e: Throwable) {
            record(ok = false, error = e.message)
            errorResult("Error: ${e.message}")
        }
    }

    /**
     * Domain + title of the page a call touched, for the log/notification.
     * Cookie tools name their own URL, so their domain comes from the
     * argument (host only); everything else uses the active tab. Private
     * tabs contribute nothing.
     */
    private fun pageContext(name: String, args: JSONObject): Pair<String?, String?> {
        if (name == "get_cookies" || name == "set_cookies") {
            McpLog.domainOf(args.optString("url"))?.let { return it to null }
        }
        val vm = McpRegistry.viewModel() ?: return McpLog.domainOf(args.optString("url")) to null
        val tab = vm.currentTabs.value.firstOrNull { it.id == vm.activeTabId.value }
            ?: return McpLog.domainOf(args.optString("url")) to null
        if (tab.isPrivate) return null to null
        val domain = McpLog.domainOf(tab.url) ?: McpLog.domainOf(args.optString("url"))
        return domain to McpLog.cleanTitle(tab.title)
    }

    private fun textResult(text: String): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
        .put("isError", false)

    private fun jsonResult(json: JSONObject): JSONObject = textResult(json.toString())

    private fun errorResult(message: String): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
        .put("isError", true)

    private fun dispatch(name: String, args: JSONObject): JSONObject = when (name) {
        "list_tabs" -> listTabs()
        "open_tab" -> openTab(args)
        "close_tab" -> closeTab(args)
        "navigate" -> navigate(args)
        "reload", "back", "forward" -> tabAction(name, args)
        "get_page_text" -> pageText(args)
        "get_html" -> pageHtml(args)
        "screenshot" -> screenshot(args)
        "evaluate_js" -> evaluateJs(args)
        "list_profiles" -> listProfiles()
        "switch_profile" -> switchProfile(args)
        "get_cookies" -> getCookies(args)
        "set_cookies" -> setCookies(args)
        "activate_tab" -> activateTab(args)
        "click" -> click(args)
        "type_text" -> typeText(args)
        "scroll" -> scroll(args)
        "wait_for" -> waitFor(args)
        "query_selector" -> querySelector(args)
        "find_in_page" -> findInPage(args)
        "download" -> download(args)
        "list_downloads" -> listDownloads()
        "upload_file" -> uploadFile(args)
        "list_history" -> listHistory(args)
        "delete_history" -> deleteHistory(args)
        "list_bookmarks" -> listBookmarks(args)
        "add_bookmark" -> addBookmark(args)
        "delete_bookmark" -> deleteBookmark(args)
        "network_log" -> pageLog(args, network = true)
        "console_log" -> pageLog(args, network = false)
        "press_key" -> pressKey(args)
        "hover" -> hover(args)
        "drag" -> drag(args)
        "select_option" -> selectOption(args)
        "set_checked" -> setChecked(args)
        "get_attribute" -> getAttribute(args)
        "set_attribute" -> setAttribute(args)
        "get_storage" -> storage(args, "get")
        "set_storage" -> storage(args, "set")
        "remove_storage" -> storage(args, "remove")
        "clear_storage" -> storage(args, "clear")
        "pdf_print" -> pdfPrint(args)
        "reader_mode" -> readerMode(args)
        "translate" -> translate(args)
        "block_domain" -> setDomainBlocked(args, true)
        "unblock_domain" -> setDomainBlocked(args, false)
        "list_blocked_domains" -> listBlockedDomains()
        "set_proxy" -> setProxy(args)
        "set_user_agent" -> setUserAgent(args)
        "clear_data" -> clearData(args)
        else -> throw McpToolException("Unknown tool: $name")
    }

    // ---- Helpers ----

    private fun viewModel(): BrowserViewModel =
        McpRegistry.viewModel() ?: throw McpToolException("Browser UI is not open; open Sky first.")

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var value: T? = null
        var failure: Throwable? = null
        Handler(Looper.getMainLooper()).post {
            try { value = block() } catch (t: Throwable) { failure = t }
            latch.countDown()
        }
        if (!latch.await(MAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw McpToolException("Timed out waiting for the browser UI thread.")
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    /** Resolves target tab id (arg or active) and enforces scope/private gates. */
    private fun resolveTabId(args: JSONObject): String {
        val vm = viewModel()
        val tabId = args.optString("tabId").ifBlank { vm.activeTabId.value }
        if (tabId.isBlank()) throw McpToolException("No active tab.")
        val tab = vm.currentTabs.value.firstOrNull { it.id == tabId }
            ?: vm.normalTabs.value.firstOrNull { it.id == tabId }
            ?: throw McpToolException("Tab not found (or not in the current profile): $tabId")
        if (tab.isPrivate && !McpSettings.state.value.allowPrivateTabs) {
            throw McpToolException("Private tabs are excluded from MCP (opt in under Settings > MCP server).")
        }
        if (!tab.isPrivate && !McpSettings.profileInScope(tab.profileId)) {
            throw McpToolException("Profile ${tab.profileId} is not in MCP scope.")
        }
        return tabId
    }

    /**
     * Waits for a tab's WebView to be composed/registered, activating the
     * tab first if it has none. While the app is backgrounded composition
     * still runs for tab-host state, but a just-opened or just-switched
     * tab needs a beat to register; failing instantly with "not loaded"
     * made every background open_tab unreadable. Returns null on timeout
     * (caller decides between a clear error and a deferred result).
     */
    private fun awaitWebView(tabId: String, timeoutMs: Long = WEBVIEW_WAIT_MS): android.webkit.WebView? {
        McpRegistry.tab(tabId)?.webView()?.let { return it }
        val vm = viewModel()
        onMain { if (vm.activeTabId.value != tabId) vm.selectTab(tabId, autoDismiss = false) }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            McpRegistry.tab(tabId)?.webView()?.let { return it }
            Thread.sleep(100)
        }
        return McpRegistry.tab(tabId)?.webView()
    }

    private fun backgroundNote(): String =
        if (McpRegistry.activityResumed) ""
        else " Sky is in the background; bring it to the foreground and retry."

    private fun runJs(tabId: String, script: String): String {
        val webView = awaitWebView(tabId)
            ?: throw McpToolException(
                "Tab WebView is not loaded yet; navigate or activate it first." + backgroundNote()
            )
        val requestId = McpJsBridge.newRequest()
        val wrapped = """
            (function(){
              var done = function(v){
                try { ${McpJsBridge.NAME}.result(${JSONObject.quote(requestId)},
                  typeof v === 'string' ? v : JSON.stringify(v === undefined ? null : v)); } catch(e) {}
              };
              try {
                var r = (function(){ return ($script); })();
                if (r && typeof r.then === 'function') {
                  r.then(done, function(e){ done(JSON.stringify({__mcpError: String(e)})); });
                } else { done(r); }
              } catch(e) { done(JSON.stringify({__mcpError: String(e)})); }
            })();
        """.trimIndent()
        onMain {
            // Backgrounded page: un-pause WebView + timers so JS runs now,
            // not when Sky returns to foreground.
            runCatching { webView.onResume() }
            runCatching { webView.resumeTimers() }
            webView.evaluateJavascript(wrapped, null)
        }
        val payload = McpJsBridge.await(requestId, JS_TIMEOUT_MS)
            ?: throw McpToolException(
                "JavaScript evaluation timed out." +
                    if (McpRegistry.activityResumed) ""
                    else " Sky is in the background and page timers may be paused; " +
                        "bring it to the foreground and retry."
            )
        val parsed = runCatching { JSONObject(payload) }.getOrNull()
        parsed?.optString("__mcpError")?.takeIf { it.isNotBlank() }?.let {
            throw McpToolException("JavaScript error: $it")
        }
        return payload
    }

    // ---- Tools ----

    private fun listTabs(): JSONObject {
        val vm = viewModel()
        val allowPrivate = McpSettings.state.value.allowPrivateTabs
        val tabs = JSONArray()
        for (tab in vm.currentTabs.value) {
            if (tab.isPrivate && !allowPrivate) continue
            if (!tab.isPrivate && !McpSettings.profileInScope(tab.profileId)) continue
            val active = vm.activeTabState.value?.takeIf { it.id == tab.id }
            tabs.put(JSONObject()
                .put("tabId", tab.id)
                .put("profileId", tab.profileId)
                .put("url", active?.url ?: tab.url)
                .put("title", active?.title ?: tab.title)
                .put("active", tab.id == vm.activeTabId.value)
                .put("private", tab.isPrivate)
                .put("loaded", McpRegistry.tab(tab.id) != null)
                .put("loading", active?.isLoading ?: false))
        }
        return jsonResult(JSONObject()
            .put("currentProfileId", vm.currentProfileId.value)
            .put("privateMode", vm.isPrivateMode.value)
            .put("browserForeground", McpRegistry.activityResumed)
            .put("tabs", tabs))
    }

    /**
     * MCP navigation is http(s) or a search query only. Explicit other
     * schemes (file:, data:, javascript:, intent:, about:, content:) are
     * refused: a token holder must not reach local files or script URLs
     * through navigate/open_tab. Bare hosts and phrases pass through to
     * the omnibox parser.
     */
    private fun requireNavigableUrl(url: String) {
        val match = Regex("^([A-Za-z][A-Za-z0-9+.-]*):").find(url.trim())
        val scheme = match?.groupValues?.get(1)?.lowercase()
        // host:port (example.com:8080/path, localhost:8931) is not a scheme.
        val afterColon = match?.let { url.trim().substring(it.value.length) } ?: ""
        val looksLikeHostPort = scheme != null && afterColon.firstOrNull()?.isDigit() == true
        if (scheme != null && !looksLikeHostPort && scheme != "http" && scheme != "https") {
            throw McpToolException("Refused URL scheme '$scheme:' — MCP navigation is http(s) or a search query only.")
        }
    }

    private fun openTab(args: JSONObject): JSONObject {
        val vm = viewModel()
        if (vm.isPrivateMode.value && !McpSettings.state.value.allowPrivateTabs) {
            throw McpToolException("Browser is in private mode; private tabs are excluded from MCP.")
        }
        val profileId = vm.currentProfileId.value
        if (!McpSettings.profileInScope(profileId)) {
            throw McpToolException("Current profile $profileId is not in MCP scope.")
        }
        val url = args.optString("url")
        if (url.isNotBlank()) requireNavigableUrl(url)
        val tabId = onMain { vm.mcpOpenTab(url, profileId) }
        // Wait for the new tab's WebView to compose/register so an
        // immediate get_page_text works, foreground or background. On
        // timeout the tab still exists and loads when Sky is foregrounded;
        // say so instead of pretending it is ready.
        val loaded = awaitWebView(tabId) != null
        val result = JSONObject()
            .put("tabId", tabId).put("profileId", profileId).put("url", url)
            .put("loaded", loaded)
            .put("browserForeground", McpRegistry.activityResumed)
        if (!loaded) {
            result.put(
                "note",
                "Tab created but its WebView has not loaded yet." + backgroundNote()
            )
        }
        return jsonResult(result)
    }

    private fun closeTab(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val vm = viewModel()
        onMain { vm.closeTab(tabId) }
        return textResult("Closed tab $tabId")
    }

    private fun navigate(args: JSONObject): JSONObject {
        val url = args.optString("url").ifBlank { throw McpToolException("url is required") }
        requireNavigableUrl(url)
        val tabId = resolveTabId(args)
        val vm = viewModel()
        // Background navigate (Redmi bug): LoadUrl SharedFlow collector
        // is Compose LaunchedEffect, paused backgrounded, event lost,
        // tab never loads, screenshot "WebView is not loaded". Load
        // the registered WebView directly instead.
        val wv = awaitWebView(tabId, 15_000)
        val parsed = onMain { vm.mcpNavigate(tabId, url, directLoad = wv != null) }
        if (wv != null && parsed.isNotBlank()) {
            onMain {
                runCatching { wv.onResume() }
                runCatching { wv.resumeTimers() }
                wv.loadUrl(parsed)
            }
        }
        // Honest loaded: poll until the new document commits (readyState
        // leaves the previous page). Returning loaded=true on WebView
        // existence alone raced DOM tools against the previous/partial
        // document on Redmi background (query_selector h1 count 0,
        // wait_for timeout on a page get_page_text could already read).
        var readyState = ""
        var committed = false
        if (wv != null && parsed.isNotBlank()) {
            val deadline = System.currentTimeMillis() + NAVIGATE_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                val state = runCatching {
                    jsJson(tabId, "(function(){return {readyState:document.readyState,url:location.href};})()")
                }.getOrNull()
                if (state != null) {
                    readyState = state.optString("readyState")
                    val here = state.optString("url")
                    val targetHost = runCatching { java.net.URI(parsed).host }.getOrNull()
                    val hereHost = runCatching { java.net.URI(here).host }.getOrNull()
                    if (here.isNotBlank() && here != "about:blank" &&
                        (targetHost == null || hereHost == targetHost) &&
                        (readyState == "interactive" || readyState == "complete")
                    ) { committed = true; break }
                }
                Thread.sleep(250)
            }
        }
        return jsonResult(
            JSONObject().put("tabId", tabId).put("url", parsed.ifBlank { url })
                .put("loaded", committed)
                .put("readyState", readyState)
                .put("browserForeground", McpRegistry.activityResumed)
        )
    }

    private fun tabAction(action: String, args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val vm = viewModel()
        awaitWebView(tabId)
        onMain { vm.mcpTabAction(tabId, action) }
        return textResult("$action tab $tabId")
    }

    private fun pageText(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val cap = args.optInt("maxChars", MAX_TEXT_CHARS).coerceIn(1_000, MAX_TEXT_CHARS)
        // innerText is layout-dependent and drops content when the
        // WebView is backgrounded/not laid out; textContent is not.
        val raw = runJs(tabId, "((document.body ? (document.body.innerText || document.body.textContent || '') : '')).slice(0, $cap)")
        val text = runCatching { JSONObject("{\"v\":$raw}").optString("v") }.getOrDefault(raw)
        return textResult(text)
    }

    private fun pageHtml(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val cap = args.optInt("maxChars", MAX_HTML_CHARS).coerceIn(1_000, MAX_HTML_CHARS)
        val raw = runJs(tabId, "document.documentElement.outerHTML.slice(0, $cap)")
        val html = runCatching { JSONObject("{\"v\":$raw}").optString("v") }.getOrDefault(raw)
        return textResult(html)
    }

    /** True when sampled pixels are (near-)uniform white/transparent. */
    private fun isBlank(bitmap: Bitmap): Boolean {
        val stepX = (bitmap.width / 16).coerceAtLeast(1)
        val stepY = (bitmap.height / 16).coerceAtLeast(1)
        var x = stepX / 2
        while (x < bitmap.width) {
            var y = stepY / 2
            while (y < bitmap.height) {
                val px = bitmap[x, y]
                val a = android.graphics.Color.alpha(px)
                if (a > 8) {
                    val r = android.graphics.Color.red(px)
                    val g = android.graphics.Color.green(px)
                    val b = android.graphics.Color.blue(px)
                    if (r < 248 || g < 248 || b < 248) return false
                }
                y += stepY
            }
            x += stepX
        }
        return true
    }

    // TODO(foreground-experimental, Xi 2026-12-26, dev-7 Redmi):
    // Keep run Foreground is Experimental. When the app is fully
    // backgrounded on a real device, the tab WebView is killed / not
    // loaded ("Tab WebView is not loaded") despite the KeepFG service
    // and its render loop, so MCP screenshot always fails in the
    // background there. Other MCP tools keep working backgrounded,
    // and screenshot works foreground/PiP (browserForeground=true)
    // and on the emulator. Future work: keep/revive the WebView
    // itself while backgrounded (not just the render cache), prove
    // it on the Redmi with browserForeground=false, then drop the
    // Experimental badge. Do not claim background screenshot fixed
    // from emulator/foreground evidence.
    // Runs on an MCP server (worker) thread; every WebView touch below is
    // marshalled through onMain. AGP 9.5 lint infers a main-thread
    // requirement from the onMain lambda and flags the polling loop.
    @SuppressLint("ThreadConstraint")
    private fun screenshot(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        // Wait for the page to finish loading before capturing: a
        // screenshot taken mid-load is blank even with Keep run
        // Foreground rendering. Bounded wait, then capture anyway.
        run {
            val deadline = System.currentTimeMillis() + 6_000
            while (System.currentTimeMillis() < deadline) {
                val progress = runCatching {
                    onMain { McpRegistry.tab(tabId)?.webView()?.progress ?: 100 }
                }.getOrDefault(100)
                if (progress >= 100) break
                Thread.sleep(250)
            }
            Thread.sleep(400) // render settle after load finish
        }
        // Keep run Foreground (independent feature): its loop keeps a fresh
        // render of the active tab (static pages included); return that
        // same render instead of drawing a cold backgrounded WebView.
        run {
            // Fresh cached render wins regardless of toggle state now:
            // it is the last valid background frame.
            val cached = com.sky.browser.foreground.PageRender.cached(tabId)
            if (cached != null) {
                val out = ByteArrayOutputStream()
                cached.compress(Bitmap.CompressFormat.PNG, 100, out)
                val png = out.toByteArray()
                if (png.size <= MAX_SCREENSHOT_BYTES) {
                    return JSONObject()
                        .put("content", JSONArray().put(JSONObject()
                            .put("type", "image")
                            .put("data", Base64.encodeToString(png, Base64.NO_WRAP))
                            .put("mimeType", "image/png")))
                        .put("isError", false)
                }
            }
        }
        val webView = awaitWebView(tabId, 15_000)
            ?: throw McpToolException("Tab WebView is not loaded." + backgroundNote())
        // Let Compose lay the tab out before drawing it; in the
        // background layout can take longer than a fixed sleep.
        val layoutDeadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < layoutDeadline) {
            val laidOut = onMain { webView.width > 0 && webView.height > 0 }
            if (laidOut) break
            Thread.sleep(100)
        }
        // A hardware-accelerated WebView with no window (app
        // backgrounded) composites nothing into a software canvas:
        // draw() yields a blank white PNG even though the page is
        // alive. Force a software layer and a fresh frame first.
        val prevLayer = onMain {
            runCatching { webView.onResume() }
            runCatching { webView.resumeTimers() }
            val prev = webView.layerType
            if (prev != android.view.View.LAYER_TYPE_SOFTWARE) {
                webView.setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            }
            webView.invalidate()
            prev
        }
        Thread.sleep(700)
        val png = try {
            onMain {
            runCatching { webView.onResume() }
            runCatching { webView.resumeTimers() }
            var width = webView.width
            var height = webView.height
            if (width <= 0 || height <= 0) {
                // A tab composed while backgrounded never got a window
                // layout pass. Measure/layout it offscreen at display
                // size so it can still be drawn; foreground layout will
                // redo this properly when Sky returns.
                val metrics = webView.resources.displayMetrics
                val w = metrics.widthPixels.coerceAtLeast(1)
                val h = metrics.heightPixels.coerceAtLeast(1)
                webView.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
                )
                webView.layout(0, 0, w, h)
                width = webView.width
                height = webView.height
            }
            if (width <= 0 || height <= 0) {
                throw McpToolException(
                    "Tab is not laid out (width=$width height=$height)." + backgroundNote()
                )
            }
            if (width > 8192 || height > 8192) {
                throw McpToolException("Tab is too large to screenshot (width=$width height=$height).")
            }
            var scale = minOf(1f, 720f / width)
            var bytes: ByteArray
            do {
                val bitmap = createBitmap(
                    (width * scale).toInt().coerceAtLeast(1),
                    (height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888
                )
                val canvas = Canvas(bitmap)
                canvas.scale(scale, scale)
                webView.draw(canvas)
                if (isBlank(bitmap)) {
                    // Software draw still blank: fall back to the
                    // legacy picture capture, which records the
                    // display list without needing a window.
                    @Suppress("DEPRECATION")
                    val picture = runCatching { webView.capturePicture() }.getOrNull()
                    if (picture != null && picture.width > 0 && picture.height > 0) {
                        canvas.drawColor(android.graphics.Color.WHITE)
                        canvas.withScale(
                            width.toFloat() / picture.width,
                            height.toFloat() / picture.height
                        ) { picture.draw(canvas) }
                    }
                }
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                bitmap.recycle()
                bytes = out.toByteArray()
                scale *= 0.7f
            } while (bytes.size > MAX_SCREENSHOT_BYTES && scale > 0.05f)
            bytes
            }
        } catch (e: McpToolException) {
            throw e
        } catch (t: Throwable) {
            // Drawing a backgrounded/destroyed WebView must surface as a
            // tool error, never take the app down with it.
            throw McpToolException("Screenshot failed: ${t.message}" + backgroundNote())
        }
        if (!com.sky.browser.foreground.KeepRunForegroundSettings.enabled.value) {
            runCatching { onMain { webView.setLayerType(prevLayer, null); webView.invalidate() } }
        }
        if (png.size > MAX_SCREENSHOT_BYTES) throw McpToolException("Screenshot exceeds size cap.")
        return JSONObject()
            .put("content", JSONArray().put(JSONObject()
                .put("type", "image")
                .put("data", Base64.encodeToString(png, Base64.NO_WRAP))
                .put("mimeType", "image/png")))
            .put("isError", false)
    }

    private fun evaluateJs(args: JSONObject): JSONObject {
        if (!McpSettings.state.value.allowEvaluateJs) {
            throw McpToolException("evaluate_js is disabled. Enable it under Settings > MCP server (separate opt-in).")
        }
        val script = args.optString("script").ifBlank { throw McpToolException("script is required") }
        if (script.length > 100_000) throw McpToolException("script exceeds 100000 chars.")
        val tabId = resolveTabId(args)
        return textResult(runJs(tabId, script))
    }

    private fun listProfiles(): JSONObject {
        val vm = viewModel()
        val profiles = JSONArray()
        for (profile in vm.profiles.value) {
            profiles.put(JSONObject()
                .put("profileId", profile.id)
                .put("name", profile.displayName)
                .put("current", profile.id == vm.currentProfileId.value)
                .put("inScope", McpSettings.profileInScope(profile.id))
                .put("locked", vm.mcpProfileLocked(profile.id)))
        }
        return jsonResult(JSONObject().put("profiles", profiles))
    }

    private fun switchProfile(args: JSONObject): JSONObject {
        val profileId = args.optString("profileId").ifBlank { throw McpToolException("profileId is required") }
        val vm = viewModel()
        if (vm.profiles.value.none { it.id == profileId }) {
            throw McpToolException("Profile not found: $profileId")
        }
        if (!McpSettings.profileInScope(profileId)) {
            throw McpToolException("Profile $profileId is not in MCP scope.")
        }
        if (vm.mcpProfileLocked(profileId)) {
            throw McpToolException("Profile $profileId is device-auth locked; unlock it in the app first. MCP never bypasses the lock.")
        }
        onMain { vm.switchProfile(profileId) }
        Thread.sleep(300)
        return jsonResult(JSONObject()
            .put("currentProfileId", vm.currentProfileId.value)
            .put("activeTabId", vm.activeTabId.value)
            .put("browserForeground", McpRegistry.activityResumed))
    }

    private fun cookieProfileId(args: JSONObject): String {
        val vm = viewModel()
        val profileId = args.optString("profileId").ifBlank { vm.currentProfileId.value }
        if (profileId == "private_session") {
            if (!McpSettings.state.value.allowPrivateTabs) {
                throw McpToolException("Private profile cookies are excluded from MCP.")
            }
            return profileId
        }
        // Must be a real profile: an unknown id would otherwise pass the
        // default all-profiles scope and create a fresh cookie jar.
        if (vm.profiles.value.none { it.id == profileId }) {
            throw McpToolException("Profile not found: $profileId")
        }
        if (!McpSettings.profileInScope(profileId)) {
            throw McpToolException("Profile $profileId is not in MCP scope.")
        }
        // Same lock gate as switch_profile: cookie tools must not read or
        // write a device-auth locked profile's session jar.
        if (vm.mcpProfileLocked(profileId)) {
            throw McpToolException("Profile $profileId is device-auth locked; unlock it in the app first. MCP never bypasses the lock.")
        }
        return profileId
    }

    /** Cookie tools operate on http(s) URLs only; returns the URL host. */
    private fun requireCookieUrl(url: String): String {
        val uri = runCatching { url.toUri() }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        val host = uri?.host?.lowercase()
        if ((scheme != "http" && scheme != "https") || host.isNullOrBlank()) {
            throw McpToolException("Cookie url must be an http(s) URL with a host: $url")
        }
        return host
    }

    private fun requireCookiesOptIn() {
        if (!McpSettings.state.value.allowCookies) {
            throw McpToolException("Cookie tools are disabled. Enable them under Settings > MCP server (separate opt-in).")
        }
    }

    private fun getCookies(args: JSONObject): JSONObject {
        requireCookiesOptIn()
        val profileId = cookieProfileId(args)
        val vm = viewModel()
        val url = args.optString("url").ifBlank {
            vm.activeTabState.value?.url?.takeIf { it.isNotBlank() }
                ?: throw McpToolException("url is required (no active tab URL).")
        }
        requireCookieUrl(url)
        val cookies = onMain {
            val manager = WebViewProfileManager.cookieManagerFor(profileId)
            manager.flush()
            var header = manager.getCookie(url)
            if (header.isNullOrBlank()) {
                val origin = runCatching {
                    val u = url.toUri()
                    "${u.scheme}://${u.host}/"
                }.getOrNull()
                if (origin != null && origin != url) header = manager.getCookie(origin)
            }
            UserScriptCookies.parseCookieHeader(header)
        }
        val array = JSONArray()
        for (cookie in cookies) {
            array.put(JSONObject()
                .put("name", cookie.name)
                .put("value", cookie.value)
                // Android CookieManager exposes name=value only (HttpOnly
                // included). Attributes are null, never fabricated.
                .put("domain", JSONObject.NULL)
                .put("path", JSONObject.NULL)
                .put("secure", JSONObject.NULL)
                .put("httpOnly", JSONObject.NULL)
                .put("sameSite", JSONObject.NULL)
                .put("expirationDate", JSONObject.NULL)
                .put("session", JSONObject.NULL))
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("url", url).put("cookies", array))
    }

    private fun setCookies(args: JSONObject): JSONObject {
        requireCookiesOptIn()
        val profileId = cookieProfileId(args)
        val url = args.optString("url").ifBlank { throw McpToolException("url is required") }
        val urlHost = requireCookieUrl(url)
        val cookies = args.optJSONArray("cookies") ?: throw McpToolException("cookies array is required")
        if (cookies.length() > 200) throw McpToolException("At most 200 cookies per call.")
        val setStrings = (0 until cookies.length()).map { i ->
            val c = cookies.optJSONObject(i) ?: throw McpToolException("cookies[$i] is not an object")
            // Domain attribute must cover the URL host (same rule as the
            // cookie-editor import): no planting cookies for foreign sites.
            val domainAttr = c.optString("domain").takeIf { it.isNotBlank() }
            if (domainAttr != null) {
                val d = domainAttr.trim().lowercase().removePrefix(".")
                if (urlHost != d && !urlHost.endsWith(".$d")) {
                    throw McpToolException("cookies[$i]: domain $domainAttr does not cover $urlHost")
                }
            }
            try {
                UserScriptCookies.buildSetCookie(
                    name = c.optString("name"),
                    value = c.optString("value"),
                    domain = c.optString("domain").takeIf { it.isNotBlank() },
                    path = c.optString("path").takeIf { it.isNotBlank() },
                    secure = c.optBoolean("secure", false),
                    httpOnly = c.optBoolean("httpOnly", false),
                    sameSite = c.optString("sameSite").takeIf { it.isNotBlank() },
                    expirationDateSeconds = if (c.has("expirationDate") && !c.isNull("expirationDate"))
                        c.optLong("expirationDate") else null
                )
            } catch (e: IllegalArgumentException) {
                throw McpToolException("cookies[$i]: ${e.message}")
            }
        }
        onMain {
            val manager = WebViewProfileManager.cookieManagerFor(profileId)
            setStrings.forEach { manager.setCookie(url, it) }
            manager.flush()
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("url", url).put("set", setStrings.size))
    }

    // ---- Interaction / data tools (Xi: lengkapi MCP tools) ----
    // Interaction tools (click/type_text/upload_file) can submit forms
    // and mutate pages: same power class as evaluate_js, same opt-in.
    // Read tools follow get_page_text. Data tools are current-profile
    // only, scope + lock gated, private mode excluded.

    private fun requireInteractionOptIn(tool: String) {
        if (!McpSettings.state.value.allowEvaluateJs) {
            throw McpToolException(
                "$tool is disabled. It shares the evaluate_js opt-in " +
                    "(Settings > MCP server) because it can mutate/submit pages."
            )
        }
    }

    private fun jsJson(tabId: String, script: String): JSONObject {
        val raw = runJs(tabId, script)
        return runCatching { JSONObject(raw) }.getOrElse {
            throw McpToolException("Unexpected page result: ${raw.take(200)}")
        }
    }

    private fun activateTab(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val vm = viewModel()
        onMain { vm.selectTab(tabId, autoDismiss = false) }
        val loaded = awaitWebView(tabId) != null
        return jsonResult(JSONObject()
            .put("tabId", tabId).put("activeTabId", vm.activeTabId.value)
            .put("loaded", loaded)
            .put("browserForeground", McpRegistry.activityResumed))
    }

    private fun click(args: JSONObject): JSONObject {
        requireInteractionOptIn("click")
        val tabId = resolveTabId(args)
        val selector = args.optString("selector")
        val text = args.optString("text")
        val hasPoint = args.has("x") && args.has("y")
        if (selector.isBlank() && text.isBlank() && !hasPoint) {
            throw McpToolException("selector, text, or x+y is required")
        }
        val find = when {
            selector.isNotBlank() ->
                "document.querySelector(${JSONObject.quote(selector)})"
            text.isNotBlank() -> """
                (function(){var t=${JSONObject.quote(text.lowercase())};
                var els=document.querySelectorAll('a,button,[role=button],input[type=submit],input[type=button]');
                for(var i=0;i<els.length;i++){var s=(els[i].innerText||els[i].value||'').trim().toLowerCase();
                if(s.indexOf(t)>=0)return els[i];}return null;})()
            """.trimIndent()
            else -> "document.elementFromPoint(${args.optInt("x")},${args.optInt("y")})"
        }
        val result = jsJson(tabId, """
            (function(){var el=$find;
            if(!el)return {clicked:false,error:'element not found'};
            el.scrollIntoView({block:'center'});
            var info={clicked:true,tag:el.tagName.toLowerCase(),
              text:(el.innerText||el.value||'').trim().slice(0,200),
              href:el.href||null};
            el.click();return info;})()
        """.trimIndent())
        if (!result.optBoolean("clicked")) {
            throw McpToolException("Click failed: ${result.optString("error", "element not found")}")
        }
        return jsonResult(result)
    }

    private fun typeText(args: JSONObject): JSONObject {
        requireInteractionOptIn("type_text")
        val tabId = resolveTabId(args)
        val selector = args.optString("selector").ifBlank { throw McpToolException("selector is required") }
        if (!args.has("text")) throw McpToolException("text is required")
        val text = args.optString("text")
        if (text.length > 100_000) throw McpToolException("text exceeds 100000 chars.")
        val submit = args.optBoolean("submit", false)
        val clear = args.optBoolean("clear", true)
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {typed:false,error:'element not found'};
            el.scrollIntoView({block:'center'});el.focus();
            var v=${JSONObject.quote(text)};
            if(el.isContentEditable){if($clear)el.innerText='';document.execCommand('insertText',false,v);}
            else{var proto=el.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
              var setter=Object.getOwnPropertyDescriptor(proto,'value');
              var next=$clear?v:(el.value||'')+v;
              if(setter&&setter.set)setter.set.call(el,next);else el.value=next;
              el.dispatchEvent(new Event('input',{bubbles:true}));
              el.dispatchEvent(new Event('change',{bubbles:true}));}
            var submitted=false;
            if($submit){var form=el.form||el.closest('form');
              if(form){if(form.requestSubmit)form.requestSubmit();else form.submit();submitted=true;}
              else{el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',bubbles:true}));submitted=true;}}
            return {typed:true,tag:el.tagName.toLowerCase(),
              value:(el.value!==undefined?el.value:el.innerText||'').slice(0,200),submitted:submitted};})()
        """.trimIndent())
        if (!result.optBoolean("typed")) {
            throw McpToolException("Type failed: ${result.optString("error", "element not found")}")
        }
        return jsonResult(result)
    }

    private fun scroll(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = args.optString("selector")
        val to = args.optString("to").lowercase()
        val script = when {
            selector.isNotBlank() -> """
                (function(){var el=document.querySelector(${JSONObject.quote(selector)});
                if(!el)return {scrolled:false,error:'element not found'};
                el.scrollIntoView({block:'center'});
                return {scrolled:true,x:window.scrollX,y:window.scrollY};})()
            """.trimIndent()
            to == "top" -> "(function(){window.scrollTo(0,0);return {scrolled:true,x:window.scrollX,y:window.scrollY};})()"
            to == "bottom" -> "(function(){window.scrollTo(0,document.body.scrollHeight);return {scrolled:true,x:window.scrollX,y:window.scrollY};})()"
            else -> "(function(){window.scrollBy(${args.optInt("dx")},${args.optInt("dy")});" +
                "return {scrolled:true,x:window.scrollX,y:window.scrollY};})()"
        }
        val result = jsJson(tabId, script)
        if (!result.optBoolean("scrolled")) {
            throw McpToolException("Scroll failed: ${result.optString("error", "element not found")}")
        }
        return jsonResult(result)
    }

    private fun waitFor(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = args.optString("selector")
        val text = args.optString("text")
        if (selector.isBlank() && text.isBlank()) {
            throw McpToolException("selector and/or text is required")
        }
        val timeoutMs = args.optLong("timeoutMs", 10_000).coerceIn(500, 30_000)
        val checks = mutableListOf<String>()
        if (selector.isNotBlank()) {
            checks += "!!document.querySelector(${JSONObject.quote(selector)})"
        }
        if (text.isNotBlank()) {
            checks += "(((document.body?(document.body.innerText||''):'').indexOf(${JSONObject.quote(text)})>=0)" +
                "||((document.body?(document.body.textContent||''):'').indexOf(${JSONObject.quote(text)})>=0))"
        }
        val script = "(function(){return {found:${checks.joinToString("&&")},url:location.href};})()"
        val started = System.currentTimeMillis()
        while (true) {
            val result = jsJson(tabId, script)
            val elapsed = System.currentTimeMillis() - started
            if (result.optBoolean("found")) {
                return jsonResult(result.put("elapsedMs", elapsed))
            }
            if (elapsed >= timeoutMs) {
                throw McpToolException("wait_for timed out after ${timeoutMs}ms (selector/text not present).")
            }
            Thread.sleep(250)
        }
    }

    private fun querySelector(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = args.optString("selector").ifBlank { throw McpToolException("selector is required") }
        val limit = args.optInt("limit", 20).coerceIn(1, 50)
        val script = """
            (function(){var els=document.querySelectorAll(${JSONObject.quote(selector)});
            var out=[];
            for(var i=0;i<els.length&&i<$limit;i++){var el=els[i];var r=el.getBoundingClientRect();
              out.push({tag:el.tagName.toLowerCase(),id:el.id||null,
                className:(el.className&&el.className.baseVal!==undefined?el.className.baseVal:String(el.className||'')).slice(0,100),
                text:(el.innerText||el.textContent||'').trim().slice(0,200),
                href:el.href||null,
                value:(el.value!==undefined&&el.type!=='password')?String(el.value).slice(0,200):null,
                type:el.type||null,
                rect:{x:Math.round(r.x),y:Math.round(r.y),width:Math.round(r.width),height:Math.round(r.height)},
                visible:r.width>0&&r.height>0&&getComputedStyle(el).visibility!=='hidden'});}
            return {count:els.length,elements:out,url:location.href,readyState:document.readyState};})()
        """.trimIndent()
        val result = jsJson(tabId, script)
        // Background loads can commit late; a zero count while the
        // document is still loading is not an answer yet.
        var current = result
        val deadline = System.currentTimeMillis() + 5_000
        while (current.optInt("count") == 0 &&
            current.optString("readyState") != "complete" &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(250)
            current = jsJson(tabId, script)
        }
        return jsonResult(current)
    }

    private fun findInPage(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val query = args.optString("query").ifBlank { throw McpToolException("query is required") }
        val result = jsJson(tabId, """
            (function(){var q=${JSONObject.quote(query)};
            var text=document.body?(document.body.innerText||document.body.textContent||''):'';
            var lower=text.toLowerCase(),needle=q.toLowerCase(),count=0,contexts=[],idx=0;
            while(true){idx=lower.indexOf(needle,idx);if(idx<0)break;count++;
              if(contexts.length<5)contexts.push(text.slice(Math.max(0,idx-60),idx+q.length+60).replace(/\s+/g,' '));
              idx+=Math.max(1,needle.length);}
            return {query:q,count:count,contexts:contexts};})()
        """.trimIndent())
        return jsonResult(result)
    }

    /** Current-profile data gate: scope, lock, no private mode. */
    private fun dataProfileId(): String {
        val vm = viewModel()
        if (vm.isPrivateMode.value) {
            throw McpToolException("Private mode: history/bookmarks/downloads are excluded from MCP.")
        }
        val profileId = vm.currentProfileId.value
        if (!McpSettings.profileInScope(profileId)) {
            throw McpToolException("Current profile $profileId is not in MCP scope.")
        }
        if (vm.mcpProfileLocked(profileId)) {
            throw McpToolException("Profile $profileId is device-auth locked; unlock it in the app first.")
        }
        return profileId
    }

    private fun download(args: JSONObject): JSONObject {
        val url = args.optString("url").ifBlank { throw McpToolException("url is required") }
        val host = requireCookieUrl(url) // http(s) + host only, same gate
        val profileId = dataProfileId()
        val tabId = if (args.optString("tabId").isNotBlank()) resolveTabId(args)
            else viewModel().activeTabId.value
        val vm = viewModel()
        onMain {
            vm.handleDownloadRequest(
                url = url, userAgent = "", contentDisposition = "",
                mimetype = "", contentLength = -1,
                originatingTabId = tabId.ifBlank { null },
                originatingProfileId = profileId, isPrivateOrigin = false
            )
        }
        return jsonResult(JSONObject()
            .put("queued", true).put("domain", host).put("profileId", profileId)
            .put("note", "Track progress with list_downloads."))
    }

    private fun listDownloads(): JSONObject {
        val profileId = dataProfileId()
        val vm = viewModel()
        val items = JSONArray()
        for (item in vm.downloads.value.take(100)) {
            items.put(JSONObject()
                .put("id", item.id).put("filename", item.filename)
                .put("url", item.url).put("mimeType", item.mimeType)
                .put("status", item.status).put("fileSizeBytes", item.fileSizeBytes)
                .put("createdAt", item.createdAt))
        }
        return jsonResult(JSONObject().put("profileId", profileId).put("downloads", items))
    }

    private fun uploadFile(args: JSONObject): JSONObject {
        requireInteractionOptIn("upload_file")
        val tabId = resolveTabId(args)
        val selector = args.optString("selector").ifBlank { throw McpToolException("selector is required") }
        val name = args.optString("name").ifBlank { throw McpToolException("name is required") }
        val base64 = args.optString("base64").ifBlank { throw McpToolException("base64 is required") }
        if (base64.length > 4_000_000) throw McpToolException("base64 exceeds ~3MB file cap.")
        val mime = args.optString("mimeType").ifBlank { "application/octet-stream" }
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {uploaded:false,error:'element not found'};
            if(el.type!=='file')return {uploaded:false,error:'element is not input[type=file]'};
            var bin=atob(${JSONObject.quote(base64)});
            var bytes=new Uint8Array(bin.length);
            for(var i=0;i<bin.length;i++)bytes[i]=bin.charCodeAt(i);
            var file=new File([bytes],${JSONObject.quote(name)},{type:${JSONObject.quote(mime)}});
            var dt=new DataTransfer();dt.items.add(file);el.files=dt.files;
            el.dispatchEvent(new Event('input',{bubbles:true}));
            el.dispatchEvent(new Event('change',{bubbles:true}));
            return {uploaded:true,name:file.name,size:file.size,type:file.type};})()
        """.trimIndent())
        if (!result.optBoolean("uploaded")) {
            throw McpToolException("Upload failed: ${result.optString("error", "element not found")}")
        }
        return jsonResult(result)
    }

    private fun listHistory(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val query = args.optString("query").lowercase()
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val vm = viewModel()
        val items = JSONArray()
        var matched = 0
        for (item in vm.history.value) {
            if (query.isNotBlank() &&
                !item.url.lowercase().contains(query) &&
                !item.title.lowercase().contains(query)
            ) continue
            matched++
            if (items.length() < limit) {
                items.put(JSONObject()
                    .put("id", item.id).put("url", item.url)
                    .put("title", item.title).put("visitedAt", item.visitedAt))
            }
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("matched", matched)
            .put("note", "Loaded history window for the current profile.")
            .put("history", items))
    }

    private fun deleteHistory(args: JSONObject): JSONObject {
        dataProfileId()
        val vm = viewModel()
        if (args.optBoolean("all", false)) {
            onMain { vm.clearAllHistory() }
            return textResult("Cleared all history for the current profile.")
        }
        if (!args.has("id")) throw McpToolException("id or all=true is required")
        val id = args.optLong("id")
        if (vm.history.value.none { it.id == id }) {
            throw McpToolException("History entry not found in current profile: $id")
        }
        onMain { vm.deleteHistoryItem(id) }
        return textResult("Deleted history entry $id")
    }

    private fun listBookmarks(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val query = args.optString("query").lowercase()
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val vm = viewModel()
        val items = JSONArray()
        var matched = 0
        for (item in vm.bookmarks.value) {
            if (query.isNotBlank() &&
                !item.url.lowercase().contains(query) &&
                !item.title.lowercase().contains(query)
            ) continue
            matched++
            if (items.length() < limit) {
                items.put(JSONObject()
                    .put("id", item.id).put("url", item.url)
                    .put("title", item.title).put("folderName", item.folderName)
                    .put("createdAt", item.createdAt))
            }
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("matched", matched)
            .put("bookmarks", items))
    }

    private fun addBookmark(args: JSONObject): JSONObject {
        val profileId = dataProfileId()
        val url = args.optString("url").ifBlank { throw McpToolException("url is required") }
        requireCookieUrl(url)
        val title = args.optString("title")
        val vm = viewModel()
        onMain { vm.mcpAddBookmark(url, title) }
        return jsonResult(JSONObject()
            .put("added", true).put("profileId", profileId).put("url", url)
            .put("title", title.ifBlank { url }))
    }

    private fun deleteBookmark(args: JSONObject): JSONObject {
        dataProfileId()
        if (!args.has("id")) throw McpToolException("id is required")
        val id = args.optLong("id")
        val vm = viewModel()
        val bookmark = vm.bookmarks.value.firstOrNull { it.id == id }
            ?: throw McpToolException("Bookmark not found in current profile: $id")
        onMain { vm.deleteBookmark(bookmark) }
        return textResult("Deleted bookmark $id")
    }

    private fun pageLog(args: JSONObject, network: Boolean): JSONObject {
        val tabId = resolveTabId(args)
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val entries = if (network) McpPageLog.networkJson(tabId, limit)
            else McpPageLog.consoleJson(tabId, limit)
        if (args.optBoolean("clear", false)) McpPageLog.clear(tabId)
        return jsonResult(JSONObject()
            .put("tabId", tabId)
            .put(if (network) "requests" else "messages", entries)
            .put("note", "In-memory only, recorded while MCP enabled; private tabs excluded."))
    }

    // ---- Batch 2 tools (Xi gas all) ----
    // Same gates: interaction/config mutation = evaluate_js opt-in,
    // storage = cookies opt-in (session data), profile config =
    // dataProfileId scope+lock gate. MCP log via call() wrapper.

    private fun selectorArg(args: JSONObject): String =
        args.optString("selector").ifBlank { throw McpToolException("selector is required") }

    private fun pressKey(args: JSONObject): JSONObject {
        requireInteractionOptIn("press_key")
        val tabId = resolveTabId(args)
        val key = args.optString("key").ifBlank { throw McpToolException("key is required") }
        if (key.length > 32) throw McpToolException("key too long")
        val selector = args.optString("selector")
        val result = jsJson(tabId, """
            (function(){var el=${if (selector.isNotBlank()) "document.querySelector(${JSONObject.quote(selector)})" else "document.activeElement||document.body"};
            if(!el)return {pressed:false,error:'element not found'};
            el.scrollIntoView({block:'center'});if(el.focus)el.focus();
            var k=${JSONObject.quote(key)};
            var opts={key:k,code:k,bubbles:true,cancelable:true};
            el.dispatchEvent(new KeyboardEvent('keydown',opts));
            el.dispatchEvent(new KeyboardEvent('keypress',opts));
            if(k.length===1&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA')&&!el.readOnly){
              document.execCommand('insertText',false,k);}
            if(k==='Enter'){var form=el.form||(el.closest?el.closest('form'):null);
              if(form&&(el.tagName==='INPUT')){if(form.requestSubmit)form.requestSubmit();else form.submit();}}
            el.dispatchEvent(new KeyboardEvent('keyup',opts));
            return {pressed:true,key:k,tag:el.tagName?el.tagName.toLowerCase():null};})()
        """.trimIndent())
        if (!result.optBoolean("pressed")) throw McpToolException("Press failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun hover(args: JSONObject): JSONObject {
        requireInteractionOptIn("hover")
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {hovered:false,error:'element not found'};
            el.scrollIntoView({block:'center'});var r=el.getBoundingClientRect();
            var opts={bubbles:true,clientX:r.x+r.width/2,clientY:r.y+r.height/2};
            ['mouseenter','mouseover','mousemove'].forEach(function(t){
              el.dispatchEvent(new MouseEvent(t,opts));});
            return {hovered:true,tag:el.tagName.toLowerCase(),
              text:(el.innerText||'').trim().slice(0,200)};})()
        """.trimIndent())
        if (!result.optBoolean("hovered")) throw McpToolException("Hover failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun drag(args: JSONObject): JSONObject {
        requireInteractionOptIn("drag")
        val tabId = resolveTabId(args)
        val fromSel = args.optString("fromSelector")
        val toSel = args.optString("toSelector")
        val hasFromPoint = args.has("fromX") && args.has("fromY")
        val hasToPoint = args.has("toX") && args.has("toY")
        if ((fromSel.isBlank() && !hasFromPoint) || (toSel.isBlank() && !hasToPoint)) {
            throw McpToolException("fromSelector/fromX+fromY and toSelector/toX+toY are required")
        }
        val fromFind = if (fromSel.isNotBlank())
            "document.querySelector(${JSONObject.quote(fromSel)})"
        else "document.elementFromPoint(${args.optInt("fromX")},${args.optInt("fromY")})"
        val toFind = if (toSel.isNotBlank())
            "document.querySelector(${JSONObject.quote(toSel)})"
        else "document.elementFromPoint(${args.optInt("toX")},${args.optInt("toY")})"
        val result = jsJson(tabId, """
            (function(){var src=$fromFind;var dst=$toFind;
            if(!src)return {dragged:false,error:'source not found'};
            if(!dst)return {dragged:false,error:'target not found'};
            src.scrollIntoView({block:'center'});
            var sr=src.getBoundingClientRect(),dr=dst.getBoundingClientRect();
            var sx=sr.x+sr.width/2,sy=sr.y+sr.height/2,dx=dr.x+dr.width/2,dy=dr.y+dr.height/2;
            function mouse(el,t,x,y){el.dispatchEvent(new MouseEvent(t,
              {bubbles:true,cancelable:true,clientX:x,clientY:y,button:0}));}
            var dt=null;try{dt=new DataTransfer();}catch(e){}
            function dnd(el,t){var ev=new DragEvent(t,{bubbles:true,cancelable:true,
              clientX:dx,clientY:dy});if(dt){try{Object.defineProperty(ev,'dataTransfer',
              {value:dt});}catch(e){}}el.dispatchEvent(ev);}
            mouse(src,'mousedown',sx,sy);
            dnd(src,'dragstart');
            for(var i=1;i<=5;i++){var x=sx+(dx-sx)*i/5,y=sy+(dy-sy)*i/5;
              mouse(document.elementFromPoint(x,y)||dst,'mousemove',x,y);dnd(dst,'dragover');}
            dnd(dst,'drop');dnd(src,'dragend');
            mouse(dst,'mouseup',dx,dy);
            return {dragged:true,from:src.tagName.toLowerCase(),
              to:dst.tagName.toLowerCase()};})()
        """.trimIndent())
        if (!result.optBoolean("dragged")) throw McpToolException("Drag failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun selectOption(args: JSONObject): JSONObject {
        requireInteractionOptIn("select_option")
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val value = if (args.has("value")) args.optString("value") else null
        val text = args.optString("text")
        val index = if (args.has("index")) args.optInt("index") else -1
        if (value == null && text.isBlank() && index < 0) {
            throw McpToolException("value, text, or index is required")
        }
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {selected:false,error:'element not found'};
            if(el.tagName!=='SELECT')return {selected:false,error:'element is not <select>'};
            var want=${if (value != null) JSONObject.quote(value) else "null"};
            var wantText=${JSONObject.quote(text.lowercase())};
            var wantIndex=$index;var found=-1;
            for(var i=0;i<el.options.length;i++){var o=el.options[i];
              if(want!==null&&o.value===want){found=i;break;}
              if(wantText&&(o.text||'').trim().toLowerCase().indexOf(wantText)>=0){found=i;break;}}
            if(found<0&&wantIndex>=0&&wantIndex<el.options.length)found=wantIndex;
            if(found<0)return {selected:false,error:'option not found',
              options:Array.from(el.options).slice(0,50).map(function(o){
                return {value:o.value,text:(o.text||'').trim().slice(0,100)};})};
            el.selectedIndex=found;
            el.dispatchEvent(new Event('input',{bubbles:true}));
            el.dispatchEvent(new Event('change',{bubbles:true}));
            return {selected:true,index:found,value:el.value,
              text:(el.options[found].text||'').trim().slice(0,200)};})()
        """.trimIndent())
        if (!result.optBoolean("selected")) {
            throw McpToolException("Select failed: ${result.optString("error")} ${result.optJSONArray("options") ?: ""}")
        }
        return jsonResult(result)
    }

    private fun setChecked(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_checked")
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val checked = args.optBoolean("checked", true)
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {done:false,error:'element not found'};
            if(el.type!=='checkbox'&&el.type!=='radio')
              return {done:false,error:'element is not checkbox/radio'};
            el.scrollIntoView({block:'center'});
            if(el.checked!==$checked)el.click();
            if(el.checked!==$checked){el.checked=$checked;
              el.dispatchEvent(new Event('input',{bubbles:true}));
              el.dispatchEvent(new Event('change',{bubbles:true}));}
            return {done:true,checked:el.checked,type:el.type,
              name:el.name||null,value:el.value||null};})()
        """.trimIndent())
        if (!result.optBoolean("done")) throw McpToolException("Set checked failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun getAttribute(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val name = args.optString("name")
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {found:false,error:'element not found'};
            var name=${JSONObject.quote(name)};
            if(name)return {found:true,tag:el.tagName.toLowerCase(),name:name,
              value:el.getAttribute(name)};
            var attrs={};for(var i=0;i<el.attributes.length;i++){
              attrs[el.attributes[i].name]=String(el.attributes[i].value).slice(0,500);}
            return {found:true,tag:el.tagName.toLowerCase(),attributes:attrs};})()
        """.trimIndent())
        if (!result.optBoolean("found")) throw McpToolException("Get attribute failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun setAttribute(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_attribute")
        val tabId = resolveTabId(args)
        val selector = selectorArg(args)
        val name = args.optString("name").ifBlank { throw McpToolException("name is required") }
        if (!name.matches(Regex("[A-Za-z][A-Za-z0-9_.:-]*"))) {
            throw McpToolException("Invalid attribute name: $name")
        }
        val remove = args.optBoolean("remove", false)
        val value = args.optString("value")
        if (!remove && !args.has("value")) throw McpToolException("value or remove=true is required")
        if (value.length > 100_000) throw McpToolException("value exceeds 100000 chars.")
        val result = jsJson(tabId, """
            (function(){var el=document.querySelector(${JSONObject.quote(selector)});
            if(!el)return {done:false,error:'element not found'};
            if($remove)el.removeAttribute(${JSONObject.quote(name)});
            else el.setAttribute(${JSONObject.quote(name)},${JSONObject.quote(value)});
            return {done:true,tag:el.tagName.toLowerCase(),
              name:${JSONObject.quote(name)},
              value:el.getAttribute(${JSONObject.quote(name)})};})()
        """.trimIndent())
        if (!result.optBoolean("done")) throw McpToolException("Set attribute failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun storage(args: JSONObject, op: String): JSONObject {
        requireCookiesOptIn()
        val tabId = resolveTabId(args)
        val area = args.optString("area", if (op == "clear") "both" else "local").lowercase()
        if (area !in setOf("local", "session", "both")) {
            throw McpToolException("area must be local, session, or both")
        }
        if (op != "clear" && area == "both") {
            throw McpToolException("area both is only valid for clear_storage")
        }
        val key = args.optString("key")
        if (op in setOf("set", "remove") && key.isBlank()) {
            throw McpToolException("key is required")
        }
        val value = args.optString("value")
        if (value.length > 100_000) throw McpToolException("value exceeds 100000 chars.")
        val store = if (area == "session") "window.sessionStorage" else "window.localStorage"
        val script = when (op) {
            "get" -> if (key.isNotBlank()) """
                (function(){try{var v=$store.getItem(${JSONObject.quote(key)});
                return {ok:true,area:${JSONObject.quote(area)},key:${JSONObject.quote(key)},
                  value:v===null?null:String(v).slice(0,100000),exists:v!==null};}
                catch(e){return {ok:false,error:String(e)};}})()
            """.trimIndent() else """
                (function(){try{var out={};var s=$store;
                for(var i=0;i<s.length&&i<200;i++){var k=s.key(i);
                  out[k]=String(s.getItem(k)).slice(0,2000);}
                return {ok:true,area:${JSONObject.quote(area)},count:s.length,entries:out};}
                catch(e){return {ok:false,error:String(e)};}})()
            """.trimIndent()
            "set" -> """
                (function(){try{$store.setItem(${JSONObject.quote(key)},${JSONObject.quote(value)});
                return {ok:true,area:${JSONObject.quote(area)},key:${JSONObject.quote(key)},
                  length:$store.length};}
                catch(e){return {ok:false,error:String(e)};}})()
            """.trimIndent()
            "remove" -> """
                (function(){try{var existed=$store.getItem(${JSONObject.quote(key)})!==null;
                $store.removeItem(${JSONObject.quote(key)});
                return {ok:true,area:${JSONObject.quote(area)},key:${JSONObject.quote(key)},
                  existed:existed};}
                catch(e){return {ok:false,error:String(e)};}})()
            """.trimIndent()
            else -> """
                (function(){try{var cleared={};
                if(${JSONObject.quote(area)}!=='session'){cleared.local=window.localStorage.length;
                  window.localStorage.clear();}
                if(${JSONObject.quote(area)}!=='local'){cleared.session=window.sessionStorage.length;
                  window.sessionStorage.clear();}
                return {ok:true,area:${JSONObject.quote(area)},cleared:cleared};}
                catch(e){return {ok:false,error:String(e)};}})()
            """.trimIndent()
        }
        val result = jsJson(tabId, script)
        if (!result.optBoolean("ok")) throw McpToolException("Storage $op failed: ${result.optString("error")}")
        return jsonResult(result)
    }

    private fun pdfPrint(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val webView = awaitWebView(tabId)
            ?: throw McpToolException("Tab WebView is not loaded yet." + backgroundNote())
        val vm = viewModel()
        val title = vm.currentTabs.value.firstOrNull { it.id == tabId }?.title ?: "Sky_Page"
        val jobName = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60).ifBlank { "Sky_Page" }
        onMain {
            var ctx: android.content.Context? = webView.context
            var activity: android.app.Activity? = null
            while (ctx != null) {
                if (ctx is android.app.Activity) { activity = ctx; break }
                ctx = (ctx as? android.content.ContextWrapper)?.baseContext
            }
            val printManager = (activity ?: webView.context)
                .getSystemService(android.content.Context.PRINT_SERVICE)
                as? android.print.PrintManager
                ?: throw McpToolException("Print service unavailable on this device")
            printManager.print(
                jobName, webView.createPrintDocumentAdapter(jobName),
                android.print.PrintAttributes.Builder().build()
            )
        }
        return jsonResult(JSONObject()
            .put("printDialogOpened", true).put("jobName", jobName)
            .put("browserForeground", McpRegistry.activityResumed)
            .put("note", "Choose Save as PDF in the system print dialog." +
                if (McpRegistry.activityResumed) "" else " Sky is backgrounded; dialog appears when foregrounded."))
    }

    private fun readerMode(args: JSONObject): JSONObject {
        val tabId = resolveTabId(args)
        val cap = args.optInt("maxChars", 50_000).coerceIn(1_000, 200_000)
        val result = jsJson(tabId, """
            (function(){try{
            var title=(document.querySelector('h1')||{}).innerText||document.title||'';
            var byline=(document.querySelector('.byline,.author,[rel="author"],[itemprop="author"]')||{}).innerText||'';
            var candidates=Array.from(document.querySelectorAll(
              'article,main,[role="main"],.post-content,.article-body,.entry-content'));
            var article=null,best=0;
            candidates.forEach(function(c){var len=(c.innerText||'').trim().length;
              if(len>best){best=len;article=c;}});
            var paragraphs=Array.from(document.querySelectorAll('p'))
              .map(function(p){return p.innerText.trim();})
              .filter(function(t){return t.length>25;});
            var pText=paragraphs.join('\n\n');
            var text=article?article.innerText:'';
            if(pText.length>text.trim().length)text=pText;
            if(!text||text.length<50)text=document.body?document.body.innerText:'';
            text=text.trim().slice(0,$cap);
            var words=text.split(/\s+/).filter(function(w){return w;}).length;
            return {title:title.trim(),byline:byline.trim(),text:text,
              wordCount:words,readingTimeMinutes:Math.max(1,Math.round(words/200)),
              url:location.href};
            }catch(e){return {title:document.title,byline:'',text:'',
              wordCount:0,readingTimeMinutes:1,url:location.href,error:String(e)};}})()
        """.trimIndent())
        return jsonResult(result)
    }

    private fun translate(args: JSONObject): JSONObject {
        requireInteractionOptIn("translate")
        val tabId = resolveTabId(args)
        val target = args.optString("targetLang").ifBlank {
            throw McpToolException("targetLang is required")
        }
        val source = args.optString("sourceLang", "auto").ifBlank { "auto" }
        val langRe = Regex("[A-Za-z]{2,3}(-[A-Za-z]{2,4})?")
        if (!target.matches(langRe) || (source != "auto" && !source.matches(langRe))) {
            throw McpToolException("Invalid language code (use e.g. id, en, zh-CN)")
        }
        val vm = viewModel()
        val currentUrl = vm.currentTabs.value.firstOrNull { it.id == tabId }?.url.orEmpty()
        requireCookieUrl(currentUrl)
        val translated = "https://translate.google.com/translate?sl=$source&tl=$target&u=" +
            java.net.URLEncoder.encode(currentUrl, "UTF-8")
        val wv = awaitWebView(tabId, 15_000)
        val parsed = onMain { vm.mcpNavigate(tabId, translated, directLoad = wv != null) }
        if (wv != null && parsed.isNotBlank()) {
            onMain {
                runCatching { wv.onResume() }
                runCatching { wv.resumeTimers() }
                wv.loadUrl(parsed)
            }
        }
        return jsonResult(JSONObject()
            .put("tabId", tabId).put("targetLang", target).put("sourceLang", source)
            .put("domain", McpLog.domainOf(currentUrl))
            .put("loaded", wv != null)
            .put("browserForeground", McpRegistry.activityResumed)
            .put("note", "Page URL sent to Google Translate."))
    }

    private fun domainArg(args: JSONObject): String {
        val raw = args.optString("domain").ifBlank { throw McpToolException("domain is required") }
        return com.sky.browser.privacy.BlockedDomains.normalize(raw)
            ?: throw McpToolException("Invalid domain: $raw")
    }

    private fun setDomainBlocked(args: JSONObject, blocked: Boolean): JSONObject {
        val profileId = dataProfileId()
        val domain = domainArg(args)
        val domains = com.sky.browser.privacy.BlockedDomains.setBlocked(profileId, domain, blocked)
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("domain", domain)
            .put("blocked", blocked)
            .put("blockedDomains", JSONArray(domains.sorted())))
    }

    private fun listBlockedDomains(): JSONObject {
        val profileId = dataProfileId()
        return jsonResult(JSONObject()
            .put("profileId", profileId)
            .put("blockedDomains", JSONArray(
                com.sky.browser.privacy.BlockedDomains.list(profileId).sorted())))
    }

    private fun currentProfile(): com.sky.browser.data.model.BrowserProfile {
        val profileId = dataProfileId()
        return viewModel().profiles.value.firstOrNull { it.id == profileId }
            ?: throw McpToolException("Current profile not found: $profileId")
    }

    private fun setProxy(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_proxy")
        if (!args.has("proxyUrl")) throw McpToolException("proxyUrl is required (blank = direct)")
        val proxyUrl = args.optString("proxyUrl").trim()
        if (proxyUrl.isNotBlank() &&
            com.sky.browser.privacy.ProfileProxyManager.parseProxyUrl(proxyUrl) == null
        ) {
            // Never echo the raw value: it may carry credentials.
            throw McpToolException("Invalid proxy URL (use http/https/socks5://host:port).")
        }
        val profile = currentProfile()
        val vm = viewModel()
        onMain { vm.updateProfile(profile.copy(proxyUrl = proxyUrl)) }
        val parsed = com.sky.browser.privacy.ProfileProxyManager.parseProxyUrl(proxyUrl)
        return jsonResult(JSONObject()
            .put("profileId", profile.id)
            .put("proxy", if (parsed == null) JSONObject.NULL else
                "${parsed.scheme}://${parsed.host}:${parsed.port}")
            .put("direct", parsed == null)
            .put("note", "Applied to current profile; WebViews recreate."))
    }

    private fun setUserAgent(args: JSONObject): JSONObject {
        requireInteractionOptIn("set_user_agent")
        if (!args.has("userAgent")) throw McpToolException("userAgent is required (blank = default)")
        val ua = com.sky.browser.browser.sanitizeUserAgent(args.optString("userAgent"))
        val profile = currentProfile()
        val vm = viewModel()
        onMain { vm.updateProfile(profile.copy(customUserAgent = ua)) }
        return jsonResult(JSONObject()
            .put("profileId", profile.id)
            .put("userAgent", ua.ifBlank { JSONObject.NULL })
            .put("custom", ua.isNotBlank())
            .put("note", "WebViews recreate with the new identity."))
    }

    private fun clearData(args: JSONObject): JSONObject {
        requireInteractionOptIn("clear_data")
        val profileId = dataProfileId()
        val domain = domainArg(args)
        val vm = viewModel()
        var cookiesRemoved = 0
        onMain {
            val manager = WebViewProfileManager.cookieManagerFor(profileId)
            for (scheme in listOf("https", "http")) {
                for (host in listOf(domain, "www.$domain")) {
                    val url = "$scheme://$host/"
                    val header = manager.getCookie(url) ?: continue
                    for (cookie in UserScriptCookies.parseCookieHeader(header)) {
                        manager.setCookie(url,
                            "${cookie.name}=; Max-Age=0; Path=/; Domain=$domain")
                        manager.setCookie(url,
                            "${cookie.name}=; Max-Age=0; Path=/")
                        cookiesRemoved++
                    }
                }
            }
            manager.flush()
            // Site storage (localStorage/IndexedDB) for both origins.
            runCatching {
                val storage = android.webkit.WebStorage.getInstance()
                storage.deleteOrigin("https://$domain")
                storage.deleteOrigin("http://$domain")
                storage.deleteOrigin("https://www.$domain")
                storage.deleteOrigin("http://www.$domain")
            }
        }
        return jsonResult(JSONObject()
            .put("profileId", profileId).put("domain", domain)
            .put("cookiesRemoved", cookiesRemoved)
            .put("siteStorageCleared", true)
            .put("note", "Reload tabs on this domain to see the effect."))
    }
}

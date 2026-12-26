package com.sky.browser.mcp

import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.sky.browser.browser.BrowserViewModel
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Live bridge between the MCP server threads and the Compose UI:
 * the current [BrowserViewModel] and one WebView per retained tab.
 * Weak references only — the registry never keeps a tab alive.
 */
object McpRegistry {

    class TabWebView(
        val tabId: String,
        val profileId: String,
        val isPrivate: Boolean,
        webView: WebView
    ) {
        val ref = WeakReference(webView)
        fun webView(): WebView? = ref.get()
    }

    @Volatile private var viewModelRef: WeakReference<BrowserViewModel>? = null
    private val tabs = ConcurrentHashMap<String, TabWebView>()

    /**
     * Whether MainActivity is resumed. MCP tools use this to explain
     * background behaviour (deferred composition, paused page timers)
     * instead of failing with a bare "not loaded".
     */
    @Volatile var activityResumed: Boolean = false
        private set

    fun setActivityResumed(resumed: Boolean) {
        activityResumed = resumed
    }

    /**
     * True while the MCP foreground service runs. WebViews must stay
     * alive (no onPause, timers running, faked visibility) so tools work
     * with Sky backgrounded, like an in-app browser driven remotely.
     * Turning it on wakes every registered tab immediately.
     */
    @Volatile var mcpKeepAlive: Boolean = false
        private set

    fun setMcpKeepAlive(on: Boolean) {
        mcpKeepAlive = on
        if (on) wakeAllTabs()
    }

    /**
     * True while Keep run Foreground (its own feature, independent of
     * MCP) runs: WebViews stay alive backgrounded for the notification
     * page preview.
     */
    @Volatile var foregroundKeepAlive: Boolean = false
        private set

    fun setForegroundKeepAlive(on: Boolean) {
        foregroundKeepAlive = on
        if (on) wakeAllTabs()
    }

    /** Either background-keep-alive feature is holding WebViews awake. */
    val keepAliveInBackground: Boolean
        get() = mcpKeepAlive || foregroundKeepAlive

    /** Resume every registered WebView + JS timers (main thread only). */
    fun wakeAllTabs() {
        for (tab in tabs.values) {
            val wv = tab.webView() ?: continue
            runCatching { wv.onResume() }
            runCatching { wv.resumeTimers() }
        }
    }

    fun registerViewModel(viewModel: BrowserViewModel) {
        viewModelRef = WeakReference(viewModel)
    }

    fun viewModel(): BrowserViewModel? = viewModelRef?.get()

    fun registerTab(tabId: String, profileId: String, isPrivate: Boolean, webView: WebView) {
        tabs[tabId] = TabWebView(tabId, profileId, isPrivate, webView)
        // Result channel for evaluate_js / page extraction. The interface is
        // inert without a live request id minted by a token-authenticated
        // MCP call; page JS cannot forge a pending id.
        runCatching { webView.addJavascriptInterface(McpJsBridge, McpJsBridge.NAME) }
    }

    fun unregisterTab(tabId: String, webView: WebView) {
        val current = tabs[tabId] ?: return
        if (current.webView() === webView || current.webView() == null) {
            tabs.remove(tabId)
        }
    }

    fun tab(tabId: String): TabWebView? = tabs[tabId]?.takeIf { it.webView() != null }

    fun tabIds(): Set<String> = tabs.keys.toSet()
}

/**
 * Page -> native result channel for script evaluation. A result is only
 * accepted for a request id currently awaited by an MCP tool call.
 */
object McpJsBridge {

    const val NAME = "__skyMcp"

    private class Pending {
        val latch = CountDownLatch(1)
        @Volatile var payload: String? = null
    }

    private val pending = ConcurrentHashMap<String, Pending>()

    fun newRequest(): String {
        val id = UUID.randomUUID().toString()
        pending[id] = Pending()
        return id
    }

    fun cancel(requestId: String) {
        pending.remove(requestId)
    }

    /** Blocks the calling (server) thread until the page answers or timeout. */
    fun await(requestId: String, timeoutMs: Long): String? {
        val entry = pending[requestId] ?: return null
        val done = entry.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        pending.remove(requestId)
        return if (done) entry.payload else null
    }

    @JavascriptInterface
    fun result(requestId: String, payload: String) {
        val entry = pending[requestId] ?: return
        // Cap what a page can push back through the bridge.
        entry.payload = payload.take(2_000_000)
        entry.latch.countDown()
    }
}

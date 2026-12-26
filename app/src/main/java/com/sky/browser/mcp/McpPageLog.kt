package com.sky.browser.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory per-tab network/console capture for the MCP network_log and
 * console_log tools. Recorded only while the MCP server is enabled and
 * never for private tabs; nothing is persisted. URLs are stored without
 * query/fragment (tokens live there), console messages are capped.
 */
object McpPageLog {

    private const val CAP_PER_TAB = 200
    private const val MAX_MESSAGE_CHARS = 500

    data class NetworkEntry(
        val atMs: Long, val method: String, val url: String,
        val mainFrame: Boolean, val blocked: Boolean
    ) {
        fun toJson() = JSONObject()
            .put("atMs", atMs).put("method", method).put("url", url)
            .put("mainFrame", mainFrame).put("blocked", blocked)
    }

    data class ConsoleEntry(
        val atMs: Long, val level: String, val message: String,
        val sourceDomain: String?, val line: Int
    ) {
        fun toJson() = JSONObject()
            .put("atMs", atMs).put("level", level).put("message", message)
            .put("sourceDomain", sourceDomain ?: JSONObject.NULL).put("line", line)
    }

    private val network = ConcurrentHashMap<String, ArrayDeque<NetworkEntry>>()
    private val console = ConcurrentHashMap<String, ArrayDeque<ConsoleEntry>>()

    private fun <T> push(map: ConcurrentHashMap<String, ArrayDeque<T>>, tabId: String, entry: T) {
        val deque = map.getOrPut(tabId) { ArrayDeque() }
        synchronized(deque) {
            deque.addLast(entry)
            while (deque.size > CAP_PER_TAB) deque.removeFirst()
        }
    }

    fun recordNetwork(tabId: String, method: String, url: String, mainFrame: Boolean, blocked: Boolean) {
        if (!McpSettings.state.value.enabled) return
        push(network, tabId, NetworkEntry(
            System.currentTimeMillis(), method, stripQuery(url), mainFrame, blocked
        ))
    }

    fun recordConsole(tabId: String, level: String, message: String, source: String?, line: Int) {
        if (!McpSettings.state.value.enabled) return
        push(console, tabId, ConsoleEntry(
            System.currentTimeMillis(), level,
            message.take(MAX_MESSAGE_CHARS), McpLog.domainOf(source ?: ""), line
        ))
    }

    fun networkJson(tabId: String, limit: Int): JSONArray {
        val deque = network[tabId] ?: return JSONArray()
        val items = synchronized(deque) { deque.toList() }.takeLast(limit)
        return JSONArray().also { arr -> items.forEach { arr.put(it.toJson()) } }
    }

    fun consoleJson(tabId: String, limit: Int): JSONArray {
        val deque = console[tabId] ?: return JSONArray()
        val items = synchronized(deque) { deque.toList() }.takeLast(limit)
        return JSONArray().also { arr -> items.forEach { arr.put(it.toJson()) } }
    }

    fun clear(tabId: String) {
        network.remove(tabId)
        console.remove(tabId)
    }

    internal fun stripQuery(url: String): String =
        url.substringBefore('?').substringBefore('#').take(500)
}

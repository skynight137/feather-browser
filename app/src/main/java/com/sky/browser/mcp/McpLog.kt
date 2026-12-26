package com.sky.browser.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * Minimal MCP development log (Xi, 2026-12-27): replaces the old audit
 * log. One record per tool call — tool, result, duration, page domain
 * and title, and the failure reason — so a failed call is diagnosable
 * from the export. Never stored: full URLs (query/fragment can carry
 * tokens), scripts, cookies, or any other argument values. Domain only.
 */
data class McpLogEntry(
    val atMs: Long,
    val tool: String,
    val ok: Boolean,
    val durationMs: Long,
    val domain: String? = null,
    val title: String? = null,
    val error: String? = null,
    val foreground: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject()
        .put("atMs", atMs)
        .put("tool", tool)
        .put("ok", ok)
        .put("durationMs", durationMs)
        .put("foreground", foreground)
        .apply {
            domain?.let { put("domain", it) }
            title?.let { put("title", it) }
            error?.let { put("error", it) }
        }

    fun toLine(): String {
        val time = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date(atMs))
        return buildString {
            append(time).append(' ').append(tool).append(' ')
            append(if (ok) "ok" else "FAIL")
            append(' ').append(durationMs).append("ms")
            append(if (foreground) " fg" else " bg")
            domain?.let { append(' ').append(it) }
            title?.let { append(" \"").append(it).append('"') }
            error?.let { append(" — ").append(it) }
        }
    }

    companion object {
        fun fromJson(o: JSONObject): McpLogEntry? {
            val tool = o.optString("tool").ifBlank { return null }
            return McpLogEntry(
                atMs = o.optLong("atMs"),
                tool = tool,
                ok = o.optBoolean("ok"),
                durationMs = o.optLong("durationMs"),
                domain = o.optString("domain").ifBlank { null },
                title = o.optString("title").ifBlank { null },
                error = o.optString("error").ifBlank { null },
                foreground = o.optBoolean("foreground", true)
            )
        }
    }
}

object McpLog {
    const val CAP = 200

    /** Host only — scheme, path, query, fragment and userinfo never kept. */
    fun domainOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val host = runCatching { URI(url.trim()).host }.getOrNull()
            ?: return null
        return host.lowercase().removePrefix("www.").ifBlank { null }
    }

    /** Titles are page-controlled: collapse whitespace, cap length. */
    fun cleanTitle(title: String?): String? =
        title?.replace(Regex("\\s+"), " ")?.trim()?.take(80)?.ifBlank { null }

    /**
     * Failure reasons are for development triage, but an error message
     * must never smuggle a full URL (query tokens) into the log:
     * URLs collapse to their domain, length is capped.
     */
    fun sanitizeError(message: String?): String? {
        if (message.isNullOrBlank()) return null
        val redacted = Regex("""https?://[^\s"']+""").replace(message) { m ->
            domainOf(m.value) ?: "<url>"
        }
        return redacted.replace(Regex("\\s+"), " ").trim().take(200).ifBlank { null }
    }

    fun entriesToJson(entries: List<McpLogEntry>): JSONArray =
        JSONArray().also { arr -> entries.forEach { arr.put(it.toJson()) } }

    fun entriesFromJson(raw: String?): List<McpLogEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { McpLogEntry.fromJson(it) }
        }.take(CAP)
    }
}

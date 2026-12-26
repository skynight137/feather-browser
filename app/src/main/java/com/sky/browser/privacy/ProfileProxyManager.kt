package com.sky.browser.privacy

import android.content.Context
import android.widget.Toast
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-Profile Network Routing & Proxy Manager.
 *
 * Bridges AndroidX WebKit's [ProxyController] (for WebView HTTP/HTTPS/WebSocket + DNS traffic)
 * and standard `java.net.Proxy` (for browser-side connections such as search suggestions
 * and first-party favicons) so each profile can route either directly or through its own
 * SOCKS5 / HTTP proxy (e.g., Orbot/Tor `socks5://127.0.0.1:9050` or a corporate HTTP proxy).
 *
 * Fail-closed rules:
 * - A non-blank but invalid proxy URL never falls back to a direct connection.
 *   The WebView override is pointed at a blackhole address and browser-side
 *   connections are refused, and the user is told why.
 * - Proxy credentials (`user:pass@`) are kept and percent-encoded into the
 *   WebKit rule instead of being silently dropped. `java.net.Proxy` cannot
 *   carry credentials, so browser-side requests through an authenticated
 *   proxy will fail authentication rather than leak direct; that is warned
 *   about once per distinct proxy value.
 * - Applies are generation-tracked: a callback from a superseded apply can
 *   never overwrite the rule a newer apply asked for.
 */
object ProfileProxyManager {

    data class ParsedProxy(
        val scheme: String, // "http", "https", or "socks5"
        val host: String, // IPv6 literals without brackets
        val port: Int,
        val username: String? = null,
        val password: String? = null
    ) {
        val hasAuth: Boolean get() = !username.isNullOrEmpty()

        fun toWebKitRule(): String {
            val auth = if (hasAuth) {
                val user = percentEncode(username.orEmpty())
                val pass = password?.let { ":" + percentEncode(it) } ?: ""
                "$user$pass@"
            } else {
                ""
            }
            val hostPart = if (host.contains(':')) "[$host]" else host
            return "$scheme://$auth$hostPart:$port"
        }

        fun toJavaNetProxy(): Proxy {
            val type = if (scheme.startsWith("socks", ignoreCase = true)) {
                Proxy.Type.SOCKS
            } else {
                Proxy.Type.HTTP
            }
            return Proxy(type, InetSocketAddress.createUnresolved(host, port))
        }

        // Never let credentials reach a log line through toString().
        override fun toString(): String =
            "ParsedProxy(scheme=$scheme, host=$host, port=$port, hasAuth=$hasAuth)"
    }

    /** Result of an [applyProfileProxy] call, for caller-side messaging. */
    enum class ApplyResult { DIRECT, PROXY, BLOCKED_INVALID, UNSUPPORTED }

    private val directExecutor = Executor { runnable -> runnable.run() }

    /**
     * Rule installed when the configured proxy is invalid: a discard-style
     * loopback endpoint where nothing listens, so requests fail instead of
     * leaking out on a direct connection.
     */
    private const val BLOCKED_RULE = "socks5://127.0.0.1:1"

    // The rule the latest apply asked for ("" = direct). Browser-side
    // connections follow the desired rule, not the last confirmed callback,
    // so a pending apply cannot leak through the previous profile's route.
    @Volatile
    private var desiredProxyRule: String = ""

    @Volatile
    private var appliedProxyRule: String = ""

    @Volatile
    private var desiredBlocked: Boolean = false

    private val applyGeneration = AtomicLong(0)

    // Rule of the most recent apply whose callback has not landed yet.
    @Volatile
    private var pendingProxyRule: String? = null

    @Volatile
    private var lastWarnedValue: String? = null

    fun isWebViewProxySupported(): Boolean = try {
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
    } catch (_: Throwable) {
        false
    }

    /**
     * Parses a user-entered proxy string such as:
     * - `socks5://127.0.0.1:9050`
     * - `http://user:pass@10.0.0.2:8080`
     * - `socks5://[::1]:9050` (IPv6 literal, brackets required)
     * - `127.0.0.1:8118` (defaults to `http`)
     *
     * Returns `null` if [raw] is blank or invalid. Use [isValidOrBlank] to
     * tell "no proxy" apart from "invalid proxy".
     */
    fun parseProxyUrl(raw: String?): ParsedProxy? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null

        val scheme: String
        var authority: String
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd >= 0) {
            scheme = trimmed.substring(0, schemeEnd).lowercase()
            authority = trimmed.substring(schemeEnd + 3)
        } else {
            scheme = "http"
            authority = trimmed
        }
        if (scheme !in setOf("http", "https", "socks5", "socks")) return null
        val canonicalScheme = if (scheme == "socks") "socks5" else scheme

        // A proxy authority has no path/query/fragment (a lone "/" is fine).
        val pathStart = authority.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (pathStart >= 0) {
            val tail = authority.substring(pathStart)
            if (tail != "/") return null
            authority = authority.substring(0, pathStart)
        }
        if (authority.isBlank()) return null

        // Optional userinfo: user[:pass]@ — split on the LAST '@' so a
        // password may contain an (encoded or literal) '@' before it.
        var username: String? = null
        var password: String? = null
        val atIndex = authority.lastIndexOf('@')
        if (atIndex >= 0) {
            val userInfo = authority.substring(0, atIndex)
            authority = authority.substring(atIndex + 1)
            if (userInfo.isBlank() || authority.isBlank()) return null
            val colon = userInfo.indexOf(':')
            if (colon >= 0) {
                username = percentDecode(userInfo.substring(0, colon))
                password = percentDecode(userInfo.substring(colon + 1))
            } else {
                username = percentDecode(userInfo)
            }
            if (username.isNullOrBlank()) return null
        }

        val host: String
        val portText: String
        if (authority.startsWith("[")) {
            // IPv6 literal: [::1]:9050
            val close = authority.indexOf(']')
            if (close < 0) return null
            host = authority.substring(1, close)
            val rest = authority.substring(close + 1)
            if (!rest.startsWith(":")) return null
            portText = rest.substring(1)
            if (!isValidIpv6Literal(host)) return null
        } else {
            val colon = authority.lastIndexOf(':')
            if (colon <= 0) return null
            host = authority.substring(0, colon)
            portText = authority.substring(colon + 1)
            if (host.contains(':')) return null // unbracketed IPv6 is ambiguous
            if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) {
                return null
            }
            if (host.startsWith(".")) return null
        }
        if (host.isBlank()) return null
        val port = portText.toIntOrNull() ?: return null
        if (port !in 1..65535) return null

        return ParsedProxy(
            scheme = canonicalScheme,
            host = host.lowercase(),
            port = port,
            username = username,
            password = password
        )
    }

    fun isValidOrBlank(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        return trimmed.isBlank() || parseProxyUrl(trimmed) != null
    }

    private fun isValidIpv6Literal(host: String): Boolean {
        if (!host.contains(':')) return false
        // Hex groups, colons, an optional embedded IPv4 tail, optional zone id.
        val zoneIndex = host.indexOf('%')
        val address = if (zoneIndex >= 0) host.substring(0, zoneIndex) else host
        if (zoneIndex >= 0 && host.substring(zoneIndex + 1).isBlank()) return false
        return address.all {
            it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.'
        }
    }

    private fun percentEncode(value: String): String {
        val unreserved = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        return buildString {
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val ch = (byte.toInt() and 0xFF).toChar()
                if (ch in unreserved) {
                    append(ch)
                } else {
                    append('%')
                    append(String.format("%02X", byte.toInt() and 0xFF))
                }
            }
        }
    }

    private fun percentDecode(value: String): String {
        if (!value.contains('%')) return value
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < value.length) {
            if (value[i] == '%' && i + 2 < value.length) {
                val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.add(hex.toByte())
                    i += 3
                    continue
                }
            }
            value[i].toString().toByteArray(Charsets.UTF_8).forEach { bytes.add(it) }
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /**
     * Applies (or clears) the WebView proxy override to match [proxyUrl].
     *
     * Blank means direct. A valid proxy is installed with no direct fallback.
     * An invalid non-blank value fails closed (blackhole rule + refused
     * browser-side connections) and warns via [context] when provided.
     */
    fun applyProfileProxy(
        proxyUrl: String?,
        context: Context? = null,
        onComplete: (() -> Unit)? = null
    ): ApplyResult {
        val trimmed = proxyUrl?.trim().orEmpty()
        val parsed = parseProxyUrl(trimmed)
        val invalid = trimmed.isNotBlank() && parsed == null
        val desiredRule = when {
            invalid -> BLOCKED_RULE
            parsed != null -> parsed.toWebKitRule()
            else -> ""
        }
        val result = when {
            invalid -> ApplyResult.BLOCKED_INVALID
            parsed != null -> ApplyResult.PROXY
            else -> ApplyResult.DIRECT
        }

        if (invalid) {
            // Do not echo the raw value: it may contain credentials.
            warnOnce(
                context,
                "invalid:${trimmed.hashCode()}",
                "Invalid proxy URL — traffic is blocked instead of going direct. " +
                    "Fix the proxy in profile settings."
            )
        } else if (parsed?.hasAuth == true) {
            warnOnce(
                context,
                "auth:${parsed.scheme}://${parsed.host}:${parsed.port}",
                "Proxy sign-in is sent to WebView pages; browser-side requests " +
                    "(suggestions, favicons) cannot authenticate and may fail."
            )
        }

        val generation = applyGeneration.incrementAndGet()
        desiredProxyRule = desiredRule
        desiredBlocked = invalid

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            appliedProxyRule = desiredRule
            if (parsed != null || invalid) {
                android.util.Log.w(
                    "SkyProxy",
                    "WebView proxy override unsupported; profile proxy cannot be enforced"
                )
            }
            onComplete?.invoke()
            return if (parsed != null || invalid) ApplyResult.UNSUPPORTED else result
        }

        if (appliedProxyRule == desiredRule && pendingProxyRule == null) {
            onComplete?.invoke()
            return result
        }
        pendingProxyRule = desiredRule

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            pendingProxyRule = null
            onComplete?.invoke()
            return result
        }
        try {
            val controller = if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                ProxyController.getInstance()
            } else {
                pendingProxyRule = null
                onComplete?.invoke()
                return result
            }
            if (desiredRule.isEmpty()) {
                controller.clearProxyOverride(directExecutor) {
                    // Ignore stale callbacks from a superseded apply.
                    if (applyGeneration.get() == generation) {
                        appliedProxyRule = ""
                        pendingProxyRule = null
                        onComplete?.invoke()
                    }
                }
            } else {
                // No bypass/fallback rules: if the proxy is unreachable the
                // request fails instead of leaking on a direct connection.
                val config = ProxyConfig.Builder()
                    .addProxyRule(desiredRule)
                    .build()
                controller.setProxyOverride(config, directExecutor) {
                    if (applyGeneration.get() == generation) {
                        appliedProxyRule = desiredRule
                        pendingProxyRule = null
                        onComplete?.invoke()
                    }
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w("SkyProxy", "Failed to apply proxy override", t)
            if (applyGeneration.get() == generation) pendingProxyRule = null
            onComplete?.invoke()
        }
        return result
    }

    private fun warnOnce(context: Context?, key: String, message: String) {
        if (lastWarnedValue == key) return
        lastWarnedValue = key
        android.util.Log.w("SkyProxy", message)
        if (context != null) {
            try {
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
            } catch (_: Throwable) { }
        }
    }

    /**
     * The `java.net.Proxy` for browser-initiated connections (search
     * suggestions, favicons, weather, artwork) so they follow the active
     * profile's route. Returns null when traffic must be refused (invalid
     * proxy configured): callers must abort instead of connecting direct.
     */
    fun getActiveJavaNetProxy(): Proxy? {
        if (desiredBlocked) return null
        val rule = desiredProxyRule
        if (rule.isBlank()) return Proxy.NO_PROXY
        val parsed = parseProxyUrl(rule) ?: return null
        return try {
            parsed.toJavaNetProxy()
        } catch (_: Throwable) {
            null
        }
    }

    /** True when a proxy (or a blocked invalid proxy) is currently desired. */
    fun isProxyActive(): Boolean = desiredBlocked || desiredProxyRule.isNotBlank()

    fun getActiveProxyRule(): String = if (desiredBlocked) "" else desiredProxyRule
}

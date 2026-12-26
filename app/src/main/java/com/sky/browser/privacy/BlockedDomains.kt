package com.sky.browser.privacy

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-profile blocked domains (MCP block_domain). Persisted in prefs,
 * enforced in WebViewContainer.shouldInterceptRequest for every request
 * whose host is the domain or a subdomain, main frame included.
 * Private sessions never consult this: their profile id is ephemeral and
 * MCP data tools are excluded there.
 */
object BlockedDomains {

    private const val PREFS = "sky_blocked_domains"
    private val cache = ConcurrentHashMap<String, Set<String>>()

    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun prefs() = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun list(profileId: String): Set<String> {
        cache[profileId]?.let { return it }
        val stored = prefs()?.getStringSet(profileId, emptySet())?.toSet() ?: emptySet()
        cache[profileId] = stored
        return stored
    }

    /** Returns normalized domain, or null when invalid. */
    fun normalize(raw: String): String? {
        val host = HostMatching.hostOfUrl(
            if (raw.contains("://")) raw else "https://$raw"
        ) ?: HostMatching.normalizeHost(raw)
        if (host.isBlank() || !host.contains('.') || host.contains(' ') ||
            host.contains('/') || host.contains(':')
        ) return null
        return host.removePrefix("www.")
    }

    fun setBlocked(profileId: String, domain: String, blocked: Boolean): Set<String> {
        val next = list(profileId).toMutableSet()
        if (blocked) {
            // Parent block makes subdomain rows redundant.
            next.removeAll { HostMatching.isSameOrSubdomain(it, domain) }
            next.add(domain)
        } else {
            next.removeAll { HostMatching.isSameOrSubdomain(domain, it) }
        }
        cache[profileId] = next
        prefs()?.edit()?.putStringSet(profileId, next)?.apply()
        return next
    }

    fun isBlocked(profileId: String, host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        return list(profileId).any { HostMatching.isSameOrSubdomain(host, it) }
    }
}

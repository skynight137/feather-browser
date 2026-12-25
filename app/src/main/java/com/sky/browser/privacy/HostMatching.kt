package com.com.sky.browser.privacy

import java.net.URI

/**
 * Exact host matching for security/privacy decisions.
 *
 * Substring checks such as `host.contains("youtube.com")` also match
 * lookalike hosts (`youtube.com.evil.example`, `notyoutube.com`), which
 * would let an unrelated site inherit YouTube/media treatment. Every
 * host decision in the browser goes through here instead: a host matches
 * a domain only when it is the domain itself or a subdomain of it.
 */
object HostMatching {

    /** Lowercases, trims whitespace and a single trailing root dot. */
    fun normalizeHost(raw: String?): String =
        raw?.trim()?.lowercase()?.removeSuffix(".").orEmpty()

    /**
     * True when [host] is [domain] or a subdomain of it. A leading `www.`
     * on either side is ignored so an exception stored for `www.example.com`
     * still covers `example.com` and vice versa.
     */
    fun isSameOrSubdomain(host: String?, domain: String?): Boolean {
        val normalizedHost = normalizeHost(host).removePrefix("www.")
        val normalizedDomain = normalizeHost(domain).removePrefix("www.")
        if (normalizedHost.isBlank() || normalizedDomain.isBlank()) return false
        return normalizedHost == normalizedDomain ||
            normalizedHost.endsWith(".$normalizedDomain")
    }

    /** Host of [url], or null when it cannot be parsed. Pure JVM (no android.net.Uri). */
    fun hostOfUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return try {
            URI(url.trim()).host?.let(::normalizeHost)?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    /** True when [url]'s host is one of [domains] or a subdomain of one. */
    fun urlHostMatchesAny(url: String?, domains: Collection<String>): Boolean {
        val host = hostOfUrl(url) ?: return false
        return domains.any { isSameOrSubdomain(host, it) }
    }

    /** True when [host] is one of [domains] or a subdomain of one. */
    fun hostMatchesAny(host: String?, domains: Collection<String>): Boolean {
        if (host.isNullOrBlank()) return false
        return domains.any { isSameOrSubdomain(host, it) }
    }

    val YOUTUBE_DOMAINS: Set<String> = setOf(
        "youtube.com",
        "youtube-nocookie.com",
        "youtu.be"
    )

    val MEDIA_DOMAINS: Set<String> = YOUTUBE_DOMAINS + setOf(
        "soundcloud.com",
        "spotify.com",
        "twitch.tv",
        "vimeo.com",
        "bandcamp.com",
        "dailymotion.com",
        "mixcloud.com",
        "audiomack.com",
        "deezer.com"
    )

    fun isYouTubeUrl(url: String?): Boolean = urlHostMatchesAny(url, YOUTUBE_DOMAINS)

    fun isMediaUrl(url: String?): Boolean = urlHostMatchesAny(url, MEDIA_DOMAINS)

    fun isMediaHost(host: String?): Boolean = hostMatchesAny(host, MEDIA_DOMAINS)
}

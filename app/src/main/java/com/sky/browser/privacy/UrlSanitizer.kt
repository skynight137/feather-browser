package com.sky.browser.privacy

import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import androidx.core.net.toUri

/**
 * Lightweight, zero-dependency URL Tracking Parameter Sanitizer.
 *
 * Strips marketing, cross-site click IDs, and affiliate/referral surveillance parameters
 * (such as `utm_*`, `fbclid`, `gclid`, `msclkid`, `ttclid`, `igshid`, `si` on YouTube/Spotify, etc.)
 * before navigation while preserving functional query parameters (`q`, `v`, `t`, `list`,
 * `page`, `id`, OAuth `code`/`state`, signed storage URLs, etc.).
 */
object UrlSanitizer {

    // Known universal tracking query parameter names (lowercase)
    private val GLOBAL_TRACKING_PARAMS = hashSetOf(
        // UTM & Google Analytics / Ads
        "utm_source",
        "utm_medium",
        "utm_campaign",
        "utm_term",
        "utm_content",
        "utm_id",
        "utm_name",
        "utm_reader",
        "utm_viz_id",
        "utm_pubreferrer",
        "utm_swu",
        "gclid",
        "gclsrc",
        "dclid",
        "wbraid",
        "gbraid",
        "_ga",
        "_gl",
        "gad_source",
        "srsltid",

        // Meta / Facebook / Instagram / Threads
        "fbclid",
        "fb_action_ids",
        "fb_action_types",
        "fb_source",
        "fb_ref",
        "igshid",
        "igsh",

        // Microsoft / Bing / LinkedIn
        "msclkid",
        "li_fat_id",
        "trk",

        // TikTok / X (Twitter) / Reddit / Snapchat / Pinterest
        "ttclid",
        "twclid",
        "ScCid",
        "sccid",
        "epik",
        "rdt_cid",
        "share_id",

        // HubSpot / Mailchimp / Marketo / Klaviyo / Vero / Matomo
        "_hsenc",
        "_hsmi",
        "__hsfp",
        "__hssc",
        "__hstc",
        "mc_cid",
        "mc_eid",
        "mkt_tok",
        "_ke",
        "vero_conv",
        "vero_id",
        "pk_campaign",
        "pk_kwd",
        "pk_source",
        "pk_medium",
        "pk_content",
        "mtm_campaign",
        "mtm_kwd",
        "mtm_source",
        "mtm_medium",
        "mtm_content",
        "mtm_cid",
        "mtm_group",
        "mtm_placement",

        // Yandex / Yahoo / Brave / Misc Ad Networks
        "yclid",
        "ymclid",
        "ysclid",
        "_openstat",
        "oly_anon_id",
        "oly_enc_id",
        "rb_clickid",
        "s_cid",
        "wickedid"
    )

    // Domain-specific tracking parameters (host suffix -> parameter names)
    private val DOMAIN_SPECIFIC_PARAMS: Map<String, Set<String>> = mapOf(
        "youtube.com" to setOf("si", "pp", "feature"),
        "youtu.be" to setOf("si", "feature"),
        "spotify.com" to setOf("si", "nd"),
        "x.com" to setOf("s", "t"),
        "twitter.com" to setOf("s", "t"),
        "reddit.com" to setOf("utm_name", "correlation_id", "ref", "ref_source"),
        "amazon.com" to setOf(
            "pd_rd_r", "pd_rd_w", "pd_rd_wg",
            "pf_rd_p", "pf_rd_r", "pf_rd_s", "pf_rd_t", "pf_rd_i", "pf_rd_m",
            "qid", "sr", "dib", "dib_tag", "linkcode", "tag", "ascsubtag"
        )
    )

    // Signature parameters of signed URLs (S3, GCS, Azure SAS, OAuth/SAML).
    // These are always preserved; other parameters are still filtered for
    // known tracking names (see sanitizeDetailed).
    private val SIGNED_URL_GUARD_PARAMS = hashSetOf(
        "x-amz-signature",
        "x-amz-credential",
        "x-goog-signature",
        "sig",
        "signature",
        "samlrequest",
        "samlresponse",
        "oauth_signature"
    )

    data class SanitizeResult(
        val url: String,
        val removedCount: Int
    )

    private val sessionStrippedCount = AtomicInteger(0)

    fun getTotalStrippedInSession(): Int = sessionStrippedCount.get()

    /**
     * Cleans tracking query parameters from [rawUrl] when [enabled] is true.
     * Safe on both Android (with `android.net.Uri`) and pure JVM unit tests.
     */
    fun sanitize(rawUrl: String, enabled: Boolean = true): String {
        return sanitizeDetailed(rawUrl, enabled).url
    }

    fun sanitizeDetailed(rawUrl: String, enabled: Boolean = true): SanitizeResult {
        if (!enabled || rawUrl.isBlank()) return SanitizeResult(rawUrl, 0)
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return SanitizeResult(rawUrl, 0)
        }

        return try {
            val hashIndex = trimmed.indexOf('#')
            val beforeFragment = if (hashIndex >= 0) trimmed.substring(0, hashIndex) else trimmed
            val fragment = if (hashIndex >= 0) trimmed.substring(hashIndex + 1) else null

            val qIndex = beforeFragment.indexOf('?')
            val basePart = if (qIndex >= 0) beforeFragment.substring(0, qIndex) else beforeFragment
            val queryPart = if (qIndex >= 0) beforeFragment.substring(qIndex + 1) else ""

            val host = extractHost(basePart)
            val domainSpecific = resolveDomainSpecificParams(host)

            // Signed URLs (S3/GCS presigned, OAuth/SAML): signature-related
            // parameters are preserved because they are never in the tracking
            // sets, but known tracking parameters are still stripped — a
            // utm_*/fbclid appended by a sharer must not ride along just
            // because the URL also carries a signature.
            var removed = 0
            val keptQuery = filterPairs(queryPart, domainSpecific) { removed += it }

            // Fragment parameters: SPA routes and share links hide tracking
            // in the fragment (#/route?utm_source=x&id=1, #utm_source=x).
            // Only the query-like portion is filtered; plain anchors
            // (#section-2) are untouched.
            var newFragment = fragment
            if (fragment != null) {
                val fragQ = fragment.indexOf('?')
                when {
                    fragQ >= 0 -> {
                        val anchor = fragment.substring(0, fragQ)
                        val fragQuery = fragment.substring(fragQ + 1)
                        var fragRemoved = 0
                        val kept = filterPairs(fragQuery, domainSpecific) { fragRemoved += it }
                        if (fragRemoved > 0) {
                            removed += fragRemoved
                            newFragment = if (kept.isEmpty()) anchor else "$anchor?$kept"
                        }
                    }
                    fragment.contains('=') -> {
                        var fragRemoved = 0
                        val kept = filterPairs(fragment, domainSpecific) { fragRemoved += it }
                        if (fragRemoved > 0) {
                            removed += fragRemoved
                            newFragment = kept.ifEmpty { null }
                        }
                    }
                }
            }

            if (removed == 0) {
                SanitizeResult(rawUrl, 0)
            } else {
                sessionStrippedCount.addAndGet(removed)
                val rebuilt = buildString(trimmed.length) {
                    append(basePart)
                    if (keptQuery.isNotEmpty()) {
                        append('?').append(keptQuery)
                    }
                    if (!newFragment.isNullOrEmpty()) {
                        append('#').append(newFragment)
                    }
                }
                SanitizeResult(rebuilt, removed)
            }
        } catch (_: Throwable) {
            SanitizeResult(rawUrl, 0)
        }
    }

    /** Filters tracking pairs out of a `k=v&k2=v2` string, reporting removals. */
    private fun filterPairs(
        pairsPart: String,
        domainSpecific: Set<String>,
        onRemoved: (Int) -> Unit
    ): String {
        if (pairsPart.isEmpty()) return pairsPart
        val kept = ArrayList<String>()
        var removed = 0
        for (pair in pairsPart.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            val rawKey = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            val decodedKey = decodeComponentSafe(rawKey).lowercase()
            // Signature parameters are never stripped, even if a domain rule
            // would otherwise match a short name.
            if (decodedKey in SIGNED_URL_GUARD_PARAMS) {
                kept.add(pair)
            } else if (shouldStripParam(decodedKey, domainSpecific)) {
                removed++
            } else {
                kept.add(pair)
            }
        }
        onRemoved(removed)
        return kept.joinToString("&")
    }

    private fun shouldStripParam(lowerKey: String, domainParams: Set<String>): Boolean {
        if (lowerKey.isBlank()) return false
        if (lowerKey.startsWith("utm_")) return true
        if (GLOBAL_TRACKING_PARAMS.contains(lowerKey)) return true
        if (domainParams.contains(lowerKey)) return true
        return false
    }

    private fun resolveDomainSpecificParams(host: String): Set<String> {
        if (host.isBlank()) return emptySet()
        val normalized = host.lowercase().removePrefix("www.").removePrefix("m.")
        for ((domain, params) in DOMAIN_SPECIFIC_PARAMS) {
            if (normalized == domain || normalized.endsWith(".$domain")) {
                return params
            }
        }
        return emptySet()
    }

    private fun extractHost(baseUrl: String): String {
        return try {
            URI(baseUrl).host?.lowercase().orEmpty()
        } catch (_: Throwable) {
            try {
                baseUrl.toUri().host?.lowercase().orEmpty()
            } catch (_: Throwable) {
                val afterScheme = baseUrl.substringAfter("://", "")
                afterScheme.substringBefore('/').substringBefore(':').lowercase()
            }
        }
    }

    private fun decodeComponentSafe(value: String): String {
        return try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Throwable) {
            value
        }
    }
}

package com.com.sky.browser.privacy

import java.io.File
import java.net.URI

/**
 * Canonical-path check for saved offline pages (`file://.../offline_pages/...`).
 *
 * Prefix string matching is not enough: `offline_pages/<profile>/../other/`
 * and percent-encoded traversals (`%2e%2e%2f`) both start with the allowed
 * prefix while escaping it. The candidate path is decoded, canonicalized,
 * and must land inside the tab profile's own offline directory (or directly
 * in the legacy flat `offline_pages/` root) with an archive extension.
 */
object OfflinePaths {

    private val ARCHIVE_EXTENSIONS = setOf("mht", "mhtml")

    fun isAllowedOfflineUrl(url: String?, filesDir: File, profileId: String): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = try {
            URI(url.trim())
        } catch (_: Throwable) {
            return false
        }
        if (!uri.scheme.equals("file", ignoreCase = true)) return false
        if (!uri.authority.isNullOrBlank() && uri.authority != "localhost") return false
        // URI.getPath() percent-decodes, so encoded traversals are visible.
        val path = uri.path ?: return false
        if (path.isBlank()) return false

        val offlineRoot = File(filesDir, "offline_pages").canonicalFile
        val candidate = File(path).canonicalFile
        if (candidate.extension.lowercase() !in ARCHIVE_EXTENSIONS) return false

        // Inside this profile's own directory...
        val profileDir = File(offlineRoot, profileId).canonicalFile
        if (candidate.path.startsWith(profileDir.path + File.separator)) return true
        // ...or a legacy flat archive directly in the root (no subdirectory).
        return candidate.parentFile == offlineRoot
    }
}

package com.sky.browser.update

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** A downloadable update found on the chosen channel. */
data class UpdateInfo(
    val versionName: String,
    val versionCode: Int,
    val apkUrl: String,
    val sha256: String?,
    val source: UpdateSource
)

/**
 * Checks GitHub Releases for a newer Sky build.
 *
 * - Stable: `releases/latest` (official Latest, manual batch only).
 * - Beta: `releases/tags/dev` (rolling dev prerelease).
 *
 * Both workflows publish an `update.json` asset carrying the epoch
 * versionCode, so "newer" is a plain versionCode comparison and the
 * APK can be sha256-verified before install. Releases that predate
 * update.json (stable v1.1.39) fall back to a semver tag comparison;
 * a dev-installed build is never offered an older stable as a
 * downgrade.
 */
object UpdateChecker {

    private const val REPO = "skynight137/sky-browser"
    private const val API = "https://api.github.com/repos/$REPO"

    fun releaseApiUrl(source: UpdateSource): String = when (source) {
        UpdateSource.STABLE -> "$API/releases/latest"
        UpdateSource.BETA -> "$API/releases/tags/dev"
    }

    /** Blocking network call; run off the main thread. Null = no update / failure. */
    fun fetchLatest(source: UpdateSource): UpdateInfo? {
        val release = getJson(releaseApiUrl(source)) ?: return null
        return parseRelease(release, source) { url -> getJson(url) }
    }

    /**
     * Parse a GitHub release object. [fetchJson] loads the update.json
     * asset when present (injected for tests).
     */
    fun parseRelease(
        release: JSONObject,
        source: UpdateSource,
        fetchJson: (String) -> JSONObject?
    ): UpdateInfo? {
        val tag = release.optString("tag_name")
        val assets = release.optJSONArray("assets") ?: return null
        var apkUrl: String? = null
        var apkName: String? = null
        var metaUrl: String? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            val url = asset.optString("browser_download_url")
            if (url.isBlank()) continue
            when {
                name == "update.json" -> metaUrl = url
                name.endsWith(".apk") -> {
                    apkUrl = url
                    apkName = name
                }
            }
        }
        val downloadUrl = apkUrl ?: return null

        val meta = metaUrl?.let { runCatching { fetchJson(it) }.getOrNull() }
        if (meta != null) {
            val code = meta.optInt("versionCode", 0)
            if (code > 0) {
                return UpdateInfo(
                    versionName = meta.optString("versionName").ifBlank { tag },
                    versionCode = code,
                    apkUrl = downloadUrl,
                    sha256 = meta.optString("sha256").ifBlank { null },
                    source = source
                )
            }
        }

        // Pre-update.json release: versionCode unknown (0), caller falls
        // back to semver comparison for stable. Beta without metadata
        // cannot be ordered against the installed build, so no offer.
        if (source == UpdateSource.BETA) return null
        return UpdateInfo(
            versionName = tag.removePrefix("v").ifBlank { apkName ?: tag },
            versionCode = 0,
            apkUrl = downloadUrl,
            sha256 = null,
            source = source
        )
    }

    /**
     * Is [candidate] newer than the installed build?
     * versionCode (epoch) decides when known; otherwise stable semver.
     */
    fun isNewer(
        candidate: UpdateInfo,
        installedVersionCode: Int,
        installedVersionName: String
    ): Boolean {
        if (candidate.versionCode > 0) {
            return candidate.versionCode > installedVersionCode
        }
        // Unknown candidate code: only a stable semver upgrade counts.
        // A dev-installed build (versionName dev-N) is ahead of any
        // pre-update.json stable, never offer it as a downgrade.
        if (installedVersionName.startsWith("dev")) return false
        val candidateParts = parseSemver(candidate.versionName) ?: return false
        val installedParts = parseSemver(installedVersionName) ?: return false
        return compareSemver(candidateParts, installedParts) > 0
    }

    fun parseSemver(name: String): List<Int>? {
        val core = name.trim().removePrefix("v").substringBefore('-')
        if (core.isEmpty()) return null
        val parts = core.split('.').map { it.toIntOrNull() ?: return null }
        return if (parts.isEmpty()) null else parts
    }

    fun compareSemver(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (diff != 0) return diff
        }
        return 0
    }

    private fun getJson(url: String): JSONObject? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "SkyBrowser")
            }
            if (connection.responseCode !in 200..299) return null
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}

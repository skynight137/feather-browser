package com.com.sky.browser.browser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.com.sky.browser.privacy.ProfileProxyManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Profile-partitioned, privacy-respecting Favicon Loader.
 *
 * - Partitioned by `(profileId, domain)` so cached favicons never cross-pollinate or reveal
 *   visited domains across isolated profiles.
 * - Fetches directly from the origin site routed through the active profile's proxy
 *   (`ProfileProxyManager`) — NEVER sending browsing domains to third-party favicon servers.
 * - Tries the page-declared icon first (when noted), then `/favicon.ico`,
 *   `/apple-touch-icon.png`, and `/apple-touch-icon-precomposed.png`.
 * - Failures are cached only for [FAILED_TTL_MS] so a transient error does not
 *   suppress the icon for the whole process lifetime; concurrent loads for the
 *   same key share one in-flight fetch; decoding is bounds-sampled.
 * - Suppressed completely in Private Mode (`isPrivate = true`).
 */
object FaviconLoader {
    private const val FAILED_TTL_MS = 10 * 60 * 1000L
    private const val MAX_ICON_BYTES = 512 * 1024
    private const val MAX_ICON_DIMENSION = 128

    private val memoryCache = ConcurrentHashMap<String, ImageBitmap>()
    private val failedUntil = ConcurrentHashMap<String, Long>()
    private val declaredIconUrls = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<ImageBitmap?>>()

    private fun cacheKey(profileId: String, domain: String): String =
        "${profileId.ifBlank { "default_personal" }}|$domain"

    fun clearForProfile(profileId: String) {
        val prefix = "$profileId|"
        memoryCache.keys.removeIf { it.startsWith(prefix) }
        failedUntil.keys.removeIf { it.startsWith(prefix) }
        declaredIconUrls.keys.removeIf { it.startsWith(prefix) }
    }

    fun clearAll() {
        memoryCache.clear()
        failedUntil.clear()
        declaredIconUrls.clear()
    }

    fun hasCached(profileId: String, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val domain = UrlUtils.extractDomain(url).trim().lowercase()
        return memoryCache.containsKey(cacheKey(profileId, domain))
    }

    /** Records a page-declared `<link rel="icon">` href for later loads. */
    fun noteDeclaredIcon(profileId: String, pageUrl: String?, iconUrl: String?, isPrivate: Boolean = false) {
        if (isPrivate || pageUrl.isNullOrBlank() || iconUrl.isNullOrBlank()) return
        if (iconUrl.startsWith("data:", ignoreCase = true)) return
        val domain = UrlUtils.extractDomain(pageUrl).trim().lowercase()
        if (domain.isBlank() || domain == "about:blank" || domain == "localhost") return
        val resolved = try {
            URL(URL(pageUrl), iconUrl).toString()
        } catch (e: Exception) {
            return
        }
        if (!resolved.startsWith("https://", ignoreCase = true) &&
            !resolved.startsWith("http://", ignoreCase = true)
        ) return
        val key = cacheKey(profileId, domain)
        if (declaredIconUrls[key] != resolved) {
            declaredIconUrls[key] = resolved
            // A newly declared icon deserves a retry even after a failure.
            failedUntil.remove(key)
        }
    }

    fun cacheFromWebViewIcon(profileId: String, url: String?, icon: Bitmap?, isPrivate: Boolean = false) {
        if (isPrivate || url.isNullOrBlank() || icon == null) return
        val domain = UrlUtils.extractDomain(url).trim().lowercase()
        if (domain.isBlank() || domain == "about:blank" || domain == "localhost") return
        if (icon.width > 1 && icon.height > 1) {
            val key = cacheKey(profileId, domain)
            memoryCache[key] = icon.asImageBitmap()
            failedUntil.remove(key)
        }
    }

    suspend fun loadFavicon(
        url: String,
        profileId: String = "default_personal",
        isPrivate: Boolean = false
    ): ImageBitmap? {
        if (isPrivate) return null
        val domain = UrlUtils.extractDomain(url).trim().lowercase()
        if (domain.isBlank() || domain == "about:blank" || domain == "localhost") return null

        val key = cacheKey(profileId, domain)
        memoryCache[key]?.let { return it }
        val failedExpiry = failedUntil[key]
        if (failedExpiry != null && System.currentTimeMillis() < failedExpiry) return null

        // Dedupe concurrent loads for the same key behind one fetch.
        val mine = CompletableDeferred<ImageBitmap?>()
        val existing = inFlight.putIfAbsent(key, mine)
        if (existing != null) return existing.await()

        try {
            val result = withContext(Dispatchers.IO) {
                try {
                    val bitmap = fetchDirectOriginFavicon(domain, declaredIconUrls[key])
                    val imageBitmap = bitmap?.asImageBitmap()
                    if (imageBitmap != null) {
                        memoryCache[key] = imageBitmap
                        failedUntil.remove(key)
                        imageBitmap
                    } else {
                        failedUntil[key] = System.currentTimeMillis() + FAILED_TTL_MS
                        null
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    failedUntil[key] = System.currentTimeMillis() + FAILED_TTL_MS
                    null
                }
            }
            mine.complete(result)
            return result
        } catch (t: Throwable) {
            mine.complete(null)
            throw t
        } finally {
            inFlight.remove(key, mine)
        }
    }

    private fun fetchDirectOriginFavicon(domain: String, declaredIconUrl: String?): Bitmap? {
        val endpoints = buildList {
            if (!declaredIconUrl.isNullOrBlank()) add(declaredIconUrl)
            add("https://$domain/favicon.ico")
            add("https://$domain/apple-touch-icon.png")
            add("https://$domain/apple-touch-icon-precomposed.png")
        }.distinct()
        val proxy = ProfileProxyManager.getActiveJavaNetProxy() ?: return null

        for (endpoint in endpoints) {
            var connection: HttpURLConnection? = null
            try {
                val url = URL(endpoint)
                connection = url.openConnection(proxy) as HttpURLConnection
                connection.connectTimeout = 3000
                connection.readTimeout = 3000
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Android; Mobile)")
                connection.connect()

                if (connection.responseCode in 200..299) {
                    val bytes = connection.inputStream.use { input ->
                        val buffer = ByteArray(MAX_ICON_BYTES + 1)
                        var total = 0
                        while (total < buffer.size) {
                            val read = input.read(buffer, total, buffer.size - total)
                            if (read < 0) break
                            total += read
                        }
                        if (total > MAX_ICON_BYTES) null else buffer.copyOf(total)
                    } ?: continue
                    val decoded = decodeSampled(bytes)
                    if (decoded != null && decoded.width > 1 && decoded.height > 1) {
                        return decoded
                    }
                }
            } catch (_: Exception) {
                // Try next direct origin path
            } finally {
                connection?.disconnect()
            }
        }
        return null
    }

    /** Bounds-first decode so a huge declared icon cannot OOM the loader. */
    internal fun decodeSampled(bytes: ByteArray, maxDimension: Int = MAX_ICON_DIMENSION): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= maxDimension ||
            bounds.outHeight / (sampleSize * 2) >= maxDimension
        ) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}

@Composable
fun rememberFavicon(
    url: String,
    profileId: String = "default_personal",
    isPrivate: Boolean = false
): State<ImageBitmap?> {
    val faviconState = remember(url, profileId, isPrivate) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url, profileId, isPrivate) {
        faviconState.value = FaviconLoader.loadFavicon(url, profileId = profileId, isPrivate = isPrivate)
    }
    return faviconState
}

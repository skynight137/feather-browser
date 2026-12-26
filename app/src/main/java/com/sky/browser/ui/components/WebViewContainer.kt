package com.sky.browser.ui.components

import android.app.Activity
import android.content.ContextWrapper
import android.view.ContextThemeWrapper
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.sky.browser.R
import com.sky.browser.browser.BrowserViewModel
import com.sky.browser.browser.FingerprintPreset
import com.sky.browser.browser.WebViewAction
import com.sky.browser.data.model.BrowserProfile
import com.sky.browser.privacy.ContentBlocker
import com.sky.browser.privacy.FingerprintScriptGenerator
import com.sky.browser.privacy.UrlSanitizer
import com.sky.browser.privacy.WebViewProfileManager
import com.sky.browser.privacy.YouTubeAdBlocker
import com.sky.browser.media.MediaControlAction
import com.sky.browser.media.MediaSessionManager
import com.sky.browser.media.BrowserPlaybackState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.HapticFeedbackConstants
import androidx.webkit.WebViewCompat
import com.sky.browser.browser.ContextMenuData
import com.sky.browser.browser.ContextMenuType
import com.sky.browser.browser.HttpsMode
import com.sky.browser.userscripts.SkyUserScriptBridge
import com.sky.browser.userscripts.UserScriptEngine
import com.sky.browser.userscripts.UserScriptManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.net.toUri
import androidx.core.graphics.toColorInt

private const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

/**
 * Desktop UA carrying the installed WebView's Chrome major version, so it
 * does not go stale (the hardcoded fallback was Chrome/128). A desktop UA
 * claiming a years-old Chrome is itself a fingerprinting tell.
 */
internal fun desktopUserAgent(defaultUserAgent: String?): String {
    val major = defaultUserAgent
        ?.let { Regex("Chrome/(\\d+)").find(it)?.groupValues?.get(1) }
        ?: return DESKTOP_USER_AGENT
    return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/$major.0.0.0 Safari/537.36"
}

/** Sec-GPC/DNT headers for a navigation, empty when disabled/non-HTTP. */
internal fun privacySignalHeaders(enabled: Boolean, url: String): Map<String, String> {
    if (!enabled) return emptyMap()
    if (!url.startsWith("http://", ignoreCase = true) &&
        !url.startsWith("https://", ignoreCase = true)
    ) {
        return emptyMap()
    }
    return mapOf("Sec-GPC" to "1", "DNT" to "1")
}

/**
 * Snapshot of every setting baked into a tab's document-start generation
 * (plus native cookie policy). Compared across recompositions so a toggle
 * made while a page is loaded can be applied on the first reload instead of
 * silently waiting for a manual refresh — the same race Desktop Mode had.
 */
internal data class DocumentStartConfig(
    val profileId: String,
    val isPrivate: Boolean,
    val adBlockEnabled: Boolean,
    val backgroundPlayEnabled: Boolean,
    val sendPrivacySignals: Boolean,
    val hideCookieBanners: Boolean,
    val preset: FingerprintPreset,
    val customUserAgent: String,
    val fingerprintSeed: Long,
    val webRtcProtectionEnabled: Boolean,
    val userScriptHash: Int?,
    val isDesktopMode: Boolean,
    val whitelistedDomains: Set<String>,
    val blockThirdPartyCookies: Boolean
)

/**
 * True when changing [previous] -> [current] cannot be applied faithfully to
 * the already-loaded page at [currentUrl] by evaluateJavascript alone, so
 * the page must reload (after the new generation is installed) for the
 * change to take effect on the first load:
 * - identity (preset/custom UA/seed/WebRTC), adblock, privacy signals and
 *   3P-cookie policy are decided at document start / request time;
 * - userscript install/edit/enable/disable cannot retro-run or un-run;
 * - disabling background play / cookie-banner hiding cannot unhook the
 *   shim or un-reject consent, so those reload only in the off direction
 *   (enabling applies immediately via evaluateJavascript);
 * - a site-exception change reloads only when it affects the current site.
 * Desktop mode is excluded: its action handler installs + reloads itself.
 * Profile/private changes are excluded: they swap tab/WebView identity.
 */
internal fun documentStartChangeRequiresReload(
    previous: DocumentStartConfig?,
    current: DocumentStartConfig,
    currentUrl: String?
): Boolean {
    if (previous == null || previous == current) return false
    if (previous.profileId != current.profileId || previous.isPrivate != current.isPrivate) {
        return false
    }
    val url = currentUrl?.trim().orEmpty()
    if (url.isBlank() || url == "about:blank") return false
    val isHttp = url.startsWith("http://", ignoreCase = true) ||
        url.startsWith("https://", ignoreCase = true)

    if (previous.userScriptHash != current.userScriptHash) {
        // Userscripts also match file:// pages; data:/blob:/javascript:
        // documents cannot be meaningfully reloaded.
        val lower = url.lowercase()
        if (!lower.startsWith("data:") && !lower.startsWith("blob:") &&
            !lower.startsWith("javascript:")
        ) {
            return true
        }
    }
    if (!isHttp) return false

    if (!current.isPrivate && (
            previous.preset != current.preset ||
                previous.customUserAgent != current.customUserAgent ||
                previous.fingerprintSeed != current.fingerprintSeed ||
                previous.webRtcProtectionEnabled != current.webRtcProtectionEnabled
            )
    ) {
        return true
    }
    if (previous.adBlockEnabled != current.adBlockEnabled) return true
    if (previous.sendPrivacySignals != current.sendPrivacySignals) return true
    if (previous.blockThirdPartyCookies != current.blockThirdPartyCookies) return true
    if (previous.backgroundPlayEnabled && !current.backgroundPlayEnabled &&
        isMediaSite(url)
    ) {
        return true
    }
    if (previous.hideCookieBanners && !current.hideCookieBanners) return true
    if (previous.whitelistedDomains != current.whitelistedDomains &&
        (previous.adBlockEnabled || current.adBlockEnabled)
    ) {
        val changed = (previous.whitelistedDomains - current.whitelistedDomains) +
            (current.whitelistedDomains - previous.whitelistedDomains)
        if (isWhitelistedUrl(url, changed)) return true
        // The YouTube ad script is installed per-generation based on whether
        // any exception covers YouTube, so that flip reloads YouTube pages
        // even when the exception domain is a sibling subdomain.
        if (YouTubeAdBlocker.isYouTube(url) &&
            isYouTubeWhitelisted(previous.whitelistedDomains) !=
            isYouTubeWhitelisted(current.whitelistedDomains)
        ) {
            return true
        }
    }
    return false
}

/**
 * The identity a tab presents: desktop mode wins, then the profile's
 * preset/custom UA. Shared by the UA string, native client hints, and the
 * injected navigator/client-hints script so they cannot contradict.
 */
private fun identityFor(
    desktop: Boolean,
    preset: FingerprintPreset,
    customUserAgent: String?,
    defaultUserAgent: String?
): com.sky.browser.browser.UserAgentIdentity =
    if (desktop) {
        com.sky.browser.browser.UserAgentIdentity.fromUserAgentString(
            desktopUserAgent(defaultUserAgent),
            FingerprintPreset.LINUX_WORKSTATION
        )
    } else {
        com.sky.browser.browser.UserAgentIdentity.derive(preset, customUserAgent, defaultUserAgent)
    }

/**
 * Client hints must agree with the UA and preset: without this,
 * Sec-CH-UA-Mobile stays ?1 and Sec-CH-UA-Platform stays "Android" under a
 * desktop/Windows/macOS identity, and brands keep the real Chrome major
 * under a preset UA. The API has no reset-to-default, so the identity is
 * always written explicitly (including back to mobile/Android).
 */
private fun applyUserAgentMetadata(
    settings: WebSettings,
    identity: com.sky.browser.browser.UserAgentIdentity,
    defaultUserAgent: String?
) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return
    try {
        val major = identity.chromeMajor
            ?: defaultUserAgent?.let { Regex("Chrome/(\\d+)").find(it)?.groupValues?.get(1) }
            ?: "128"
        val fullVersion = identity.chromeFullVersion ?: "$major.0.0.0"
        val metadata = androidx.webkit.UserAgentMetadata.Builder()
            .setBrandVersionList(
                listOf(
                    androidx.webkit.UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Chromium").setMajorVersion(major).setFullVersion(fullVersion).build(),
                    androidx.webkit.UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Google Chrome").setMajorVersion(major).setFullVersion(fullVersion).build(),
                    androidx.webkit.UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Not_A Brand").setMajorVersion("24").setFullVersion("24.0.0.0").build()
                )
            )
            .setPlatform(identity.uaPlatform)
            .setPlatformVersion(identity.platformVersion)
            .setArchitecture(identity.architecture)
            .setBitness(identity.bitness)
            .setModel(identity.model)
            .setMobile(identity.mobile)
            .build()
        WebSettingsCompat.setUserAgentMetadata(settings, metadata)
    } catch (t: Throwable) {
        android.util.Log.w("SkyWebView", "UserAgentMetadata override failed", t)
    }
}

/**
 * Desktop layout viewport: pages shipping <meta viewport width=device-width>
 * otherwise stay at device width under a desktop UA. Force a desktop-width
 * layout viewport (1280px) like desktop-site mode in Chrome for Android.
 */
private const val DESKTOP_VIEWPORT_SCRIPT = """
(function() {
  function apply() {
    try {
      var meta = document.querySelector('meta[name="viewport"]');
      if (!meta) {
        meta = document.createElement('meta');
        meta.name = 'viewport';
        (document.head || document.documentElement).appendChild(meta);
      }
      meta.setAttribute('content', 'width=1280');
    } catch (e) {}
  }
  apply();
  document.addEventListener('DOMContentLoaded', apply);
})();
"""

private fun isMediaSite(url: String?): Boolean =
    com.sky.browser.privacy.HostMatching.isMediaUrl(url)

/** True when [url]'s host is covered by one of the profile's site exceptions. */
private fun isWhitelistedUrl(url: String?, whitelistedDomains: Set<String>): Boolean =
    com.sky.browser.privacy.HostMatching.urlHostMatchesAny(url, whitelistedDomains)

/**
 * True when a site exception covers YouTube itself (or a YouTube subdomain),
 * in which case the YouTube ad script must not be installed at all: document
 * -start origins cannot exclude a single whitelisted subdomain.
 */
private fun isYouTubeWhitelisted(whitelistedDomains: Set<String>): Boolean =
    whitelistedDomains.any { exception ->
        com.sky.browser.privacy.HostMatching.YOUTUBE_DOMAINS.any { youtube ->
            com.sky.browser.privacy.HostMatching.isSameOrSubdomain(exception, youtube) ||
                com.sky.browser.privacy.HostMatching.isSameOrSubdomain(youtube, exception)
        }
    }

private val MEDIA_SCRIPT_ORIGINS: Set<String> = setOf(
    "https://*.youtube.com", "https://youtube.com", "https://*.youtu.be", "https://youtu.be",
    "https://*.youtube-nocookie.com", "https://youtube-nocookie.com",
    "https://*.soundcloud.com", "https://soundcloud.com",
    "https://*.spotify.com", "https://spotify.com",
    "https://*.twitch.tv", "https://twitch.tv",
    "https://*.vimeo.com", "https://vimeo.com",
    "https://*.bandcamp.com", "https://bandcamp.com",
    "https://*.dailymotion.com", "https://dailymotion.com",
    "https://*.mixcloud.com", "https://mixcloud.com",
    "https://*.audiomack.com", "https://audiomack.com",
    "https://*.deezer.com", "https://deezer.com"
)

private val YOUTUBE_SCRIPT_ORIGINS: Set<String> = setOf(
    "https://*.youtube.com", "https://youtube.com",
    "https://*.youtube-nocookie.com", "https://youtube-nocookie.com",
    "https://*.youtu.be", "https://youtu.be"
)

private val documentStartHandlers =
    java.util.Collections.synchronizedMap(java.util.WeakHashMap<WebView, MutableList<ScriptHandler>>())

private fun removeDocumentStartScripts(webView: WebView) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    documentStartHandlers.remove(webView)?.forEach { handler ->
        try { handler.remove() } catch (t: Throwable) { }
    }
}

private fun installDocumentStartScripts(
    webView: WebView,
    profileId: String,
    adBlockEnabled: Boolean,
    backgroundPlayEnabled: Boolean,
    sendPrivacySignals: Boolean,
    hideCookieBanners: Boolean,
    preset: FingerprintPreset,
    customUserAgent: String?,
    fingerprintSeed: Long,
    webRtcProtectionEnabled: Boolean,
    isPrivate: Boolean,
    userScript: String? = null,
    isDesktopMode: Boolean = false,
    whitelistedDomains: Set<String> = emptySet()
) {
    val oldHandlers = documentStartHandlers[webView]?.toList().orEmpty()
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
        removeDocumentStartScripts(webView)
        return
    }
    val scripts = mutableListOf<Pair<String, Set<String>>>()
    if (adBlockEnabled && !isYouTubeWhitelisted(whitelistedDomains)) {
        scripts += YouTubeAdBlocker.getYouTubeAdBlockScript() to YOUTUBE_SCRIPT_ORIGINS
    }
    // The media-session bridge is independent of background play. It must be present so
    // the notification, lock screen, Bluetooth controls, and seek bar work even when the
    // user has not opted into background playback.
    scripts += FingerprintScriptGenerator.generateMediaSessionScript() to MEDIA_SCRIPT_ORIGINS
    if (backgroundPlayEnabled) {
        scripts += FingerprintScriptGenerator.generateBackgroundPlayShimScript() to MEDIA_SCRIPT_ORIGINS
    }
    if (sendPrivacySignals) {
        scripts += FingerprintScriptGenerator.generatePrivacySignalsScript() to setOf("*")
    }
    if (hideCookieBanners) {
        scripts += FingerprintScriptGenerator.generateCookieBannerHiderScript() to setOf("*")
    }
    // Always install per-profile seeded hardware anti-fingerprinting (Canvas, WebGL, AudioContext,
    // Battery, and WebRTC IP leak guard) so every profile & private session has an isolated hardware hash!
    // Desktop mode must not contradict itself: navigator.platform /
    // userAgentData / touch from a mobile preset under a desktop UA is a
    // giveaway, so identity spoofing follows the desktop identity.
    val effectivePreset = if (isDesktopMode) FingerprintPreset.LINUX_WORKSTATION else preset
    val shouldSpoofNavigator = !isPrivate &&
        (isDesktopMode || preset != FingerprintPreset.DEFAULT || !customUserAgent.isNullOrBlank())
    if (isDesktopMode) {
        scripts += DESKTOP_VIEWPORT_SCRIPT to setOf("*")
    }
    scripts += FingerprintScriptGenerator.generateInjectionScript(
        preset = effectivePreset,
        customUserAgent = customUserAgent,
        enableCanvasNoise = true,
        fingerprintSeed = fingerprintSeed,
        enableWebRtcProtection = webRtcProtectionEnabled,
        spoofNavigatorIdentity = shouldSpoofNavigator
    ) to setOf("*")
    // User scripts run in every profile (global in v1) and in private tabs
    // only when the user installed them; matching happens inside the script.
    if (!userScript.isNullOrBlank()) {
        scripts += userScript to setOf("*")
    }
    val handlers = mutableListOf<ScriptHandler>()
    try {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            scripts.forEach { (script, origins) ->
                handlers += WebViewCompat.addDocumentStartJavaScript(webView, script, origins)
            }
        }
        documentStartHandlers[webView] = handlers
        // Remove the previous generation only after the replacement is live, so a failed
        // update can never leave the tab without document-start protection.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            oldHandlers.forEach { runCatching { it.remove() } }
        }
    } catch (t: Throwable) {
        android.util.Log.w("SkyWebView", "Document-start script installation failed for $profileId", t)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            handlers.forEach { runCatching { it.remove() } }
        }
    }
}

class PersistentWebView(context: Context) : WebView(context) {
    /** Background-play setting OR MCP keep-alive: either keeps page alive. */
    private val keepAliveInBackground: Boolean
        get() = allowBackgroundPlayback || com.sky.browser.mcp.McpRegistry.keepAliveInBackground

    var allowBackgroundPlayback: Boolean = true
        set(value) {
            val wasDisabled = field
            field = value
            // When background playback gets disabled again (e.g. tab close / exit browser),
            // re-sync real visibility so Chromium can release compositor/GPU resources.
            if (wasDisabled && !value) restoreRealVisibility()
        }

    private var isReleased = false

    /**
     * Idempotent teardown for WebView recreation flows (browser theme flip / renderer crash
     * recreation / tab close). Several flows may race to destroy the same instance, e.g. the
     * AndroidView onRelease firing after the tab-close cleanup, so a second call is a no-op.
     */
    fun destroySafely() {
        if (isReleased) return
        isReleased = true
        try {
            stopLoading()
            (parent as? ViewGroup)?.removeView(this)
            destroy()
        } catch (e: Throwable) { }
    }

    var onScrollChangedListener: ((deltaY: Int, scrollY: Int) -> Unit)? = null
    var isAddressBarEditing: Boolean = false
    var onDismissAddressBar: (() -> Unit)? = null

    // Tracks the real (suppressed) visibility values while background playback fakes VISIBLE,
    // so we can replay them once suppression is turned off again.
    private var lastRealViewVisibility: Int? = null
    private var lastRealWindowVisibility: Int? = null

    fun restoreRealVisibility() {
        try {
            lastRealViewVisibility?.let { super.onVisibilityChanged(this, it) }
            lastRealWindowVisibility?.let { super.onWindowVisibilityChanged(it) }
        } catch (e: Throwable) { }
    }

    private var touchStartX = 0f
    private var touchStartY = 0f
    private var lastTouchY = 0f
    private var isTouchDragging = false
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                touchStartX = event.x
                touchStartY = event.y
                lastTouchY = event.rawY
                isTouchDragging = false
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                val currentY = event.rawY
                val deltaY = (lastTouchY - currentY).toInt()
                val dx = event.x - touchStartX
                val dy = event.y - touchStartY
                if (kotlin.math.hypot(dx, dy) > touchSlop) {
                    isTouchDragging = true
                }
                if (isTouchDragging && kotlin.math.abs(deltaY) >= 10) {
                    onScrollChangedListener?.invoke(deltaY, scrollY)
                    lastTouchY = currentY
                }
            }
            android.view.MotionEvent.ACTION_UP -> {
                if (!isTouchDragging) performClick()
                if (!isTouchDragging && isAddressBarEditing) {
                    checkAndDismissAddressBar(event.x, event.y)
                }
                isTouchDragging = false
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                isTouchDragging = false
            }
        }
        return super.onTouchEvent(event)
    }

    private fun checkAndDismissAddressBar(x: Float, y: Float) {
        if (!isAddressBarEditing) return
        val hit = hitTestResult
        val hitType = hit?.type ?: HitTestResult.UNKNOWN_TYPE
        if (hitType == HitTestResult.SRC_ANCHOR_TYPE ||
            hitType == HitTestResult.SRC_IMAGE_ANCHOR_TYPE ||
            hitType == HitTestResult.PHONE_TYPE ||
            hitType == HitTestResult.GEO_TYPE ||
            hitType == HitTestResult.EMAIL_TYPE ||
            hitType == HitTestResult.EDIT_TEXT_TYPE) {
            post { onDismissAddressBar?.invoke() }
            return
        }

        val density = resources.displayMetrics.density
        val cssX = (x / density).toInt()
        val cssY = (y / density).toInt()
        val js = "(function(){" +
                "var el = document.elementFromPoint($cssX, $cssY);" +
                "if (!el) return 'non-interactive';" +
                "var interactive = el.closest('a, button, input, textarea, select, [role=\"button\"], [role=\"link\"], [contenteditable=\"true\"]');" +
                "return interactive ? 'interactive' : 'non-interactive';" +
                "})()"
        evaluateJavascript(js) {
            post { onDismissAddressBar?.invoke() }
        }
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (!isTouchDragging) {
            val deltaY = t - oldt
            if (deltaY != 0) {
                onScrollChangedListener?.invoke(deltaY, t)
            }
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        try {
            if (keepAliveInBackground) {
                lastRealViewVisibility = visibility
                super.onVisibilityChanged(changedView, View.VISIBLE)
            } else {
                lastRealViewVisibility = null
                super.onVisibilityChanged(changedView, visibility)
            }
        } catch (e: Throwable) { }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        try {
            if (keepAliveInBackground) {
                lastRealWindowVisibility = visibility
                super.onWindowVisibilityChanged(View.VISIBLE)
            } else {
                lastRealWindowVisibility = null
                super.onWindowVisibilityChanged(visibility)
            }
        } catch (e: Throwable) { }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (keepAliveInBackground && w <= 0 && h <= 0 && ow > 0 && oh > 0) {
            return
        }
        super.onSizeChanged(w, h, ow, oh)
    }

    override fun onPause() {
        if (!keepAliveInBackground) {
            try {
                super.onPause()
            } catch (e: Throwable) { }
        }
    }

    override fun onResume() {
        try {
            super.onResume()
        } catch (e: Throwable) { }
    }
}

/**
 * Page -> media-session bridge. The interface object is visible to every
 * page in the tab, so each call is origin-gated: only known media/YouTube
 * hosts (the same set the media script is installed on) may drive the
 * system media session. Any other site calling SkyMediaBridge directly
 * is ignored.
 */
class SkyMediaBridge(
    private val context: Context,
    private val tabId: String,
    private val isPrivate: Boolean = false,
    private val urlProvider: () -> String? = { null }
) {
    private fun isAllowedOrigin(): Boolean =
        com.sky.browser.privacy.HostMatching.isMediaUrl(urlProvider())

    @JavascriptInterface
    fun updateMetadata(title: String, artist: String, album: String, artworkUrl: String) {
        if (!isAllowedOrigin()) return
        try {
            MediaSessionManager.updateMetadata(
                context, tabId, title, artist, album, artworkUrl,
                isPrivate = isPrivate
            )
        } catch (e: Throwable) { }
    }

    @JavascriptInterface
    fun updatePlaybackState(stateStr: String) {
        if (!isAllowedOrigin()) return
        try {
            val state = when (stateStr.trim().uppercase()) {
                "PLAYING", "TRUE" -> BrowserPlaybackState.PLAYING
                "BUFFERING" -> BrowserPlaybackState.BUFFERING
                "STOPPED", "ENDED" -> BrowserPlaybackState.ENDED
                else -> BrowserPlaybackState.PAUSED
            }
            MediaSessionManager.updatePlaybackState(context, tabId, state, isPrivate = isPrivate)
        } catch (e: Throwable) { }
    }

    @JavascriptInterface
    fun updateProgress(positionMs: Long, durationMs: Long) {
        if (!isAllowedOrigin()) return
        try {
            MediaSessionManager.updateProgress(context, tabId, positionMs, durationMs)
        } catch (e: Throwable) { }
    }

    @JavascriptInterface
    fun updatePlaybackRate(rate: Double) {
        if (!isAllowedOrigin()) return
        try {
            MediaSessionManager.updatePlaybackRate(context, tabId, rate.toFloat())
        } catch (e: Throwable) { }
    }

    @JavascriptInterface
    fun onMediaPlaying(title: String, artist: String) {
        if (!isAllowedOrigin()) return
        try {
            // Claim ownership by playing before publishing metadata.
            MediaSessionManager.updatePlaybackState(
                context, tabId, BrowserPlaybackState.PLAYING, isPrivate = isPrivate
            )
            MediaSessionManager.updateMetadata(
                context, tabId, title, artist, isPrivate = isPrivate
            )
        } catch (e: Throwable) { }
    }

    @JavascriptInterface
    fun onMediaPaused() {
        if (!isAllowedOrigin()) return
        try {
            MediaSessionManager.updatePlaybackState(
                context, tabId, BrowserPlaybackState.PAUSED, isPrivate = isPrivate
            )
        } catch (e: Throwable) { }
    }

    @JavascriptInterface
    fun onMediaEnded() {
        if (!isAllowedOrigin()) return
        try {
            MediaSessionManager.onMediaEnded(context, tabId)
        } catch (e: Throwable) { }
    }
}

/**
 * Extracts a blob: URL's bytes inside the originating page (the only place
 * the blob exists) and hands the resulting data: URL to the ViewModel.
 * The JS bridge is one-shot and token-guarded: page scripts cannot forge a
 * result without the token, which never enters the page DOM, and the
 * interface is removed after the first result or a 30s timeout.
 */
private fun extractBlobDownload(
    webView: WebView,
    action: WebViewAction.ExtractBlobDownload,
    viewModel: BrowserViewModel
) {
    val token = java.util.UUID.randomUUID().toString()
    var finished = false
    val handler = Handler(Looper.getMainLooper())

    fun finish(dataUrl: String?, error: String?) {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(token)
        try {
            webView.removeJavascriptInterface("SkyBlobBridge")
        } catch (_: Throwable) { }
        viewModel.onBlobDownloadExtracted(
            dataUrl = dataUrl,
            filename = action.filename,
            mimeType = action.mimeType,
            recordProfileId = action.recordProfileId,
            isPrivate = action.isPrivate,
            error = error
        )
    }

    val bridge = object {
        @JavascriptInterface
        fun onResult(resultToken: String, json: String) {
            if (resultToken != token) return
            webView.post {
                try {
                    val parsed = org.json.JSONObject(json)
                    if (parsed.optBoolean("ok")) {
                        finish(parsed.optString("data").takeIf { it.isNotBlank() }, null)
                    } else {
                        finish(null, parsed.optString("error").ifBlank { "extraction failed" })
                    }
                } catch (e: Throwable) {
                    finish(null, e.message)
                }
            }
        }
    }

    try {
        webView.addJavascriptInterface(bridge, "SkyBlobBridge")
    } catch (e: Throwable) {
        finish(null, e.message)
        return
    }
    handler.postAtTime(
        { finish(null, "timed out waiting for page") },
        token,
        android.os.SystemClock.uptimeMillis() + 30_000
    )

    val quotedUrl = org.json.JSONObject.quote(action.blobUrl)
    val quotedToken = org.json.JSONObject.quote(token)
    val script = """
        (function() {
          var token = $quotedToken;
          function done(ok, data, error) {
            try {
              window.SkyBlobBridge.onResult(token, JSON.stringify(
                {ok: ok, data: data || '', error: error || ''}));
            } catch (e) {}
          }
          fetch($quotedUrl).then(function(r) { return r.blob(); }).then(function(b) {
            if (b.size > 33554432) { done(false, '', 'file too large (over 32 MB)'); return; }
            var reader = new FileReader();
            reader.onload = function() { done(true, String(reader.result || ''), ''); };
            reader.onerror = function() { done(false, '', 'could not read blob'); };
            reader.readAsDataURL(b);
          }).catch(function(e) {
            done(false, '', String((e && e.message) || e));
          });
        })();
    """.trimIndent()
    webView.evaluateJavascript(script, null)
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun WebViewContainer(
    tabId: String,
    initialUrl: String,
    isDesktopMode: Boolean,
    isAdBlockEnabled: Boolean,
    whitelistedDomains: Set<String>,
    blockThirdPartyCookies: Boolean,
    enableBackgroundPlay: Boolean,
    httpsMode: HttpsMode,
    isDarkTheme: Boolean,
    currentProfile: BrowserProfile?,
    tabProfileId: String = currentProfile?.id ?: WebViewProfileManager.DEFAULT_PROFILE_ID,
    privateFingerprintSeed: Long = 0L,
    viewModel: BrowserViewModel,
    actions: SharedFlow<WebViewAction>,
    isActive: Boolean = true,
    isPrivate: Boolean = false,
    profileIdentityVersion: Int = 0,
    stripTrackingParams: Boolean = true,
    sendPrivacySignals: Boolean = true,
    hideCookieBanners: Boolean = true,
    pageTextZoom: Int = 100,
    isAddressBarEditing: Boolean = false,
    onDismissAddressBar: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    // Current top-level URL for the media bridge origin gate (bridge calls
    // arrive off the UI thread, where WebView.url must not be read).
    val mediaOriginUrl = remember(tabId) {
        java.util.concurrent.atomic.AtomicReference<String?>(initialUrl)
    }
    var defaultUserAgent by remember { mutableStateOf<String?>(null) }
    var customVideoView by remember { mutableStateOf<View?>(null) }
    var customVideoCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    var uploadMessageCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val fileChooserLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = uploadMessageCallback
        uploadMessageCallback = null
        if (result.resultCode == Activity.RESULT_OK) {
            val intentData = result.data
            val results: Array<Uri>? = when {
                intentData?.clipData != null -> {
                    val clip = intentData.clipData!!
                    Array(clip.itemCount) { clip.getItemAt(it).uri }
                }
                intentData?.data != null -> {
                    arrayOf(intentData.data!!)
                }
                else -> null
            }
            callback?.onReceiveValue(results)
        } else {
            callback?.onReceiveValue(null)
        }
    }

    val currentLauncher by rememberUpdatedState(fileChooserLauncher)

    val onShowFileChooserImpl = remember {
        { filePathCallback: ValueCallback<Array<Uri>>?, fileChooserParams: WebChromeClient.FileChooserParams? ->
            uploadMessageCallback?.onReceiveValue(null)
            uploadMessageCallback = filePathCallback

            val contentIntent = try {
                fileChooserParams?.createIntent()?.apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    if (type.isNullOrBlank()) {
                        type = "*/*"
                    }
                } ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
            } catch (e: Throwable) {
                Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
            }

            if (fileChooserParams?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                contentIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }

            val acceptTypes = fileChooserParams?.acceptTypes?.filter { it.isNotBlank() }
            if (!acceptTypes.isNullOrEmpty()) {
                if (acceptTypes.size == 1) {
                    contentIntent.type = acceptTypes[0]
                } else {
                    contentIntent.type = "*/*"
                    contentIntent.putExtra(Intent.EXTRA_MIME_TYPES, acceptTypes.toTypedArray())
                }
            }

            val chooserTitle = fileChooserParams?.title?.ifBlank { "Select File" } ?: "Select File"
            val chooserIntent = Intent.createChooser(contentIntent, chooserTitle)

            try {
                currentLauncher.launch(chooserIntent)
                true
            } catch (e: Throwable) {
                uploadMessageCallback?.onReceiveValue(null)
                uploadMessageCallback = null
                false
            }
        }
    }

    // Web content always follows the active browser theme:
    // light browser -> websites render with prefers-color-scheme: light,
    // dark browser -> websites render with prefers-color-scheme: dark.
    // This is enforced via the ContextThemeWrapper used to create the WebView below.
    val effectiveDark = isDarkTheme

    // Derived from the TAB's profile, never from whichever profile happens
    // to be current: retained WebViews of another profile (profile-switch
    // race) keep their own cookie jar/identity instead of adopting the new
    // current profile's.
    val effectiveProfileId = if (isPrivate) {
        WebViewProfileManager.PRIVATE_PROFILE_ID
    } else {
        tabProfileId
    }
    val profilePreset = remember(currentProfile?.fingerprintPreset) {
        FingerprintPreset.fromString(currentProfile?.fingerprintPreset)
    }
    val activePreset = if (isPrivate) FingerprintPreset.DEFAULT else profilePreset
    val effectiveCustomUserAgent = if (isPrivate) "" else currentProfile?.customUserAgent
    val effectiveFingerprintSeed = if (isPrivate) {
        // Rotated by the ViewModel on every private-session entry.
        privateFingerprintSeed.takeIf { it != 0L }
            ?: (effectiveProfileId.hashCode().toLong() or 0x100000001L)
    } else {
        (currentProfile?.fingerprintSeed?.takeIf { it != 0L }) ?: (effectiveProfileId.hashCode().toLong() or 0x100000001L)
    }
    val effectiveWebRtcProtection = if (isPrivate) {
        true
    } else {
        currentProfile?.webRtcProtectionEnabled ?: true
    }

    val activeSearchEngine = viewModel.searchEngine.collectAsState().value
    val currentSearchEngine by rememberUpdatedState(activeSearchEngine)
    val currentHttpsMode by rememberUpdatedState(httpsMode)
    // WebViewClient instances outlive recomposition. Always read the latest values instead
    // of the ones captured when the WebView was first constructed.
    val currentAdBlockEnabled by rememberUpdatedState(isAdBlockEnabled)
    val currentWhitelistedDomains by rememberUpdatedState(whitelistedDomains)
    val currentBlockThirdPartyCookies by rememberUpdatedState(blockThirdPartyCookies)
    val currentEnableBackgroundPlay by rememberUpdatedState(enableBackgroundPlay)
    val currentStripTrackingParams by rememberUpdatedState(stripTrackingParams)
    val currentSendPrivacySignals by rememberUpdatedState(sendPrivacySignals)
    val currentHideCookieBanners by rememberUpdatedState(hideCookieBanners)
    val currentPresetState by rememberUpdatedState(activePreset)
    val currentCustomUserAgentState by rememberUpdatedState(effectiveCustomUserAgent)
    val currentFingerprintSeed by rememberUpdatedState(effectiveFingerprintSeed)
    val currentWebRtcProtection by rememberUpdatedState(effectiveWebRtcProtection)
    val currentEffectiveProfileId by rememberUpdatedState(effectiveProfileId)
    val currentIsPrivate by rememberUpdatedState(isPrivate)
    val collectedUserScript by UserScriptManager.combinedScript.collectAsStateWithLifecycle()
    // User scripts never run in private tabs: their GM storage is persistent
    // and shared, which would leak across the private boundary.
    val combinedUserScript = if (isPrivate) null else collectedUserScript
    val currentCombinedUserScript by rememberUpdatedState(combinedUserScript)
    // Last document-start generation installed in this tab, and the WebView
    // instance it was installed into. A recreated WebView (theme/identity
    // flip) loads its first page with the current generation in the factory,
    // so it baselines instead of reloading again.
    val lastDocumentStartConfig = remember(tabId) {
        mutableStateOf<DocumentStartConfig?>(null)
    }
    val lastDocumentStartWebView = remember(tabId) { mutableStateOf<WebView?>(null) }
    // Settings changed while this tab was inactive: handlers are already
    // replaced for the next navigation, but the retained page is not
    // reloaded behind the user's back (media/form state); they are told
    // once when they return to the tab.
    val pendingSettingsReload = remember(tabId) { mutableStateOf(false) }

    var renderCrashCount by remember(tabId) { mutableStateOf(0) }

    // Handle incoming actions from ViewModel
    LaunchedEffect(tabId, webViewRef) {
        val webView = webViewRef ?: return@LaunchedEffect
        actions.collect { action ->
            if (action.targetTabId != null && action.targetTabId != tabId) {
                return@collect
            }
            when (action) {
                is WebViewAction.LoadUrl -> {
                    webView.settings.allowFileAccess =
                        com.sky.browser.privacy.OfflinePaths.isAllowedOfflineUrl(
                            action.url, context.filesDir, effectiveProfileId
                        )
                    val headers = privacySignalHeaders(currentSendPrivacySignals, action.url)
                    if (headers.isNotEmpty()) {
                        webView.loadUrl(action.url, headers)
                    } else {
                        webView.loadUrl(action.url)
                    }
                }
                is WebViewAction.Reload -> {
                    // Re-load HTTP(S) pages with the current header set:
                    // reload() resends the previous navigation's extra
                    // headers, so turning privacy signals off would keep
                    // sending Sec-GPC/DNT on the reload. An explicit
                    // loadUrl with an empty header map clears them.
                    // Non-HTTP pages keep plain reload.
                    val currentUrl = webView.url.orEmpty()
                    if (currentUrl.startsWith("http://", ignoreCase = true) ||
                        currentUrl.startsWith("https://", ignoreCase = true)
                    ) {
                        webView.loadUrl(
                            currentUrl,
                            privacySignalHeaders(currentSendPrivacySignals, currentUrl)
                        )
                    } else {
                        webView.reload()
                    }
                }
                is WebViewAction.ExtractBlobDownload -> {
                    extractBlobDownload(webView, action, viewModel)
                }
                is WebViewAction.StopLoading -> {
                    webView.stopLoading()
                }
                is WebViewAction.GoBack -> {
                    if (webView.canGoBack()) webView.goBack()
                }
                is WebViewAction.GoForward -> {
                    if (webView.canGoForward()) webView.goForward()
                }
                is WebViewAction.SetDesktopMode -> {
                    val ua = when {
                        action.enabled -> desktopUserAgent(defaultUserAgent)
                        !currentCustomUserAgentState.isNullOrBlank() -> currentCustomUserAgentState
                        currentPresetState.userAgent.isNotBlank() -> currentPresetState.userAgent
                        else -> defaultUserAgent
                    }
                    if (!ua.isNullOrBlank()) {
                        webView.settings.userAgentString = ua
                    }
                    applyUserAgentMetadata(
                        webView.settings,
                        identityFor(
                            action.enabled,
                            currentPresetState,
                            currentCustomUserAgentState,
                            defaultUserAgent
                        ),
                        defaultUserAgent
                    )
                    // Install the new document-start generation synchronously,
                    // before reloading. Waiting for the isDesktopMode effect
                    // races this reload: the first navigation could still use
                    // the previous generation (no desktop viewport script when
                    // enabling, stale desktop viewport/identity when disabling),
                    // so desktop layout only appeared after a manual refresh.
                    installDocumentStartScripts(
                        webView = webView,
                        profileId = currentEffectiveProfileId,
                        adBlockEnabled = currentAdBlockEnabled,
                        backgroundPlayEnabled = currentEnableBackgroundPlay,
                        sendPrivacySignals = currentSendPrivacySignals,
                        hideCookieBanners = currentHideCookieBanners,
                        preset = currentPresetState,
                        customUserAgent = currentCustomUserAgentState,
                        fingerprintSeed = currentFingerprintSeed,
                        webRtcProtectionEnabled = currentWebRtcProtection,
                        isPrivate = currentIsPrivate,
                        userScript = currentCombinedUserScript,
                        isDesktopMode = action.enabled,
                        whitelistedDomains = currentWhitelistedDomains
                    )
                    val currentUrl = webView.url.orEmpty()
                    if (currentUrl.startsWith("http://", ignoreCase = true) ||
                        currentUrl.startsWith("https://", ignoreCase = true)
                    ) {
                        webView.loadUrl(
                            currentUrl,
                            privacySignalHeaders(currentSendPrivacySignals, currentUrl)
                        )
                    } else {
                        webView.reload()
                    }
                }
                is WebViewAction.FindAllAsync -> {
                    if (action.query.isNotBlank()) {
                        webView.findAllAsync(action.query)
                    } else {
                        webView.clearMatches()
                    }
                }
                is WebViewAction.FindNext -> {
                    webView.findNext(action.forward)
                }
                is WebViewAction.ClearFindMatches -> {
                    webView.clearMatches()
                }
                is WebViewAction.PrintPage -> {
                    try {
                        val activity = context.findActivity()
                        val printManager = (activity ?: context)
                            .getSystemService(Context.PRINT_SERVICE) as? android.print.PrintManager
                        if (printManager != null) {
                            val safeJobName = action.documentName
                                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                                .take(60)
                                .ifBlank { "Sky_Page" }
                            val printAdapter = webView.createPrintDocumentAdapter(safeJobName)
                            printManager.print(
                                safeJobName,
                                printAdapter,
                                android.print.PrintAttributes.Builder().build()
                            )
                        } else {
                            android.widget.Toast.makeText(context, "Print service unavailable on this device", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Throwable) {
                        android.widget.Toast.makeText(context, "Unable to print page: ${e.localizedMessage}", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                is WebViewAction.SaveOfflineArchive -> {
                    try {
                        webView.saveWebArchive(action.destinationPath, false) { savedPath ->
                            action.onResult(savedPath)
                        }
                    } catch (e: Throwable) {
                        action.onResult(null)
                    }
                }
                is WebViewAction.ExtractReaderContent -> {
                    val script = """
                        (function() {
                            try {
                                var title = document.querySelector('h1')?.innerText || document.title || '';
                                var byline = document.querySelector('.byline, .author, [rel="author"], [itemprop="author"]')?.innerText || '';
                                var candidates = Array.from(document.querySelectorAll('article, main, [role="main"], .post-content, .article-body, .entry-content'));
                                var article = null;
                                var bestLen = 0;
                                candidates.forEach(function(c) {
                                    var len = (c.innerText || '').trim().length;
                                    if (len > bestLen) { bestLen = len; article = c; }
                                });
                                var paragraphs = Array.from(document.querySelectorAll('p'))
                                    .map(function(p) { return p.innerText.trim(); })
                                    .filter(function(t) { return t.length > 25; });
                                var paragraphText = paragraphs.join('\n\n');
                                var text = article ? article.innerText : '';
                                if (paragraphText.length > text.trim().length) {
                                    text = paragraphText;
                                }
                                if (!text || text.length < 50) {
                                    text = document.body ? document.body.innerText : '';
                                }
                                return JSON.stringify({
                                    title: title.trim(),
                                    byline: byline.trim(),
                                    text: text.substring(0, 50000).trim()
                                });
                            } catch (e) {
                                return JSON.stringify({ title: document.title, byline: '', text: '' });
                            }
                        })();
                    """.trimIndent()
                    webView.evaluateJavascript(script) { result ->
                        try {
                            val parsedJson = if (result != null && result.startsWith("\"") && result.endsWith("\"")) {
                                org.json.JSONObject(org.json.JSONTokener(result).nextValue().toString())
                            } else if (result != null && result != "null") {
                                org.json.JSONObject(result)
                            } else null

                            if (parsedJson != null) {
                                val currentTitle = webView.title ?: ""
                                val title = parsedJson.optString("title", currentTitle)
                                val byline = parsedJson.optString("byline", "")
                                val text = parsedJson.optString("text", "")
                                val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }.size
                                val minutes = (words / 200).coerceAtLeast(1)
                                val article = com.sky.browser.browser.ReaderArticle(
                                    title = if (title.isNotBlank()) title else currentTitle,
                                    byline = byline,
                                    domain = com.sky.browser.browser.UrlUtils.extractDomain(webView.url ?: ""),
                                    contentText = text,
                                    wordCount = words,
                                    readingTimeMinutes = minutes
                                )
                                action.callback(article)
                            } else {
                                action.callback(null)
                            }
                        } catch (e: Exception) {
                            action.callback(null)
                        }
                    }
                }
            }
        }
    }

    // A tab can keep its WebView alive while it is hidden. Re-sync navigation
    // controls when it becomes visible again instead of waiting for a new page
    // callback that may never arrive.
    LaunchedEffect(tabId, isActive, webViewRef) {
        val webView = webViewRef ?: return@LaunchedEffect
        if (!isActive) return@LaunchedEffect
        if (pendingSettingsReload.value) {
            pendingSettingsReload.value = false
            android.widget.Toast.makeText(
                context,
                "Browser settings changed while this tab was inactive — reload to apply them to this page",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
        viewModel.onNavigationStateChanged(
            tabId = tabId,
            canGoBack = webView.canGoBack(),
            canGoForward = webView.canGoForward()
        )
        webView.url?.takeIf { it.isNotBlank() }?.let { viewModel.onUrlChanged(tabId, it) }
        webView.title?.takeIf { it.isNotBlank() }?.let { viewModel.onTitleChanged(tabId, it, webView.url) }
    }

    // Clean up WebView memory, media players, and textures when tab is closed
    LaunchedEffect(effectiveDark) {
        val webView = webViewRef ?: return@LaunchedEffect
        try {
            val themeScript = FingerprintScriptGenerator.generateThemeScript(effectiveDark)
            webView.evaluateJavascript(themeScript, null)
        } catch (e: Exception) { }
    }

    val supportsDocumentStart = remember {
        try { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) } catch (t: Throwable) { false }
    }

    // Profile edits and privacy toggles should affect the loaded page, not
    // just future navigations. The factory installs these scripts before the
    // first load; this effect replaces the handlers when settings change,
    // then either applies the change to the current page immediately
    // (evaluateJavascript, where that is faithful) or reloads once — after
    // installing the new generation, so the first reload already carries it
    // (see documentStartChangeRequiresReload for the per-toggle policy).
    LaunchedEffect(
        tabId,
        webViewRef,
        effectiveProfileId,
        isAdBlockEnabled,
        enableBackgroundPlay,
        sendPrivacySignals,
        hideCookieBanners,
        activePreset,
        effectiveCustomUserAgent,
        effectiveFingerprintSeed,
        effectiveWebRtcProtection,
        isPrivate,
        combinedUserScript,
        isDesktopMode,
        whitelistedDomains,
        blockThirdPartyCookies
    ) {
        val webView = webViewRef ?: return@LaunchedEffect
        val config = DocumentStartConfig(
            profileId = effectiveProfileId,
            isPrivate = isPrivate,
            adBlockEnabled = isAdBlockEnabled,
            backgroundPlayEnabled = enableBackgroundPlay,
            sendPrivacySignals = sendPrivacySignals,
            hideCookieBanners = hideCookieBanners,
            preset = activePreset,
            customUserAgent = effectiveCustomUserAgent.orEmpty(),
            fingerprintSeed = effectiveFingerprintSeed,
            webRtcProtectionEnabled = effectiveWebRtcProtection,
            userScriptHash = combinedUserScript?.hashCode(),
            isDesktopMode = isDesktopMode,
            whitelistedDomains = whitelistedDomains,
            blockThirdPartyCookies = blockThirdPartyCookies
        )
        val previousConfig = lastDocumentStartConfig.value
        val sameWebView = lastDocumentStartWebView.value === webView
        val requiresReload = sameWebView && documentStartChangeRequiresReload(
            previous = previousConfig,
            current = config,
            currentUrl = webView.url
        )
        if (supportsDocumentStart) {
            installDocumentStartScripts(
                webView = webView,
                profileId = effectiveProfileId,
                adBlockEnabled = isAdBlockEnabled,
                backgroundPlayEnabled = enableBackgroundPlay,
                sendPrivacySignals = sendPrivacySignals,
                hideCookieBanners = hideCookieBanners,
                preset = activePreset,
                customUserAgent = effectiveCustomUserAgent,
                fingerprintSeed = effectiveFingerprintSeed,
                webRtcProtectionEnabled = effectiveWebRtcProtection,
                isPrivate = isPrivate,
                userScript = combinedUserScript,
                isDesktopMode = isDesktopMode,
                whitelistedDomains = whitelistedDomains
            )
        }
        // Native cookie policy must be in place before any reload below, or
        // the first reload still runs under the old 3P-cookie rule.
        if (!sameWebView || previousConfig?.blockThirdPartyCookies != blockThirdPartyCookies ||
            previousConfig?.profileId != effectiveProfileId
        ) {
            WebViewProfileManager.configureCookies(
                webView, effectiveProfileId, blockThirdPartyCookies
            )
        }
        lastDocumentStartConfig.value = config
        lastDocumentStartWebView.value = webView
        val currentUrl = webView.url ?: return@LaunchedEffect
        if (requiresReload) {
            val identityChanged = previousConfig != null &&
                (previousConfig.preset != config.preset ||
                    previousConfig.customUserAgent != config.customUserAgent ||
                    previousConfig.fingerprintSeed != config.fingerprintSeed ||
                    previousConfig.webRtcProtectionEnabled != config.webRtcProtectionEnabled)
            if (identityChanged) {
                // A current-profile identity edit also recreates the
                // WebView (profileIdentityVersion) once the profiles flow
                // reflects it, and the recreated WebView loads the page
                // itself. Reloading here too would load the page twice.
                // Give recreation a brief window to supersede this effect
                // (it cancels on webViewRef change); if none comes — e.g.
                // the edit targeted a non-current profile — reload below.
                delay(700)
                if (lastDocumentStartWebView.value !== webView) return@LaunchedEffect
            }
            if (isActive) {
                if (currentUrl.startsWith("http://", ignoreCase = true) ||
                    currentUrl.startsWith("https://", ignoreCase = true)
                ) {
                    // Explicit header map (possibly empty) so disabling
                    // privacy signals actually drops Sec-GPC/DNT instead
                    // of reload() resending the old extra headers.
                    webView.loadUrl(
                        currentUrl,
                        privacySignalHeaders(sendPrivacySignals, currentUrl)
                    )
                } else {
                    webView.reload()
                }
            } else {
                pendingSettingsReload.value = true
            }
            return@LaunchedEffect
        }
        try {
            if (sendPrivacySignals) {
                webView.evaluateJavascript(FingerprintScriptGenerator.generatePrivacySignalsScript(), null)
            }
            if (hideCookieBanners) {
                webView.evaluateJavascript(FingerprintScriptGenerator.generateCookieBannerHiderScript(), null)
            } else {
                // Immediate teardown: drop the hide-CSS and re-arm guard so
                // banners return without waiting for a reload.
                webView.evaluateJavascript(
                    "(function(){try{var s=document.getElementById('__sky_cookie_css');" +
                        "if(s)s.remove();window.__sky_cookie_guard_active=false;}catch(e){}})()",
                    null
                )
            }
            if (isMediaSite(currentUrl)) {
                webView.evaluateJavascript(FingerprintScriptGenerator.generateMediaSessionScript(), null)
                if (enableBackgroundPlay) {
                    webView.evaluateJavascript(FingerprintScriptGenerator.generateBackgroundPlayShimScript(), null)
                }
            }
            if (isAdBlockEnabled && YouTubeAdBlocker.isYouTube(currentUrl) &&
                !isWhitelistedUrl(currentUrl, currentWhitelistedDomains)) {
                webView.evaluateJavascript(YouTubeAdBlocker.getYouTubeAdBlockScript(), null)
            }
            val shouldSpoofNavigator = !isPrivate &&
                (isDesktopMode || activePreset != FingerprintPreset.DEFAULT || !effectiveCustomUserAgent.isNullOrBlank())
            if (isDesktopMode) {
                webView.evaluateJavascript(DESKTOP_VIEWPORT_SCRIPT, null)
            }
            webView.evaluateJavascript(
                FingerprintScriptGenerator.generateInjectionScript(
                    preset = if (isDesktopMode) FingerprintPreset.LINUX_WORKSTATION else activePreset,
                    customUserAgent = effectiveCustomUserAgent,
                    enableCanvasNoise = true,
                    fingerprintSeed = effectiveFingerprintSeed,
                    enableWebRtcProtection = effectiveWebRtcProtection,
                    spoofNavigatorIdentity = shouldSpoofNavigator
                ),
                null
            )
        } catch (t: Throwable) { }
    }

    DisposableEffect(tabId) {
        onDispose {
            try {
                uploadMessageCallback?.onReceiveValue(null)
                uploadMessageCallback = null
                if (MediaSessionManager.activeMediaTabId.value == tabId) {
                    MediaSessionManager.onMediaEnded(context.applicationContext, tabId)
                }
                MediaSessionManager.unregisterWebView(tabId)
                webViewRef?.let {
                    removeDocumentStartScripts(it)
                    UserScriptManager.unregisterWebView(it)
                }
                webViewRef?.apply {
                    if (this is PersistentWebView) {
                        this.allowBackgroundPlayback = false
                        webViewClient = object : WebViewClient() {
                            override fun onReceivedSslError(
                                view: WebView?,
                                handler: SslErrorHandler?,
                                error: SslError?
                            ) {
                                showSslErrorDialog(
                                    context = context,
                                    view = view,
                                    handler = handler,
                                    error = error,
                                    isDarkTheme = effectiveDark,
                                    searchQueryUrl = currentSearchEngine.searchUrl,
                                    onLoadError = { viewModel.onPageLoadError(tabId, it) }
                                )
                            }

                            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean = true
                        }
                        webChromeClient = WebChromeClient()
                        clearHistory()
                        this.destroySafely()
                    }
                }
                webViewRef = null
            } catch (e: Throwable) { }
        }
    }

    // Key includes `effectiveDark`: `prefers-color-scheme` is resolved by Chromium once,
    // from the theme of the context the WebView is created with, so flipping the browser
    // theme must recreate the WebView (reloading the tab's current URL) to re-resolve it.
    key(tabId, renderCrashCount, effectiveDark, profileIdentityVersion) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) {
            AndroidView<PersistentWebView>(
                factory = { ctx ->
                    // Direct Activity reference so WebView retains a valid WindowManager token for HTML <select> dropdowns and dialogs
                    val activity = ctx.findActivity() ?: ctx

                    // Chromium derives `prefers-color-scheme` solely from the `android:isLightTheme`
                    // attribute of the theme on the context the WebView is created with — not from
                    // the system day/night setting and not from the Compose theme. Wrapping the
                    // activity context in a pinned theme (see themes.xml) makes websites follow the
                    // browser theme: light browser -> light sites, dark browser -> dark sites.
                    // https://developer.android.com/develop/ui/views/layout/webapps/dark-theme
                    val webThemeContext = ContextThemeWrapper(
                        activity,
                        if (effectiveDark) R.style.Theme_Sky_Web_Dark else R.style.Theme_Sky_Web_Light
                    )

                    PersistentWebView(webThemeContext).apply {
                        // Must happen before the first navigation / JavaScript evaluation.
                        WebViewProfileManager.applyToWebView(this, effectiveProfileId)
                        com.sky.browser.mcp.McpRegistry.registerTab(tabId, effectiveProfileId, isPrivate, this)
                        this.isAddressBarEditing = isAddressBarEditing
                        this.onDismissAddressBar = onDismissAddressBar
                        allowBackgroundPlayback = enableBackgroundPlay
                        visibility = if (isActive) View.VISIBLE else View.GONE
                        isFocusable = true
                        isFocusableInTouchMode = true
                        onScrollChangedListener = { deltaY, scrollY ->
                            viewModel.onWebScroll(deltaY, scrollY)
                            // Keep run Foreground preview must follow
                            // scroll (throttled inside poke, no-op OFF).
                            if (!com.sky.browser.foreground.PageRender.suppressScrollPoke) {
                                com.sky.browser.foreground.KeepRunForegroundService.poke(ctx)
                            }
                        }
                        addJavascriptInterface(
                            SkyMediaBridge(
                                ctx.applicationContext,
                                tabId,
                                isPrivate = isPrivate,
                                urlProvider = { mediaOriginUrl.get() }
                            ),
                            "SkyMediaBridge"
                        )
                        val userScriptBridge = SkyUserScriptBridge(
                            java.lang.ref.WeakReference(this),
                            profileIdProvider = { currentEffectiveProfileId },
                            activityContext = ctx
                        )
                        addJavascriptInterface(userScriptBridge, UserScriptEngine.BRIDGE_NAME)
                        UserScriptManager.registerWebView(this, userScriptBridge)
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )

                        // Set opaque background matching current theme to avoid transparent surface compositor overhead
                        val initialBgColor = if (effectiveDark) "#121212".toColorInt() else android.graphics.Color.WHITE
                        setBackgroundColor(initialBgColor)

                        // High refresh rate (90Hz/120Hz) nested scrolling optimization
                        isNestedScrollingEnabled = true
                        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                        isVerticalScrollBarEnabled = true
                        isHorizontalScrollBarEnabled = false

                        // Touch listener to gain focus away from address bar on tap
                        setOnTouchListener { v, event ->
                            if (event.action == MotionEvent.ACTION_DOWN) {
                                v.requestFocus()
                            }
                            false
                        }

                        // Long-press context menu for links, images, and image-links
                        isLongClickable = true
                        setOnLongClickListener { v ->
                            val hitTest = hitTestResult ?: return@setOnLongClickListener false
                            val type = hitTest.type
                            val extra = hitTest.extra

                            when (type) {
                                WebView.HitTestResult.SRC_ANCHOR_TYPE,
                                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
                                WebView.HitTestResult.IMAGE_TYPE -> {
                                    v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                    val msg = Message.obtain()
                                    msg.target = object : Handler(Looper.getMainLooper()) {
                                        override fun handleMessage(m: Message) {
                                            val linkUrl = m.data.getString("url")?.takeIf { it.isNotBlank() } ?: (if (type != WebView.HitTestResult.IMAGE_TYPE) extra else null)
                                            val title = m.data.getString("title")?.takeIf { it.isNotBlank() }
                                            val src = m.data.getString("src")?.takeIf { it.isNotBlank() } ?: (if (type == WebView.HitTestResult.IMAGE_TYPE) extra else null)

                                            val menuType = when {
                                                type == WebView.HitTestResult.IMAGE_TYPE -> ContextMenuType.IMAGE
                                                type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> ContextMenuType.IMAGE_LINK
                                                else -> ContextMenuType.LINK
                                            }

                                            viewModel.showContextMenu(
                                                ContextMenuData(
                                                    url = linkUrl,
                                                    title = title,
                                                    imageUrl = src,
                                                    type = menuType,
                                                    tabId = tabId,
                                                    profileId = effectiveProfileId,
                                                    isPrivate = isPrivate,
                                                    userAgent = settings.userAgentString.orEmpty(),
                                                    pageUrl = url
                                                )
                                            )
                                        }
                                    }
                                    requestFocusNodeHref(msg)
                                    true
                                }
                                WebView.HitTestResult.PHONE_TYPE,
                                WebView.HitTestResult.EMAIL_TYPE,
                                WebView.HitTestResult.GEO_TYPE -> {
                                    if (extra.isNullOrBlank()) {
                                        false
                                    } else {
                                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        val menuType = when (type) {
                                            WebView.HitTestResult.PHONE_TYPE -> ContextMenuType.PHONE
                                            WebView.HitTestResult.EMAIL_TYPE -> ContextMenuType.EMAIL
                                            else -> ContextMenuType.GEO
                                        }
                                        val targetUrl = when (menuType) {
                                            ContextMenuType.PHONE ->
                                                if (extra.startsWith("tel:", ignoreCase = true)) extra else "tel:$extra"
                                            ContextMenuType.EMAIL ->
                                                if (extra.startsWith("mailto:", ignoreCase = true)) extra else "mailto:$extra"
                                            else ->
                                                if (extra.startsWith("geo:", ignoreCase = true)) extra else "geo:0,0?q=${Uri.encode(extra)}"
                                        }
                                        viewModel.showContextMenu(
                                            ContextMenuData(
                                                url = targetUrl,
                                                title = extra,
                                                type = menuType
                                            )
                                        )
                                        true
                                    }
                                }
                                else -> false
                            }
                        }

                        // Default user agent capture - sanitize Version/4.0 and wv tags for Google sign-in compatibility
                        if (defaultUserAgent == null) {
                            val raw = settings.userAgentString
                            defaultUserAgent = raw.replace("; wv", "")
                                .replace("; wv;", ";")
                                .replace("Version/4.0 ", "")
                        }

                        // Configure Settings
                        settings.apply {
                            javaScriptEnabled = true
                            javaScriptCanOpenWindowsAutomatically = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            setSupportZoom(true)
                            builtInZoomControls = true
                            displayZoomControls = false
                            textZoom = pageTextZoom.coerceIn(50, 200)
                            allowFileAccess =
                                com.sky.browser.privacy.OfflinePaths.isAllowedOfflineUrl(
                                    initialUrl, context.filesDir, effectiveProfileId
                                )
                            allowContentAccess = false
                            setSupportMultipleWindows(true)
                            mediaPlaybackRequiresUserGesture = false
                            cacheMode = WebSettings.LOAD_DEFAULT

                            // Profile Fingerprint & User-Agent Configuration
                            userAgentString = when {
                                isDesktopMode -> desktopUserAgent(defaultUserAgent)
                                !effectiveCustomUserAgent.isNullOrBlank() -> effectiveCustomUserAgent
                                activePreset.userAgent.isNotBlank() -> activePreset.userAgent
                                else -> defaultUserAgent ?: settings.userAgentString
                            }
                            applyUserAgentMetadata(
                                this,
                                identityFor(
                                    isDesktopMode,
                                    activePreset,
                                    effectiveCustomUserAgent,
                                    defaultUserAgent
                                ),
                                defaultUserAgent
                            )

                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                safeBrowsingEnabled = true
                            }

                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        }

                        // Cookie Policy (applied to this WebView's profile, not to the
                        // process-wide default profile)
                        WebViewProfileManager.configureCookies(this, effectiveProfileId, blockThirdPartyCookies)

                        // Dark mode for web content.
                        // `prefers-color-scheme` is driven by the ContextThemeWrapper used to create
                        // this WebView (android:isLightTheme), so the force-dark APIs are not needed
                        // (they are no-ops anyway for apps targeting API 33+). Algorithmic darkening
                        // additionally darkens pages that ship no dark styles of their own while the
                        // browser theme is dark, and must stay OFF in light mode so pages are never
                        // auto-darkened against the browser theme.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            settings.isAlgorithmicDarkeningAllowed = effectiveDark
                        } else if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, effectiveDark)
                        }

                        // Find in page listener: update match index and count on every search & navigation step
                        setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                            viewModel.onFindMatchResult(tabId, activeMatchOrdinal, numberOfMatches)
                        }

                        // Download Listener
                        setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
                            viewModel.handleDownloadRequest(
                                url = url,
                                userAgent = userAgent,
                                contentDisposition = contentDisposition,
                                mimetype = mimetype,
                                contentLength = contentLength,
                                originatingTabId = tabId,
                                originatingProfileId = effectiveProfileId,
                                isPrivateOrigin = isPrivate
                            )
                        }

                        // Custom WebViewClient with Render Process Crash Protection and Custom Error Page
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val uri = request?.url ?: return null
                                // Site exceptions describe the top-level page the
                                // user whitelisted, not every subresource host:
                                // whitelisting example.com must also allow the
                                // third-party requests that page makes.
                                // shouldInterceptRequest runs on a background thread: never
                                // touch view.url here (crashes). mediaOriginUrl is the
                                // main-thread-tracked page URL snapshot.
                                val pageHost = com.sky.browser.privacy.HostMatching.hostOfUrl(mediaOriginUrl.get())
                                val isWhitelisted = pageHost != null &&
                                    currentWhitelistedDomains.any {
                                        com.sky.browser.privacy.HostMatching.isSameOrSubdomain(pageHost, it)
                                    }

                                val domainBlocked = !isPrivate &&
                                    com.sky.browser.privacy.BlockedDomains.isBlocked(
                                        currentEffectiveProfileId, uri.host
                                    )
                                val blocked = domainBlocked || ContentBlocker.shouldBlock(
                                        uri,
                                        currentAdBlockEnabled,
                                        isWhitelisted,
                                        isForMainFrame = request.isForMainFrame
                                    )
                                if (!isPrivate) {
                                    com.sky.browser.mcp.McpPageLog.recordNetwork(
                                        tabId, request.method ?: "GET", uri.toString(),
                                        request.isForMainFrame, blocked
                                    )
                                }
                                if (blocked) {
                                    ContentBlocker.recordBlockForTab(tabId)
                                    return ContentBlocker.createEmptyResponse(uri)
                                }
                                return super.shouldInterceptRequest(view, request)
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                mediaOriginUrl.set(url)
                                UserScriptManager.updatePageUrl(view, url)
                                url?.let {
                                    viewModel.onPageStarted(tabId, it)
                                }
                                viewModel.onNavigationStateChanged(
                                    tabId = tabId,
                                    canGoBack = view?.canGoBack() ?: false,
                                    canGoForward = view?.canGoForward() ?: false
                                )
                            }

                            override fun onPageCommitVisible(view: WebView?, url: String?) {
                                super.onPageCommitVisible(view, url)
                                val committedUrl = url ?: view?.url
                                if (isMediaSite(committedUrl)) {
                                    try {
                                        val themeScript = FingerprintScriptGenerator.generateThemeScript(effectiveDark)
                                        view?.evaluateJavascript(themeScript, null)
                                    } catch (e: Exception) { }
                                }

                                // Document-start handlers already run before page scripts on
                                // modern WebView. Only fall back to post-load injection when
                                // that API is unavailable.
                                if (!supportsDocumentStart) {
                                    try {
                                        if (isMediaSite(committedUrl)) {
                                            view?.evaluateJavascript(
                                                FingerprintScriptGenerator.generateMediaSessionScript(),
                                                null
                                            )
                                            if (currentEnableBackgroundPlay) {
                                                view?.evaluateJavascript(
                                                    FingerprintScriptGenerator.generateBackgroundPlayShimScript(),
                                                    null
                                                )
                                            }
                                        }
                                        if (currentAdBlockEnabled && YouTubeAdBlocker.isYouTube(committedUrl) &&
                                            !isWhitelistedUrl(committedUrl, currentWhitelistedDomains)) {
                                            view?.evaluateJavascript(
                                                YouTubeAdBlocker.getYouTubeAdBlockScript(),
                                                null
                                            )
                                        }
                                        if (currentSendPrivacySignals) {
                                            view?.evaluateJavascript(
                                                FingerprintScriptGenerator.generatePrivacySignalsScript(),
                                                null
                                            )
                                        }
                                        if (currentHideCookieBanners) {
                                            view?.evaluateJavascript(
                                                FingerprintScriptGenerator.generateCookieBannerHiderScript(),
                                                null
                                            )
                                        }
                                        val shouldSpoofNavigator = !isPrivate &&
                                            (currentPresetState != FingerprintPreset.DEFAULT ||
                                                !currentCustomUserAgentState.isNullOrBlank())
                                        view?.evaluateJavascript(
                                            FingerprintScriptGenerator.generateInjectionScript(
                                                preset = currentPresetState,
                                                customUserAgent = currentCustomUserAgentState,
                                                enableCanvasNoise = true,
                                                fingerprintSeed = currentFingerprintSeed,
                                                enableWebRtcProtection = currentWebRtcProtection,
                                                spoofNavigatorIdentity = shouldSpoofNavigator
                                            ),
                                            null
                                        )
                                    } catch (e: Exception) { }
                                }
                            }

                            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                super.doUpdateVisitedHistory(view, url, isReload)
                                mediaOriginUrl.set(url)
                                UserScriptManager.updatePageUrl(view, url)
                                url?.let {
                                    // History-API (SPA) route changes arrive
                                    // here without a page load; the ViewModel
                                    // records them as visits.
                                    viewModel.onUrlChanged(
                                        tabId,
                                        it,
                                        fromHistoryUpdate = !isReload
                                    )
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                mediaOriginUrl.set(url)
                                UserScriptManager.updatePageUrl(view, url)
                                // Fallback for WebViews without document-start
                                // script support: run user scripts at page
                                // finish (document-idle semantics).
                                if (!isPrivate &&
                                    !WebViewFeature.isFeatureSupported(
                                        WebViewFeature.DOCUMENT_START_SCRIPT
                                    )
                                ) {
                                    UserScriptManager.combinedScript.value?.let { script ->
                                        view?.evaluateJavascript(script, null)
                                    }
                                }
                                url?.let { finishedUrl ->
                                    viewModel.onPageFinished(tabId, finishedUrl, view?.title)
                                    view?.title?.let { pageTitle ->
                                        viewModel.onTitleChanged(tabId, pageTitle, finishedUrl)
                                    }
                                }
                                if (!isPrivate && view != null &&
                                    !com.sky.browser.browser.FaviconLoader.hasCached(effectiveProfileId, url)
                                ) {
                                    try {
                                        view.evaluateJavascript(
                                            "(function(){var l=document.querySelector('link[rel~=icon],link[rel=apple-touch-icon],link[rel=\"shortcut icon\"]');return l?l.href:'';})()",
                                            { result ->
                                                val href = result?.trim()?.trim('"')
                                                if (!href.isNullOrBlank() && href != "null") {
                                                    com.sky.browser.browser.FaviconLoader.noteDeclaredIcon(
                                                        profileId = effectiveProfileId,
                                                        pageUrl = url,
                                                        iconUrl = href,
                                                        isPrivate = isPrivate
                                                    )
                                                }
                                            }
                                        )
                                    } catch (e: Exception) { }
                                }
                                viewModel.onNavigationStateChanged(
                                    tabId = tabId,
                                    canGoBack = view?.canGoBack() ?: false,
                                    canGoForward = view?.canGoForward() ?: false
                                )

                                // Legacy WebView fallback: this is the old post-load path and is
                                // only used when DOCUMENT_START_SCRIPT is unavailable.
                                if (!supportsDocumentStart) {
                                    val finishedUrl = url ?: view?.url
                                    try {
                                        if (isMediaSite(finishedUrl)) {
                                            view?.evaluateJavascript(
                                                FingerprintScriptGenerator.generateMediaSessionScript(),
                                                null
                                            )
                                            if (currentEnableBackgroundPlay) {
                                                view?.evaluateJavascript(
                                                    FingerprintScriptGenerator.generateBackgroundPlayShimScript(),
                                                    null
                                                )
                                            }
                                        }
                                        if (currentAdBlockEnabled && YouTubeAdBlocker.isYouTube(finishedUrl) &&
                                            !isWhitelistedUrl(finishedUrl, currentWhitelistedDomains)) {
                                            view?.evaluateJavascript(
                                                YouTubeAdBlocker.getYouTubeAdBlockScript(),
                                                null
                                            )
                                        }
                                        if (currentSendPrivacySignals) {
                                            view?.evaluateJavascript(
                                                FingerprintScriptGenerator.generatePrivacySignalsScript(),
                                                null
                                            )
                                        }
                                        if (currentHideCookieBanners) {
                                            view?.evaluateJavascript(
                                                FingerprintScriptGenerator.generateCookieBannerHiderScript(),
                                                null
                                            )
                                        }
                                        val shouldSpoofNavigator = !isPrivate &&
                                            (currentPresetState != FingerprintPreset.DEFAULT ||
                                                !currentCustomUserAgentState.isNullOrBlank())
                                        view?.evaluateJavascript(
                                            FingerprintScriptGenerator.generateInjectionScript(
                                                preset = currentPresetState,
                                                customUserAgent = currentCustomUserAgentState,
                                                enableCanvasNoise = true,
                                                fingerprintSeed = currentFingerprintSeed,
                                                enableWebRtcProtection = currentWebRtcProtection,
                                                spoofNavigatorIdentity = shouldSpoofNavigator
                                            ),
                                            null
                                        )
                                    } catch (e: Exception) { }
                                }
                            }

                            override fun onReceivedSslError(
                                view: WebView?,
                                handler: SslErrorHandler?,
                                error: SslError?
                            ) {
                                showSslErrorDialog(
                                    context = context,
                                    view = view,
                                    handler = handler,
                                    error = error,
                                    isDarkTheme = effectiveDark,
                                    searchQueryUrl = currentSearchEngine.searchUrl,
                                    onLoadError = { viewModel.onPageLoadError(tabId, it) }
                                )
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?
                            ) {
                                super.onReceivedError(view, request, error)
                                if (request?.isForMainFrame == true) {
                                    val failingUrl = request.url.toString()
                                    val errCode = error?.errorCode ?: -1
                                    val description = error?.description?.toString() ?: "ERR_CONNECTION_FAILED"

                                    val fallbackUrl = viewModel.getHttpsFallbackUrl(
                                        tabId = tabId,
                                        failingUrl = failingUrl,
                                        errorCode = errCode,
                                        description = description
                                    )
                                    if (!fallbackUrl.isNullOrBlank()) {
                                        val cleanFallback = UrlSanitizer.sanitize(
                                            fallbackUrl, currentStripTrackingParams
                                        )
                                        val headers = privacySignalHeaders(
                                            currentSendPrivacySignals, cleanFallback
                                        )
                                        if (headers.isNotEmpty()) {
                                            view?.loadUrl(cleanFallback, headers)
                                        } else {
                                            view?.loadUrl(cleanFallback)
                                        }
                                        return
                                    }

                                    val customHtml = ErrorPageHtml.buildErrorPage(
                                        failingUrl = failingUrl,
                                        errorCode = errCode,
                                        description = description,
                                        isDarkTheme = effectiveDark,
                                        searchQueryUrl = currentSearchEngine.searchUrl
                                    )

                                    view?.loadDataWithBaseURL(
                                        failingUrl,
                                        customHtml,
                                        "text/html",
                                        "UTF-8",
                                        null
                                    )
                                    viewModel.onPageLoadError(tabId, failingUrl)
                                }
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?
                            ): Boolean {
                                // Diagnostics for real-device triage of heavy-site crashes
                                // (e.g. github.com). Log renderer/process state, then recreate.
                                try {
                                    val crashedRenderer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        detail?.didCrash() ?: false
                                    } else {
                                        false
                                    }
                                    val rendererPriority = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        detail?.rendererPriorityAtExit()
                                    } else {
                                        null
                                    }
                                    val pkgVersion = androidx.webkit.WebViewCompat
                                        .getCurrentWebViewPackage(context.applicationContext)?.versionName ?: "unknown"
                                    val memClassMb = (context.applicationContext
                                        .getSystemService(android.app.ActivityManager::class.java))
                                        ?.memoryClass ?: -1
                                    val activityManager = context.applicationContext
                                        .getSystemService(android.app.ActivityManager::class.java)
                                    val memInfo = android.app.ActivityManager.MemoryInfo().also {
                                        activityManager?.getMemoryInfo(it)
                                    }
                                    android.util.Log.e(
                                        "SkyWebView",
                                        "onRenderProcessGone tab=$tabId didCrash=$crashedRenderer " +
                                            "rendererOutdated=$rendererPriority " +
                                            "webViewPkg=$pkgVersion " +
                                            "deviceMemoryClassMb=$memClassMb " +
                                            "availMemMb=${memInfo.availMem / (1024 * 1024)} " +
                                            "lowMemory=${memInfo.lowMemory} " +
                                            "alive=${view != null && view.javaClass.name.isNotEmpty()}",
                                    )
                                } catch (e: Throwable) {
                                    android.util.Log.e("SkyWebView", "onRenderProcessGone diagnostics failed", e)
                                }
                                try {
                                    (view?.parent as? ViewGroup)?.removeView(view)
                                    view?.destroy()
                                } catch (e: Exception) { }
                                webViewRef = null
                                renderCrashCount++
                                return true
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val uri = request?.url ?: return false
                                return handleUrlOverride(
                                    view = view,
                                    url = uri.toString(),
                                    isMainFrame = request.isForMainFrame,
                                    method = request.method ?: "GET",
                                    hasGesture = request.hasGesture(),
                                    referer = request.requestHeaders?.get("Referer")
                                )
                            }

                            @Deprecated("Deprecated in Java")
                            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                                if (url.isNullOrBlank()) return false
                                return handleUrlOverride(view, url)
                            }

                            private fun loadWithPrivacyHeaders(
                                view: WebView?,
                                targetUrl: String,
                                referer: String?
                            ) {
                                val headers = privacySignalHeaders(
                                    currentSendPrivacySignals, targetUrl
                                ).toMutableMap()
                                if (!referer.isNullOrBlank()) {
                                    headers["Referer"] = referer
                                }
                                if (headers.isNotEmpty()) {
                                    view?.loadUrl(targetUrl, headers)
                                } else {
                                    view?.loadUrl(targetUrl)
                                }
                            }

                            private fun handleUrlOverride(
                                view: WebView?,
                                url: String,
                                isMainFrame: Boolean = true,
                                method: String = "GET",
                                hasGesture: Boolean = false,
                                referer: String? = null
                            ): Boolean {
                                if (url.startsWith("sky://home", ignoreCase = true)) {
                                    viewModel.goHome()
                                    return true
                                }
                                val sanitizedUrl = UrlSanitizer.sanitize(url, currentStripTrackingParams)
                                // Route HTTP links through the ViewModel so Prefer HTTPS can
                                // retry the original address when the upgrade is unavailable.
                                if (sanitizedUrl.startsWith("http://", ignoreCase = true) && currentHttpsMode != HttpsMode.NORMAL) {
                                    if (viewModel.activeTabId.value == tabId) {
                                        viewModel.navigateTo(sanitizedUrl)
                                    } else {
                                        val upgradedUrl = com.sky.browser.browser.UrlUtils.applyHttpsMode(sanitizedUrl, currentHttpsMode)
                                        if (upgradedUrl == null) {
                                            android.widget.Toast.makeText(context, "HTTPS-only mode blocked this insecure link", android.widget.Toast.LENGTH_SHORT).show()
                                        } else {
                                            loadWithPrivacyHeaders(view, upgradedUrl, referer)
                                        }
                                    }
                                    return true
                                }
                                val secureUrl = com.sky.browser.browser.UrlUtils.applyHttpsMode(sanitizedUrl, currentHttpsMode)
                                if (secureUrl == null) {
                                    android.widget.Toast.makeText(context, "HTTPS-only mode blocked this insecure link", android.widget.Toast.LENGTH_SHORT).show()
                                    return true
                                }
                                if (secureUrl != url) {
                                    // Sanitized/upgraded reload keeps privacy headers.
                                    loadWithPrivacyHeaders(view, secureUrl, referer)
                                    return true
                                }
                                if (sanitizedUrl.startsWith("file://", ignoreCase = true)) {
                                    val allowed =
                                        com.sky.browser.privacy.OfflinePaths.isAllowedOfflineUrl(
                                            sanitizedUrl, context.filesDir, effectiveProfileId
                                        )
                                    view?.settings?.allowFileAccess = allowed
                                    return !allowed
                                }
                                if (sanitizedUrl.startsWith("http://", ignoreCase = true) ||
                                    sanitizedUrl.startsWith("https://", ignoreCase = true)) {
                                    // In-page navigation: intercept user-gesture
                                    // main-frame GETs so Sec-GPC/DNT headers are
                                    // sent. Non-gesture navigations (JS
                                    // redirects, server redirect chains) are left
                                    // to WebView to avoid breaking history/POST
                                    // semantics; they still get the JS privacy
                                    // signals (navigator.globalPrivacyControl).
                                    if (isMainFrame && method.equals("GET", ignoreCase = true) &&
                                        hasGesture && currentSendPrivacySignals
                                    ) {
                                        loadWithPrivacyHeaders(view, secureUrl, referer)
                                        return true
                                    }
                                    return false
                                }
                                if (sanitizedUrl.startsWith("about:", ignoreCase = true) ||
                                    sanitizedUrl.startsWith("javascript:", ignoreCase = true) ||
                                    sanitizedUrl.startsWith("data:", ignoreCase = true) ||
                                    sanitizedUrl.startsWith("blob:", ignoreCase = true)) {
                                    return false
                                }

                                // Handle intent:// URI schemes (YouTube, Play Store, Google Maps, etc.)
                                if (url.startsWith("intent://", ignoreCase = true)) {
                                    try {
                                        val intent = android.content.Intent.parseUri(url, android.content.Intent.URI_INTENT_SCHEME).apply {
                                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        context.startActivity(intent)
                                        return true
                                    } catch (e: Exception) {
                                        try {
                                            val parsedIntent = android.content.Intent.parseUri(url, android.content.Intent.URI_INTENT_SCHEME)
                                            val fallbackUrl = parsedIntent.getStringExtra("browser_fallback_url")
                                            if (!fallbackUrl.isNullOrBlank()) {
                                                val cleanFallback = UrlSanitizer.sanitize(
                                                    fallbackUrl, currentStripTrackingParams
                                                )
                                                val headers = privacySignalHeaders(
                                                    currentSendPrivacySignals, cleanFallback
                                                )
                                                if (headers.isNotEmpty()) {
                                                    view?.loadUrl(cleanFallback, headers)
                                                } else {
                                                    view?.loadUrl(cleanFallback)
                                                }
                                                return true
                                            }
                                        } catch (ex: Exception) { }
                                        return true
                                    }
                                }

                                // Handle tel:, mailto:, sms:, market:, etc.
                                try {
                                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, url.toUri()).apply {
                                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                    return true
                                } catch (e: Exception) {
                                    return true
                                }
                            }
                        }

                        // Custom WebChromeClient
                        webChromeClient = object : WebChromeClient() {
                            override fun onCreateWindow(
                                view: WebView?,
                                isDialog: Boolean,
                                isUserGesture: Boolean,
                                resultMsg: Message?
                            ): Boolean {
                                // User-initiated target=_blank links should become real
                                // Sky tabs. Reject script-only popups so ad scripts
                                // cannot fill the tab switcher.
                                if (!isUserGesture || resultMsg == null) return false
                                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                                val popup = WebView(ctx)
                                // CRITICAL ISOLATION FIX: Bind temporary popup WebView to the active
                                // profile BEFORE Chromium touches any cookies/storage during target=_blank
                                // redirects, and disable third-party cookies on it.
                                WebViewProfileManager.applyToWebView(popup, effectiveProfileId)
                                WebViewProfileManager.configureCookies(popup, effectiveProfileId, currentBlockThirdPartyCookies)
                                // JS + DOM storage on: OAuth popups commonly
                                // open about:blank, write/redirect via script,
                                // and need storage to complete the flow. The
                                // popup stays bound to the originating profile
                                // (private popups stay private).
                                popup.settings.javaScriptEnabled = true
                                popup.settings.domStorageEnabled = true
                                popup.settings.allowFileAccess = false
                                popup.settings.allowContentAccess = false
                                popup.settings.setSupportMultipleWindows(false)
                                view?.settings?.userAgentString?.let { popup.settings.userAgentString = it }
                                var opened = false
                                val popupHandler = Handler(Looper.getMainLooper())

                                fun destroyPopup() {
                                    popupHandler.removeCallbacksAndMessages(popup)
                                    try {
                                        popup.stopLoading()
                                        popup.destroy()
                                    } catch (_: Throwable) { }
                                }

                                fun routePopupUrl(url: String) {
                                    if (opened || url.isBlank()) return
                                    // about:blank is the OAuth staging page:
                                    // keep the popup alive until script
                                    // navigates it to the real URL.
                                    if (url == "about:blank") return
                                    if (url.startsWith("http://", ignoreCase = true) ||
                                        url.startsWith("https://", ignoreCase = true)
                                    ) {
                                        opened = true
                                        // NOTE: window.opener/postMessage to the
                                        // popup page is not preserved once routed
                                        // to a real tab (the tab is a different
                                        // WebView). Flows that only need the
                                        // redirect + cookies work; opener-polling
                                        // flows are a known limitation.
                                        viewModel.openLinkInNewTab(url, openInBackground = false, isPrivate = isPrivate)
                                        destroyPopup()
                                        return
                                    }
                                    if (url.startsWith("javascript:", ignoreCase = true) ||
                                        url.startsWith("data:", ignoreCase = true) ||
                                        url.startsWith("blob:", ignoreCase = true)
                                    ) {
                                        return
                                    }
                                    // External schemes (tel:, mailto:, intent:)
                                    opened = true
                                    try {
                                        val intent = android.content.Intent(
                                            android.content.Intent.ACTION_VIEW, url.toUri()
                                        ).apply {
                                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        context.startActivity(intent)
                                    } catch (_: Throwable) { }
                                    destroyPopup()
                                }

                                popup.setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
                                    viewModel.handleDownloadRequest(
                                        url = url,
                                        userAgent = userAgent,
                                        contentDisposition = contentDisposition,
                                        mimetype = mimetype,
                                        contentLength = contentLength,
                                        originatingTabId = tabId,
                                        originatingProfileId = effectiveProfileId,
                                        isPrivateOrigin = isPrivate
                                    )
                                }

                                popup.webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                                        super.onPageStarted(v, url, favicon)
                                        url?.let(::routePopupUrl)
                                    }

                                    override fun shouldOverrideUrlLoading(v: WebView?, url: String?): Boolean {
                                        url?.let(::routePopupUrl)
                                        return true
                                    }

                                    override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                                        request?.url?.toString()?.let(::routePopupUrl)
                                        return true
                                    }
                                }
                                popup.webChromeClient = object : WebChromeClient() {
                                    override fun onCloseWindow(window: WebView?) {
                                        destroyPopup()
                                    }
                                }
                                // A popup that never navigates (abandoned
                                // about:blank) is reaped instead of leaking.
                                popupHandler.postAtTime(
                                    {
                                        if (!opened) destroyPopup()
                                    },
                                    popup,
                                    android.os.SystemClock.uptimeMillis() + 60_000
                                )
                                transport.webView = popup
                                resultMsg.sendToTarget()
                                return true
                            }

                            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                                super.onReceivedIcon(view, icon)
                                com.sky.browser.browser.FaviconLoader.cacheFromWebViewIcon(
                                    profileId = effectiveProfileId,
                                    url = view?.url,
                                    icon = icon,
                                    isPrivate = isPrivate
                                )
                                // Persist faviconUrl on the tab row so the tab
                                // manager can show it after restart.
                                viewModel.onFaviconLoaded(tabId, view?.url)
                            }

                            override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
                                if (request == null) return
                                // Deny hardware Camera/Mic/MIDI permissions by default in Private Mode
                                // and prompt explicitly per-origin in normal profiles so permissions
                                // never silently carry across profiles.
                                if (isPrivate) {
                                    request.deny()
                                    return
                                }
                                val activity = ctx.findActivity()
                                if (activity == null || activity.isFinishing || activity.isDestroyed) {
                                    request.deny()
                                    return
                                }
                                val originLabel = request.origin?.host ?: request.origin?.toString() ?: "This site"
                                val resources = request.resources ?: emptyArray()
                                val readable = resources.mapNotNull { res ->
                                    when (res) {
                                        android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "Camera"
                                        android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "Microphone"
                                        android.webkit.PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> "Protected Media (DRM)"
                                        else -> null
                                    }
                                }
                                if (readable.isEmpty()) {
                                    request.deny()
                                    return
                                }
                                val profileLabel = currentProfile?.displayName ?: "Current Profile"
                                try {
                                    android.app.AlertDialog.Builder(activity)
                                        .setTitle("Site Permission ($profileLabel)")
                                        .setMessage("$originLabel wants to access: ${readable.joinToString(", ")}")
                                        .setPositiveButton("Allow") { _, _ ->
                                            try { request.grant(resources) } catch (_: Throwable) { request.deny() }
                                        }
                                        .setNegativeButton("Block") { _, _ -> request.deny() }
                                        .setOnCancelListener { request.deny() }
                                        .show()
                                } catch (_: Throwable) {
                                    request.deny()
                                }
                            }

                            override fun onGeolocationPermissionsShowPrompt(
                                origin: String?,
                                callback: android.webkit.GeolocationPermissions.Callback?
                            ) {
                                if (callback == null) return
                                // Never retain geolocation across sessions (`retain = false`) and block in Private Mode
                                if (isPrivate) {
                                    callback.invoke(origin, false, false)
                                    return
                                }
                                val activity = ctx.findActivity()
                                if (activity == null || activity.isFinishing || activity.isDestroyed) {
                                    callback.invoke(origin, false, false)
                                    return
                                }
                                val profileLabel = currentProfile?.displayName ?: "Current Profile"
                                try {
                                    android.app.AlertDialog.Builder(activity)
                                        .setTitle("Location Access ($profileLabel)")
                                        .setMessage("${origin ?: "This website"} wants to know your device location for this session.")
                                        .setPositiveButton("Allow Once") { _, _ ->
                                            callback.invoke(origin, true, false)
                                        }
                                        .setNegativeButton("Block") { _, _ ->
                                            callback.invoke(origin, false, false)
                                        }
                                        .setOnCancelListener {
                                            callback.invoke(origin, false, false)
                                        }
                                        .show()
                                } catch (_: Throwable) {
                                    callback.invoke(origin, false, false)
                                }
                            }

                            override fun onJsBeforeUnload(
                                view: WebView?,
                                url: String?,
                                message: String?,
                                result: JsResult?
                            ): Boolean {
                                val activity = ctx.findActivity()
                                if (activity == null || activity.isFinishing || activity.isDestroyed) {
                                    result?.confirm()
                                    return true
                                }
                                try {
                                    android.app.AlertDialog.Builder(activity)
                                        .setTitle("Leave site?")
                                        .setMessage(
                                            if (!message.isNullOrBlank()) message
                                            else "Changes you made may not be saved."
                                        )
                                        .setPositiveButton("Leave") { _, _ ->
                                            result?.confirm()
                                        }
                                        .setNegativeButton("Cancel") { _, _ ->
                                            result?.cancel()
                                            view?.url?.let { currentActualUrl ->
                                                viewModel.onUrlChanged(tabId, currentActualUrl)
                                            }
                                        }
                                        .setOnCancelListener {
                                            result?.cancel()
                                            view?.url?.let { currentActualUrl ->
                                                viewModel.onUrlChanged(tabId, currentActualUrl)
                                            }
                                        }
                                        .show()
                                } catch (e: Exception) {
                                    result?.confirm()
                                }
                                return true
                            }

                            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                                try {
                                    android.app.AlertDialog.Builder(ctx)
                                        .setMessage(message ?: "")
                                        .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                                        .setOnCancelListener { result?.cancel() }
                                        .show()
                                } catch (e: Exception) {
                                    result?.confirm()
                                }
                                return true
                            }

                            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                                try {
                                    android.app.AlertDialog.Builder(ctx)
                                        .setMessage(message ?: "")
                                        .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                                        .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                                        .setOnCancelListener { result?.cancel() }
                                        .show()
                                } catch (e: Exception) {
                                    result?.cancel()
                                }
                                return true
                            }

                            override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
                                try {
                                    val input = android.widget.EditText(ctx).apply {
                                        setText(defaultValue ?: "")
                                    }
                                    android.app.AlertDialog.Builder(ctx)
                                        .setTitle(message ?: "")
                                        .setView(input)
                                        .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm(input.text.toString()) }
                                        .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                                        .setOnCancelListener { result?.cancel() }
                                        .show()
                                } catch (e: Exception) {
                                    result?.cancel()
                                }
                                return true
                            }

                            override fun onConsoleMessage(
                                consoleMessage: android.webkit.ConsoleMessage?
                            ): Boolean {
                                if (!isPrivate && consoleMessage != null) {
                                    com.sky.browser.mcp.McpPageLog.recordConsole(
                                        tabId,
                                        consoleMessage.messageLevel()?.name ?: "LOG",
                                        consoleMessage.message() ?: "",
                                        consoleMessage.sourceId(),
                                        consoleMessage.lineNumber()
                                    )
                                }
                                return super.onConsoleMessage(consoleMessage)
                            }

                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                super.onProgressChanged(view, newProgress)
                                viewModel.onProgressChanged(tabId, newProgress)
                            }

                            override fun onReceivedTitle(view: WebView?, title: String?) {
                                super.onReceivedTitle(view, title)
                                title?.let { viewModel.onTitleChanged(tabId, it, view?.url) }
                            }

                            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                                customVideoView = view
                                customVideoCallback = callback
                            }

                            override fun onHideCustomView() {
                                customVideoView = null
                                customVideoCallback?.onCustomViewHidden()
                                customVideoCallback = null
                            }

                            override fun onShowFileChooser(
                                webView: WebView?,
                                filePathCallback: ValueCallback<Array<Uri>>?,
                                fileChooserParams: FileChooserParams?
                            ): Boolean {
                                return onShowFileChooserImpl(filePathCallback, fileChooserParams)
                            }
                        }

                        // Install before the first navigation so ad-blocking, the media
                        // bridge, and the fingerprint are active from document start.
                        installDocumentStartScripts(
                            webView = this,
                            profileId = effectiveProfileId,
                            adBlockEnabled = isAdBlockEnabled,
                            backgroundPlayEnabled = enableBackgroundPlay,
                            sendPrivacySignals = sendPrivacySignals,
                            hideCookieBanners = hideCookieBanners,
                            preset = activePreset,
                            customUserAgent = effectiveCustomUserAgent,
                            fingerprintSeed = effectiveFingerprintSeed,
                            webRtcProtectionEnabled = effectiveWebRtcProtection,
                            isPrivate = isPrivate,
                            userScript = combinedUserScript,
                            isDesktopMode = isDesktopMode,
                            whitelistedDomains = whitelistedDomains
                        )

                        webViewRef = this
                        MediaSessionManager.registerWebView(tabId, this)
                        if (initialUrl.isNotBlank() && initialUrl != "about:blank") {
                            // Tab-restore load is sanitized like any other
                            // navigation (tracking params persisted by an
                            // older session must not be re-sent).
                            val cleanInitialUrl = UrlSanitizer.sanitize(
                                initialUrl, currentStripTrackingParams
                            )
                            val headers = privacySignalHeaders(
                                sendPrivacySignals, cleanInitialUrl
                            )
                            if (headers.isNotEmpty()) {
                                loadUrl(cleanInitialUrl, headers)
                            } else {
                                loadUrl(cleanInitialUrl)
                            }
                        }
                    }
                },
                update = { webView ->
                    webViewRef = webView
                    webView.visibility = if (isActive) View.VISIBLE else View.GONE
                    MediaSessionManager.registerWebView(tabId, webView)
                    if (webView is PersistentWebView) {
                        webView.allowBackgroundPlayback = enableBackgroundPlay
                        webView.isAddressBarEditing = isAddressBarEditing
                        webView.onDismissAddressBar = onDismissAddressBar
                    }

                    val desiredZoom = pageTextZoom.coerceIn(50, 200)
                    if (webView.settings.textZoom != desiredZoom) {
                        webView.settings.textZoom = desiredZoom
                    }

                    val desiredUserAgent = when {
                        isDesktopMode -> desktopUserAgent(defaultUserAgent)
                        !effectiveCustomUserAgent.isNullOrBlank() -> effectiveCustomUserAgent
                        activePreset.userAgent.isNotBlank() -> activePreset.userAgent
                        else -> defaultUserAgent
                    }
                    if (!desiredUserAgent.isNullOrBlank() &&
                        webView.settings.userAgentString != desiredUserAgent
                    ) {
                        webView.settings.userAgentString = desiredUserAgent
                        applyUserAgentMetadata(
                            webView.settings,
                            identityFor(
                                isDesktopMode,
                                activePreset,
                                effectiveCustomUserAgent,
                                defaultUserAgent
                            ),
                            defaultUserAgent
                        )
                    }

                    // Keep web rendering synchronized with the active browser theme.
                    // The WebView itself is recreated when the theme flips (see key() above) so
                    // `prefers-color-scheme` re-resolves; here we only keep the background color
                    // and algorithmic darkening in sync between recompositions.
                    val targetBg = if (effectiveDark) "#121212".toColorInt() else android.graphics.Color.WHITE
                    webView.setBackgroundColor(targetBg)

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        webView.settings.isAlgorithmicDarkeningAllowed = effectiveDark
                    } else if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                        WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, effectiveDark)
                    }
                },
                onRelease = { oldWebView ->
                    com.sky.browser.mcp.McpRegistry.unregisterTab(tabId, oldWebView)
                    // The WebView is recreated whenever the browser theme flips (key above).
                    // Destroy the replaced instance so the old renderer is not leaked; the
                    // current instance is torn down by the tab-close cleanup instead.
                    removeDocumentStartScripts(oldWebView)
                    (oldWebView as? PersistentWebView)?.destroySafely()
                },
                modifier = Modifier.fillMaxSize()
            )

            // Fullscreen Video overlay
            if (customVideoView != null) {
                AndroidView(
                    factory = {
                        customVideoView!!
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .background(androidx.compose.ui.graphics.Color.Black)
                )
            }
        }
    }
}

/**
 * Chrome-style SSL interstitial: the page is NOT loaded until the user taps
 * Proceed (handler.proceed()); Back/Cancel cancels the load and shows the
 * secure-connection error page. WebView has no built-in dialog for this —
 * without onReceivedSslError the load just fails with no way through.
 */
private fun showSslErrorDialog(
    context: Context,
    view: WebView?,
    handler: SslErrorHandler?,
    error: SslError?,
    isDarkTheme: Boolean,
    searchQueryUrl: String,
    onLoadError: (String) -> Unit
) {
    val activity = context.findActivity()
    val failingUrl = error?.url ?: view?.url ?: ""
    if (activity == null || activity.isFinishing || activity.isDestroyed) {
        handler?.cancel()
        return
    }
    val host = try { failingUrl.toUri().host ?: failingUrl } catch (e: Exception) { failingUrl }
    val reason = when (error?.primaryError) {
        SslError.SSL_EXPIRED -> "The certificate has expired."
        SslError.SSL_IDMISMATCH -> "The certificate does not match the site name."
        SslError.SSL_NOTYETVALID -> "The certificate is not yet valid."
        SslError.SSL_UNTRUSTED -> "The certificate authority is not trusted."
        SslError.SSL_DATE_INVALID -> "The certificate date is invalid."
        SslError.SSL_INVALID -> "The certificate is invalid."
        else -> "The certificate could not be verified."
    }
    try {
        android.app.AlertDialog.Builder(activity)
            .setTitle("Secure Connection Failed")
            .setMessage("$reason\n\n$host\n\nProceeding may expose your data to interception.")
            .setPositiveButton("Proceed") { _, _ -> handler?.proceed() }
            .setNegativeButton("Back") { _, _ ->
                handler?.cancel()
                val customHtml = ErrorPageHtml.buildErrorPage(
                    failingUrl = failingUrl,
                    errorCode = -11,
                    description = "ERR_SSL_PROTOCOL_ERROR",
                    isDarkTheme = isDarkTheme,
                    searchQueryUrl = searchQueryUrl
                )
                view?.loadDataWithBaseURL(failingUrl, customHtml, "text/html", "UTF-8", null)
                onLoadError(failingUrl)
            }
            .setOnCancelListener { handler?.cancel() }
            .show()
    } catch (e: Throwable) {
        handler?.cancel()
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}


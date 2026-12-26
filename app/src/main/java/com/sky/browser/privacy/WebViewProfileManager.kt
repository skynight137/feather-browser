package com.sky.browser.privacy

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.core.content.edit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Thin, feature-gated wrapper around WebKit's multi-profile APIs.
 *
 * A named WebKit profile owns its own cookie jar, DOM storage, IndexedDB, cache,
 * geolocation and service workers. That is the only way a WebView-based browser can
 * offer real per-profile isolation; separate Room rows alone only separate history.
 *
 * On older WebView versions the methods quietly fall back to the process-wide profile,
 * preserving the previous behaviour instead of crashing.
 */
object WebViewProfileManager {

    const val DEFAULT_PROFILE_ID = "default_personal"
    const val PRIVATE_PROFILE_ID = "private_session"

    private const val PREFS_NAME = "sky_webview_profiles"
    private const val KEY_PENDING_DELETIONS = "pending_profile_deletions"
    private const val NAME_PREFIX = "sky_"

    // Delay after the first frame before the deferred startup cleanup runs, so it
    // neither blocks launch nor competes with the first page load's opening burst.
    private const val STARTUP_CLEANUP_DELAY_MS = 1_000L

    // Upper bound an off-main-thread caller waits for the cleanup to run on the
    // main thread. Only reached if the main thread is wedged; proceeding after
    // the timeout beats hanging the caller forever.
    private const val STARTUP_CLEANUP_WAIT_MS = 10_000L

    /**
     * Deferred startup cleanup (pending profile deletions + private-session
     * clear). Running it synchronously in Application.onCreate forced
     * [ProfileStore.getInstance] — which is @UiThread-only, so it cannot move to
     * a background thread — to initialise the WebView provider on the launch
     * critical path, where it blocked ~1.1s on a ConnectivityManager Binder
     * transact (getActiveNetworkInfo). Instead onCreate only schedules it: it
     * runs on the main thread shortly after the first frame, and
     * [ensureStartupCleanupBeforeUse] runs it synchronously before the first
     * use of a profile it affects (private session, or one pending deletion),
     * so ordering guarantees are unchanged. A launch that only opens the
     * default profile pays nothing on the critical path.
     *
     * State machine, all transitions under [startupCleanupLock]:
     * IDLE -> PENDING (schedule) -> RUNNING (main thread executing) -> DONE.
     * A main-thread call while RUNNING is the cleanup re-entering itself (the
     * cache-clear dummy WebView goes through [applyToWebView]) and returns
     * immediately. Off-main callers wait on [startupCleanupDone].
     */
    private enum class StartupCleanupState { IDLE, PENDING, RUNNING, DONE }

    private val startupCleanupLock = Any()
    @Volatile private var startupCleanupState = StartupCleanupState.IDLE
    private var startupCleanupContext: java.lang.ref.WeakReference<Context>? = null
    private var startupCleanupDone: CountDownLatch? = null

    /** True while a scheduled startup cleanup has not finished. For tests/diagnostics. */
    internal val isStartupCleanupPending: Boolean
        get() = startupCleanupState == StartupCleanupState.PENDING ||
            startupCleanupState == StartupCleanupState.RUNNING

    /**
     * Schedules the startup cleanup without touching the profile store. Call
     * once from Application.onCreate. Safe to call from any thread; repeat
     * calls while one is already pending/running are ignored.
     */
    fun scheduleStartupCleanup(context: Context) {
        val appContext = context.applicationContext
        synchronized(startupCleanupLock) {
            if (startupCleanupState == StartupCleanupState.PENDING ||
                startupCleanupState == StartupCleanupState.RUNNING
            ) return
            startupCleanupState = StartupCleanupState.PENDING
            startupCleanupContext = java.lang.ref.WeakReference(appContext)
            startupCleanupDone = CountDownLatch(1)
        }
        val runDeferred = Runnable {
            Handler(Looper.getMainLooper()).postDelayed(
                { ensureStartupCleanup() },
                STARTUP_CLEANUP_DELAY_MS
            )
        }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                // After the first frame is drawn, not during launch. If no frame
                // ever runs (background start), the before-use gate still covers
                // correctness and this fires when the UI first appears.
                Choreographer.getInstance().postFrameCallback { runDeferred.run() }
            } else {
                runDeferred.run()
            }
        } catch (t: Throwable) {
            runDeferred.run()
        }
    }

    /**
     * Runs the scheduled startup cleanup now if it has not run yet. Must be
     * called before a profile the cleanup affects is opened or read; the
     * cleanup itself executes on the main thread (ProfileStore is
     * @UiThread-only), so off-main callers post it there and wait.
     */
    fun ensureStartupCleanup() {
        if (startupCleanupState == StartupCleanupState.IDLE ||
            startupCleanupState == StartupCleanupState.DONE
        ) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val latch = synchronized(startupCleanupLock) { startupCleanupDone }
            Handler(Looper.getMainLooper()).post { ensureStartupCleanup() }
            try {
                if (latch?.await(STARTUP_CLEANUP_WAIT_MS, TimeUnit.MILLISECONDS) == false) {
                    android.util.Log.w(
                        "SkyProfiles",
                        "Startup profile cleanup did not finish within " +
                            "${STARTUP_CLEANUP_WAIT_MS}ms; proceeding"
                    )
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return
        }
        val context = synchronized(startupCleanupLock) {
            if (startupCleanupState != StartupCleanupState.PENDING) {
                // RUNNING: re-entrant call from the cleanup itself (dummy
                // WebView). DONE/IDLE: nothing to do.
                return
            }
            startupCleanupState = StartupCleanupState.RUNNING
            startupCleanupContext?.get()
        }
        try {
            if (context != null) {
                // Finish profile deletions that WebKit had to defer because a
                // WebView was still alive at the time, and drop any
                // private-session cookies from the last run.
                processPendingDeletions(context)
                clearProfileData(context, PRIVATE_PROFILE_ID)
            }
        } catch (t: Throwable) {
            android.util.Log.w("SkyProfiles", "Startup profile cleanup failed", t)
        } finally {
            val latch = synchronized(startupCleanupLock) {
                startupCleanupState = StartupCleanupState.DONE
                startupCleanupContext = null
                startupCleanupDone
            }
            latch?.countDown()
        }
    }

    /**
     * Lazy gate for first profile use: only profiles the startup cleanup
     * affects (the private session, whose last-run data must be gone before
     * reuse, and profiles pending deletion, which must be deleted before they
     * could be reopened) wait for it. Other profiles — including the default
     * profile every normal launch opens — never pay for it on the critical
     * path; the deferred run still completes it shortly after launch.
     */
    private fun ensureStartupCleanupBeforeUse(context: Context?, profileId: String) {
        if (!isStartupCleanupPending) return
        if (isPrivateProfile(profileId)) {
            ensureStartupCleanup()
            return
        }
        val ctx = context ?: synchronized(startupCleanupLock) { startupCleanupContext?.get() }
        if (ctx != null && profileNameFor(profileId) in pendingDeletions(ctx)) {
            ensureStartupCleanup()
        }
    }

    fun isSupported(): Boolean = try {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    } catch (t: Throwable) {
        false
    }

    fun isDefaultProfile(profileId: String): Boolean = profileId == DEFAULT_PROFILE_ID

    fun isPrivateProfile(profileId: String): Boolean = profileId == PRIVATE_PROFILE_ID

    fun profileNameFor(profileId: String): String {
        val safe = profileId
            .replace(Regex("[^A-Za-z0-9_]"), "_")
            .take(80)
            .ifBlank { "unnamed" }
        return NAME_PREFIX + safe
    }

    /**
     * Assigns the WebView to its profile. Must be called before the first navigation or
     * JavaScript evaluation; WebKit rejects profile changes after that point.
     */
    fun applyToWebView(webView: WebView, profileId: String) {
        // Before the profile is opened: last-run private data cleared and any
        // pending deletion of this profile finished (see scheduleStartupCleanup).
        ensureStartupCleanupBeforeUse(webView.context, profileId)
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) || isDefaultProfile(profileId)) return
        try {
            WebViewCompat.setProfile(webView, profileNameFor(profileId))
        } catch (t: Throwable) {
            android.util.Log.w(
                "SkyProfiles",
                "Unable to assign WebView profile for $profileId; using the default profile",
                t
            )
        }
    }

    /**
     * Configures cookie policy on the profile that owns [webView], not on the global
     * default profile. Falls back to the process-wide CookieManager when isolation is
     * unavailable.
     */
    fun configureCookies(webView: WebView, profileId: String, blockThirdPartyCookies: Boolean) {
        try {
            // Ask the WebView which profile it actually has. If setProfile failed and the
            // WebView fell back to the default profile, this still configures the jar that
            // the WebView will really use instead of a different named profile.
            val manager = if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                runCatching { WebViewCompat.getProfile(webView).cookieManager }
                    .getOrElse { CookieManager.getInstance() }
            } else {
                CookieManager.getInstance()
            }
            manager.setAcceptCookie(true)
            manager.setAcceptThirdPartyCookies(webView, !blockThirdPartyCookies)
            manager.flush()
        } catch (t: Throwable) {
            android.util.Log.w("SkyProfiles", "Unable to configure cookies for $profileId", t)
        }
    }

    fun cookieForUrl(profileId: String, url: String): String? {
        return try {
            cookieManagerFor(profileId).getCookie(url)
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Clears cookies, site storage, and the HTTP cache for one profile
     * without deleting the profile itself. Must be called on the main thread
     * (cache clearing uses a temporary WebView bound to the profile).
     */
    fun clearProfileData(context: Context, profileId: String) {
        try {
            if (isDefaultProfile(profileId)) {
                clearDefaultProfileData()
                clearProfileCache(context, profileId)
                return
            }
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
            val name = profileNameFor(profileId)
            // A missing profile has no data to clear. In particular, do NOT fall back to
            // the default profile here: that would erase the user's normal session every
            // time the private-session cleanup runs at startup.
            val profile = runCatching { ProfileStore.getInstance().getProfile(name) }.getOrNull()
            if (profile != null) {
                clearProfileObject(profile)
                clearProfileCache(context, profileId)
            }
        } catch (t: Throwable) {
            android.util.Log.w("SkyProfiles", "Unable to clear data for $profileId", t)
        }
    }

    /** Clears one profile's Chromium HTTP cache via a temporary bound WebView. */
    fun clearProfileCache(context: Context, profileId: String) {
        try {
            val dummy = WebView(context)
            try {
                applyToWebView(dummy, profileId)
                dummy.clearCache(true)
            } finally {
                try { dummy.destroy() } catch (_: Throwable) { }
            }
        } catch (t: Throwable) {
            android.util.Log.w("SkyProfiles", "Unable to clear cache for $profileId", t)
        }
    }

    /** Clears cookies for a single profile without touching other profiles. */
    fun clearProfileCookies(profileId: String) {
        try {
            if (isDefaultProfile(profileId)) {
                clearDefaultCookies()
                return
            }
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
            val name = profileNameFor(profileId)
            val profile = runCatching { ProfileStore.getInstance().getProfile(name) }.getOrNull() ?: return
            profile.cookieManager.removeAllCookies(null)
            profile.cookieManager.flush()
        } catch (t: Throwable) {
            android.util.Log.w("SkyProfiles", "Unable to clear cookies for $profileId", t)
        }
    }

    /** Clears site storage (localStorage, IndexedDB, service workers) for a single profile. */
    fun clearProfileSiteData(profileId: String) {
        try {
            if (isDefaultProfile(profileId)) {
                clearDefaultSiteData()
                return
            }
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
            val name = profileNameFor(profileId)
            val profile = runCatching { ProfileStore.getInstance().getProfile(name) }.getOrNull() ?: return
            profile.webStorage.deleteAllData()
        } catch (t: Throwable) {
            android.util.Log.w("SkyProfiles", "Unable to clear site data for $profileId", t)
        }
    }

    /** Clears cookies for every profile, used by "Clear browsing data (All profiles)". */
    fun clearAllCookies() {
        try {
            clearDefaultCookies()
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
            val store = ProfileStore.getInstance()
            store.allProfileNames.forEach { name ->
                runCatching {
                    val profile = store.getProfile(name) ?: return@runCatching
                    profile.cookieManager.removeAllCookies(null)
                    profile.cookieManager.flush()
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w("SkyProfiles", "Unable to clear all profile cookies", t)
        }
    }

    /** Clears site storage (localStorage, IndexedDB, service workers, ...) for every profile. */
    fun clearAllSiteData() {
        try {
            clearDefaultSiteData()
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
            val store = ProfileStore.getInstance()
            store.allProfileNames.forEach { name ->
                runCatching { store.getProfile(name)?.webStorage?.deleteAllData() }
            }
        } catch (t: Throwable) {
            android.util.Log.w("SkyProfiles", "Unable to clear all profile site data", t)
        }
    }

    /** Clears cookies/site data for every profile, used by profile deletion fallbacks. */
    fun clearAllProfileData() {
        clearAllCookies()
        clearAllSiteData()
    }

    /**
     * Deletes a profile. WebKit refuses to delete a profile that is still open; in that
     * case the cookies/storage are cleared immediately and deletion is retried at the
     * next process start, before any WebView has opened a profile.
     */
    fun deleteProfile(context: Context, profileId: String) {
        if (isDefaultProfile(profileId)) {
            clearDefaultProfileData()
            return
        }
        // Without multi-profile support there is no per-profile jar to delete. Clearing
        // the shared default jar here would log the user out of every site, so leave it
        // to the explicit "Clear browsing data" action.
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        val name = profileNameFor(profileId)
        try {
            val store = ProfileStore.getInstance()
            if (store.deleteProfile(name)) {
                removePendingDeletion(context, name)
                return
            }
            // No such profile (for example a profile that was created and deleted before
            // any WebView used it). There is nothing to defer.
            if (store.allProfileNames.none { it == name }) {
                removePendingDeletion(context, name)
                return
            }
        } catch (t: Throwable) {
            android.util.Log.d("SkyProfiles", "Profile $name still open; deferring deletion")
        }
        // The WebViews that used it may still be tearing down. Clear their private data
        // now and finish the deletion on the next launch.
        try {
            ProfileStore.getInstance().getProfile(name)?.let(::clearProfileObject)
        } catch (t: Throwable) { }
        addPendingDeletion(context, name)
    }

    /**
     * Finishes deferred deletions. Run by the deferred startup cleanup (see
     * [scheduleStartupCleanup]), gated before any affected profile is opened —
     * never synchronously from Application.onCreate, where touching the
     * profile store stalls launch.
     */
    fun processPendingDeletions(context: Context) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        val pending = pendingDeletions(context)
        if (pending.isEmpty()) return
        try {
            val store = ProfileStore.getInstance()
            pending.toList().forEach { name ->
                if (store.allProfileNames.none { it == name }) {
                    removePendingDeletion(context, name)
                    return@forEach
                }
                val deleted = runCatching { store.deleteProfile(name) }.getOrDefault(false)
                if (deleted) {
                    removePendingDeletion(context, name)
                } else {
                    runCatching { store.getProfile(name) }.getOrNull()?.let(::clearProfileObject)
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w("SkyProfiles", "Unable to process pending profile deletions", t)
        }
    }

    /** CookieManager bound to [profileId]'s isolated storage (default profile = process-wide). */
    fun cookieManagerFor(profileId: String): CookieManager {
        // Reading/writing a jar the startup cleanup affects must not race it:
        // e.g. last-run private cookies must be gone before they can be read.
        ensureStartupCleanupBeforeUse(null, profileId)
        if (isDefaultProfile(profileId) || !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            return CookieManager.getInstance()
        }
        val name = profileNameFor(profileId)
        val store = ProfileStore.getInstance()
        val profile = store.getProfile(name) ?: store.getOrCreateProfile(name)
        return profile.cookieManager
    }

    private fun clearProfileObject(profile: Profile) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        try {
            profile.cookieManager.removeAllCookies(null)
            profile.cookieManager.flush()
        } catch (t: Throwable) { }
        try {
            profile.webStorage.deleteAllData()
        } catch (t: Throwable) { }
    }

    private fun clearDefaultProfileData() {
        clearDefaultCookies()
        clearDefaultSiteData()
    }

    private fun clearDefaultCookies() {
        try {
            val cookies = CookieManager.getInstance()
            cookies.removeAllCookies(null)
            cookies.flush()
        } catch (t: Throwable) { }
    }

    private fun clearDefaultSiteData() {
        try {
            WebStorage.getInstance().deleteAllData()
        } catch (t: Throwable) { }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun pendingDeletions(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_PENDING_DELETIONS, emptySet())?.toSet() ?: emptySet()

    private fun addPendingDeletion(context: Context, name: String) {
        try {
            val current = pendingDeletions(context).toMutableSet()
            if (current.add(name)) {
                prefs(context).edit { putStringSet(KEY_PENDING_DELETIONS, current) }
            }
        } catch (t: Throwable) { }
    }

    private fun removePendingDeletion(context: Context, name: String) {
        try {
            val current = pendingDeletions(context).toMutableSet()
            if (current.remove(name)) {
                prefs(context).edit { putStringSet(KEY_PENDING_DELETIONS, current) }
            }
        } catch (t: Throwable) { }
    }
}

package com.sky.browser

import android.content.Context
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.sky.browser.privacy.WebViewProfileManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Startup profile cleanup must stay off the Application.onCreate critical path
 * (touching ProfileStore there stalled launch ~1.1s) while still completing
 * before the first use of a profile it affects.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProfileStartupCleanupUnitTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun schedule_doesNotRunCleanupSynchronously_ensureRunsItOnce() {
        WebViewProfileManager.scheduleStartupCleanup(context)
        assertTrue(
            "cleanup must be deferred, not run during schedule (onCreate)",
            WebViewProfileManager.isStartupCleanupPending
        )

        WebViewProfileManager.ensureStartupCleanup()
        assertFalse(WebViewProfileManager.isStartupCleanupPending)

        // Idempotent: a second ensure (e.g. the deferred post-frame run after
        // the lazy gate already ran it) is a no-op.
        WebViewProfileManager.ensureStartupCleanup()
        assertFalse(WebViewProfileManager.isStartupCleanupPending)
    }

    @Test
    fun defaultProfileUse_doesNotTriggerCleanup_privateUseDoes() {
        WebViewProfileManager.scheduleStartupCleanup(context)
        assertTrue(WebViewProfileManager.isStartupCleanupPending)

        // Normal launch path: opening the default profile must not pay for the
        // cleanup on the critical path.
        WebViewProfileManager.applyToWebView(
            WebView(context),
            WebViewProfileManager.DEFAULT_PROFILE_ID
        )
        assertTrue(
            "default-profile use must not trigger startup cleanup",
            WebViewProfileManager.isStartupCleanupPending
        )

        // First private-session use must clear last-run private data first.
        WebViewProfileManager.applyToWebView(
            WebView(context),
            WebViewProfileManager.PRIVATE_PROFILE_ID
        )
        assertFalse(
            "private-profile use must run startup cleanup before opening it",
            WebViewProfileManager.isStartupCleanupPending
        )
    }

    @Test
    fun privateCookieAccess_triggersCleanup() {
        WebViewProfileManager.scheduleStartupCleanup(context)
        assertTrue(WebViewProfileManager.isStartupCleanupPending)

        WebViewProfileManager.cookieManagerFor(WebViewProfileManager.PRIVATE_PROFILE_ID)
        assertFalse(
            "private cookie access must run startup cleanup before reading the jar",
            WebViewProfileManager.isStartupCleanupPending
        )
    }
}

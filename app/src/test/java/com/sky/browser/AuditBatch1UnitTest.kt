package com.sky.browser

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.com.sky.browser.browser.FingerprintPreset
import com.com.sky.browser.browser.UserAgentIdentity
import com.com.sky.browser.browser.sanitizeUserAgent
import com.com.sky.browser.media.BrowserPlaybackState
import com.com.sky.browser.media.MediaSessionManager
import com.com.sky.browser.privacy.ContentBlocker
import com.com.sky.browser.privacy.FingerprintScriptGenerator
import com.com.sky.browser.privacy.HostMatching
import com.com.sky.browser.privacy.OfflinePaths
import com.com.sky.browser.privacy.ProfileProxyManager
import com.com.sky.browser.privacy.YouTubeAdBlocker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuditBatch1UnitTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        MediaSessionManager.stopPlayback(context)
    }

    // --- Host matching (M7) ---

    @Test
    fun hostMatching_rejectsLookalikeHosts() {
        assertTrue(HostMatching.isYouTubeUrl("https://www.youtube.com/watch?v=x"))
        assertTrue(HostMatching.isYouTubeUrl("https://m.youtube.com/"))
        assertTrue(HostMatching.isYouTubeUrl("https://youtu.be/abc"))
        assertFalse(HostMatching.isYouTubeUrl("https://youtube.com.evil.example/"))
        assertFalse(HostMatching.isYouTubeUrl("https://notyoutube.com/"))
        assertFalse(HostMatching.isYouTubeUrl("https://evil.example/youtube.com"))
        assertFalse(HostMatching.isMediaUrl("https://soundcloud.com.evil.example/"))
        assertTrue(HostMatching.isMediaUrl("https://open.spotify.com/track/1"))
        assertTrue(HostMatching.isSameOrSubdomain("m.example.com", "example.com"))
        assertTrue(HostMatching.isSameOrSubdomain("www.example.com", "example.com"))
        assertFalse(HostMatching.isSameOrSubdomain("example.com", "m.example.com"))
        assertFalse(HostMatching.isSameOrSubdomain("badexample.com", "example.com"))
    }

    @Test
    fun contentBlocker_mainFrameNeverBlocked_andDeadRulesNowMatch() {
        val adUri = Uri.parse("https://googleads.g.doubleclick.net/pagead/ads")
        assertFalse(
            ContentBlocker.shouldBlock(
                adUri, isGlobalBlockerEnabled = true,
                isSiteWhitelisted = false, isForMainFrame = true
            )
        )
        assertTrue(
            ContentBlocker.shouldBlock(
                adUri, isGlobalBlockerEnabled = true, isSiteWhitelisted = false
            )
        )
        // Formerly dead host+path rules.
        assertTrue(
            ContentBlocker.shouldBlock(
                Uri.parse("https://yandex.ru/metrika/tag.js"),
                isGlobalBlockerEnabled = true, isSiteWhitelisted = false
            )
        )
        assertTrue(
            ContentBlocker.shouldBlock(
                Uri.parse("https://t.co/i/adsct?x=1"),
                isGlobalBlockerEnabled = true, isSiteWhitelisted = false
            )
        )
        // Lookalike googlevideo host is not a media stream host.
        assertFalse(
            YouTubeAdBlocker.isYouTubeAdMedia(
                Uri.parse("https://googlevideo.com.evil.example/videoplayback?adformat=1")
            )
        )
        assertTrue(
            YouTubeAdBlocker.isYouTubeAdMedia(
                Uri.parse("https://rr1.googlevideo.com/videoplayback?adformat=1")
            )
        )
    }

    // --- Proxy parsing (H2) ---

    @Test
    fun proxy_parseIpv6AndAuth() {
        val v6 = ProfileProxyManager.parseProxyUrl("socks5://[::1]:9050")
        assertNotNull(v6)
        assertEquals("::1", v6!!.host)
        assertEquals(9050, v6.port)
        assertEquals("socks5://[::1]:9050", v6.toWebKitRule())

        val auth = ProfileProxyManager.parseProxyUrl("http://user:p%40ss@proxy.example.com:8080")
        assertNotNull(auth)
        assertEquals("user", auth!!.username)
        assertEquals("p@ss", auth.password)
        assertTrue(auth.hasAuth)
        // Credentials are re-encoded into the rule, never dropped, and never
        // printed by toString().
        assertEquals("http://user:p%40ss@proxy.example.com:8080", auth.toWebKitRule())
        assertFalse(auth.toString().contains("p@ss"))

        assertNull(ProfileProxyManager.parseProxyUrl("socks5://::1:9050")) // unbracketed IPv6
        assertNull(ProfileProxyManager.parseProxyUrl("http://host:8080/path"))
        assertNull(ProfileProxyManager.parseProxyUrl("http://host:99999"))
        assertNull(ProfileProxyManager.parseProxyUrl("http://ho st:8080"))
        assertFalse(ProfileProxyManager.isValidOrBlank("http://host:notaport"))
    }

    // --- UA identity (H3) ---

    @Test
    fun identity_presetsAreConsistent() {
        val windows = UserAgentIdentity.derive(FingerprintPreset.WINDOWS_DESKTOP, "")
        assertEquals("Windows", windows.uaPlatform)
        assertFalse(windows.mobile)
        assertEquals(0, windows.maxTouchPoints)
        assertEquals("131", windows.chromeMajor)
        assertEquals(8, windows.deviceMemory)

        val pixel = UserAgentIdentity.derive(FingerprintPreset.ANONYMOUS_STEALTH, "")
        assertEquals("Android", pixel.uaPlatform)
        assertTrue(pixel.mobile)
        assertEquals(5, pixel.maxTouchPoints)
        assertEquals("Pixel 9 Pro", pixel.model)
        assertEquals("15.0.0", pixel.platformVersion)
        assertEquals(8, pixel.deviceMemory) // capped, preset must not claim 16
    }

    @Test
    fun identity_customUaDerivesFromStringNotPreset() {
        // Desktop custom UA under a mobile preset must not claim mobile/Android.
        val desktop = UserAgentIdentity.derive(
            FingerprintPreset.ANONYMOUS_STEALTH,
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.6478.127 Safari/537.36"
        )
        assertEquals("Windows", desktop.uaPlatform)
        assertEquals("Win32", desktop.platform)
        assertFalse(desktop.mobile)
        assertEquals(0, desktop.maxTouchPoints)
        assertEquals("126", desktop.chromeMajor)
        assertEquals("126.0.6478.127", desktop.chromeFullVersion)

        val android = UserAgentIdentity.derive(
            FingerprintPreset.WINDOWS_DESKTOP,
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        )
        assertEquals("Android", android.uaPlatform)
        assertTrue(android.mobile)
        assertEquals("Pixel 7", android.model)
        assertEquals("13.0.0", android.platformVersion)
    }

    @Test
    fun sanitizeUserAgent_stripsNewlines() {
        assertEquals(
            "Mozilla/5.0 X-Injected: 1",
            sanitizeUserAgent("Mozilla/5.0\r\nX-Injected: 1")
        )
    }

    // --- Fingerprint script (H3/M1/M5) ---

    @Test
    fun fingerprintScript_doesNotExposeSeed_andCapsMemory() {
        val seed = 0x1122334455667788L
        val script = FingerprintScriptGenerator.generateInjectionScript(
            preset = FingerprintPreset.WINDOWS_DESKTOP,
            fingerprintSeed = seed,
            enableWebRtcProtection = true,
            spoofNavigatorIdentity = true
        )
        assertFalse(script.contains(java.lang.Long.toHexString(seed)))
        assertTrue(script.contains("const targetMemory = 8;"))
        assertTrue(script.contains("maxTouchPoints"))
        assertTrue(script.contains("fullVersionList"))
        assertTrue(script.contains("uaFullVersion"))
        // WebRTC: turns kept, mixed entries filtered, relay forced.
        assertTrue(script.contains("turns:"))
        assertTrue(script.contains("iceTransportPolicy = 'relay'"))
        // Canvas/audio noise operates on copies.
        assertTrue(script.contains("noisedCopy"))
        assertTrue(script.contains("new Float32Array(buf)"))
        assertFalse(script.contains("__sky_noised"))
    }

    // --- Offline paths (low) ---

    @Test
    fun offlinePaths_canonicalCheck() {
        val filesDir = File("/data/data/com.sky.browser/files")
        assertTrue(
            OfflinePaths.isAllowedOfflineUrl(
                "file:///data/data/com.sky.browser/files/offline_pages/profile_a/page.mht",
                filesDir, "profile_a"
            )
        )
        assertTrue(
            OfflinePaths.isAllowedOfflineUrl(
                "file:///data/data/com.sky.browser/files/offline_pages/legacy.mhtml",
                filesDir, "profile_a"
            )
        )
        // Traversal into another profile, raw and percent-encoded.
        assertFalse(
            OfflinePaths.isAllowedOfflineUrl(
                "file:///data/data/com.sky.browser/files/offline_pages/profile_a/../profile_b/page.mht",
                filesDir, "profile_a"
            )
        )
        assertFalse(
            OfflinePaths.isAllowedOfflineUrl(
                "file:///data/data/com.sky.browser/files/offline_pages/profile_a/%2e%2e/profile_b/page.mht",
                filesDir, "profile_a"
            )
        )
        assertFalse(
            OfflinePaths.isAllowedOfflineUrl(
                "file:///data/data/com.sky.browser/files/offline_pages/profile_b/page.mht",
                filesDir, "profile_a"
            )
        )
        assertFalse(
            OfflinePaths.isAllowedOfflineUrl(
                "file:///etc/passwd", filesDir, "profile_a"
            )
        )
    }

    // --- Media ownership (H6/H8) ---

    @Test
    fun media_metadataCannotStealAndPausedFromNonOwnerIgnored() {
        val owner = "tab_owner"
        val other = "tab_other"
        MediaSessionManager.updatePlaybackState(context, owner, BrowserPlaybackState.PLAYING)
        MediaSessionManager.updateMetadata(context, owner, "Owner Track", "Artist", "YouTube", "")

        // Paused preload in another tab: metadata must not steal.
        MediaSessionManager.updateMetadata(context, other, "Other Track", "Artist", "YouTube", "")
        assertEquals("Owner Track", MediaSessionManager.currentMetadata.value?.title)
        assertEquals(owner, MediaSessionManager.activeMediaTabId.value)

        // PAUSED from the non-owner must not pause the owner.
        MediaSessionManager.updatePlaybackState(context, other, BrowserPlaybackState.PAUSED)
        assertEquals(BrowserPlaybackState.PLAYING, MediaSessionManager.playbackState.value)

        // Actually playing in the other tab claims the session.
        MediaSessionManager.updatePlaybackState(context, other, BrowserPlaybackState.PLAYING)
        MediaSessionManager.updateMetadata(context, other, "Other Track", "Artist", "YouTube", "")
        assertEquals("Other Track", MediaSessionManager.currentMetadata.value?.title)
        assertEquals(other, MediaSessionManager.activeMediaTabId.value)
    }

    @Test
    fun media_privateFlagCarriedInMetadata() {
        val tabId = "tab_private"
        MediaSessionManager.updatePlaybackState(
            context, tabId, BrowserPlaybackState.PLAYING, isPrivate = true
        )
        MediaSessionManager.updateMetadata(
            context, tabId, "Secret Track", "Artist", "YouTube", "",
            isPrivate = true
        )
        assertTrue(MediaSessionManager.currentMetadata.value?.isPrivate == true)
    }
}

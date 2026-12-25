package com.sky.browser

import com.com.sky.browser.browser.FingerprintPreset
import com.com.sky.browser.ui.components.DocumentStartConfig
import com.com.sky.browser.ui.components.documentStartChangeRequiresReload
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Toggle-apply policy: settings baked into the document-start generation
 * must reload the loaded page (after installing the new generation) instead
 * of silently waiting for a manual refresh, while changes that apply
 * faithfully via evaluateJavascript must not reload.
 */
class DocumentStartToggleUnitTest {

    private fun config(
        profileId: String = "default_personal",
        isPrivate: Boolean = false,
        adBlockEnabled: Boolean = true,
        backgroundPlayEnabled: Boolean = true,
        sendPrivacySignals: Boolean = true,
        hideCookieBanners: Boolean = true,
        preset: FingerprintPreset = FingerprintPreset.DEFAULT,
        customUserAgent: String = "",
        fingerprintSeed: Long = 42L,
        webRtcProtectionEnabled: Boolean = true,
        userScriptHash: Int? = null,
        isDesktopMode: Boolean = false,
        whitelistedDomains: Set<String> = emptySet(),
        blockThirdPartyCookies: Boolean = true
    ) = DocumentStartConfig(
        profileId = profileId,
        isPrivate = isPrivate,
        adBlockEnabled = adBlockEnabled,
        backgroundPlayEnabled = backgroundPlayEnabled,
        sendPrivacySignals = sendPrivacySignals,
        hideCookieBanners = hideCookieBanners,
        preset = preset,
        customUserAgent = customUserAgent,
        fingerprintSeed = fingerprintSeed,
        webRtcProtectionEnabled = webRtcProtectionEnabled,
        userScriptHash = userScriptHash,
        isDesktopMode = isDesktopMode,
        whitelistedDomains = whitelistedDomains,
        blockThirdPartyCookies = blockThirdPartyCookies
    )

    private val page = "https://example.com/article"

    @Test
    fun baselineAndNoChange_neverReload() {
        assertFalse(documentStartChangeRequiresReload(null, config(), page))
        assertFalse(documentStartChangeRequiresReload(config(), config(), page))
        assertFalse(
            documentStartChangeRequiresReload(
                config(), config(adBlockEnabled = false), "about:blank"
            )
        )
    }

    @Test
    fun documentStartToggles_reloadBothDirections() {
        assertTrue(
            documentStartChangeRequiresReload(
                config(), config(adBlockEnabled = false), page
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                config(adBlockEnabled = false), config(), page
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                config(), config(sendPrivacySignals = false), page
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                config(sendPrivacySignals = false), config(), page
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                config(), config(blockThirdPartyCookies = false), page
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                config(), config(preset = FingerprintPreset.WINDOWS_DESKTOP), page
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                config(), config(customUserAgent = "Custom/1.0"), page
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                config(), config(fingerprintSeed = 43L), page
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                config(), config(webRtcProtectionEnabled = false), page
            )
        )
    }

    @Test
    fun userscriptChange_reloadsHttpAndFileButNotData() {
        assertTrue(
            documentStartChangeRequiresReload(
                config(), config(userScriptHash = 7), page
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                config(userScriptHash = 7), config(), "file:///data/page.html"
            )
        )
        assertFalse(
            documentStartChangeRequiresReload(
                config(), config(userScriptHash = 7), "data:text/html,hi"
            )
        )
    }

    @Test
    fun backgroundPlayAndCookieBanner_reloadOnlyWhenDisabling() {
        val media = "https://www.youtube.com/watch?v=x"
        assertTrue(
            documentStartChangeRequiresReload(
                config(), config(backgroundPlayEnabled = false), media
            )
        )
        assertFalse(
            documentStartChangeRequiresReload(
                config(backgroundPlayEnabled = false), config(), media
            )
        )
        // Shim is only installed on media origins.
        assertFalse(
            documentStartChangeRequiresReload(
                config(), config(backgroundPlayEnabled = false), page
            )
        )
        assertTrue(
            documentStartChangeRequiresReload(
                config(), config(hideCookieBanners = false), page
            )
        )
        assertFalse(
            documentStartChangeRequiresReload(
                config(hideCookieBanners = false), config(), page
            )
        )
    }

    @Test
    fun siteException_reloadsOnlyAffectedSite() {
        assertTrue(
            documentStartChangeRequiresReload(
                config(),
                config(whitelistedDomains = setOf("example.com")),
                page
            )
        )
        assertFalse(
            documentStartChangeRequiresReload(
                config(),
                config(whitelistedDomains = setOf("other.example")),
                page
            )
        )
        // Exception stored while the blocker is off changes nothing yet.
        assertFalse(
            documentStartChangeRequiresReload(
                config(adBlockEnabled = false),
                config(
                    adBlockEnabled = false,
                    whitelistedDomains = setOf("example.com")
                ),
                page
            )
        )
    }

    @Test
    fun desktopProfileAndPrivateChanges_doNotReloadHere() {
        // Desktop toggle installs + reloads in its own action handler.
        assertFalse(
            documentStartChangeRequiresReload(
                config(), config(isDesktopMode = true), page
            )
        )
        assertFalse(
            documentStartChangeRequiresReload(
                config(isDesktopMode = true), config(), page
            )
        )
        // Profile switch swaps tab/WebView identity, not this page's config.
        assertFalse(
            documentStartChangeRequiresReload(
                config(),
                config(profileId = "work", adBlockEnabled = false),
                page
            )
        )
        // Private seed rotation belongs to a fresh private session.
        assertFalse(
            documentStartChangeRequiresReload(
                config(isPrivate = true),
                config(isPrivate = true, fingerprintSeed = 99L),
                page
            )
        )
    }
}

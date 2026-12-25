package com.sky.browser

import com.com.sky.browser.browser.OmniboxBangs
import com.com.sky.browser.browser.SearchEngine
import com.com.sky.browser.browser.SearchSuggestionService
import com.com.sky.browser.browser.UrlUtils
import com.com.sky.browser.data.BookmarkExportHelper
import com.com.sky.browser.data.model.Bookmark
import com.com.sky.browser.privacy.UrlSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuditBatch2UnitTest {

    // ---- Omnibox parsing ----

    @Test
    fun omnibox_localhostVariants() {
        assertEquals("http://localhost", UrlUtils.parseInputToUrl("localhost"))
        assertEquals("http://localhost:8080/path", UrlUtils.parseInputToUrl("localhost:8080/path"))
        assertEquals("http://localhost", UrlUtils.parseInputToUrl("localhost."))
        // localhostfoo.com is a public domain, not localhost.
        assertEquals("https://localhostfoo.com", UrlUtils.parseInputToUrl("localhostfoo.com"))
        assertEquals("https://localhost.example.com", UrlUtils.parseInputToUrl("localhost.example.com"))
    }

    @Test
    fun omnibox_ipv6AndIpv4() {
        assertEquals("http://[::1]:8080/x", UrlUtils.parseInputToUrl("[::1]:8080/x"))
        assertEquals("http://[::1]", UrlUtils.parseInputToUrl("::1"))
        assertEquals("https://[2001:db8::1]/a", UrlUtils.parseInputToUrl("[2001:db8::1]/a"))
        assertEquals("https://192.168.1.1:8443", UrlUtils.parseInputToUrl("192.168.1.1:8443"))
        assertEquals("http://127.0.0.1:3000", UrlUtils.parseInputToUrl("127.0.0.1:3000"))
        // Invalid IPv4 is a search, not a host.
        assertTrue(UrlUtils.parseInputToUrl("999.1.1.1").contains("search?q="))
        assertTrue(UrlUtils.parseInputToUrl("[::1").contains("search?q="))
    }

    @Test
    fun omnibox_idnTrailingDotSingleLabel() {
        assertEquals("https://xn--mnchen-3ya.de", UrlUtils.parseInputToUrl("münchen.de"))
        assertEquals("https://example.com/path", UrlUtils.parseInputToUrl("example.com./path"))
        assertEquals("https://example.com:8080", UrlUtils.parseInputToUrl("example.com.:8080"))
        // Bare single word stays a search; with port/path/dot it is a host.
        assertTrue(UrlUtils.parseInputToUrl("router").contains("search?q="))
        assertEquals("http://router:8080/admin", UrlUtils.parseInputToUrl("router:8080/admin"))
        assertEquals("http://nas/files", UrlUtils.parseInputToUrl("nas/files"))
        assertEquals("http://intranet", UrlUtils.parseInputToUrl("intranet."))
        // Email-like text is a search.
        assertTrue(UrlUtils.parseInputToUrl("user@example.com").contains("search?q="))
        // Phrase with spaces is a search even if it contains a domain.
        assertTrue(UrlUtils.parseInputToUrl("example.com reviews").contains("search?q="))
    }

    @Test
    fun omnibox_bangTabSeparatorAndMapsEncoding() {
        val gh = OmniboxBangs.resolve("!gh\tkotlin coroutines")
        assertEquals("https://github.com/search?q=kotlin+coroutines", gh?.resolvedUrl)
        val maps = OmniboxBangs.resolve("!maps coffee shop/near me?")
        assertEquals(
            "https://www.google.com/maps/search/coffee%20shop%2Fnear%20me%3F",
            maps?.resolvedUrl
        )
    }

    @Test
    fun bookmarkUrlValidation_rejectsPlainText() {
        assertNull(UrlUtils.validateBookmarkUrl("hello world"))
        assertNull(UrlUtils.validateBookmarkUrl("hello"))
        assertNull(UrlUtils.validateBookmarkUrl("javascript:alert(1)"))
        assertEquals("https://example.com/a", UrlUtils.validateBookmarkUrl("example.com/a"))
        assertEquals("http://localhost:8080", UrlUtils.validateBookmarkUrl("localhost:8080"))
    }

    // ---- UrlSanitizer ----

    @Test
    fun sanitizer_signedUrlStripsTrackingKeepsSignature() {
        val signed = "https://bucket.s3.amazonaws.com/report.pdf" +
            "?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=deadbeef&utm_source=email&fbclid=x"
        assertEquals(
            "https://bucket.s3.amazonaws.com/report.pdf" +
                "?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=deadbeef",
            UrlSanitizer.sanitize(signed, enabled = true)
        )
    }

    @Test
    fun sanitizer_fragmentParams() {
        assertEquals(
            "https://example.com/app#/route?id=1",
            UrlSanitizer.sanitize("https://example.com/app#/route?utm_source=x&id=1", true)
        )
        assertEquals(
            "https://example.com/page",
            UrlSanitizer.sanitize("https://example.com/page#utm_source=x&fbclid=y", true)
        )
        assertEquals(
            "https://example.com/page#section-2",
            UrlSanitizer.sanitize("https://example.com/page#section-2", true)
        )
        assertEquals(
            "https://example.com/page?id=3#comments",
            UrlSanitizer.sanitize("https://example.com/page?id=3&utm_medium=m#comments", true)
        )
    }

    // ---- Remote suggestion gating ----

    @Test
    fun suggestionGate_blocksUrlBangTokenPrivate() {
        assertFalse(SearchSuggestionService.shouldSendRemoteSuggestions("example.com/path", false))
        assertFalse(SearchSuggestionService.shouldSendRemoteSuggestions("https://example.com/?a=b", false))
        assertFalse(SearchSuggestionService.shouldSendRemoteSuggestions("localhost:8080/admin", false))
        assertFalse(SearchSuggestionService.shouldSendRemoteSuggestions("!gh kotlin", false))
        assertFalse(SearchSuggestionService.shouldSendRemoteSuggestions("user@example.com", false))
        assertFalse(
            SearchSuggestionService.shouldSendRemoteSuggestions(
                "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signaturepart", false
            )
        )
        assertFalse(
            SearchSuggestionService.shouldSendRemoteSuggestions(
                "api_key=sk_live_1234567890abcdef", false
            )
        )
        assertFalse(
            SearchSuggestionService.shouldSendRemoteSuggestions(
                "550e8400-e29b-41d4-a716-446655440000", false
            )
        )
        assertFalse(SearchSuggestionService.shouldSendRemoteSuggestions("kotlin coroutines", true))
    }

    @Test
    fun suggestionGate_allowsPlainPhrases() {
        assertTrue(SearchSuggestionService.shouldSendRemoteSuggestions("kotlin coroutines", false))
        assertTrue(SearchSuggestionService.shouldSendRemoteSuggestions("how to cook rice", false))
        assertTrue(SearchSuggestionService.shouldSendRemoteSuggestions("weather tomorrow", false))
        assertEquals(
            SearchEngine.GOOGLE.searchUrl + "kotlin",
            UrlUtils.parseInputToUrl("kotlin")
        )
    }

    // ---- Bookmark dedupe ----

    @Test
    fun bookmarkDedupe_normalizesHostPortAndTrailingSlash() {
        assertEquals(
            BookmarkExportHelper.normalizeUrlForDedupe("https://Example.COM:443/a/"),
            BookmarkExportHelper.normalizeUrlForDedupe("https://example.com/a")
        )
        assertEquals(
            BookmarkExportHelper.normalizeUrlForDedupe("https://example.com./"),
            BookmarkExportHelper.normalizeUrlForDedupe("https://example.com")
        )
        // Path case and query stay significant.
        assertFalse(
            BookmarkExportHelper.normalizeUrlForDedupe("https://example.com/A") ==
                BookmarkExportHelper.normalizeUrlForDedupe("https://example.com/a")
        )
    }

    @Test
    fun bookmarkDedupe_filterNewAgainstExistingAndBatch() {
        val existing = listOf("https://example.com/a")
        val parsed = listOf(
            Bookmark(profileId = "p1", title = "dup existing", url = "https://EXAMPLE.com/a/"),
            Bookmark(profileId = "p1", title = "new", url = "https://example.com/b"),
            Bookmark(profileId = "p1", title = "dup batch", url = "https://example.com/b/"),
            Bookmark(profileId = "p1", title = "new2", url = "https://other.example.com/")
        )
        val fresh = BookmarkExportHelper.filterNewBookmarks(existing, parsed)
        assertEquals(listOf("new", "new2"), fresh.map { it.title })
    }
}

package com.sky.browser

import com.com.sky.browser.browser.HttpsMode
import com.com.sky.browser.browser.UrlUtils
import com.com.sky.browser.ui.components.QrCodeGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuditBatch3UnitTest {

    @Test
    fun httpsOnly_allowsLocalhostAndLan() {
        assertEquals(
            "http://localhost:8080/dev",
            UrlUtils.applyHttpsMode("http://localhost:8080/dev", HttpsMode.HTTPS_ONLY)
        )
        assertEquals(
            "http://192.168.1.10/admin",
            UrlUtils.applyHttpsMode("http://192.168.1.10/admin", HttpsMode.HTTPS_ONLY)
        )
        assertEquals(
            "http://10.0.0.5/",
            UrlUtils.applyHttpsMode("http://10.0.0.5/", HttpsMode.PREFER_HTTPS)
        )
        assertEquals(
            "http://172.16.0.9/",
            UrlUtils.applyHttpsMode("http://172.16.0.9/", HttpsMode.HTTPS_ONLY)
        )
        assertEquals(
            "http://printer.local/",
            UrlUtils.applyHttpsMode("http://printer.local/", HttpsMode.HTTPS_ONLY)
        )
    }

    @Test
    fun httpsOnly_stillBlocksPublicHttp() {
        assertNull(UrlUtils.applyHttpsMode("http://example.com/", HttpsMode.HTTPS_ONLY))
        assertNull(UrlUtils.applyHttpsMode("http://172.32.0.9/", HttpsMode.HTTPS_ONLY))
        assertEquals(
            "https://example.com/",
            UrlUtils.applyHttpsMode("http://example.com/", HttpsMode.PREFER_HTTPS)
        )
    }

    @Test
    fun isLocalOrLanHost_boundaries() {
        assertTrue(UrlUtils.isLocalOrLanHost("127.0.0.1"))
        assertTrue(UrlUtils.isLocalOrLanHost("172.31.255.255"))
        assertFalse(UrlUtils.isLocalOrLanHost("172.32.0.1"))
        assertFalse(UrlUtils.isLocalOrLanHost("8.8.8.8"))
        assertFalse(UrlUtils.isLocalOrLanHost("example.com"))
        assertFalse(UrlUtils.isLocalOrLanHost(null))
        assertFalse(UrlUtils.isLocalOrLanHost(""))
    }

    @Test
    fun qr_nonAsciiEncodesWithEciAndDiffersFromAscii() {
        val ascii = QrCodeGenerator.encodeMatrix("https://example.com/cafe")
        val unicode = QrCodeGenerator.encodeMatrix("https://example.com/café")
        assertNotNull(ascii)
        assertNotNull(unicode)
        // ECI segment changes the bitstream, so matrices must differ.
        val same = ascii!!.size == unicode!!.size &&
            ascii.indices.all { r -> ascii[r].contentEquals(unicode[r]) }
        assertFalse(same)
    }

    @Test
    fun qr_asciiStillEncodes() {
        assertNotNull(QrCodeGenerator.encodeMatrix("https://example.com/"))
        assertNull(QrCodeGenerator.encodeMatrix(""))
    }
}

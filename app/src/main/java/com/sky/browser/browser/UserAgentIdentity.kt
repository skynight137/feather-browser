package com.com.sky.browser.browser

/**
 * One consistent browser identity derived from a fingerprint preset and/or a
 * custom user-agent string.
 *
 * Every surface that can contradict the UA reads from here: the WebView
 * user-agent string, `navigator.userAgent/appVersion/platform/vendor/
 * maxTouchPoints/deviceMemory`, JS `navigator.userAgentData` (brands +
 * high-entropy values), and the native client-hints metadata
 * (`Sec-CH-UA-*` request headers). Deriving them separately is how a desktop
 * UA ended up with `Sec-CH-UA-Mobile: ?1` / platform "Android".
 *
 * Pure JVM logic so it can be unit-tested without Android.
 */
data class UserAgentIdentity(
    /** Effective UA string; blank means "keep the WebView default". */
    val userAgent: String,
    /** navigator.platform */
    val platform: String,
    /** Client-hints platform ("Windows", "macOS", "Android", "Linux", "iOS", "Chrome OS"). */
    val uaPlatform: String,
    val mobile: Boolean,
    val vendor: String,
    val hardwareConcurrency: Int,
    /** navigator.deviceMemory — the spec caps reporting at 8. */
    val deviceMemory: Int,
    val maxTouchPoints: Int,
    /** High-entropy client hints. Empty string / 0 when not applicable. */
    val architecture: String,
    val bitness: Int,
    val model: String,
    val platformVersion: String,
    /** Chrome major version from the UA, when one can be determined. */
    val chromeMajor: String?,
    /** Full Chrome version from the UA (e.g. 131.0.6778.86). */
    val chromeFullVersion: String?
) {
    /** navigator.appVersion: the UA without the leading "Mozilla/". */
    val appVersion: String
        get() = userAgent.removePrefix("Mozilla/")

    companion object {
        /**
         * Builds the identity for [preset], overridden by [customUserAgent]
         * when non-blank. [defaultUserAgent] (the WebView's own UA) supplies
         * the Chrome version for the DEFAULT preset, whose UA is not spoofed.
         */
        fun derive(
            preset: FingerprintPreset,
            customUserAgent: String?,
            defaultUserAgent: String? = null
        ): UserAgentIdentity {
            val custom = sanitizeUserAgent(customUserAgent)
            if (custom.isNotBlank()) {
                return fromUserAgentString(custom, preset)
            }
            val ua = preset.userAgent.ifBlank { sanitizeUserAgent(defaultUserAgent) }
            val (major, full) = chromeVersionOf(ua)
            val base = presetIdentity(preset)
            return base.copy(
                userAgent = preset.userAgent,
                chromeMajor = major,
                chromeFullVersion = full
            )
        }

        /** Identity matching an explicit UA string (custom UA / desktop mode). */
        fun fromUserAgentString(
            userAgent: String,
            fallbackPreset: FingerprintPreset = FingerprintPreset.DEFAULT
        ): UserAgentIdentity {
            val ua = sanitizeUserAgent(userAgent)
            val lower = ua.lowercase()
            val (major, full) = chromeVersionOf(ua)

            val isIPhone = "iphone" in lower || "ipod" in lower
            val isIPad = "ipad" in lower
            val isAndroid = "android" in lower
            val isWindows = "windows nt" in lower || "win64" in lower || "win32" in lower
            val isMac = "macintosh" in lower || "mac os x" in lower
            val isCrOs = "cros" in lower
            val isLinux = "linux" in lower || "x11" in lower
            // Tablets (iPad, Android without "Mobile") report mobile=false
            // in client hints but still have touch.
            val mobile = isIPhone || "mobile" in lower
            val touch = if (mobile || isIPad || (isAndroid && !isWindows)) 5 else 0
            val isAppleSafari = (isIPhone || isIPad || isMac) &&
                "chrome/" !in lower && "crios/" !in lower && "chromium/" !in lower

            val platform: String
            val uaPlatform: String
            var architecture = ""
            var bitness = 0
            var model = ""
            var platformVersion = ""

            when {
                isIPhone -> {
                    platform = "iPhone"
                    uaPlatform = "iOS"
                    model = "iPhone"
                    platformVersion = osVersionAfter(ua, "OS ") ?: ""
                }
                isIPad -> {
                    platform = "iPad"
                    uaPlatform = "iOS"
                    model = "iPad"
                    platformVersion = osVersionAfter(ua, "OS ") ?: ""
                }
                isAndroid -> {
                    platform = "Linux armv8l"
                    uaPlatform = "Android"
                    model = androidModelOf(ua)
                    platformVersion = androidVersionOf(ua)?.let { "$it.0.0" } ?: ""
                }
                isWindows -> {
                    platform = "Win32"
                    uaPlatform = "Windows"
                    architecture = if ("arm64" in lower) "arm" else "x86"
                    bitness = 64
                    // NT 10.0 covers both Windows 10 and 11; client hints
                    // distinguish them by platformVersion (>= 13 is Win11).
                    // A custom UA cannot tell us which, so claim Windows 10.
                    platformVersion = "10.0.0"
                }
                isCrOs -> {
                    platform = "Linux x86_64"
                    uaPlatform = "Chrome OS"
                    architecture = if ("aarch64" in lower || "arm" in lower) "arm" else "x86"
                    bitness = 64
                }
                isMac -> {
                    platform = "MacIntel"
                    uaPlatform = "macOS"
                    architecture = if ("arm" in lower) "arm" else "x86"
                    bitness = 64
                    platformVersion = osVersionAfter(ua, "Mac OS X ") ?: ""
                }
                isLinux -> {
                    val arm = "aarch64" in lower || "arm64" in lower
                    platform = if (arm) "Linux aarch64" else "Linux x86_64"
                    uaPlatform = "Linux"
                    architecture = if (arm) "arm" else "x86"
                    bitness = 64
                }
                else -> {
                    // Unknown UA shape: keep the preset's platform claims
                    // rather than inventing a contradiction.
                    val base = presetIdentity(fallbackPreset)
                    return base.copy(
                        userAgent = ua,
                        mobile = mobile,
                        maxTouchPoints = touch,
                        chromeMajor = major,
                        chromeFullVersion = full
                    )
                }
            }

            return UserAgentIdentity(
                userAgent = ua,
                platform = platform,
                uaPlatform = uaPlatform,
                mobile = mobile,
                vendor = if (isAppleSafari) "Apple Computer, Inc." else "Google Inc.",
                hardwareConcurrency = fallbackPreset.hardwareConcurrency,
                deviceMemory = minOf(fallbackPreset.deviceMemory, 8),
                maxTouchPoints = touch,
                architecture = architecture,
                bitness = bitness,
                model = model,
                platformVersion = platformVersion,
                chromeMajor = major,
                chromeFullVersion = full
            )
        }

        private fun presetIdentity(preset: FingerprintPreset): UserAgentIdentity {
            val common = { platform: String, uaPlatform: String, arch: String, bitness: Int,
                           model: String, platformVersion: String ->
                UserAgentIdentity(
                    userAgent = preset.userAgent,
                    platform = platform,
                    uaPlatform = uaPlatform,
                    mobile = preset.isMobile,
                    vendor = preset.vendor,
                    hardwareConcurrency = preset.hardwareConcurrency,
                    deviceMemory = minOf(preset.deviceMemory, 8),
                    maxTouchPoints = if (preset.isMobile) 5 else 0,
                    architecture = arch,
                    bitness = bitness,
                    model = model,
                    platformVersion = platformVersion,
                    chromeMajor = null,
                    chromeFullVersion = null
                )
            }
            return when (preset) {
                FingerprintPreset.DEFAULT ->
                    common("Linux armv8l", "Android", "", 0, "", "")
                FingerprintPreset.WINDOWS_DESKTOP ->
                    // Windows 11 reports platformVersion 15.0.0 in client hints.
                    common("Win32", "Windows", "x86", 64, "", "15.0.0")
                FingerprintPreset.MAC_DESKTOP ->
                    common("MacIntel", "macOS", "arm", 64, "", "15.0.0")
                FingerprintPreset.IPHONE_SAFARI ->
                    common("Linux armv8l", "Android", "", 0, "SM-S928B", "14.0.0")
                FingerprintPreset.LINUX_WORKSTATION ->
                    common("Linux x86_64", "Linux", "x86", 64, "", "")
                FingerprintPreset.ANONYMOUS_STEALTH ->
                    common("Linux armv8l", "Android", "", 0, "Pixel 9 Pro", "15.0.0")
            }
        }

        private fun chromeVersionOf(ua: String): Pair<String?, String?> {
            val match = Regex("""(?:Chrome|Chromium|CriOS)/(\d+(?:\.\d+){0,3})""").find(ua)
                ?: return null to null
            val full = match.groupValues[1]
            val major = full.substringBefore('.')
            val paddedFull = if (full.count { it == '.' } >= 3) full else "$major.0.0.0"
            return major to paddedFull
        }

        /** "Android 14;" -> "14"; "Android 13.1;" -> "13" (CH uses major.0.0). */
        private fun androidVersionOf(ua: String): String? =
            Regex("""Android (\d+)""").find(ua)?.groupValues?.get(1)

        /** Model token: last "; "-separated field inside the UA parentheses. */
        private fun androidModelOf(ua: String): String {
            val inside = ua.substringAfter('(', "").substringBefore(')', "")
            if (inside.isBlank()) return ""
            val parts = inside.split(';').map { it.trim() }
            // e.g. "Linux; Android 14; SM-S928B" or "...; Pixel 9 Pro Build/AP1A"
            val candidate = parts.lastOrNull { part ->
                part.isNotBlank() &&
                    !part.startsWith("Linux", ignoreCase = true) &&
                    !part.startsWith("Android", ignoreCase = true) &&
                    !part.equals("wv", ignoreCase = true)
            } ?: return ""
            return candidate.substringBefore(" Build/").trim()
        }

        /** "OS 17_2 like" / "Mac OS X 10_15_7)" -> "17.2.0" / "10.15.7". */
        private fun osVersionAfter(ua: String, marker: String): String? {
            val match = Regex(Regex.escape(marker) + """(\d+(?:[_.]\d+)*)""").find(ua)
                ?: return null
            val parts = match.groupValues[1].split('_', '.').toMutableList()
            while (parts.size < 3) parts.add("0")
            return parts.take(3).joinToString(".")
        }
    }
}

/**
 * Strips CR/LF and other control characters from a user-agent string.
 * A newline in a UA is a header-injection primitive wherever the string is
 * later placed into an HTTP header (downloads, external intents).
 */
fun sanitizeUserAgent(raw: String?): String =
    raw.orEmpty().map { if (it.isISOControl()) ' ' else it }.joinToString("").replace(Regex("\\s+"), " ").trim()

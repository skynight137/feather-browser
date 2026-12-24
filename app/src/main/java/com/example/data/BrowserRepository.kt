package com.example.data

import android.app.DownloadManager
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import com.example.data.model.*
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class BrowserRepository(
    private val database: AppDatabase,
    private val context: Context? = null
) {
    private val preferences = context?.let(::BrowserPreferences)
    private val secureRandom = SecureRandom()

    fun generateFingerprintSeed(): Long {
        var seed = secureRandom.nextLong()
        while (seed == 0L) {
            seed = secureRandom.nextLong()
        }
        return seed
    }

    private fun removeOwnedDownloadFile(item: DownloadItem) {
        val uri = item.fileUri?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return
        if (uri.scheme == "file") {
            val path = uri.path
            if (!path.isNullOrBlank()) {
                runCatching { java.io.File(path).delete() }
            }
            return
        }
        if (uri.scheme != "content") return
        val downloadId = runCatching { ContentUris.parseId(uri) }.getOrNull() ?: return
        val manager = context?.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return
        runCatching { manager.remove(downloadId) }
    }

    val profiles: Flow<List<BrowserProfile>> = database.profileDao().getAllProfiles()

    fun getTabsForProfile(profileId: String): Flow<List<BrowserTab>> =
        database.tabDao().getTabsForProfile(profileId)

    val privateTabs: Flow<List<BrowserTab>> = database.tabDao().getPrivateTabs()

    fun getBookmarks(profileId: String): Flow<List<Bookmark>> =
        database.bookmarkDao().getBookmarksForProfile(profileId)

    fun searchBookmarks(profileId: String, query: String): Flow<List<Bookmark>> =
        database.bookmarkDao().searchBookmarks(profileId, query)

    fun getHistory(profileId: String): Flow<List<HistoryItem>> =
        database.historyDao().getHistoryForProfile(profileId)

    fun searchHistory(profileId: String, query: String): Flow<List<HistoryItem>> =
        database.historyDao().searchHistory(profileId, query)

    fun getDownloads(profileId: String): Flow<List<DownloadItem>> =
        database.downloadDao().getDownloadsForProfile(profileId)

    fun getTopVisitedSites(profileId: String): Flow<List<TopSiteDto>> =
        database.historyDao().getTopVisitedHistory(profileId)

    fun getCustomShortcuts(profileId: String): Flow<List<CustomShortcut>> =
        database.shortcutDao().getShortcutsForProfile(profileId)

    val exceptions: Flow<List<SiteException>> = database.privacyDao().getAllExceptions()

    suspend fun saveCustomShortcut(profileId: String, title: String, url: String, id: String? = null) = withContext(Dispatchers.IO) {
        // UUID ids: timestamp ids collided across profiles, and REPLACE on a
        // colliding id silently moved the other profile's shortcut here.
        val existing = id?.let { database.shortcutDao().getShortcutById(it) }
        val shortcutId = if (id != null && (existing == null || existing.profileId == profileId)) {
            id
        } else {
            "sc_" + java.util.UUID.randomUUID().toString()
        }
        database.shortcutDao().insertShortcut(
            CustomShortcut(
                id = shortcutId,
                profileId = profileId,
                title = title.ifBlank { url },
                url = url
            )
        )
    }

    suspend fun deleteCustomShortcut(id: String) = withContext(Dispatchers.IO) {
        database.shortcutDao().deleteShortcutById(id)
    }

    fun getDismissedShortcuts(profileId: String): Flow<List<String>> =
        database.dismissedShortcutDao().getDismissedUrlsForProfile(profileId)

    suspend fun dismissShortcut(profileId: String, url: String) = withContext(Dispatchers.IO) {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        val id = "dismissed_${profileId}_$digest"
        database.dismissedShortcutDao().insertDismissedShortcut(
            DismissedShortcut(id = id, profileId = profileId, url = url)
        )
    }

    suspend fun initializeDefaultShortcutsIfNeeded(profileId: String) = withContext(Dispatchers.IO) {
        // This runs during every app start. Only seed an actually empty profile;
        // replacing the rows on each launch used to undo shortcut edits. Keep a
        // marker as well so intentionally deleting every shortcut remains a
        // user choice instead of triggering the defaults again next launch.
        if (preferences?.wereDefaultShortcutsSeeded(profileId) == true) {
            return@withContext
        }
        if (database.shortcutDao().getShortcutsForProfile(profileId).first().isNotEmpty()) {
            preferences?.markDefaultShortcutsSeeded(profileId)
            return@withContext
        }
        // Profile-scoped ids: seeding a second profile must not REPLACE-move
        // the first profile's seeded shortcuts into it.
        val shortcuts = listOf(
            CustomShortcut("sc_${profileId}_google", profileId, "Google", "https://www.google.com", position = 0),
            CustomShortcut("sc_${profileId}_youtube", profileId, "YouTube", "https://www.youtube.com", position = 1),
            CustomShortcut("sc_${profileId}_github", profileId, "GitHub", "https://github.com", position = 2),
            CustomShortcut("sc_${profileId}_reddit", profileId, "Reddit", "https://www.reddit.com", position = 3),
            CustomShortcut("sc_${profileId}_wikipedia", profileId, "Wikipedia", "https://www.wikipedia.org", position = 4)
        )
        for (sc in shortcuts) {
            database.shortcutDao().insertShortcut(sc)
        }
        preferences?.markDefaultShortcutsSeeded(profileId)
    }

    suspend fun initializeDefaultProfilesIfNeeded() = withContext(Dispatchers.IO) {
        val existing = database.profileDao().getProfileById("default_personal")
        if (existing == null) {
            database.profileDao().insertProfile(
                BrowserProfile(
                    id = "default_personal",
                    displayName = "Personal",
                    iconName = "person",
                    colorHex = "#3B82F6",
                    fingerprintPreset = "DEFAULT",
                    fingerprintSeed = generateFingerprintSeed()
                )
            )
        } else if (existing.fingerprintSeed == 0L) {
            database.profileDao().updateProfile(existing.copy(fingerprintSeed = generateFingerprintSeed()))
        }
        // Ensure every surviving profile has a non-zero cryptographic fingerprint seed
        database.profileDao().getAllProfiles().first().forEach { prof ->
            if (prof.fingerprintSeed == 0L) {
                database.profileDao().updateProfile(prof.copy(fingerprintSeed = generateFingerprintSeed()))
            }
        }
        // Remove legacy pre-seeded default profiles so the browser ships with
        // the default "personal" profile only. Guarded: runs once, and a
        // legacy-id profile that actually holds user data (tabs, bookmarks,
        // history, downloads, shortcuts) is kept, never wiped.
        if (preferences?.isLegacyProfileCleanupDone() != true) {
            val legacyDefaultProfileIds = listOf("work", "university", "testing")
            for (legacyId in legacyDefaultProfileIds) {
                if (database.profileDao().getProfileById(legacyId) == null) continue
                val hasUserData =
                    database.tabDao().getTabsForProfile(legacyId).first().isNotEmpty() ||
                        database.bookmarkDao().getBookmarksForProfile(legacyId).first().isNotEmpty() ||
                        database.historyDao().getHistoryForProfile(legacyId).first().isNotEmpty() ||
                        database.downloadDao().getDownloadsForProfileOnce(legacyId).isNotEmpty() ||
                        database.shortcutDao().getShortcutsForProfile(legacyId).first().isNotEmpty()
                if (hasUserData) continue
                database.tabDao().deleteTabsForProfile(legacyId)
                database.bookmarkDao().deleteBookmarksForProfile(legacyId)
                database.historyDao().deleteHistoryForProfile(legacyId)
                deleteDownloadsForProfileInternal(legacyId)
                database.shortcutDao().deleteShortcutsForProfile(legacyId)
                database.dismissedShortcutDao().clearDismissedShortcutsForProfile(legacyId)
                database.privacyDao().removeExceptionsForProfile(legacyId)
                database.profileDao().deleteProfileById(legacyId)
            }
            preferences?.markLegacyProfileCleanupDone()
        }
    }

    suspend fun createProfile(
        displayName: String,
        iconName: String,
        colorHex: String,
        fingerprintPreset: String = "DEFAULT",
        customUserAgent: String = "",
        adBlockEnabled: Boolean = true,
        blockThirdPartyCookies: Boolean = true,
        backgroundPlayEnabled: Boolean = true,
        webRtcProtectionEnabled: Boolean = true,
        proxyUrl: String = "",
        requireDeviceAuth: Boolean = false
    ): BrowserProfile = withContext(Dispatchers.IO) {
        val id = "profile_" + java.util.UUID.randomUUID().toString()
        val profile = BrowserProfile(
            id = id,
            displayName = displayName,
            iconName = iconName,
            colorHex = colorHex,
            fingerprintPreset = fingerprintPreset,
            customUserAgent = com.example.browser.sanitizeUserAgent(customUserAgent),
            adBlockEnabled = adBlockEnabled,
            blockThirdPartyCookies = blockThirdPartyCookies,
            backgroundPlayEnabled = backgroundPlayEnabled,
            fingerprintSeed = generateFingerprintSeed(),
            webRtcProtectionEnabled = webRtcProtectionEnabled,
            proxyUrl = proxyUrl.trim(),
            requireDeviceAuth = requireDeviceAuth
        )
        database.profileDao().insertProfile(profile)
        profile
    }

    suspend fun updateProfile(profile: BrowserProfile) = withContext(Dispatchers.IO) {
        database.profileDao().updateProfile(profile)
    }

    /**
     * Applies a settings update against the latest row. Reading and writing in one
     * suspend call prevents two quick toggles from overwriting each other with stale
     * profile copies.
     */
    suspend fun updateProfileFields(
        profileId: String,
        transform: (BrowserProfile) -> BrowserProfile
    ) = withContext(Dispatchers.IO) {
        val current = database.profileDao().getProfileById(profileId) ?: return@withContext
        database.profileDao().updateProfile(transform(current))
    }

    private suspend fun deleteDownloadsForProfileInternal(profileId: String) {
        database.downloadDao().getDownloadsForProfileOnce(profileId).forEach(::removeOwnedDownloadFile)
        database.downloadDao().deleteDownloadsForProfile(profileId)
    }

    suspend fun deleteDownloadsForProfile(profileId: String) = withContext(Dispatchers.IO) {
        deleteDownloadsForProfileInternal(profileId)
    }

    suspend fun deleteProfile(profileId: String) = withContext(Dispatchers.IO) {
        database.tabDao().deleteTabsForProfile(profileId)
        database.bookmarkDao().deleteBookmarksForProfile(profileId)
        database.historyDao().deleteHistoryForProfile(profileId)
        deleteDownloadsForProfileInternal(profileId)
        context?.let { ctx ->
            runCatching {
                java.io.File(java.io.File(ctx.filesDir, "offline_pages"), profileId).deleteRecursively()
            }
        }
        database.shortcutDao().deleteShortcutsForProfile(profileId)
        database.dismissedShortcutDao().clearDismissedShortcutsForProfile(profileId)
        database.privacyDao().removeExceptionsForProfile(profileId)
        database.profileDao().deleteProfileById(profileId)
    }

    // Tabs
    suspend fun getTab(tabId: String): BrowserTab? = withContext(Dispatchers.IO) {
        database.tabDao().getTabById(tabId)
    }

    suspend fun saveTab(tab: BrowserTab) = withContext(Dispatchers.IO) {
        database.tabDao().insertTab(tab)
    }

    suspend fun deleteTab(tabId: String) = withContext(Dispatchers.IO) {
        database.tabDao().deleteTabById(tabId)
    }

    suspend fun clearPrivateTabs() = withContext(Dispatchers.IO) {
        database.tabDao().deleteAllPrivateTabs()
    }

    suspend fun clearTabsForProfile(profileId: String, isPrivate: Boolean) = withContext(Dispatchers.IO) {
        if (isPrivate) {
            database.tabDao().deleteAllPrivateTabs()
        } else {
            database.tabDao().deleteNormalTabsForProfile(profileId)
        }
    }

    suspend fun resetTabsToSingleTab(profileId: String, isPrivate: Boolean): BrowserTab = withContext(Dispatchers.IO) {
        if (isPrivate) {
            database.tabDao().deleteAllPrivateTabs()
        } else {
            database.tabDao().deleteNormalTabsForProfile(profileId)
        }
        val newTabId = java.util.UUID.randomUUID().toString()
        val singleTab = BrowserTab(
            id = newTabId,
            profileId = profileId,
            url = "",
            title = "New Tab",
            isPrivate = isPrivate
        )
        database.tabDao().insertTab(singleTab)
        singleTab
    }

    // Bookmarks
    suspend fun addBookmark(
        profileId: String,
        title: String,
        url: String,
        folderName: String = "Mobile Bookmarks"
    ) = withContext(Dispatchers.IO) {
        val cleanFolder = folderName.trim().ifBlank { "Mobile Bookmarks" }
        val existing = database.bookmarkDao().getBookmarkByUrl(profileId, url)
        if (existing == null) {
            database.bookmarkDao().insertBookmark(
                Bookmark(profileId = profileId, folderName = cleanFolder, title = title, url = url)
            )
        }
    }

    suspend fun updateBookmark(bookmark: Bookmark) = withContext(Dispatchers.IO) {
        database.bookmarkDao().updateBookmark(
            bookmark.copy(
                title = bookmark.title.trim().ifBlank { bookmark.url },
                url = bookmark.url.trim(),
                folderName = bookmark.folderName.trim().ifBlank { "Mobile Bookmarks" }
            )
        )
    }

    suspend fun deleteBookmark(bookmark: Bookmark) = withContext(Dispatchers.IO) {
        database.bookmarkDao().deleteBookmark(bookmark)
    }

    suspend fun importBookmarks(bookmarks: List<Bookmark>): Int = withContext(Dispatchers.IO) {
        if (bookmarks.isEmpty()) return@withContext 0
        database.bookmarkDao().insertBookmarks(bookmarks)
        bookmarks.size
    }

    suspend fun isBookmarked(profileId: String, url: String): Boolean = withContext(Dispatchers.IO) {
        database.bookmarkDao().getBookmarkByUrl(profileId, url) != null
    }

    // History
    suspend fun recordHistory(profileId: String, title: String, url: String, isPrivate: Boolean) = withContext(Dispatchers.IO) {
        if (!isPrivate && url.isNotBlank() && !url.startsWith("about:") && !url.startsWith("data:")) {
            database.historyDao().insertHistory(
                HistoryItem(profileId = profileId, title = title.ifBlank { url }, url = url)
            )
        }
    }

    suspend fun deleteHistoryItem(id: Long) = withContext(Dispatchers.IO) {
        database.historyDao().deleteHistoryById(id)
    }

    suspend fun clearHistoryForProfile(profileId: String) = withContext(Dispatchers.IO) {
        database.historyDao().deleteHistoryForProfile(profileId)
    }

    // Downloads
    suspend fun recordDownload(
        profileId: String,
        url: String,
        filename: String,
        mimeType: String,
        sizeBytes: Long = 0,
        uri: String? = null,
        status: String = "COMPLETED"
    ) = withContext(Dispatchers.IO) {
        database.downloadDao().insertDownload(
            DownloadItem(
                profileId = profileId,
                url = url,
                filename = filename,
                mimeType = mimeType,
                status = status,
                fileSizeBytes = sizeBytes,
                fileUri = uri
            )
        )
    }

    suspend fun deleteDownloadItem(id: Long) = withContext(Dispatchers.IO) {
        database.downloadDao().getDownloadById(id)?.let(::removeOwnedDownloadFile)
        database.downloadDao().deleteDownloadById(id)
    }

    suspend fun updateDownloadState(
        id: Long,
        status: String,
        fileUri: String?,
        fileSizeBytes: Long = 0
    ) = withContext(Dispatchers.IO) {
        database.downloadDao().updateDownloadState(id, status, fileUri, fileSizeBytes)
    }

    // Privacy Exceptions (per profile, subdomain-aware)

    /**
     * True when [domain] is covered by an exception stored for [profileId]:
     * an exception for `example.com` covers `m.example.com`, so toggling from
     * a subdomain must see (and remove) the parent row instead of adding a
     * second, redundant one.
     */
    suspend fun isSiteAdBlockDisabled(profileId: String, domain: String): Boolean =
        withContext(Dispatchers.IO) {
            database.privacyDao().getExceptionsForProfile(profileId).any { ex ->
                ex.isAdBlockDisabled &&
                    com.example.privacy.HostMatching.isSameOrSubdomain(domain, ex.domain)
            }
        }

    suspend fun toggleSiteAdBlockException(
        profileId: String,
        domain: String,
        disableBlocking: Boolean
    ) = withContext(Dispatchers.IO) {
        val normalized = com.example.privacy.HostMatching.normalizeHost(domain)
        if (normalized.isBlank()) return@withContext
        val existing = database.privacyDao().getExceptionsForProfile(profileId)
        if (disableBlocking) {
            // Drop rows the new parent exception makes redundant (subdomains
            // of [normalized]) so the table never accumulates duplicates.
            existing.filter {
                com.example.privacy.HostMatching.isSameOrSubdomain(it.domain, normalized)
            }.forEach { database.privacyDao().removeException(profileId, it.domain) }
            database.privacyDao().setException(
                SiteException(profileId = profileId, domain = normalized, isAdBlockDisabled = true)
            )
        } else {
            // Remove every row covering [normalized] (exact or parent domain).
            existing.filter {
                com.example.privacy.HostMatching.isSameOrSubdomain(normalized, it.domain)
            }.forEach { database.privacyDao().removeException(profileId, it.domain) }
        }
    }

    suspend fun clearExceptionsForProfile(profileId: String) = withContext(Dispatchers.IO) {
        database.privacyDao().removeExceptionsForProfile(profileId)
    }
}

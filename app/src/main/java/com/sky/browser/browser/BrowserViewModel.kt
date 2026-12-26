package com.sky.browser.browser

import android.app.Application
import android.app.DownloadManager
import android.content.ContentUris
import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.URLUtil
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sky.browser.data.AppDatabase
import com.sky.browser.data.BrowserPreferences
import com.sky.browser.data.BookmarkExportHelper
import com.sky.browser.data.BrowserRepository
import com.sky.browser.data.model.*
import com.sky.browser.privacy.ContentBlocker
import com.sky.browser.privacy.PrivacyManager
import com.sky.browser.privacy.ProfileProxyManager
import com.sky.browser.privacy.UrlSanitizer
import com.sky.browser.privacy.WebViewProfileManager
import com.sky.browser.weather.WeatherRepository
import com.sky.browser.weather.WeatherUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import androidx.core.net.toUri

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        /** ~5 MB of bookmark HTML/JSON is far beyond any real collection. */
        const val MAX_BOOKMARK_IMPORT_CHARS = 5_000_000
        const val MAX_INLINE_DOWNLOAD_BYTES = 32L * 1024 * 1024
    }

    private val context: Context get() = getApplication()
    private val database = AppDatabase.getDatabase(context)
    val repository = BrowserRepository(database, context)
    val privacyManager = PrivacyManager(context, database)

    // Current Active Profile
    private val _currentProfileId = MutableStateFlow("default_personal")
    val currentProfileId: StateFlow<String> = _currentProfileId.asStateFlow()

    // Session-unlocked profile IDs (for profiles protected with requireDeviceAuth)
    private val unlockedProfileIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * A device-auth challenge waiting for the UI to run the keyguard prompt.
     * Every operation on a locked profile goes through this gate — opening,
     * editing, deleting, and clearing its data — not just switching to it.
     * [onAuthenticated] runs only after a successful prompt.
     */
    data class PendingProfileAuth(
        val profile: BrowserProfile,
        val actionLabel: String,
        val onAuthenticated: () -> Unit
    )

    private val _pendingProfileAuth = MutableStateFlow<PendingProfileAuth?>(null)
    val pendingProfileAuth: StateFlow<PendingProfileAuth?> = _pendingProfileAuth.asStateFlow()

    /**
     * Runs [action] immediately when [profile] is not locked (or already
     * unlocked this session); otherwise queues a keyguard challenge and runs
     * it only on success. Fails closed: the UI reports failure when the
     * device has no screen lock instead of waving the action through.
     */
    fun requestProfileAuth(
        profile: BrowserProfile,
        actionLabel: String,
        action: () -> Unit
    ) {
        if (!profile.requireDeviceAuth || unlockedProfileIds.contains(profile.id)) {
            action()
            return
        }
        _pendingProfileAuth.value = PendingProfileAuth(profile, actionLabel, action)
    }

    fun onProfileAuthResult(authenticated: Boolean) {
        val pending = _pendingProfileAuth.value ?: return
        _pendingProfileAuth.value = null
        if (authenticated) {
            unlockedProfileIds.add(pending.profile.id)
            pending.onAuthenticated()
        } else {
            Toast.makeText(
                context,
                "Authentication required for locked profile",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** True when [profileId] is locked and not yet unlocked this session. */
    private fun isProfileLocked(profileId: String): Boolean {
        val profile = profiles.value.firstOrNull { it.id == profileId } ?: return false
        return profile.requireDeviceAuth && !unlockedProfileIds.contains(profileId)
    }

    // Is in Temporary Private / Incognito Mode
    private val _isPrivateMode = MutableStateFlow(false)
    val isPrivateMode: StateFlow<Boolean> = _isPrivateMode.asStateFlow()

    // Fingerprint seed for the current private session. Rotated on every
    // entry into private mode so separate private sessions cannot be
    // correlated by their canvas/WebGL/audio hash (previously one lazy
    // process-wide seed was reused for the whole process lifetime).
    private val _privateFingerprintSeed = MutableStateFlow(repository.generateFingerprintSeed())
    val privateFingerprintSeed: StateFlow<Long> = _privateFingerprintSeed.asStateFlow()

    private fun rotatePrivateSeed() {
        _privateFingerprintSeed.value = repository.generateFingerprintSeed()
    }
    // Cold-start intents arrive before Room tab restore finishes. Queue them
    // so restore cannot clobber the requested page / media tab.
    @Volatile private var tabsRestored = false
    @Volatile private var pendingExternalInput: String? = null
    @Volatile private var pendingMediaTabId: String? = null

    // Profiles Flow from DB
    val profiles: StateFlow<List<BrowserProfile>> = repository.profiles
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // Active Profile Object
    val currentProfile: StateFlow<BrowserProfile?> = combine(profiles, currentProfileId) { list, id ->
        list.find { it.id == id } ?: list.firstOrNull()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Current Normal Tabs for Active Profile
    private val _normalTabs = MutableStateFlow<List<BrowserTab>>(emptyList())
    val normalTabs: StateFlow<List<BrowserTab>> = _normalTabs.asStateFlow()

    // Private Tabs Flow
    val privateTabs: StateFlow<List<BrowserTab>> = repository.privateTabs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Displayed Tabs depending on mode (Normal or Private)
    val currentTabs: StateFlow<List<BrowserTab>> = combine(_normalTabs, privateTabs, isPrivateMode) { normal, priv, isPriv ->
        if (isPriv) priv else normal
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // Active Tab ID
    private val _activeTabId = MutableStateFlow<String>("")
    val activeTabId: StateFlow<String> = _activeTabId.asStateFlow()

    // Active Tab Runtime State (url, title, progress, etc.)
    private val _activeTabState = MutableStateFlow<ActiveTabState?>(null)
    val activeTabState: StateFlow<ActiveTabState?> = _activeTabState.asStateFlow()

    // WebView callbacks can arrive while a tab is not selected. Keep the latest
    // navigation affordances so switching tabs does not temporarily disable Back
    // and Forward until the page happens to emit another callback.
    private val navigationStates = java.util.concurrent.ConcurrentHashMap<String, Pair<Boolean, Boolean>>()

    // A title can be reported several times for one navigation (especially on SPAs).
    // Guard history writes by tab + URL so History remains useful instead of filling
    // with duplicate entries.
    private val recordedHistoryUrls = java.util.concurrent.ConcurrentHashMap<String, String>()

    // Latest known URL/title per tab, so history recording can pair them
    // correctly regardless of which WebView callback arrives first.
    private val latestUrlByTab = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val latestTitleByTab = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val lastFinishedUrlByTab = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val loadingTabs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val historyRecordJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    // Tabs whose next finished load is an explicit reload and must count as
    // a fresh visit even though the URL is unchanged.
    private val forceHistoryOnFinish = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // Private-session generation: bumped on every enter/exit so a delayed
    // clear from a previous session can never wipe a re-entered session.
    private val privateGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private var pendingPrivateClearJob: kotlinx.coroutines.Job? = null
    // Snapshot of the ending session's tab/download ids, so a delayed clear
    // never deletes tabs/downloads created by a newer private session.
    private var pendingPrivateClearTabIds: List<String> = emptyList()
    private var pendingPrivateClearDownloadIds: List<Long> = emptyList()

    // Live download progress (percent/paused) keyed by download record id.
    private val _downloadProgress = MutableStateFlow<Map<Long, DownloadProgressInfo>>(emptyMap())
    val downloadProgress: StateFlow<Map<Long, DownloadProgressInfo>> = _downloadProgress.asStateFlow()

    // Used by Prefer HTTPS to retry the original HTTP address when HTTPS is not
    // available. This is intentionally per-tab so one failed navigation cannot
    // affect another tab.
    private val httpsFallbackUrls = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val failedMainFrameUrls = java.util.concurrent.ConcurrentHashMap<String, String>()

    // Navigation / Action Events for WebView (buffered to prevent dropped navigation events)
    private val _webViewActionEvent = MutableSharedFlow<WebViewAction>(
        extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    val webViewActionEvent: SharedFlow<WebViewAction> = _webViewActionEvent.asSharedFlow()

    // Reactive Persistent Privacy Blocked Items Flows
    val totalBlockedCount: StateFlow<Int> = ContentBlocker.totalBlockedCount
    val totalTrackersCount: StateFlow<Int> = ContentBlocker.totalTrackersCount
    val totalAdsCount: StateFlow<Int> = ContentBlocker.totalAdsCount

    fun resetPrivacyStats() {
        ContentBlocker.resetStats()
    }

    // Sheets & Dialogs
    private val _activeSheet = MutableStateFlow(ActiveSheet.NONE)
    val activeSheet: StateFlow<ActiveSheet> = _activeSheet.asStateFlow()

    // Immersive Auto-Hiding Controls state (bars hide when scrolling down, reappear when scrolling up)
    private val _isBarsVisible = MutableStateFlow(true)
    val isBarsVisible: StateFlow<Boolean> = _isBarsVisible.asStateFlow()
    private var accumulatedScrollY = 0
    private var lastVisibilityToggleTime = 0L

    fun setBarsVisible(visible: Boolean) {
        if (_isBarsVisible.value != visible) {
            _isBarsVisible.value = visible
            lastVisibilityToggleTime = System.currentTimeMillis()
        }
        accumulatedScrollY = 0
    }

    fun onWebScroll(deltaY: Int, scrollY: Int) {
        val now = System.currentTimeMillis()

        // When near page top, always smoothly restore bars
        if (scrollY <= 35) {
            accumulatedScrollY = 0
            if (!_isBarsVisible.value) {
                _isBarsVisible.value = true
                lastVisibilityToggleTime = now
            }
            return
        }

        // Filter out microscopic finger tremors (< 3px)
        if (kotlin.math.abs(deltaY) < 3) return

        // Direction reversal: clean reset so sudden scroll direction changes respond immediately
        if ((deltaY > 0 && accumulatedScrollY < 0) || (deltaY < 0 && accumulatedScrollY > 0)) {
            accumulatedScrollY = 0
        }
        accumulatedScrollY += deltaY

        // Deliberate user scroll threshold to trigger hide or show
        if (accumulatedScrollY > 60) {
            // Scrolling down: hide bars with light debounce to prevent flapping
            if (_isBarsVisible.value && now - lastVisibilityToggleTime > 120) {
                _isBarsVisible.value = false
                lastVisibilityToggleTime = now
            }
            accumulatedScrollY = 0
        } else if (accumulatedScrollY < -25) {
            // Scrolling up: show bars promptly without artificial lag or dropped touch frames
            if (!_isBarsVisible.value) {
                _isBarsVisible.value = true
                lastVisibilityToggleTime = now
            }
            accumulatedScrollY = 0
        }
    }

    // Link / Image Long-Press Context Menu
    private val _contextMenuData = MutableStateFlow<ContextMenuData?>(null)
    val contextMenuData: StateFlow<ContextMenuData?> = _contextMenuData.asStateFlow()

    fun showContextMenu(data: ContextMenuData) {
        _contextMenuData.value = data
    }

    fun dismissContextMenu() {
        _contextMenuData.value = null
    }

    fun openLinkInNewTab(
        url: String,
        openInBackground: Boolean = false,
        isPrivate: Boolean = _isPrivateMode.value
    ) {
        if (url.startsWith("tel:", ignoreCase = true) ||
            url.startsWith("mailto:", ignoreCase = true) ||
            url.startsWith("sms:", ignoreCase = true) ||
            url.startsWith("geo:", ignoreCase = true)
        ) {
            openExternalScheme(url)
            return
        }
        val cleanedUrl = UrlSanitizer.sanitize(url, stripTrackingParams.value)
        val secureUrl = UrlUtils.applyHttpsMode(cleanedUrl, httpsMode.value)
        if (secureUrl == null) {
            Toast.makeText(context, "HTTPS-only mode blocked this insecure link", Toast.LENGTH_SHORT).show()
            return
        }
        if (secureUrl.isBlank()) return

        viewModelScope.launch {
            val tabId = UUID.randomUUID().toString()
            val targetProfileId = if (isPrivate) "private_session" else _currentProfileId.value
            val newTab = BrowserTab(
                id = tabId,
                profileId = targetProfileId,
                url = secureUrl,
                title = secureUrl,
                isPrivate = isPrivate
            )
            repository.saveTab(newTab)
            if (httpsMode.value == HttpsMode.PREFER_HTTPS &&
                cleanedUrl.startsWith("http://", ignoreCase = true) &&
                secureUrl != cleanedUrl
            ) {
                httpsFallbackUrls[tabId] = cleanedUrl
            }
            if (!openInBackground) {
                // Mode transitions go through the private-session helpers:
                // opening a private tab from normal force-completes any
                // pending clear first, and opening a normal tab from
                // private clears the private session instead of silently
                // exiting it. A private link opened from private stays
                // private (no mode flip at all).
                when {
                    isPrivate && !_isPrivateMode.value ->
                        enterPrivateMode { activateTab(newTab, autoDismiss = true) }
                    !isPrivate && _isPrivateMode.value -> {
                        exitPrivateMode()
                        activateTab(newTab, autoDismiss = true)
                    }
                    else -> activateTab(newTab, autoDismiss = true)
                }
            }
        }
    }

    // Find in Page state
    private val _isFindInPageActive = MutableStateFlow(false)
    val isFindInPageActive: StateFlow<Boolean> = _isFindInPageActive.asStateFlow()
    private val _findQuery = MutableStateFlow("")
    val findQuery: StateFlow<String> = _findQuery.asStateFlow()
    // Match counts per tab, so a background tab's find listener can never
    // overwrite the counts shown for the active tab.
    private val findResultsByTab = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Int>>()

    // Settings Preferences
    val preferences = BrowserPreferences(application)

    // Settings State
    val searchEngine = MutableStateFlow(preferences.getSearchEngine())
    val themeMode = MutableStateFlow(preferences.getThemeMode())
    val useMaterialYou = MutableStateFlow(preferences.getUseMaterialYou())
    val newTabStyle = MutableStateFlow(preferences.getNewTabStyle())
    // Profile is the single source of truth for these three toggles;
    // applyProfileSettings overwrites the defaults when the profile loads.
    val isAdBlockEnabled = MutableStateFlow(true)
    val blockThirdPartyCookies = MutableStateFlow(true)
    val httpsMode = MutableStateFlow(preferences.getHttpsMode())
    val enableBackgroundPlay = MutableStateFlow(true)
    val downloadProvider = MutableStateFlow(preferences.getDownloadProvider())
    val isWeatherOnNewTab = MutableStateFlow(preferences.isWeatherOnNewTab())
    val isWeatherFahrenheit = MutableStateFlow(preferences.isWeatherFahrenheit())
    val toolbarPosition = MutableStateFlow(preferences.getToolbarPosition())
    val stripTrackingParams = MutableStateFlow(preferences.isStripTrackingParamsEnabled())
    val sendPrivacySignals = MutableStateFlow(preferences.isSendPrivacySignalsEnabled())
    val hideCookieBanners = MutableStateFlow(preferences.isHideCookieBannersEnabled())
    val pageTextZoom = MutableStateFlow(preferences.getDefaultTextZoom())

    // Recently closed non-private tabs (per profile, capped at 10) for Undo / Reopen Closed Tab
    private val _recentlyClosedTabs = MutableStateFlow<List<BrowserTab>>(emptyList())
    val recentlyClosedTabs: StateFlow<List<BrowserTab>> = _recentlyClosedTabs.asStateFlow()

    val canReopenClosedTab: StateFlow<Boolean> = combine(
        _recentlyClosedTabs,
        _currentProfileId,
        _isPrivateMode
    ) { closed, profileId, isPrivate ->
        !isPrivate && closed.any { it.profileId == profileId }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // Bumped when the active profile's fingerprint / user-agent changes. WebViews are
    // recreated so the new identity is installed at document start instead of lingering
    // in pages that were already open.
    val profileIdentityVersion = MutableStateFlow(0)

    // Reader Mode State
    private val _readerArticle = MutableStateFlow<ReaderArticle?>(null)
    val readerArticle: StateFlow<ReaderArticle?> = _readerArticle.asStateFlow()

    private val _readerTheme = MutableStateFlow(preferences.getReaderTheme())
    val readerTheme: StateFlow<ReaderTheme> = _readerTheme.asStateFlow()

    private val _readerFontSize = MutableStateFlow(preferences.getReaderFontSize())
    val readerFontSize: StateFlow<Int> = _readerFontSize.asStateFlow()

    private val _readerIsSerif = MutableStateFlow(preferences.isReaderSerif())
    val readerIsSerif: StateFlow<Boolean> = _readerIsSerif.asStateFlow()

    fun setToolbarPosition(position: ToolbarPosition) {
        toolbarPosition.value = position
        preferences.setToolbarPosition(position)
    }

    fun setReaderTheme(theme: ReaderTheme) {
        _readerTheme.value = theme
        preferences.setReaderTheme(theme)
    }
    fun setReaderFontSize(size: Int) {
        val clamped = size.coerceIn(12, 28)
        _readerFontSize.value = clamped
        preferences.setReaderFontSize(clamped)
    }
    fun setReaderIsSerif(isSerif: Boolean) {
        _readerIsSerif.value = isSerif
        preferences.setReaderSerif(isSerif)
    }
    fun setReaderArticle(article: ReaderArticle?) { _readerArticle.value = article }

    fun openReaderMode() {
        val tabId = _activeTabId.value
        val currentTab = _activeTabState.value
        if (tabId.isBlank() || currentTab == null || currentTab.url.isBlank() || currentTab.url == "about:blank") return

        viewModelScope.launch {
            _webViewActionEvent.emit(WebViewAction.ExtractReaderContent(
                callback = { extracted ->
                    if (extracted != null && extracted.contentText.isNotBlank()) {
                        _readerArticle.value = extracted
                        openSheet(ActiveSheet.READER_MODE)
                    } else {
                        // Fallback article if extraction returns sparse text
                        val fallback = ReaderArticle(
                            title = currentTab.title,
                            domain = UrlUtils.extractDomain(currentTab.url),
                            contentText = "Unable to extract formatted article content for this page. The page may not contain long-form text or may be an interactive web application.",
                            wordCount = 25,
                            readingTimeMinutes = 1
                        )
                        _readerArticle.value = fallback
                        openSheet(ActiveSheet.READER_MODE)
                    }
                },
                targetTabId = tabId
            ))
        }
    }

    // Weather Repository & UI State Flow
    val weatherRepository = WeatherRepository(application)
    val weatherUiState: StateFlow<WeatherUiState> = weatherRepository.weatherState

    fun setWeatherOnNewTab(enabled: Boolean) {
        isWeatherOnNewTab.value = enabled
        preferences.setWeatherOnNewTab(enabled)
        if (enabled) refreshWeather(forceNetwork = false)
    }

    fun setWeatherFahrenheit(fahrenheit: Boolean) {
        isWeatherFahrenheit.value = fahrenheit
        preferences.setWeatherFahrenheit(fahrenheit)
    }

    fun refreshWeather(forceNetwork: Boolean = false) {
        // Weather lookup reveals approximate location; never fetch in private.
        if (_isPrivateMode.value) return
        viewModelScope.launch {
            weatherRepository.refreshWeather(forceNetwork)
        }
    }

    fun setSearchEngine(engine: SearchEngine) {
        searchEngine.value = engine
        preferences.setSearchEngine(engine)
    }

    fun setThemeMode(mode: AppThemeMode) {
        themeMode.value = mode
        preferences.setThemeMode(mode)
    }

    fun setUseMaterialYou(enabled: Boolean) {
        useMaterialYou.value = enabled
        preferences.setUseMaterialYou(enabled)
    }

    fun setNewTabStyle(style: NewTabStyle) {
        newTabStyle.value = style
        preferences.setNewTabStyle(style)
    }

    fun setAdBlockEnabled(enabled: Boolean) {
        isAdBlockEnabled.value = enabled
        updateActiveProfile { it.copy(adBlockEnabled = enabled) }
        // No reload prompt: WebViewContainer installs the new document-start
        // generation and reloads the active page itself (inactive tabs are
        // told on return), so the toggle applies on the first load.
    }

    fun setBlockThirdPartyCookies(enabled: Boolean) {
        blockThirdPartyCookies.value = enabled
        updateActiveProfile { it.copy(blockThirdPartyCookies = enabled) }
    }

    fun setHttpsMode(mode: HttpsMode) {
        httpsMode.value = mode
        preferences.setHttpsMode(mode)
    }

    fun setBackgroundPlay(enabled: Boolean) {
        enableBackgroundPlay.value = enabled
        updateActiveProfile { it.copy(backgroundPlayEnabled = enabled) }
        // Enabling applies immediately (shim evaluate + visibility behavior);
        // disabling reloads media pages via WebViewContainer, since the shim
        // cannot be unhooked from a loaded page.
    }

    fun setDownloadProvider(provider: DownloadProvider) {
        downloadProvider.value = provider
        preferences.setDownloadProvider(provider)
    }

    fun setStripTrackingParams(enabled: Boolean) {
        stripTrackingParams.value = enabled
        preferences.setStripTrackingParamsEnabled(enabled)
    }

    fun setSendPrivacySignals(enabled: Boolean) {
        sendPrivacySignals.value = enabled
        preferences.setSendPrivacySignalsEnabled(enabled)
    }

    fun setHideCookieBanners(enabled: Boolean) {
        hideCookieBanners.value = enabled
        preferences.setHideCookieBannersEnabled(enabled)
    }

    fun setPageTextZoom(zoomPercent: Int) {
        val clamped = zoomPercent.coerceIn(50, 200)
        pageTextZoom.value = clamped
        preferences.setDefaultTextZoom(clamped)
    }

    fun switchAdjacentTab(next: Boolean) {
        val tabs = currentTabs.value
        if (tabs.size <= 1) return
        val currentIdx = tabs.indexOfFirst { it.id == _activeTabId.value }
        val baseIdx = if (currentIdx >= 0) currentIdx else 0
        val targetIdx = if (next) {
            (baseIdx + 1) % tabs.size
        } else {
            (baseIdx - 1 + tabs.size) % tabs.size
        }
        selectTab(tabs[targetIdx].id, autoDismiss = false)
    }

    // Whitelisted domains flow
    val adBlockExceptions: StateFlow<List<SiteException>> = repository.exceptions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Bookmarks for current profile
    val bookmarks: StateFlow<List<Bookmark>> = currentProfileId.flatMapLatest { profileId ->
        repository.getBookmarks(profileId)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // History for current profile
    val history: StateFlow<List<HistoryItem>> = currentProfileId.flatMapLatest { profileId ->
        repository.getHistory(profileId)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Downloads for the active context: private downloads are recorded
    // under private_session and are only visible while in private mode;
    // they never appear in the normal profile's list.
    val downloads: StateFlow<List<DownloadItem>> =
        combine(currentProfileId, isPrivateMode) { profileId, isPrivate ->
            if (isPrivate) WebViewProfileManager.PRIVATE_PROFILE_ID else profileId
        }.flatMapLatest { profileId ->
            repository.getDownloads(profileId)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Full-text history search over the whole profile (not just loaded 200). */
    fun searchHistory(query: String): Flow<List<HistoryItem>> =
        repository.searchHistory(_currentProfileId.value, query.trim())

    /** Full-text bookmark search over the whole profile. */
    fun searchBookmarks(query: String): Flow<List<Bookmark>> =
        repository.searchBookmarks(_currentProfileId.value, query.trim())

    /**
     * Omnibox local suggestions backed by DAO search, so matches beyond the
     * loaded history window still surface. Empty in private mode.
     */
    fun omniboxLocalSuggestions(query: String): Flow<List<OmniboxLocalSuggestion>> {
        val trimmed = query.trim()
        if (trimmed.isBlank() || _isPrivateMode.value) return flowOf(emptyList())
        val profileId = _currentProfileId.value
        return combine(
            repository.searchBookmarks(profileId, trimmed),
            repository.searchHistory(profileId, trimmed)
        ) { bookmarkMatches, historyMatches ->
            OmniboxMatcher.matchLocalSuggestions(
                query = trimmed,
                bookmarks = bookmarkMatches,
                history = historyMatches,
                isPrivateMode = false
            )
        }
    }

    // Custom Shortcuts & Top Visited Sites
    val customShortcuts: StateFlow<List<CustomShortcut>> = currentProfileId.flatMapLatest { profileId ->
        repository.getCustomShortcuts(profileId)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val topVisitedSites: StateFlow<List<TopSiteDto>> = currentProfileId.flatMapLatest { profileId ->
        repository.getTopVisitedSites(profileId)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val dismissedShortcuts: StateFlow<List<String>> = currentProfileId.flatMapLatest { profileId ->
        repository.getDismissedShortcuts(profileId)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val quickShortcuts: StateFlow<List<QuickShortcutItem>> = combine(
        customShortcuts,
        topVisitedSites,
        dismissedShortcuts
    ) { custom, top, dismissed ->
        val dismissedSet = dismissed.toHashSet()
        val list = mutableListOf<QuickShortcutItem>()
        custom.forEach {
            list.add(QuickShortcutItem(id = it.id, title = it.title, url = it.url, isAutoGenerated = false))
        }
        top.forEach { topSite ->
            val domain = UrlUtils.extractDomain(topSite.url)
            val isDismissed = dismissedSet.contains(topSite.url) || dismissedSet.contains(domain)
            if (!isDismissed && list.none { UrlUtils.extractDomain(it.url) == domain || it.url == topSite.url }) {
                list.add(QuickShortcutItem(id = "auto_" + topSite.url.hashCode(), title = topSite.title.ifBlank { domain }, url = topSite.url, isAutoGenerated = true))
            }
        }
        list
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun addQuickShortcut(title: String, url: String) {
        if (_isPrivateMode.value) {
            Toast.makeText(context, "Shortcuts are disabled in private mode", Toast.LENGTH_SHORT).show()
            return
        }
        val parsedUrl = UrlUtils.parseInputToUrl(url)
        viewModelScope.launch {
            repository.saveCustomShortcut(_currentProfileId.value, title, parsedUrl)
        }
    }

    fun editQuickShortcut(id: String, title: String, url: String) {
        if (_isPrivateMode.value) {
            Toast.makeText(context, "Shortcuts are disabled in private mode", Toast.LENGTH_SHORT).show()
            return
        }
        val parsedUrl = UrlUtils.parseInputToUrl(url)
        viewModelScope.launch {
            if (id.startsWith("auto_")) {
                val oldItem = quickShortcuts.value.firstOrNull { it.id == id }
                if (oldItem != null) {
                    repository.dismissShortcut(_currentProfileId.value, oldItem.url)
                }
                repository.saveCustomShortcut(_currentProfileId.value, title, parsedUrl)
            } else {
                repository.saveCustomShortcut(_currentProfileId.value, title, parsedUrl, id = id)
            }
        }
    }

    fun removeQuickShortcut(id: String) {
        if (_isPrivateMode.value) {
            Toast.makeText(context, "Shortcuts are disabled in private mode", Toast.LENGTH_SHORT).show()
            return
        }
        viewModelScope.launch {
            if (id.startsWith("auto_")) {
                val item = quickShortcuts.value.firstOrNull { it.id == id }
                if (item != null) {
                    repository.dismissShortcut(_currentProfileId.value, item.url)
                }
            } else {
                repository.deleteCustomShortcut(id)
            }
        }
    }

    // Is Current URL Bookmarked
    val isCurrentUrlBookmarked: StateFlow<Boolean> = combine(bookmarks, _activeTabState) { bList, tab ->
        val url = tab?.url ?: ""
        if (url.isBlank()) {
            false
        } else {
            val normalized = BookmarkExportHelper.normalizeUrlForDedupe(url)
            bList.any { BookmarkExportHelper.normalizeUrlForDedupe(it.url) == normalized }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    init {
        // Initialize ContentBlocker with persistent preferences so blocked statistics survive app restarts
        ContentBlocker.initialize(preferences)

        viewModelScope.launch {
            // Private tab metadata is session-only. Do not resurrect old private
            // tabs after the process has been recreated.
            repository.clearPrivateTabs()
            // Private download records from a previous process must not
            // survive either (the files themselves are public Downloads).
            repository.deleteDownloadRecordsOnly(WebViewProfileManager.PRIVATE_PROFILE_ID)
            repository.initializeDefaultProfilesIfNeeded()
            // Restore the last active profile. A locked (device-auth)
            // profile is never restored silently; fall back to default.
            val lastProfileId = preferences.getLastProfileId()
            if (!lastProfileId.isNullOrBlank() && lastProfileId != _currentProfileId.value) {
                val lastProfile = repository.getProfile(lastProfileId)
                if (lastProfile != null && !lastProfile.requireDeviceAuth) {
                    _currentProfileId.value = lastProfileId
                    applyProfileSettings(lastProfile)
                } else {
                    preferences.setLastProfileId(_currentProfileId.value)
                }
            }
            repository.initializeDefaultShortcutsIfNeeded("default_personal")
            loadTabsForProfile(_currentProfileId.value)
            if (isWeatherOnNewTab.value) {
                weatherRepository.refreshWeather(forceNetwork = false)
            }
        }

        // The settings screen edits the active profile, so keep its privacy toggles in
        // sync when the user switches profiles (or edits the profile from the manager).
        viewModelScope.launch {
            currentProfile.collect { profile ->
                if (profile != null) applyProfileSettings(profile)
            }
        }
    }

    private fun applyProfileSettings(profile: BrowserProfile) {
        isAdBlockEnabled.value = profile.adBlockEnabled
        blockThirdPartyCookies.value = profile.blockThirdPartyCookies
        enableBackgroundPlay.value = profile.backgroundPlayEnabled
        // Private mode never inherits the normal profile's proxy: the
        // override is process-wide, so it is cleared while private and
        // restored from the profile when private mode ends.
        if (_isPrivateMode.value) {
            ProfileProxyManager.applyProfileProxy("", context)
        } else {
            ProfileProxyManager.applyProfileProxy(profile.proxyUrl, context)
        }
    }

    /** Restores the active normal profile's proxy after private mode ends. */
    private fun restoreProfileProxy() {
        val profile = profiles.value.firstOrNull { it.id == _currentProfileId.value }
        ProfileProxyManager.applyProfileProxy(profile?.proxyUrl ?: "", context)
    }

    private fun updateActiveProfile(transform: (BrowserProfile) -> BrowserProfile) {
        val profileId = _currentProfileId.value
        if (profileId.isBlank()) return
        viewModelScope.launch {
            repository.updateProfileFields(profileId, transform)
        }
    }

    /** Clears cookies and site storage for one isolated profile. */
    fun clearProfileData(profileId: String) {
        val profile = profiles.value.firstOrNull { it.id == profileId }
        if (profile != null && isProfileLocked(profileId)) {
            requestProfileAuth(profile, "clear data for") { performClearProfileData(profileId) }
            return
        }
        performClearProfileData(profileId)
    }

    private fun performClearProfileData(profileId: String) {
        WebViewProfileManager.clearProfileData(context, profileId)
        FaviconLoader.clearForProfile(profileId)
        Toast.makeText(context, "Cookies and site data cleared", Toast.LENGTH_SHORT).show()
    }

    fun rotateProfileFingerprintSeed(profileId: String) {
        val profile = profiles.value.firstOrNull { it.id == profileId }
        if (profile != null && isProfileLocked(profileId)) {
            requestProfileAuth(profile, "rotate fingerprint for") {
                rotateProfileFingerprintSeed(profileId)
            }
            return
        }
        viewModelScope.launch {
            val freshSeed = repository.generateFingerprintSeed()
            repository.updateProfileFields(profileId) { it.copy(fingerprintSeed = freshSeed) }
            if (_currentProfileId.value == profileId) {
                // Recreate WebViews only once the profiles flow carries the
                // new seed; recreating on the stale profile would load the
                // first page with the old identity and only fix the handlers
                // afterwards (same race class as the Desktop Mode toggle).
                withTimeoutOrNull(2_000) {
                    profiles.first { list ->
                        list.firstOrNull { it.id == profileId }?.fingerprintSeed == freshSeed
                    }
                }
                profileIdentityVersion.value += 1
            }
            Toast.makeText(context, "Generated new hardware fingerprint identity", Toast.LENGTH_SHORT).show()
        }
    }

    private var tabsJob: kotlinx.coroutines.Job? = null

    private fun loadTabsForProfile(profileId: String) {
        tabsJob?.cancel()
        tabsJob = viewModelScope.launch {
            repository.getTabsForProfile(profileId).collect { tabs ->
                _normalTabs.value = tabs
                if (!tabsRestored) {
                    tabsRestored = true
                    val pendingUrl = pendingExternalInput
                    pendingExternalInput = null
                    val pendingMedia = pendingMediaTabId
                    pendingMediaTabId = null
                    if (!pendingUrl.isNullOrBlank()) {
                        // New tab: never overwrite a restored tab's page.
                        openLinkInNewTab(
                            url = UrlUtils.parseInputToUrl(pendingUrl, searchEngine.value),
                            openInBackground = false,
                            isPrivate = false
                        )
                    } else if (!pendingMedia.isNullOrBlank()) {
                        openMediaTab(pendingMedia)
                    }
                    if (!pendingUrl.isNullOrBlank()) return@collect
                }
                if (!_isPrivateMode.value) {
                    if (tabs.isEmpty()) {
                        _activeTabId.value = ""
                        _activeTabState.value = null
                    } else {
                        val currentTabId = _activeTabId.value
                        val existingTab = tabs.find { it.id == currentTabId }
                        if (existingTab == null) {
                            // Restore the most recently accessed tab; the
                            // list itself stays in stable creation order.
                            val mostRecent = tabs.maxByOrNull { it.lastAccessedAt } ?: tabs.first()
                            selectTab(mostRecent.id, autoDismiss = false)
                        } else {
                            val curState = _activeTabState.value
                            if (curState == null || curState.id != existingTab.id) {
                                activateTab(existingTab, autoDismiss = false)
                            }
                        }
                    }
                }
            }
        }
    }

    fun switchProfile(profileId: String) {
        if (_currentProfileId.value == profileId && !_isPrivateMode.value) {
            dismissSheet()
            return
        }
        val targetProfile = profiles.value.firstOrNull { it.id == profileId }
        if (targetProfile != null && isProfileLocked(profileId)) {
            requestProfileAuth(targetProfile, "open") { performSwitchProfile(profileId) }
            return
        }
        performSwitchProfile(profileId)
    }

    private fun performSwitchProfile(profileId: String) {
        val wasPrivate = _isPrivateMode.value
        _isPrivateMode.value = false
        _currentProfileId.value = profileId
        preferences.setLastProfileId(profileId)
        profiles.value.firstOrNull { it.id == profileId }?.let(::applyProfileSettings)
        _activeTabId.value = ""
        _activeTabState.value = null
        loadTabsForProfile(profileId)
        viewModelScope.launch {
            repository.initializeDefaultShortcutsIfNeeded(profileId)
        }
        if (wasPrivate) clearPrivateSessionAsync()
        dismissSheet()
    }

    /**
     * Ends a private session: removes its tab rows and download records,
     * then clears the isolated WebKit profile once Compose has detached the
     * private WebViews. The generation guard ensures a delayed clear never
     * wipes a session that was re-entered during the delay; re-entry
     * force-completes the pending clear first (see [enterPrivateMode]).
     */
    private fun clearPrivateSessionAsync() {
        val generationAtExit = privateGeneration.incrementAndGet()
        pendingPrivateClearJob?.cancel()
        val tabIds = privateTabs.value.map { it.id }
        val downloadIds = downloads.value
            .filter { it.profileId == WebViewProfileManager.PRIVATE_PROFILE_ID }
            .map { it.id }
        pendingPrivateClearTabIds = tabIds
        pendingPrivateClearDownloadIds = downloadIds
        rotatePrivateSeed()
        pendingPrivateClearJob = viewModelScope.launch {
            repository.clearExceptionsForProfile(WebViewProfileManager.PRIVATE_PROFILE_ID)
            FaviconLoader.clearForProfile(WebViewProfileManager.PRIVATE_PROFILE_ID)
            tabIds.forEach { repository.deleteTab(it) }
            downloadIds.forEach { repository.deleteDownloadRecordOnly(it) }
            delay(500)
            if (privateGeneration.get() != generationAtExit || _isPrivateMode.value) {
                // A new private session started meanwhile; its storage must
                // not be wiped by this stale clear.
                return@launch
            }
            WebViewProfileManager.clearProfileData(
                context,
                WebViewProfileManager.PRIVATE_PROFILE_ID
            )
            pendingPrivateClearJob = null
            pendingPrivateClearTabIds = emptyList()
            pendingPrivateClearDownloadIds = emptyList()
        }
    }

    /**
     * Exit-browser cleanup: removes private tab rows and the private
     * cookie/storage/cache jar, then invokes [onReadyToFinish]. Exiting
     * straight from private mode previously left the private jar on disk.
     */
    fun exitBrowser(onReadyToFinish: () -> Unit) {
        val wasPrivate = _isPrivateMode.value
        _isPrivateMode.value = false
        rotatePrivateSeed()
        viewModelScope.launch {
            repository.clearTabsForProfile(WebViewProfileManager.PRIVATE_PROFILE_ID, true)
            repository.clearExceptionsForProfile(WebViewProfileManager.PRIVATE_PROFILE_ID)
            FaviconLoader.clearForProfile(WebViewProfileManager.PRIVATE_PROFILE_ID)
            if (wasPrivate) {
                // Let Compose detach the private WebViews before clearing.
                delay(500)
            }
            WebViewProfileManager.clearProfileData(
                context,
                WebViewProfileManager.PRIVATE_PROFILE_ID
            )
            onReadyToFinish()
        }
    }

    /**
     * Enters private mode, first force-completing any pending clear from a
     * previous session so old cookies/storage cannot bleed into the new
     * session and the new session cannot be wiped by the old clear.
     * [onReady] runs after the mode flag is set (and any forced clear done).
     */
    private fun enterPrivateMode(onReady: () -> Unit) {
        privateGeneration.incrementAndGet()
        val pending = pendingPrivateClearJob
        pendingPrivateClearJob = null
        if (pending != null && pending.isActive) {
            pending.cancel()
            val tabIds = pendingPrivateClearTabIds
            val downloadIds = pendingPrivateClearDownloadIds
            pendingPrivateClearTabIds = emptyList()
            pendingPrivateClearDownloadIds = emptyList()
            viewModelScope.launch {
                tabIds.forEach { repository.deleteTab(it) }
                downloadIds.forEach { repository.deleteDownloadRecordOnly(it) }
                WebViewProfileManager.clearProfileData(
                    context,
                    WebViewProfileManager.PRIVATE_PROFILE_ID
                )
                _isPrivateMode.value = true
                rotatePrivateSeed()
                ProfileProxyManager.applyProfileProxy("", context)
                onReady()
            }
        } else {
            _isPrivateMode.value = true
            rotatePrivateSeed()
            ProfileProxyManager.applyProfileProxy("", context)
            onReady()
        }
    }

    /** Leaves private mode and clears the session (never a silent exit). */
    private fun exitPrivateMode() {
        if (!_isPrivateMode.value) return
        _isPrivateMode.value = false
        restoreProfileProxy()
        clearPrivateSessionAsync()
    }

    fun switchToNextProfile() {
        val list = profiles.value
        if (list.size <= 1) return
        val currentIndex = list.indexOfFirst { it.id == _currentProfileId.value }
        val nextIndex = if (currentIndex >= 0) (currentIndex + 1) % list.size else 0
        switchProfile(list[nextIndex].id)
    }

    fun switchToPrevProfile() {
        val list = profiles.value
        if (list.size <= 1) return
        val currentIndex = list.indexOfFirst { it.id == _currentProfileId.value }
        val prevIndex = if (currentIndex > 0) currentIndex - 1 else list.size - 1
        switchProfile(list[prevIndex].id)
    }

    fun togglePrivateMode() {
        if (!_isPrivateMode.value) {
            _activeTabId.value = ""
            _activeTabState.value = null
            enterPrivateMode {
                viewModelScope.launch {
                    val privTabs = privateTabs.value
                    if (privTabs.isEmpty()) {
                        createNewTab(profileId = "private_session", isPrivate = true)
                    } else {
                        val mostRecent = privTabs.maxByOrNull { it.lastAccessedAt } ?: privTabs.first()
                        selectTab(mostRecent.id)
                    }
                }
            }
        } else {
            _activeTabId.value = ""
            _activeTabState.value = null
            // Private browsing ends when the mode is left: discard its tabs
            // and isolated storage instead of resurrecting them later. Flip
            // the mode first so tab selection sees the normal tab list.
            exitPrivateMode()
            val normal = _normalTabs.value
            if (normal.isNotEmpty()) {
                val mostRecent = normal.maxByOrNull { it.lastAccessedAt } ?: normal.first()
                selectTab(mostRecent.id)
            } else {
                createNewTab(profileId = _currentProfileId.value, isPrivate = false)
            }
        }
        dismissSheet()
    }

    fun createNewProfile(
        displayName: String,
        iconName: String,
        colorHex: String,
        fingerprintPreset: String = "DEFAULT"
    ) {
        viewModelScope.launch {
            val newProfile = repository.createProfile(
                displayName = displayName,
                iconName = iconName,
                colorHex = colorHex,
                fingerprintPreset = fingerprintPreset,
                adBlockEnabled = isAdBlockEnabled.value,
                blockThirdPartyCookies = blockThirdPartyCookies.value,
                backgroundPlayEnabled = enableBackgroundPlay.value
            )
            repository.initializeDefaultShortcutsIfNeeded(newProfile.id)
            switchProfile(newProfile.id)
        }
    }

    fun updateProfile(profile: BrowserProfile) {
        // Editing a locked profile requires the same authentication as
        // opening it. (The edit dialog is gated too; this is defense in
        // depth for any other caller.)
        val existing = profiles.value.firstOrNull { it.id == profile.id }
        if (existing != null && isProfileLocked(profile.id)) {
            requestProfileAuth(existing, "edit") { performUpdateProfile(profile) }
            return
        }
        performUpdateProfile(profile)
    }

    private fun performUpdateProfile(profile: BrowserProfile) {
        viewModelScope.launch {
            val previous = profiles.value.firstOrNull { it.id == profile.id }
            val sanitized = profile.copy(
                customUserAgent = sanitizeUserAgent(profile.customUserAgent)
            )
            val ensuredProfile = if (sanitized.fingerprintSeed == 0L) {
                sanitized.copy(fingerprintSeed = repository.generateFingerprintSeed())
            } else {
                sanitized
            }
            // Never auto-unlock here: saving an edit used to mark the profile
            // unlocked, so anyone could edit a locked profile from the
            // manager and then open it without authentication. Unlocking
            // happens only through a successful keyguard prompt. If the lock
            // was just turned off, drop any stale unlock state.
            if (!ensuredProfile.requireDeviceAuth) {
                unlockedProfileIds.remove(ensuredProfile.id)
            }
            repository.updateProfile(ensuredProfile)
            if (_currentProfileId.value == ensuredProfile.id && !_isPrivateMode.value) {
                ProfileProxyManager.applyProfileProxy(ensuredProfile.proxyUrl, context)
            }
            val identityChanged = previous != null &&
                (previous.fingerprintPreset != ensuredProfile.fingerprintPreset ||
                    previous.customUserAgent != ensuredProfile.customUserAgent ||
                    previous.fingerprintSeed != ensuredProfile.fingerprintSeed ||
                    previous.webRtcProtectionEnabled != ensuredProfile.webRtcProtectionEnabled ||
                    previous.proxyUrl != ensuredProfile.proxyUrl)
            if (identityChanged && _currentProfileId.value == ensuredProfile.id) {
                // Wait until the profiles flow reflects the edit before
                // recreating WebViews, or the recreated WebView's first load
                // still uses the previous preset/UA/seed/WebRTC identity.
                withTimeoutOrNull(2_000) {
                    profiles.first { list ->
                        val updated = list.firstOrNull { it.id == ensuredProfile.id }
                        updated != null &&
                            updated.fingerprintPreset == ensuredProfile.fingerprintPreset &&
                            updated.customUserAgent == ensuredProfile.customUserAgent &&
                            updated.fingerprintSeed == ensuredProfile.fingerprintSeed &&
                            updated.webRtcProtectionEnabled == ensuredProfile.webRtcProtectionEnabled &&
                            updated.proxyUrl == ensuredProfile.proxyUrl
                    }
                }
                profileIdentityVersion.value += 1
            }
        }
    }

    fun deleteProfile(profileId: String) {
        if (profileId == WebViewProfileManager.DEFAULT_PROFILE_ID) return // Protect default profile
        val profile = profiles.value.firstOrNull { it.id == profileId }
        if (profile != null && isProfileLocked(profileId)) {
            requestProfileAuth(profile, "delete") { performDeleteProfile(profileId) }
            return
        }
        performDeleteProfile(profileId)
    }

    private fun performDeleteProfile(profileId: String) {
        unlockedProfileIds.remove(profileId)
        _recentlyClosedTabs.update { list -> list.filterNot { it.profileId == profileId } }
        viewModelScope.launch {
            repository.deleteProfile(profileId)
            if (_currentProfileId.value == profileId) {
                switchProfile(WebViewProfileManager.DEFAULT_PROFILE_ID)
            }
            // Let Compose dispose the profile's WebViews before asking WebKit to delete
            // the profile. If it is still open the manager clears it and retries next
            // launch, so the user's data is never left behind in either case.
            delay(600)
            WebViewProfileManager.deleteProfile(context, profileId)
        }
    }

    private fun activateTab(tab: BrowserTab, autoDismiss: Boolean) {
        setBarsVisible(true)
        _activeTabId.value = tab.id
        val navigation = navigationStates[tab.id]
        // Restored tabs are sanitized before display/load so tracking
        // parameters persisted by an older session do not ride along.
        val displayUrl = UrlSanitizer.sanitize(tab.url, stripTrackingParams.value)
        _activeTabState.value = ActiveTabState(
            id = tab.id,
            profileId = tab.profileId,
            url = displayUrl,
            title = tab.title.ifBlank { if (tab.url.isBlank()) "New Tab" else tab.url },
            faviconUrl = tab.faviconUrl,
            canGoBack = navigation?.first ?: false,
            canGoForward = navigation?.second ?: false,
            blockedCount = ContentBlocker.getBlockCountForTab(tab.id),
            isSecure = displayUrl.isBlank() || displayUrl == "about:blank" || UrlUtils.isHttps(displayUrl),
            isPrivate = tab.isPrivate,
            isDesktopMode = tab.isDesktopMode
        )
        if (_isFindInPageActive.value && _findQuery.value.isNotBlank()) {
            // Counts belong to the previous tab until this tab reports its
            // own; clear them and re-run the search on the newly active tab.
            _activeTabState.update { it?.copy(searchMatchCurrent = 0, searchMatchCount = 0) }
            val query = _findQuery.value
            viewModelScope.launch {
                _webViewActionEvent.emit(WebViewAction.FindAllAsync(query, targetTabId = tab.id))
            }
        }
        if (autoDismiss) dismissSheet()
    }

    fun createNewTab(
        url: String = "",
        profileId: String = if (_isPrivateMode.value) "private_session" else _currentProfileId.value,
        isPrivate: Boolean = _isPrivateMode.value,
        autoDismiss: Boolean = true,
        // Replacement tabs (close last / close all) pass the active id they
        // are replacing: if something else became active while the insert
        // was in flight (e.g. reopen-closed-tab), the blank replacement
        // must not steal focus back.
        activateOnlyIfActiveTabId: String? = null
    ) {
        val cleanUrl = UrlSanitizer.sanitize(url, stripTrackingParams.value)
        viewModelScope.launch {
            val tabId = UUID.randomUUID().toString()
            val newTab = BrowserTab(
                id = tabId,
                profileId = profileId,
                url = cleanUrl,
                title = if (cleanUrl.isBlank()) "New Tab" else cleanUrl,
                isPrivate = isPrivate
            )
            repository.saveTab(newTab)
            // Activate from the inserted value rather than waiting for Room's Flow
            // emission; this keeps the new-tab action visually immediate.
            if (activateOnlyIfActiveTabId == null ||
                _activeTabId.value == activateOnlyIfActiveTabId
            ) {
                activateTab(newTab, autoDismiss)
            }
        }
    }

    fun selectTab(tabId: String, autoDismiss: Boolean = true) {
        val tab = currentTabs.value.find { it.id == tabId }
            ?: BrowserTab(
                id = tabId,
                profileId = if (_isPrivateMode.value) "private_session" else _currentProfileId.value,
                url = "",
                title = "New Tab",
                isPrivate = _isPrivateMode.value
            )
        activateTab(tab, autoDismiss)
        // Persist last-accessed so restart restores this tab. Order is by
        // creation (rowid), so this never makes the tab jump in the list.
        viewModelScope.launch {
            repository.updateTabLastAccessed(tabId, System.currentTimeMillis())
        }
    }

    /**
     * Brings the tab that currently owns the media session to the front (used when the media
     * notification or lock screen player is tapped). Tabs of another profile are ignored so a
     * background media session can never switch the user's profile unexpectedly.
     */
    fun openMediaTab(tabId: String) {
        if (tabId.isBlank()) return
        if (!tabsRestored) {
            pendingMediaTabId = tabId
            return
        }
        if (currentTabs.value.any { it.id == tabId }) {
            selectTab(tabId, autoDismiss = false)
            return
        }
        // Media tab may live in the other mode's list; switch mode to reach it
        // instead of dropping the notification tap.
        val inPrivate = privateTabs.value.any { it.id == tabId }
        val inNormal = _normalTabs.value.any { it.id == tabId }
        when {
            inPrivate && !_isPrivateMode.value -> {
                _isPrivateMode.value = true
                privateTabs.value.firstOrNull { it.id == tabId }?.let { activateTab(it, autoDismiss = false) }
            }
            inNormal && _isPrivateMode.value -> {
                _isPrivateMode.value = false
                _normalTabs.value.firstOrNull { it.id == tabId }?.let { activateTab(it, autoDismiss = false) }
            }
            else -> Unit // Unknown tab (closed / other profile): ignore.
        }
    }

    /**
     * Entry point for VIEW / SEND / WEB_SEARCH intents. External links never
     * open inside a private session: while private they open in a new normal
     * tab. Before tab restore completes the request is queued (see above).
     */
    fun openExternalUrl(input: String) {
        val trimmed = input.trim()
        if (trimmed.isBlank()) return
        if (!tabsRestored) {
            pendingExternalInput = trimmed
            return
        }
        val parsed = UrlUtils.parseInputToUrl(trimmed, searchEngine.value)
        if (_isPrivateMode.value) {
            openLinkInNewTab(url = parsed, openInBackground = false, isPrivate = false)
        } else if (_activeTabId.value.isBlank() ||
            _activeTabState.value?.url.isNullOrBlank() ||
            _activeTabState.value?.url == "about:blank"
        ) {
            navigateTo(trimmed)
        } else {
            openLinkInNewTab(url = parsed, openInBackground = false, isPrivate = false)
        }
    }

    private fun pushClosedTabForUndo(tab: BrowserTab) {
        if (tab.isPrivate) return
        if (tab.url.isBlank() || tab.url == "about:blank") return
        _recentlyClosedTabs.update { existing ->
            // Cap is per profile: closing tabs in one profile must not evict
            // another profile's undo history.
            val sameProfile = (listOf(tab) + existing.filter {
                it.profileId == tab.profileId && it.id != tab.id
            }).take(10)
            val otherProfiles = existing.filter { it.profileId != tab.profileId }
            sameProfile + otherProfiles
        }
    }

    /** Batch push for close-all: reopen restores in original tab order. */
    private fun pushClosedTabsForUndo(tabs: List<BrowserTab>) {
        val eligible = tabs.filter {
            !it.isPrivate && it.url.isNotBlank() && it.url != "about:blank"
        }
        if (eligible.isEmpty()) return
        _recentlyClosedTabs.update { existing ->
            val profileIds = eligible.map { it.profileId }.toSet()
            val keptOthers = existing.filter { it.profileId !in profileIds }
            // Per profile, batch first (original order), then older entries.
            val merged = profileIds.flatMap { profileId ->
                val batch = eligible.filter { it.profileId == profileId }
                val older = existing.filter {
                    it.profileId == profileId && batch.none { b -> b.id == it.id }
                }
                (batch + older).take(10)
            }
            merged + keptOthers
        }
    }

    fun reopenLastClosedTab() {
        if (_isPrivateMode.value) return
        val profileId = _currentProfileId.value
        val candidate = _recentlyClosedTabs.value.firstOrNull { it.profileId == profileId } ?: return
        _recentlyClosedTabs.update { list -> list.filterNot { it.id == candidate.id } }

        viewModelScope.launch {
            val restoredTab = candidate.copy(
                id = UUID.randomUUID().toString(),
                url = UrlSanitizer.sanitize(candidate.url, stripTrackingParams.value),
                lastAccessedAt = System.currentTimeMillis(),
                isPrivate = false
            )
            repository.saveTab(restoredTab)
            activateTab(restoredTab, autoDismiss = false)
        }
    }

    private fun clearTabRuntimeState(tabId: String) {
        navigationStates.remove(tabId)
        recordedHistoryUrls.remove(tabId)
        latestUrlByTab.remove(tabId)
        latestTitleByTab.remove(tabId)
        lastFinishedUrlByTab.remove(tabId)
        loadingTabs.remove(tabId)
        forceHistoryOnFinish.remove(tabId)
        historyRecordJobs.remove(tabId)?.cancel()
        httpsFallbackUrls.remove(tabId)
        failedMainFrameUrls.remove(tabId)
        ContentBlocker.resetTabBlockCount(tabId)
    }

    fun closeTab(tabId: String) {
        viewModelScope.launch {
            val allTabs = currentTabs.value
            val closedIndex = allTabs.indexOfFirst { it.id == tabId }
            val closedTab = allTabs.getOrNull(closedIndex)
            if (closedTab != null) {
                // Capture latest live URL/title if closing the currently active tab
                val liveTab = if (_activeTabState.value?.id == tabId) {
                    val state = _activeTabState.value!!
                    closedTab.copy(
                        url = state.url.ifBlank { closedTab.url },
                        title = state.title.ifBlank { closedTab.title },
                        isDesktopMode = state.isDesktopMode
                    )
                } else {
                    closedTab
                }
                pushClosedTabForUndo(liveTab)
            }
            repository.deleteTab(tabId)
            clearTabRuntimeState(tabId)
            navigationStates.remove(tabId)
            recordedHistoryUrls.remove(tabId)
            httpsFallbackUrls.remove(tabId)
            failedMainFrameUrls.remove(tabId)
            ContentBlocker.resetTabBlockCount(tabId)
            findResultsByTab.remove(tabId)
            try {
                if (com.sky.browser.media.MediaSessionManager.activeMediaTabId.value == tabId) {
                    com.sky.browser.media.MediaSessionManager.onMediaEnded(context, tabId)
                }
            } catch (e: Throwable) { }
            val remaining = allTabs.filter { it.id != tabId }
            if (remaining.isNotEmpty()) {
                if (_activeTabId.value == tabId) {
                    val nextIndex = (if (closedIndex >= 0) closedIndex else 0)
                        .coerceAtMost(remaining.size - 1)
                    selectTab(remaining[nextIndex].id, autoDismiss = false)
                }
            } else {
                // Closing the last tab leaves a fresh home tab in the same
                // profile/mode instead of a blank, tab-less browser.
                val wasPrivate = closedTab?.isPrivate ?: _isPrivateMode.value
                val profileId = closedTab?.profileId
                    ?: if (wasPrivate) "private_session" else _currentProfileId.value
                createNewTab(
                    profileId = profileId,
                    isPrivate = wasPrivate,
                    autoDismiss = false,
                    activateOnlyIfActiveTabId = tabId
                )
            }
        }
    }

    fun closeAllTabs() {
        viewModelScope.launch {
            val wasPrivate = _isPrivateMode.value
            if (!wasPrivate) {
                pushClosedTabsForUndo(currentTabs.value)
            }
            try {
                com.sky.browser.media.MediaSessionManager.stopPlayback(context)
            } catch (e: Throwable) { }
            val profileId = if (wasPrivate) "private_session" else _currentProfileId.value
            repository.clearTabsForProfile(profileId, wasPrivate)
            navigationStates.clear()
            recordedHistoryUrls.clear()
            latestUrlByTab.clear()
            latestTitleByTab.clear()
            lastFinishedUrlByTab.clear()
            loadingTabs.clear()
            forceHistoryOnFinish.clear()
            historyRecordJobs.values.forEach { it.cancel() }
            historyRecordJobs.clear()
            httpsFallbackUrls.clear()
            failedMainFrameUrls.clear()
            if (wasPrivate) {
                // Closing all private tabs ends the session's storage too;
                // the replacement tab starts from a clean jar.
                privateGeneration.incrementAndGet()
                pendingPrivateClearJob?.cancel()
                pendingPrivateClearJob = null
                repository.deleteDownloadRecordsOnly(WebViewProfileManager.PRIVATE_PROFILE_ID)
                privacyManager.cleanPrivateSessionData()
            }
            _activeTabId.value = ""
            _activeTabState.value = null
            createNewTab(
                profileId = profileId,
                isPrivate = wasPrivate,
                autoDismiss = false,
                activateOnlyIfActiveTabId = ""
            )
        }
    }

    fun navigateTo(input: String) {
        setBarsVisible(true)
        val rawParsedUrl = UrlUtils.parseInputToUrl(input, searchEngine.value)
        val parsedUrl = UrlSanitizer.sanitize(rawParsedUrl, stripTrackingParams.value)
        val secureUrl = UrlUtils.applyHttpsMode(parsedUrl, httpsMode.value)
        if (secureUrl == null) {
            Toast.makeText(context, "HTTPS-only mode blocked this insecure address", Toast.LENGTH_SHORT).show()
            return
        }
        if (secureUrl.isNotBlank()) {
            var tabId = _activeTabId.value
            if (tabId.isBlank()) {
                tabId = UUID.randomUUID().toString()
                _activeTabId.value = tabId
            }

            // A new explicit navigation is a fresh visit even when its URL
            // matches the previous page (for example after returning home).
            recordedHistoryUrls.remove(tabId)
            val originalHttpUrl = parsedUrl.takeIf {
                httpsMode.value == HttpsMode.PREFER_HTTPS &&
                    it.startsWith("http://", ignoreCase = true)
            }
            if (originalHttpUrl != null && originalHttpUrl != secureUrl) {
                httpsFallbackUrls[tabId] = originalHttpUrl
            } else {
                httpsFallbackUrls.remove(tabId)
            }
            failedMainFrameUrls.remove(tabId)

            val curState = _activeTabState.value
            if (curState == null || curState.id != tabId) {
                _activeTabState.value = ActiveTabState(
                    id = tabId,
                    profileId = if (_isPrivateMode.value) "private_session" else _currentProfileId.value,
                    url = secureUrl,
                    title = secureUrl,
                    isSecure = UrlUtils.isHttps(secureUrl),
                    blockedCount = 0,
                    isPrivate = _isPrivateMode.value,
                    isLoading = true,
                    progress = 10,
                    canGoBack = false,
                    canGoForward = false
                )
            } else {
                _activeTabState.update {
                    it?.copy(
                        url = secureUrl,
                        title = secureUrl,
                        isSecure = UrlUtils.isHttps(secureUrl),
                        blockedCount = 0,
                        progress = 10,
                        isLoading = true,
                        canGoBack = false,
                        canGoForward = false,
                        searchMatchCurrent = 0,
                        searchMatchCount = 0
                    )
                }
            }
            viewModelScope.launch {
                _webViewActionEvent.emit(WebViewAction.LoadUrl(secureUrl, targetTabId = tabId))
                val cur = currentTabs.value.find { it.id == tabId }
                if (cur != null) {
                    repository.saveTab(cur.copy(url = secureUrl))
                } else {
                    repository.saveTab(
                        BrowserTab(
                            id = tabId,
                            profileId = if (_isPrivateMode.value) "private_session" else _currentProfileId.value,
                            url = secureUrl,
                            title = secureUrl,
                            isPrivate = _isPrivateMode.value
                        )
                    )
                }
            }
        }
    }

    fun reload() {
        setBarsVisible(true)
        val tabId = _activeTabId.value
        if (tabId.isNotBlank()) {
            // An explicit reload counts as a fresh visit once it finishes.
            forceHistoryOnFinish.add(tabId)
            viewModelScope.launch {
                val failedUrl = failedMainFrameUrls[tabId]
                if (!failedUrl.isNullOrBlank()) {
                    failedMainFrameUrls.remove(tabId)
                    _webViewActionEvent.emit(WebViewAction.LoadUrl(failedUrl, targetTabId = tabId))
                } else {
                    _webViewActionEvent.emit(WebViewAction.Reload(targetTabId = tabId))
                }
            }
        }
    }

    fun stopLoading() {
        val tabId = _activeTabId.value
        if (tabId.isNotBlank()) {
            viewModelScope.launch { _webViewActionEvent.emit(WebViewAction.StopLoading(targetTabId = tabId)) }
        }
    }

    fun goBack() {
        setBarsVisible(true)
        val tabId = _activeTabId.value
        if (tabId.isNotBlank()) {
            viewModelScope.launch { _webViewActionEvent.emit(WebViewAction.GoBack(targetTabId = tabId)) }
        }
    }

    fun goForward() {
        setBarsVisible(true)
        val tabId = _activeTabId.value
        if (tabId.isNotBlank()) {
            viewModelScope.launch { _webViewActionEvent.emit(WebViewAction.GoForward(targetTabId = tabId)) }
        }
    }

    fun goHome() {
        setBarsVisible(true)
        val tabId = _activeTabId.value
        recordedHistoryUrls.remove(tabId)
        failedMainFrameUrls.remove(tabId)
        httpsFallbackUrls.remove(tabId)
        _activeTabState.update { it?.copy(url = "", title = "New Tab", progress = 0, isLoading = false) }
        if (tabId.isNotBlank()) {
            viewModelScope.launch {
                _webViewActionEvent.emit(WebViewAction.StopLoading(targetTabId = tabId))
                _webViewActionEvent.emit(WebViewAction.LoadUrl("about:blank", targetTabId = tabId))
                val cur = currentTabs.value.find { it.id == tabId }
                if (cur != null) {
                    repository.saveTab(cur.copy(url = "", title = "New Tab"))
                }
            }
        }
    }

    fun toggleDesktopMode() {
        val tabId = _activeTabId.value
        val newDesktop = !(_activeTabState.value?.isDesktopMode ?: false)
        _activeTabState.update { it?.copy(isDesktopMode = newDesktop) }
        viewModelScope.launch {
            _webViewActionEvent.emit(WebViewAction.SetDesktopMode(newDesktop, targetTabId = tabId))
            val cur = currentTabs.value.find { it.id == tabId }
            if (cur != null) {
                repository.saveTab(cur.copy(isDesktopMode = newDesktop))
            }
        }
    }

    fun startFindInPage() {
        setBarsVisible(true)
        _isFindInPageActive.value = true
        _findQuery.value = ""
        _activeTabState.update {
            it?.copy(
                searchMatchCurrent = 0,
                searchMatchCount = 0
            )
        }
    }

    fun closeFindInPage() {
        val tabId = _activeTabId.value
        _isFindInPageActive.value = false
        _findQuery.value = ""
        _activeTabState.update {
            it?.copy(
                searchMatchCurrent = 0,
                searchMatchCount = 0
            )
        }
        viewModelScope.launch { _webViewActionEvent.emit(WebViewAction.ClearFindMatches(targetTabId = tabId)) }
    }

    fun setFindQuery(query: String) {
        val tabId = _activeTabId.value
        _findQuery.value = query
        if (query.isBlank()) {
            _activeTabState.update {
                it?.copy(
                    searchMatchCurrent = 0,
                    searchMatchCount = 0
                )
            }
            viewModelScope.launch { _webViewActionEvent.emit(WebViewAction.ClearFindMatches(targetTabId = tabId)) }
        } else {
            viewModelScope.launch { _webViewActionEvent.emit(WebViewAction.FindAllAsync(query, targetTabId = tabId)) }
        }
    }

    fun findNext(forward: Boolean) {
        val tabId = _activeTabId.value
        viewModelScope.launch { _webViewActionEvent.emit(WebViewAction.FindNext(forward, targetTabId = tabId)) }
    }

    fun onFindMatchResult(tabId: String, activeMatchOrdinal: Int, numberOfMatches: Int) {
        val current = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0
        findResultsByTab[tabId] = current to numberOfMatches
        if (tabId != _activeTabId.value) return
        _activeTabState.update {
            it?.copy(searchMatchCurrent = current, searchMatchCount = numberOfMatches)
        }
    }

    // Callbacks from WebView
    fun onPageStarted(tabId: String, url: String) {
        if (tabId == _activeTabId.value) {
            setBarsVisible(true)
        }
        failedMainFrameUrls.remove(tabId)
        if (url == httpsFallbackUrls[tabId]) {
            // We are now loading the explicit HTTP fallback; do not try HTTPS
            // again if this request also fails.
            httpsFallbackUrls.remove(tabId)
        }
        if (url.isBlank() || url == "about:blank") {
            recordedHistoryUrls.remove(tabId)
            latestUrlByTab.remove(tabId)
            loadingTabs.remove(tabId)
            if (tabId == _activeTabId.value) {
                _activeTabState.update { it?.copy(isLoading = false, progress = 0) }
            }
            return
        }
        loadingTabs.add(tabId)
        latestUrlByTab[tabId] = url
        onUrlChanged(tabId, url)
        if (tabId == _activeTabId.value) {
            _activeTabState.update {
                it?.copy(
                    title = url,
                    isLoading = true,
                    progress = it.progress.coerceIn(15, 90)
                )
            }
        }
    }

    fun onPageFinished(tabId: String, url: String, title: String? = null) {
        if (url.startsWith("https://", ignoreCase = true)) {
            httpsFallbackUrls.remove(tabId)
        }
        loadingTabs.remove(tabId)
        if (url.isNotBlank() && url != "about:blank") {
            lastFinishedUrlByTab[tabId] = url
            latestUrlByTab[tabId] = url
            if (!title.isNullOrBlank() && title != "about:blank") {
                latestTitleByTab[tabId] = title
            }
            // Record on page-finished (paired with the best known title),
            // not only when a title callback happens to fire.
            scheduleHistoryRecord(tabId, url)
        }
        if (tabId == _activeTabId.value) {
            _activeTabState.update {
                it?.copy(
                    isLoading = false,
                    progress = 100
                )
            }
        }
    }

    /**
     * Prefer HTTPS is an upgrade attempt, not a hard HTTPS-only policy. If the
     * upgraded request fails for a transport/TLS reason, retry the original HTTP
     * address once. The caller performs the actual WebView load.
     */
    fun getHttpsFallbackUrl(
        tabId: String,
        failingUrl: String,
        errorCode: Int,
        description: String
    ): String? {
        if (!failingUrl.startsWith("https://", ignoreCase = true)) return null
        val isRetryable = errorCode in setOf(-1, -6, -7, -8, -11) ||
            description.contains("SSL", ignoreCase = true) ||
            description.contains("CONNECTION", ignoreCase = true) ||
            description.contains("TIMED_OUT", ignoreCase = true)
        if (!isRetryable) return null
        return httpsFallbackUrls.remove(tabId)
    }

    fun onPageLoadError(tabId: String, failingUrl: String? = null) {
        failingUrl?.takeIf { it.isNotBlank() }?.let { failedMainFrameUrls[tabId] = it }
        if (tabId == _activeTabId.value) {
            _activeTabState.update {
                it?.copy(
                    isLoading = false,
                    progress = 100
                )
            }
        }
    }

    fun onUrlChanged(tabId: String, url: String, fromHistoryUpdate: Boolean = false) {
        if (url.isBlank() || url == "about:blank") return
        val previousUrl = latestUrlByTab.put(tabId, url)
        val isSec = UrlUtils.isHttps(url)
        val blocked = ContentBlocker.getBlockCountForTab(tabId)

        if (tabId == _activeTabId.value) {
            val curState = _activeTabState.value
            if (curState?.url != url || curState.isSecure != isSec || curState.blockedCount != blocked) {
                _activeTabState.update {
                    it?.copy(url = url, isSecure = isSec, blockedCount = blocked)
                }
            }
        }
        viewModelScope.launch {
            val cur = currentTabs.value.find { it.id == tabId } ?: repository.getTab(tabId)
            if (cur != null && cur.url != url) {
                // No lastAccessedAt bump: navigation must not reorder tabs
                // or steal the restart-restore slot from the selected tab.
                repository.saveTab(cur.copy(url = url))
            }
        }
        // SPA route change: URL changed via history API after the page had
        // finished loading, with no new page load in progress. Record it
        // (debounced, so the SPA's title update pairs with the new URL).
        if (fromHistoryUpdate && url != previousUrl &&
            !loadingTabs.contains(tabId) &&
            lastFinishedUrlByTab[tabId] != null &&
            lastFinishedUrlByTab[tabId] != url
        ) {
            lastFinishedUrlByTab[tabId] = url
            scheduleHistoryRecord(tabId, url)
        }
    }

    fun onTitleChanged(tabId: String, title: String, pageUrl: String? = null) {
        if (title.isBlank() || title == "about:blank") return
        // Pair the title with the URL the WebView reports for it, not with
        // whatever URL the tab state happens to hold (title/URL race on
        // fast navigations and SPA route changes).
        val url = pageUrl?.takeIf { it.isNotBlank() && it != "about:blank" }
            ?: latestUrlByTab[tabId]
            ?: if (tabId == _activeTabId.value) _activeTabState.value?.url else null
        if (!url.isNullOrBlank()) {
            latestUrlByTab[tabId] = url
            latestTitleByTab[tabId] = title
        }
        if (tabId == _activeTabId.value) {
            val curState = _activeTabState.value
            if (curState?.title != title) {
                _activeTabState.update { it?.copy(title = title) }
            }
        }
        viewModelScope.launch {
            val cur = currentTabs.value.find { it.id == tabId } ?: repository.getTab(tabId)
            if (cur != null && cur.title != title) {
                repository.saveTab(cur.copy(title = title))
            }
        }
        if (!url.isNullOrBlank()) {
            scheduleHistoryRecord(tabId, url)
        }
    }

    /**
     * Debounced history recording: page-finished, title, and SPA callbacks
     * for one navigation collapse into a single visit with the final
     * URL+title pair. A repeat of the last recorded URL is skipped unless
     * it was an explicit reload.
     */
    private fun scheduleHistoryRecord(tabId: String, url: String) {
        if (url.isBlank() || url == "about:blank" ||
            url.startsWith("data:") || url.startsWith("blob:") || url.startsWith("file:")
        ) {
            return
        }
        historyRecordJobs.remove(tabId)?.cancel()
        historyRecordJobs[tabId] = viewModelScope.launch {
            delay(400)
            // A newer navigation superseded this one while debouncing.
            if (latestUrlByTab[tabId] != url) return@launch
            val force = forceHistoryOnFinish.remove(tabId)
            if (!force && recordedHistoryUrls[tabId] == url) return@launch
            val cur = currentTabs.value.find { it.id == tabId } ?: repository.getTab(tabId)
                ?: return@launch
            if (cur.isPrivate) return@launch
            // Claim before writing so concurrent callbacks cannot double-record.
            val previous = recordedHistoryUrls.put(tabId, url)
            if (!force && previous == url) return@launch
            val title = latestTitleByTab[tabId]?.takeIf { it.isNotBlank() }
                ?: cur.title.takeIf { it.isNotBlank() && it != "New Tab" }
                ?: UrlUtils.extractDomain(url).ifBlank { url }
            repository.recordHistory(
                profileId = cur.profileId,
                title = title,
                url = url,
                isPrivate = false
            )
        }
    }

    /** Persists the tab's favicon URL (origin /favicon.ico) on icon load. */
    fun onFaviconLoaded(tabId: String, pageUrl: String?) {
        if (pageUrl.isNullOrBlank()) return
        if (!pageUrl.startsWith("http://", ignoreCase = true) &&
            !pageUrl.startsWith("https://", ignoreCase = true)
        ) {
            return
        }
        val uri = runCatching { pageUrl.toUri() }.getOrNull() ?: return
        val host = uri.host ?: return
        val faviconUrl = buildString {
            append(uri.scheme).append("://").append(host)
            if (uri.port > 0) append(':').append(uri.port)
            append("/favicon.ico")
        }
        if (tabId == _activeTabId.value) {
            _activeTabState.update { it?.copy(faviconUrl = faviconUrl) }
        }
        viewModelScope.launch {
            val cur = currentTabs.value.find { it.id == tabId } ?: repository.getTab(tabId)
            if (cur != null && cur.faviconUrl != faviconUrl) {
                repository.saveTab(cur.copy(faviconUrl = faviconUrl))
            }
        }
    }

    fun onProgressChanged(tabId: String, progress: Int) {
        if (tabId != _activeTabId.value) return
        val curState = _activeTabState.value ?: return
        // If on Home or about:blank, keep loading disabled
        if (curState.url.isBlank() || curState.url == "about:blank") {
            if (curState.isLoading || curState.progress != 0) {
                _activeTabState.update { it?.copy(isLoading = false, progress = 0) }
            }
            return
        }

        if (progress >= 100) {
            if (curState.isLoading || curState.progress != 100) {
                _activeTabState.update { it?.copy(isLoading = false, progress = 100) }
            }
        } else if (curState.isLoading) {
            // Only update progress increment while a real page load is active
            if (curState.progress != progress) {
                _activeTabState.update { it?.copy(progress = progress) }
            }
        }
    }

    fun onNavigationStateChanged(tabId: String, canGoBack: Boolean, canGoForward: Boolean) {
        navigationStates[tabId] = canGoBack to canGoForward
        if (tabId != _activeTabId.value) return
        val curState = _activeTabState.value ?: return
        if (curState.canGoBack == canGoBack && curState.canGoForward == canGoForward) {
            return
        }
        _activeTabState.update {
            it?.copy(canGoBack = canGoBack, canGoForward = canGoForward)
        }
    }

    fun onBlockerHit(tabId: String) {
        val count = ContentBlocker.getBlockCountForTab(tabId)
        if (_activeTabId.value == tabId) {
            _activeTabState.update { it?.copy(blockedCount = count) }
        }
    }

    // Bookmark Toggle
    fun toggleBookmarkCurrentUrl() {
        val tab = _activeTabState.value ?: return
        val url = tab.url
        if (url.isBlank() || url == "about:blank") return

        viewModelScope.launch {
            // A deliberate bookmark from a private tab is still useful in the
            // normal bookmark collection. Never persist it under the ephemeral
            // private_session profile where it would become inaccessible.
            val bookmarkProfileId = if (tab.isPrivate) _currentProfileId.value else tab.profileId
            val isBm = repository.isBookmarked(bookmarkProfileId, url)
            if (isBm) {
                val normalized = BookmarkExportHelper.normalizeUrlForDedupe(url)
                val currentBm = bookmarks.value.find {
                    BookmarkExportHelper.normalizeUrlForDedupe(it.url) == normalized
                }
                if (currentBm != null) {
                    repository.deleteBookmark(currentBm)
                    Toast.makeText(context, "Bookmark removed", Toast.LENGTH_SHORT).show()
                }
            } else {
                repository.addBookmark(bookmarkProfileId, tab.title.ifBlank { url }, url)
                Toast.makeText(context, "Bookmark added", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun deleteBookmark(bookmark: Bookmark) {
        viewModelScope.launch {
            repository.deleteBookmark(bookmark)
        }
    }

    fun updateBookmark(bookmark: Bookmark) {
        // Plain text must not silently become a search URL in bookmarks.
        val validatedUrl = UrlUtils.validateBookmarkUrl(bookmark.url)
        if (validatedUrl == null) {
            Toast.makeText(context, "Enter a valid URL (e.g. example.com)", Toast.LENGTH_SHORT).show()
            return
        }
        viewModelScope.launch {
            val updated = repository.updateBookmark(bookmark.copy(url = validatedUrl))
            Toast.makeText(
                context,
                if (updated) "Bookmark updated"
                else "Another bookmark already uses this URL",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    fun printCurrentPage() {
        val tabId = _activeTabId.value
        val tab = _activeTabState.value
        if (tabId.isBlank() || tab == null || tab.url.isBlank() || tab.url == "about:blank") return
        val docName = tab.title.takeIf { it.isNotBlank() && it != "New Tab" }
            ?: UrlUtils.extractDomain(tab.url).ifBlank { "Sky_Page" }
        viewModelScope.launch {
            _webViewActionEvent.emit(
                WebViewAction.PrintPage(
                    documentName = docName,
                    targetTabId = tabId
                )
            )
        }
    }

    fun saveCurrentPageOffline() {
        val tabId = _activeTabId.value
        val tab = _activeTabState.value
        if (tabId.isBlank() || tab == null || tab.url.isBlank() || tab.url == "about:blank") return
        if (tab.isPrivate || _isPrivateMode.value) {
            Toast.makeText(
                context,
                "Saving offline pages is disabled in private mode",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        // Attribute to the originating tab: a private tab's offline archive
        // is recorded under private_session, never the normal profile.
        val profileId = if (tab.isPrivate) {
            WebViewProfileManager.PRIVATE_PROFILE_ID
        } else {
            tab.profileId.ifBlank { _currentProfileId.value }
        }
        val archiveDir = java.io.File(java.io.File(context.filesDir, "offline_pages"), profileId).apply { mkdirs() }
        val baseTitle = (tab.title.takeIf { it.isNotBlank() && it != "New Tab" }
            ?: UrlUtils.extractDomain(tab.url).ifBlank { "page" })
            .replace(Regex("[^a-zA-Z0-9._-]+"), "_")
            .trim('_')
            .take(48)
            .ifBlank { "saved_page" }
        val filename = "${baseTitle}_${System.currentTimeMillis() / 1000}.mht"
        val destFile = java.io.File(archiveDir, filename)
        val sourceUrl = tab.url

        viewModelScope.launch {
            _webViewActionEvent.emit(
                WebViewAction.SaveOfflineArchive(
                    destinationPath = destFile.absolutePath,
                    onResult = { savedPath ->
                        if (!savedPath.isNullOrBlank()) {
                            val savedFile = java.io.File(savedPath)
                            val fileUri = Uri.fromFile(savedFile).toString()
                            viewModelScope.launch {
                                repository.recordDownload(
                                    profileId = profileId,
                                    url = sourceUrl,
                                    filename = savedFile.name,
                                    mimeType = "multipart/related",
                                    sizeBytes = savedFile.length(),
                                    uri = fileUri,
                                    status = "COMPLETED"
                                )
                                Toast.makeText(
                                    context,
                                    "Saved offline page (${savedFile.name}) — tap in Downloads to open",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        } else {
                            Toast.makeText(context, "Unable to save offline archive for this page", Toast.LENGTH_SHORT).show()
                        }
                    },
                    targetTabId = tabId
                )
            )
        }
    }

    fun shareCurrentPage() {
        val tab = _activeTabState.value ?: return
        val rawUrl = tab.url
        if (rawUrl.isBlank() || rawUrl == "about:blank") return
        val cleanShareUrl = UrlSanitizer.sanitize(rawUrl, stripTrackingParams.value)
        try {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                if (tab.title.isNotBlank() && tab.title != rawUrl) {
                    putExtra(Intent.EXTRA_SUBJECT, tab.title)
                }
                putExtra(Intent.EXTRA_TEXT, cleanShareUrl)
            }
            val chooser = Intent.createChooser(shareIntent, "Share page").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Toast.makeText(context, "Unable to share link", Toast.LENGTH_SHORT).show()
        }
    }

    fun addCurrentPageToHomeScreen() {
        val tab = _activeTabState.value ?: return
        val rawUrl = tab.url
        if (rawUrl.isBlank() || rawUrl == "about:blank") return
        val cleanUrl = UrlSanitizer.sanitize(rawUrl, stripTrackingParams.value)
        val label = tab.title.takeIf { it.isNotBlank() && it != rawUrl }
            ?: UrlUtils.extractDomain(cleanUrl).ifBlank { "Website" }

        try {
            val launchIntent = Intent(Intent.ACTION_VIEW, cleanUrl.toUri()).apply {
                setPackage(context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val shortcutId = "web_" + cleanUrl.hashCode().toUInt().toString(16)
            val shortcut = androidx.core.content.pm.ShortcutInfoCompat.Builder(context, shortcutId)
                .setShortLabel(label.take(24))
                .setLongLabel(label.take(48))
                .setIcon(androidx.core.graphics.drawable.IconCompat.createWithResource(context, com.sky.browser.R.mipmap.ic_launcher))
                .setIntent(launchIntent)
                .build()

            if (androidx.core.content.pm.ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
                val requested = androidx.core.content.pm.ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
                if (!requested) {
                    Toast.makeText(context, "Home screen shortcuts are disabled by your launcher", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(context, "Your launcher does not support pinned shortcuts", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(context, "Unable to add shortcut: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    fun exportBookmarksHtml(profileName: String = "Sky"): String {
        return BookmarkExportHelper.exportToNetscapeHtml(bookmarks.value, profileName)
    }

    /**
     * Imports bookmarks off the main thread. [onComplete] receives the
     * number of NEW bookmarks added (duplicates excluded), or -1 when the
     * file exceeds the size cap.
     */
    fun importBookmarks(rawContent: String, targetProfileId: String = _currentProfileId.value, onComplete: (Int) -> Unit) {
        if (rawContent.length > MAX_BOOKMARK_IMPORT_CHARS) {
            onComplete(-1)
            return
        }
        viewModelScope.launch {
            val count = withContext(Dispatchers.IO) {
                val parsed = BookmarkExportHelper.parseBookmarks(rawContent, targetProfileId)
                repository.importBookmarks(parsed)
            }
            onComplete(count)
        }
    }

    fun deleteHistoryItem(id: Long) {
        viewModelScope.launch {
            repository.deleteHistoryItem(id)
        }
    }

    fun clearAllHistory() {
        viewModelScope.launch {
            repository.clearHistoryForProfile(_currentProfileId.value)
            recordedHistoryUrls.clear()
            _recentlyClosedTabs.update { list -> list.filterNot { it.profileId == _currentProfileId.value } }
            Toast.makeText(context, "History cleared", Toast.LENGTH_SHORT).show()
        }
    }

    fun deleteDownloadItem(id: Long) {
        viewModelScope.launch {
            repository.deleteDownloadItem(id)
            _downloadProgress.update { it - id }
        }
    }

    /**
     * Cancels an in-progress download (removes it from DownloadManager and
     * deletes the record). Distinct from deleting a completed download,
     * which removes the finished file.
     */
    fun cancelDownloadItem(id: Long) {
        viewModelScope.launch {
            repository.deleteDownloadItem(id)
            _downloadProgress.update { it - id }
            Toast.makeText(context, "Download cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    /** Synchronizes Sky's download history with Android DownloadManager. */
    fun refreshDownloadStates() {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return
        val items = downloads.value.filter { it.fileUri?.startsWith("content:") == true }
        if (items.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            val progress = HashMap<Long, DownloadProgressInfo>()
            items.forEach { item ->
                val downloadId = runCatching {
                    ContentUris.parseId(item.fileUri!!.toUri())
                }.getOrNull() ?: return@forEach

                var nextStatus: String? = null
                var nextUri = item.fileUri
                var nextSize = item.fileSizeBytes
                manager.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                    if (!cursor.moveToFirst()) {
                        nextStatus = "FAILED"
                    } else {
                        val statusIndex = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                        val sizeIndex = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                        val downloadedIndex = cursor.getColumnIndex(
                            DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR
                        )
                        val totalBytes = if (sizeIndex >= 0) cursor.getLong(sizeIndex) else -1L
                        val downloadedBytes = if (downloadedIndex >= 0) {
                            cursor.getLong(downloadedIndex).coerceAtLeast(0L)
                        } else {
                            0L
                        }
                        if (totalBytes > 0) nextSize = totalBytes
                        when (cursor.getInt(statusIndex)) {
                            DownloadManager.STATUS_SUCCESSFUL -> {
                                val localUri = manager.getUriForDownloadedFile(downloadId)
                                if (localUri == null) {
                                    nextStatus = "FAILED"
                                } else {
                                    nextStatus = "COMPLETED"
                                    nextUri = localUri.toString()
                                }
                            }
                            DownloadManager.STATUS_FAILED -> nextStatus = "FAILED"
                            DownloadManager.STATUS_PAUSED -> {
                                nextStatus = "PAUSED"
                                progress[item.id] = DownloadProgressInfo(
                                    percent = percentOf(downloadedBytes, totalBytes),
                                    downloadedBytes = downloadedBytes,
                                    totalBytes = totalBytes.coerceAtLeast(0L),
                                    isPaused = true
                                )
                            }
                            DownloadManager.STATUS_PENDING,
                            DownloadManager.STATUS_RUNNING -> {
                                nextStatus = "DOWNLOADING"
                                progress[item.id] = DownloadProgressInfo(
                                    percent = percentOf(downloadedBytes, totalBytes),
                                    downloadedBytes = downloadedBytes,
                                    totalBytes = totalBytes.coerceAtLeast(0L),
                                    isPaused = false
                                )
                            }
                        }
                    }
                }

                if (nextStatus != null &&
                    (nextStatus != item.status || nextUri != item.fileUri || nextSize != item.fileSizeBytes)
                ) {
                    repository.updateDownloadState(
                        id = item.id,
                        status = nextStatus!!,
                        fileUri = nextUri,
                        fileSizeBytes = nextSize
                    )
                }
            }
            _downloadProgress.value = progress
        }
    }

    private fun percentOf(downloaded: Long, total: Long): Int? {
        if (total <= 0) return null
        return ((downloaded * 100) / total).toInt().coerceIn(0, 100)
    }

    fun openDownloadedFile(item: DownloadItem) {
        try {
            var resolvedUri: Uri? = null
            val storedUri = item.fileUri?.let { runCatching { it.toUri() }.getOrNull() }
            val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager

            // Built-in downloads are stored as a DownloadManager content URI.
            // Resolve it before launching so tapping a download opens the local
            // file instead of re-requesting the original web URL.
            if (storedUri?.scheme == "content" && downloadManager != null) {
                val downloadId = runCatching { ContentUris.parseId(storedUri) }.getOrNull()
                if (downloadId != null) {
                    downloadManager.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                        if (!cursor.moveToFirst()) {
                            viewModelScope.launch {
                                repository.updateDownloadState(
                                    id = item.id,
                                    status = "FAILED",
                                    fileUri = storedUri.toString(),
                                    fileSizeBytes = item.fileSizeBytes
                                )
                            }
                            Toast.makeText(context, "This download is no longer available", Toast.LENGTH_SHORT).show()
                            return
                        }
                        val statusIndex = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                        when (cursor.getInt(statusIndex)) {
                            DownloadManager.STATUS_PENDING,
                            DownloadManager.STATUS_RUNNING,
                            DownloadManager.STATUS_PAUSED -> {
                                Toast.makeText(context, "Download is still in progress or paused", Toast.LENGTH_SHORT).show()
                                return
                            }
                            DownloadManager.STATUS_FAILED -> {
                                Toast.makeText(context, "This download failed", Toast.LENGTH_SHORT).show()
                                return
                            }
                            DownloadManager.STATUS_SUCCESSFUL -> {
                                resolvedUri = downloadManager.getUriForDownloadedFile(downloadId) ?: storedUri
                                viewModelScope.launch {
                                    repository.updateDownloadState(
                                        id = item.id,
                                        status = "COMPLETED",
                                        fileUri = resolvedUri?.toString() ?: storedUri.toString(),
                                        fileSizeBytes = item.fileSizeBytes
                                    )
                                }
                            }
                        }
                    }
                }
            }

            val targetUri = resolvedUri ?: storedUri ?: item.url.toUri()
            val isLocalOfflineArchive = targetUri.scheme == "file" &&
                (item.filename.endsWith(".mht", ignoreCase = true) ||
                    item.filename.endsWith(".mhtml", ignoreCase = true) ||
                    item.mimeType.equals("multipart/related", ignoreCase = true) ||
                    item.mimeType.equals("message/rfc822", ignoreCase = true))

            if (isLocalOfflineArchive) {
                val archivePath = targetUri.path
                val archiveFile = archivePath?.let { java.io.File(it) }
                if (archiveFile == null || !archiveFile.exists()) {
                    Toast.makeText(context, "Offline page file was deleted", Toast.LENGTH_SHORT).show()
                    return
                }
                dismissSheet()
                navigateTo(targetUri.toString())
                return
            }

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(targetUri, item.mimeType.ifBlank { "application/octet-stream" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(context, "Cannot open file: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** Opens tel:/mailto:/sms:/geo: links in the matching system app. */
    fun openExternalScheme(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(context, "No app found to open this link", Toast.LENGTH_SHORT).show()
        }
    }

    /** Copies an image (http(s) or data:) to the clipboard via MediaStore. */
    fun copyImageToClipboard(imageUrl: String) {
        if (imageUrl.startsWith("blob:", ignoreCase = true)) {
            Toast.makeText(
                context,
                "Blob images cannot be copied directly; open the image first",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val bitmap = try {
                if (imageUrl.startsWith("data:", ignoreCase = true)) {
                    decodeDataUrl(imageUrl)?.second?.let {
                        android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)
                    }
                } else {
                    val connection = java.net.URL(imageUrl)
                        .openConnection(ProfileProxyManager.getActiveJavaNetProxy())
                        as java.net.HttpURLConnection
                    connection.connectTimeout = 5000
                    connection.readTimeout = 5000
                    try {
                        if (connection.responseCode in 200..299) {
                            val bytes = connection.inputStream.use { it.readBytes() }
                            FaviconLoader.decodeSampled(bytes, maxDimension = 2048)
                        } else null
                    } finally {
                        connection.disconnect()
                    }
                }
            } catch (e: Exception) {
                null
            }
            if (bitmap == null) {
                launch(Dispatchers.Main) {
                    Toast.makeText(context, "Unable to copy image", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            val uri = try {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "sky_image_${System.currentTimeMillis()}.png")
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Sky")
                    }
                }
                val inserted = context.contentResolver.insert(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                )
                if (inserted != null) {
                    context.contentResolver.openOutputStream(inserted)?.use { out ->
                        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                    }
                }
                inserted
            } catch (e: Exception) {
                null
            }
            launch(Dispatchers.Main) {
                if (uri != null) {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newUri(context.contentResolver, "Image", uri))
                    Toast.makeText(context, "Image copied", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "Unable to copy image", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /** Parses a data: URL into (mimeType, bytes); null when malformed. */
    private fun decodeDataUrl(url: String): Pair<String, ByteArray>? {
        return try {
            val comma = url.indexOf(',')
            if (comma < 0) return null
            val header = url.substring(5, comma)
            val payload = url.substring(comma + 1)
            val mime = header.substringBefore(';').ifBlank { "application/octet-stream" }
            val bytes = if (header.contains("base64", ignoreCase = true)) {
                android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
            } else {
                java.net.URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
            }
            mime to bytes
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Download handler from WebView / context menu.
     *
     * Attribution comes from the ORIGINATING tab/profile/private flag, never
     * from whatever mode is current when the download starts: a download
     * from a private tab is recorded under private_session (visible only in
     * private mode, records deleted when the session ends) with a warning
     * that the file itself lands in the public Downloads folder.
     */
    fun handleDownloadRequest(
        url: String,
        userAgent: String,
        contentDisposition: String,
        mimetype: String,
        contentLength: Long,
        originatingTabId: String? = null,
        originatingProfileId: String? = null,
        isPrivateOrigin: Boolean? = null
    ) {
        val originTab = originatingTabId?.let { tabId ->
            currentTabs.value.find { it.id == tabId }
                ?: _activeTabState.value?.takeIf { it.id == tabId }?.let { state ->
                    BrowserTab(
                        id = state.id,
                        profileId = state.profileId,
                        url = state.url,
                        title = state.title,
                        isPrivate = state.isPrivate
                    )
                }
        }
        val isPrivate = isPrivateOrigin ?: originTab?.isPrivate ?: _isPrivateMode.value
        val recordProfileId = if (isPrivate) {
            WebViewProfileManager.PRIVATE_PROFILE_ID
        } else {
            originatingProfileId?.takeIf { it.isNotBlank() }
                ?: originTab?.profileId?.takeIf { it.isNotBlank() }
                ?: _currentProfileId.value
        }
        val cookieProfileId = recordProfileId
        val resolvedMimeType = mimetype.ifBlank { "application/octet-stream" }
        val filename = URLUtil.guessFileName(
            url.substringBefore('?').ifBlank { url },
            contentDisposition,
            resolvedMimeType
        )

        // data: URLs are decoded and saved directly; DownloadManager and
        // external apps cannot fetch them.
        if (url.startsWith("data:", ignoreCase = true)) {
            saveDataUrlDownload(url, filename, resolvedMimeType, recordProfileId, isPrivate)
            return
        }
        // blob: URLs only exist inside the originating page; extract the
        // bytes through that tab's WebView via JS.
        if (url.startsWith("blob:", ignoreCase = true)) {
            val tabId = originatingTabId ?: _activeTabId.value
            if (tabId.isBlank()) {
                Toast.makeText(
                    context,
                    "Cannot download this blob: originating tab is gone",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            viewModelScope.launch {
                _webViewActionEvent.emit(
                    WebViewAction.ExtractBlobDownload(
                        blobUrl = url,
                        filename = filename,
                        mimeType = resolvedMimeType,
                        recordProfileId = recordProfileId,
                        isPrivate = isPrivate,
                        targetTabId = tabId
                    )
                )
            }
            Toast.makeText(context, "Preparing download…", Toast.LENGTH_SHORT).show()
            return
        }
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            Toast.makeText(
                context,
                "Cannot download this link type",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val cookie = WebViewProfileManager.cookieForUrl(cookieProfileId, url)

        if (ProfileProxyManager.isProxyActive()) {
            Toast.makeText(
                context,
                "Downloads cannot use the profile proxy and will connect directly",
                Toast.LENGTH_LONG
            ).show()
        }
        if (downloadProvider.value == DownloadProvider.EXTERNAL_APP) {
            try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(url.toUri(), resolvedMimeType)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, context.packageName)
                    // Forward UA + cookies + referer; honoring them is up to
                    // the external app, so warn when cookies matter.
                    putExtra(android.provider.Browser.EXTRA_HEADERS, Bundle().apply {
                        if (userAgent.isNotBlank()) putString("User-Agent", userAgent)
                        if (!cookie.isNullOrBlank()) putString("Cookie", cookie)
                        originTab?.url?.takeIf { it.isNotBlank() }
                            ?.let { putString("Referer", it) }
                    })
                }
                val chooser = Intent.createChooser(intent, "Download with...").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
                // The external app owns the file and its lifecycle. Do not add a
                // misleading local record that Sky cannot open or track.
                val warning = when {
                    isPrivate ->
                        "Private download sent to external app — the file will be public"
                    !cookie.isNullOrBlank() ->
                        "Opening downloader for $filename — it may ignore login cookies"
                    else -> "Opening downloader for $filename..."
                }
                Toast.makeText(context, warning, Toast.LENGTH_LONG).show()
                return
            } catch (e: Exception) {
                // Fallback to built-in if no external downloader resolved
            }
        }

        try {
            val request = DownloadManager.Request(url.toUri()).apply {
                setMimeType(resolvedMimeType)
                if (userAgent.isNotBlank()) addRequestHeader("User-Agent", userAgent)
                cookie?.let { addRequestHeader("Cookie", it) }
                setDescription("Downloading $filename")
                setTitle(filename)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
            }
            val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val downloadId = downloadManager.enqueue(request)
            // DownloadManager does not expose its base content URI in the public SDK.
            // Its per-app download records use content://downloads/my_downloads/<id>.
            val downloadUri = ContentUris.withAppendedId(
                "content://downloads/my_downloads".toUri(),
                downloadId
            )

            viewModelScope.launch {
                repository.recordDownload(
                    profileId = recordProfileId,
                    url = url,
                    filename = filename,
                    mimeType = resolvedMimeType,
                    sizeBytes = contentLength.coerceAtLeast(0L),
                    uri = downloadUri.toString(),
                    status = "DOWNLOADING"
                )
            }
            Toast.makeText(
                context,
                if (isPrivate) {
                    "Downloading $filename — file will be saved in public Downloads"
                } else {
                    "Downloading $filename..."
                },
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(context, "Download failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** Decodes a data: URL and saves it to public Downloads. */
    private fun saveDataUrlDownload(
        dataUrl: String,
        filename: String,
        mimeType: String,
        recordProfileId: String,
        isPrivate: Boolean
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val comma = dataUrl.indexOf(',')
                if (comma < 0) throw IllegalArgumentException("Malformed data URL")
                val header = dataUrl.substring(5, comma)
                val payload = dataUrl.substring(comma + 1)
                val dataMime = header.substringBefore(';').ifBlank { mimeType }
                val bytes = if (header.contains("base64", ignoreCase = true)) {
                    if (payload.length > MAX_INLINE_DOWNLOAD_BYTES * 4 / 3 + 1024) {
                        throw IllegalArgumentException("File too large to save inline")
                    }
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    Uri.decode(payload).toByteArray(Charsets.UTF_8)
                }
                if (bytes.size > MAX_INLINE_DOWNLOAD_BYTES) {
                    throw IllegalArgumentException("File too large to save inline")
                }
                saveBytesDownload(bytes, filename, dataMime, dataUrl.take(64), recordProfileId, isPrivate)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        context,
                        "Download failed: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /** Called by the WebView blob-extraction bridge with a data: URL result. */
    fun onBlobDownloadExtracted(
        dataUrl: String?,
        filename: String,
        mimeType: String,
        recordProfileId: String,
        isPrivate: Boolean,
        error: String? = null
    ) {
        if (dataUrl.isNullOrBlank()) {
            Toast.makeText(
                context,
                "Blob download failed: ${error ?: "page could not provide the file"}",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        saveDataUrlDownload(dataUrl, filename, mimeType, recordProfileId, isPrivate)
    }

    private suspend fun saveBytesDownload(
        bytes: ByteArray,
        filename: String,
        mimeType: String,
        sourceUrl: String,
        recordProfileId: String,
        isPrivate: Boolean
    ) {
        val savedUri = writeToPublicDownloads(bytes, filename, mimeType)
            ?: throw IllegalStateException("Could not write to Downloads")
        repository.recordDownload(
            profileId = recordProfileId,
            url = sourceUrl,
            filename = filename,
            mimeType = mimeType,
            sizeBytes = bytes.size.toLong(),
            uri = savedUri,
            status = "COMPLETED"
        )
        withContext(Dispatchers.Main) {
            Toast.makeText(
                context,
                if (isPrivate) {
                    "Saved $filename to public Downloads"
                } else {
                    "Downloaded $filename"
                },
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun writeToPublicDownloads(
        bytes: ByteArray,
        filename: String,
        mimeType: String
    ): String? {
        val safeName = filename.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "download" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                values
            ) ?: return null
            context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: return null
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            context.contentResolver.update(uri, values, null, null)
            return uri.toString()
        }
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        val file = java.io.File(dir, safeName)
        file.writeBytes(bytes)
        return Uri.fromFile(file).toString()
    }

    // Privacy Shield Whitelist Toggle
    fun toggleCurrentSiteAdBlockException() {
        val tab = _activeTabState.value ?: return
        val domain = UrlUtils.extractDomain(tab.url)
        if (domain.isBlank()) return
        // Exceptions belong to the tab's own profile. In a private tab that is
        // the ephemeral private_session scope, whose rows are deleted when the
        // private session ends instead of whitelisting the site everywhere.
        val profileId = if (tab.isPrivate) {
            WebViewProfileManager.PRIVATE_PROFILE_ID
        } else {
            tab.profileId
        }

        viewModelScope.launch {
            val isExempt = repository.isSiteAdBlockDisabled(profileId, domain)
            repository.toggleSiteAdBlockException(profileId, domain, !isExempt)
            // No reload() here: emitting Reload raced the exceptions flow, so
            // the first reload could still carry the old whitelist generation.
            // WebViewContainer reloads once the new whitelist arrives, after
            // installing the matching document-start scripts.
        }
    }

    // ---- MCP server helpers (called on the main thread by McpTools) ----

    /** Opens a tab in [profileId] (must be the current profile) and returns its id. */
    fun mcpOpenTab(url: String, profileId: String): String {
        val tabId = UUID.randomUUID().toString()
        val cleanUrl = UrlSanitizer.sanitize(url, stripTrackingParams.value)
        val tab = BrowserTab(
            id = tabId,
            profileId = profileId,
            url = cleanUrl,
            title = if (cleanUrl.isBlank()) "New Tab" else cleanUrl,
            isPrivate = false
        )
        viewModelScope.launch { repository.saveTab(tab) }
        activateTab(tab, autoDismiss = false)
        return tabId
    }

    /** Returns parsed URL; when [directLoad] the caller loads the registered WebView itself. */
    fun mcpNavigate(tabId: String, url: String, directLoad: Boolean = false): String {
        val parsed = UrlSanitizer.sanitize(
            UrlUtils.parseInputToUrl(url, searchEngine.value), stripTrackingParams.value
        )
        if (parsed.isBlank()) return ""
        if (_activeTabId.value != tabId) selectTab(tabId, autoDismiss = false)
        _activeTabState.update {
            if (it?.id == tabId) it.copy(url = parsed, isLoading = true, progress = 10) else it
        }
        viewModelScope.launch {
            // Background: Compose collector may be paused, SharedFlow
            // LoadUrl would be lost. Direct load bypasses it.
            if (!directLoad) {
                _webViewActionEvent.emit(WebViewAction.LoadUrl(parsed, targetTabId = tabId))
            }
            currentTabs.value.find { it.id == tabId }?.let {
                repository.saveTab(it.copy(url = parsed))
            }
        }
        return parsed
    }

    fun mcpTabAction(tabId: String, action: String) {
        if (_activeTabId.value != tabId) selectTab(tabId, autoDismiss = false)
        viewModelScope.launch {
            _webViewActionEvent.emit(
                when (action) {
                    "reload" -> WebViewAction.Reload(targetTabId = tabId)
                    "back" -> WebViewAction.GoBack(targetTabId = tabId)
                    else -> WebViewAction.GoForward(targetTabId = tabId)
                }
            )
        }
    }

    /** MCP add_bookmark: current profile only, no toast spam. */
    fun mcpAddBookmark(url: String, title: String) {
        viewModelScope.launch {
            repository.addBookmark(_currentProfileId.value, title.ifBlank { url }, url)
        }
    }

    /** True when [profileId] needs device auth and is not unlocked. MCP never bypasses it. */
    fun mcpProfileLocked(profileId: String): Boolean = isProfileLocked(profileId)

    // Sheets management
    fun openSheet(sheet: ActiveSheet) {
        setBarsVisible(true)
        _activeSheet.value = sheet
    }

    fun dismissSheet() {
        _activeSheet.value = ActiveSheet.NONE
    }

    // Clear Data Action (defaults to currentProfileOnly = true so other isolated profiles keep their sessions!)
    fun executeClearData(
        history: Boolean,
        cookies: Boolean,
        cache: Boolean,
        siteData: Boolean,
        downloads: Boolean,
        currentProfileOnly: Boolean = true
    ) {
        // In private mode, clear-data clears the private session — never the
        // normal profile behind it, and never "all profiles" from inside a
        // private session.
        val inPrivate = _isPrivateMode.value
        val activeProfile = if (inPrivate) {
            WebViewProfileManager.PRIVATE_PROFILE_ID
        } else {
            _currentProfileId.value
        }
        val effectiveCurrentOnly = currentProfileOnly || inPrivate
        if (history) {
            if (effectiveCurrentOnly) {
                _recentlyClosedTabs.update { list -> list.filterNot { it.profileId == activeProfile } }
            } else {
                _recentlyClosedTabs.value = emptyList()
            }
        }
        viewModelScope.launch {
            privacyManager.clearBrowsingData(
                clearHistory = history,
                clearCookies = cookies,
                clearCache = cache,
                clearSiteData = siteData,
                clearDownloads = downloads,
                targetProfileId = if (effectiveCurrentOnly) activeProfile else null
            )
            val scopeLabel = when {
                inPrivate -> "private session"
                effectiveCurrentOnly -> "active profile"
                else -> "all profiles"
            }
            Toast.makeText(context, "Cleared selected data for $scopeLabel", Toast.LENGTH_SHORT).show()
            dismissSheet()
        }
    }
}

sealed class WebViewAction {
    abstract val targetTabId: String?

    data class LoadUrl(val url: String, override val targetTabId: String? = null) : WebViewAction()
    data class Reload(override val targetTabId: String? = null) : WebViewAction()
    data class StopLoading(override val targetTabId: String? = null) : WebViewAction()
    data class GoBack(override val targetTabId: String? = null) : WebViewAction()
    data class GoForward(override val targetTabId: String? = null) : WebViewAction()
    data class SetDesktopMode(val enabled: Boolean, override val targetTabId: String? = null) : WebViewAction()
    data class FindAllAsync(val query: String, override val targetTabId: String? = null) : WebViewAction()
    data class FindNext(val forward: Boolean, override val targetTabId: String? = null) : WebViewAction()
    data class ClearFindMatches(override val targetTabId: String? = null) : WebViewAction()
    data class PrintPage(val documentName: String, override val targetTabId: String? = null) : WebViewAction()
    data class SaveOfflineArchive(
        val destinationPath: String,
        val onResult: (String?) -> Unit,
        override val targetTabId: String? = null
    ) : WebViewAction()
    data class ExtractBlobDownload(
        val blobUrl: String,
        val filename: String,
        val mimeType: String,
        val recordProfileId: String,
        val isPrivate: Boolean,
        override val targetTabId: String? = null
    ) : WebViewAction()
    data class ExtractReaderContent(
        val callback: (ReaderArticle?) -> Unit,
        override val targetTabId: String? = null
    ) : WebViewAction()
}

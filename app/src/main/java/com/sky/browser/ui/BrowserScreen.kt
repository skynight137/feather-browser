package com.sky.browser.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sky.browser.browser.*
import com.sky.browser.data.model.*
import com.sky.browser.media.MediaSessionManager
import com.sky.browser.ui.components.*
import kotlinx.coroutines.delay

// Scaffold innerPadding deliberately unused: content insets are computed
// manually below so WebView layout does not thrash on bar animations.
@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
fun BrowserScreen(
    viewModel: BrowserViewModel,
    modifier: Modifier = Modifier
) {
    // Tab-host state collects down to CREATED, not just STARTED: the MCP
    // server drives tabs while the app is backgrounded, and a tab opened
    // then must still compose its WebViewContainer (registering the
    // WebView) or every read tool fails with "WebView is not loaded".
    // All other flows keep the default STARTED gate.
    val activeTabState by viewModel.activeTabState
        .collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    val currentProfile by viewModel.currentProfile
        .collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    val isPrivateMode by viewModel.isPrivateMode
        .collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    val profiles by viewModel.profiles
        .collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    val currentTabs by viewModel.currentTabs
        .collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    val bookmarks by viewModel.bookmarks.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()
    val isBookmarked by viewModel.isCurrentUrlBookmarked.collectAsStateWithLifecycle()
    val activeSheet by viewModel.activeSheet.collectAsStateWithLifecycle()
    val isFindInPageActive by viewModel.isFindInPageActive.collectAsStateWithLifecycle()
    val findQuery by viewModel.findQuery.collectAsStateWithLifecycle()
    val isBarsVisible by viewModel.isBarsVisible.collectAsStateWithLifecycle()
    val contextMenuData by viewModel.contextMenuData.collectAsStateWithLifecycle()
    val toolbarPosition by viewModel.toolbarPosition.collectAsStateWithLifecycle()
    val readerArticle by viewModel.readerArticle.collectAsStateWithLifecycle()
    val readerTheme by viewModel.readerTheme.collectAsStateWithLifecycle()
    val readerFontSize by viewModel.readerFontSize.collectAsStateWithLifecycle()
    val readerIsSerif by viewModel.readerIsSerif.collectAsStateWithLifecycle()
    var isAddressBarEditing by remember { mutableStateOf(false) }

    // Settings
    val searchEngine by viewModel.searchEngine.collectAsStateWithLifecycle()
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val useMaterialYou by viewModel.useMaterialYou.collectAsStateWithLifecycle()
    val newTabStyle by viewModel.newTabStyle.collectAsStateWithLifecycle()
    val isAdBlockEnabled by viewModel.isAdBlockEnabled.collectAsStateWithLifecycle()
    val blockThirdPartyCookies by viewModel.blockThirdPartyCookies.collectAsStateWithLifecycle()
    val httpsMode by viewModel.httpsMode.collectAsStateWithLifecycle()
    val enableBackgroundPlay by viewModel.enableBackgroundPlay.collectAsStateWithLifecycle()
    val profileIdentityVersion by viewModel.profileIdentityVersion.collectAsStateWithLifecycle()
    val downloadProvider by viewModel.downloadProvider.collectAsStateWithLifecycle()
    val isWeatherEnabled by viewModel.isWeatherOnNewTab.collectAsStateWithLifecycle()
    val isWeatherFahrenheit by viewModel.isWeatherFahrenheit.collectAsStateWithLifecycle()
    val weatherUiState by viewModel.weatherUiState.collectAsStateWithLifecycle()
    val adBlockExceptions by viewModel.adBlockExceptions.collectAsStateWithLifecycle()
    val quickShortcuts by viewModel.quickShortcuts.collectAsStateWithLifecycle()
    val stripTrackingParams by viewModel.stripTrackingParams.collectAsStateWithLifecycle()
    val sendPrivacySignals by viewModel.sendPrivacySignals.collectAsStateWithLifecycle()
    val hideCookieBanners by viewModel.hideCookieBanners.collectAsStateWithLifecycle()
    val pageTextZoom by viewModel.pageTextZoom.collectAsStateWithLifecycle()
    val canReopenClosedTab by viewModel.canReopenClosedTab.collectAsStateWithLifecycle()
    val pendingProfileAuth by viewModel.pendingProfileAuth.collectAsStateWithLifecycle()
    val privateFingerprintSeed by viewModel.privateFingerprintSeed.collectAsStateWithLifecycle()
    val activeMediaTabId by MediaSessionManager.activeMediaTabId.collectAsStateWithLifecycle()

    var showMenuSheet by remember { mutableStateOf(false) }
    var showClearDataDialog by remember { mutableStateOf(false) }
    var qrCodePayload by remember { mutableStateOf<Pair<String, String>?>(null) }

    val authContext = LocalContext.current
    val deviceAuthLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        viewModel.onProfileAuthResult(result.resultCode == Activity.RESULT_OK)
    }

    LaunchedEffect(pendingProfileAuth) {
        val pending = pendingProfileAuth ?: return@LaunchedEffect
        val target = pending.profile
        val keyguard = authContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard == null || !keyguard.isDeviceSecure) {
            // Fail closed: without a screen lock there is nothing to
            // authenticate against, so the locked profile stays locked
            // instead of being waved through.
            Toast.makeText(
                authContext,
                "Set a device screen lock to access locked profile '${target.displayName}'",
                Toast.LENGTH_LONG
            ).show()
            viewModel.onProfileAuthResult(false)
            return@LaunchedEffect
        }
        @Suppress("DEPRECATION")
        val confirmIntent = keyguard.createConfirmDeviceCredentialIntent(
            "Unlock ${target.displayName}",
            "Authenticate with your device PIN, pattern, or biometric to " +
                "${pending.actionLabel} this isolated profile."
        )
        if (confirmIntent != null) {
            try {
                deviceAuthLauncher.launch(confirmIntent)
            } catch (_: Exception) {
                viewModel.onProfileAuthResult(false)
            }
        } else {
            Toast.makeText(
                authContext,
                "Device authentication is unavailable; locked profile stays locked",
                Toast.LENGTH_LONG
            ).show()
            viewModel.onProfileAuthResult(false)
        }
    }

    LaunchedEffect(activeSheet == ActiveSheet.DOWNLOADS) {
        if (activeSheet == ActiveSheet.DOWNLOADS) {
            while (true) {
                viewModel.refreshDownloadStates()
                delay(1500)
            }
        }
    }

    // Site exceptions are per profile: a tab only sees its own profile's
    // whitelist (private tabs use the ephemeral private_session scope).
    val activeTabProfileIdForWhitelist = activeTabState?.profileId ?: currentProfile?.id
    val whitelistedDomains = remember(adBlockExceptions, activeTabProfileIdForWhitelist) {
        adBlockExceptions
            .filter { it.isAdBlockDisabled && it.profileId == activeTabProfileIdForWhitelist }
            .map { it.domain }
            .toSet()
    }

    val whitelistByProfile = remember(adBlockExceptions) {
        adBlockExceptions.filter { it.isAdBlockDisabled }
            .groupBy({ it.profileId }, { it.domain })
            .mapValues { it.value.toSet() }
    }
    val currentUrl = activeTabState?.url ?: ""
    val isHome = currentUrl.isBlank() || currentUrl == "about:blank"
    val isSiteWhitelisted = remember(currentUrl, whitelistedDomains) {
        val domain = UrlUtils.extractDomain(currentUrl)
        whitelistedDomains.any { UrlUtils.isSameOrSubdomain(domain, it) }
    }

    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val dismissAddressBar: () -> Unit = {
        if (isAddressBarEditing) {
            isAddressBarEditing = false
            focusManager.clearFocus(force = true)
        }
    }

    LaunchedEffect(activeSheet) {
        if (activeSheet != ActiveSheet.NONE) {
            dismissAddressBar()
        }
    }

    val systemInDark = isSystemInDarkTheme()
    val isDarkTheme = when (themeMode) {
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK, AppThemeMode.AMOLED -> true
        AppThemeMode.SYSTEM -> systemInDark
    }

    Box(modifier = modifier.fillMaxSize()) {
        // Hardware back press handling for main browser
        BackHandler(enabled = activeSheet == ActiveSheet.NONE) {
            if (isAddressBarEditing) {
                dismissAddressBar()
            } else if (isFindInPageActive) {
                viewModel.closeFindInPage()
            } else if (activeTabState?.canGoBack == true) {
                viewModel.goBack()
            } else if (!isHome) {
                viewModel.goHome()
            } else {
                // An empty/new-tab browser should still obey Android back
                // instead of consuming the gesture with no visible effect.
                (context as? android.app.Activity)?.finish()
            }
        }

        Scaffold(
            topBar = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                ) {
                    // Persistent Status Bar protection area: Keeps phone status bar visible at all times
                    Spacer(
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsTopHeight(WindowInsets.statusBars)
                    )

                    if (toolbarPosition == ToolbarPosition.TOP) {
                        AnimatedVisibility(
                            visible = isBarsVisible || isHome || isFindInPageActive || isAddressBarEditing,
                            enter = slideInVertically(
                                initialOffsetY = { -it },
                                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
                            ),
                            exit = slideOutVertically(
                                targetOffsetY = { -it },
                                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
                            )
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.surface,
                                tonalElevation = 2.dp,
                                shadowElevation = 3.dp,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (isFindInPageActive) {
                                    FindInPageBar(
                                        query = findQuery,
                                        matchCurrent = activeTabState?.searchMatchCurrent ?: 0,
                                        matchTotal = activeTabState?.searchMatchCount ?: 0,
                                        onQueryChange = { viewModel.setFindQuery(it) },
                                        onFindNext = { forward -> viewModel.findNext(forward) },
                                        onClose = { viewModel.closeFindInPage() }
                                    )
                                } else {
                                    // Top URL Bar
                                    AddressBar(
                                        activeTab = activeTabState,
                                        currentProfile = currentProfile,
                                        isPrivateMode = isPrivateMode,
                                        tabCount = currentTabs.size,
                                        isBookmarked = isBookmarked,
                                        searchEngine = searchEngine,
                                        isEditingExternally = isAddressBarEditing,
                                        isBottomPosition = false,
                                        onOpenReaderMode = { viewModel.openReaderMode() },
                                        onEditingChanged = { isAddressBarEditing = it },
                                        onNavigate = {
                                            focusManager.clearFocus(force = true)
                                            viewModel.navigateTo(it)
                                        },
                                        onReload = { viewModel.reload() },
                                        onStop = { viewModel.stopLoading() },
                                        onToggleBookmark = { viewModel.toggleBookmarkCurrentUrl() },
                                        onOpenTabs = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.TABS) },
                                        onOpenProfiles = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.PROFILES) },
                                        onOpenPrivacyShield = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.PRIVACY_SHIELD) },
                                        onOpenMenu = { dismissAddressBar(); showMenuSheet = true },
                                        onGoHome = { dismissAddressBar(); viewModel.goHome() },
                                        onSwipeTab = { next -> viewModel.switchAdjacentTab(next) },
                                        stripTrackingParams = stripTrackingParams,
                                        localBookmarks = bookmarks,
                                        localHistory = history,
                                        onLocalSearch = { viewModel.omniboxLocalSuggestions(it) }
                                    )
                                }
                            }
                        }
                    } else {
                        // Bottom toolbar mode: topBar hosts status bar, plus FindInPage if active
                        AnimatedVisibility(
                            visible = isFindInPageActive,
                            enter = slideInVertically(
                                initialOffsetY = { -it },
                                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
                            ),
                            exit = slideOutVertically(
                                targetOffsetY = { -it },
                                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
                            )
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.surface,
                                tonalElevation = 2.dp,
                                shadowElevation = 3.dp,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                FindInPageBar(
                                    query = findQuery,
                                    matchCurrent = activeTabState?.searchMatchCurrent ?: 0,
                                    matchTotal = activeTabState?.searchMatchCount ?: 0,
                                    onQueryChange = { viewModel.setFindQuery(it) },
                                    onFindNext = { forward -> viewModel.findNext(forward) },
                                    onClose = { viewModel.closeFindInPage() }
                                )
                            }
                        }
                    }
                }
            },
            bottomBar = {
                AnimatedVisibility(
                    visible = !isFindInPageActive && (isBarsVisible || isHome || isAddressBarEditing),
                    enter = slideInVertically(
                        initialOffsetY = { it },
                        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
                    ),
                    exit = slideOutVertically(
                        targetOffsetY = { it },
                        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
                    )
                ) {
                    if (toolbarPosition == ToolbarPosition.BOTTOM) {
                        UnifiedBottomCommandBar(
                            activeTab = activeTabState,
                            currentProfile = currentProfile,
                            isPrivateMode = isPrivateMode,
                            tabCount = currentTabs.size,
                            canGoBack = activeTabState?.canGoBack == true,
                            canGoForward = activeTabState?.canGoForward == true,
                            isBookmarked = isBookmarked,
                            searchEngine = searchEngine,
                            isEditingExternally = isAddressBarEditing,
                            onGoBack = { viewModel.goBack() },
                            onGoForward = { viewModel.goForward() },
                            onGoHome = { dismissAddressBar(); viewModel.goHome() },
                            onOpenTabs = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.TABS) },
                            onOpenMenu = { dismissAddressBar(); showMenuSheet = true },
                            onOpenPrivacyShield = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.PRIVACY_SHIELD) },
                            onOpenProfiles = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.PROFILES) },
                            onNavigate = {
                                focusManager.clearFocus(force = true)
                                viewModel.navigateTo(it)
                            },
                            onReload = { viewModel.reload() },
                            onStop = { viewModel.stopLoading() },
                            onToggleBookmark = { viewModel.toggleBookmarkCurrentUrl() },
                            onEditingChanged = { isAddressBarEditing = it },
                            onOpenReaderMode = { viewModel.openReaderMode() },
                            onSwipeTab = { next -> viewModel.switchAdjacentTab(next) },
                            stripTrackingParams = stripTrackingParams,
                            localBookmarks = bookmarks,
                            localHistory = history,
                            onLocalSearch = { viewModel.omniboxLocalSuggestions(it) }
                        )
                    } else {
                        BrowserBottomBar(
                            canGoBack = activeTabState?.canGoBack == true,
                            canGoForward = activeTabState?.canGoForward == true,
                            tabCount = currentTabs.size,
                            isPrivateMode = isPrivateMode,
                            currentProfile = currentProfile,
                            onGoBack = { viewModel.goBack() },
                            onGoForward = { viewModel.goForward() },
                            onGoHome = { dismissAddressBar(); viewModel.goHome() },
                            onOpenTabs = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.TABS) },
                            onOpenProfiles = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.PROFILES) },
                            onNextProfile = { viewModel.switchToNextProfile() },
                            onPrevProfile = { viewModel.switchToPrevProfile() },
                            onOpenMenu = { dismissAddressBar(); showMenuSheet = true }
                        )
                    }
                }
            },
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            modifier = Modifier.fillMaxSize()
        ) { _ ->
            val activeTabId = activeTabState?.id ?: ""
            val activeTabProfileId = activeTabState?.profileId
            val activeTabUrl = activeTabState?.url
            val activeTabTitle = activeTabState?.title
            val activeTabIsDesktop = activeTabState?.isDesktopMode
            val activeTabIsPrivate = activeTabState?.isPrivate

            val openTabs = remember(
                currentTabs,
                activeTabId,
                activeTabUrl,
                activeTabTitle,
                activeTabIsDesktop,
                activeTabIsPrivate
            ) {
                val map = linkedMapOf<String, BrowserTab>()
                currentTabs.forEach { tab ->
                    if (tab.id == activeTabId && activeTabUrl != null) {
                        map[tab.id] = tab.copy(
                            url = activeTabUrl,
                            title = activeTabTitle ?: tab.title,
                            isDesktopMode = activeTabIsDesktop ?: tab.isDesktopMode,
                            isPrivate = activeTabIsPrivate ?: tab.isPrivate
                        )
                    } else {
                        map[tab.id] = tab
                    }
                }
                if (activeTabId.isNotBlank() && !map.containsKey(activeTabId)) {
                    map[activeTabId] = BrowserTab(
                        id = activeTabId,
                        profileId = activeTabProfileId ?: "default",
                        url = activeTabUrl ?: "",
                        title = activeTabTitle ?: "New Tab",
                        isDesktopMode = activeTabIsDesktop ?: false,
                        isPrivate = activeTabIsPrivate ?: false
                    )
                }
                map.values.toList()
            }

            // Keep status bar and navigation bar insets cleanly separated from web content
            // so web page elements (like YouTube's bottom navigation menu) never collide with browser toolbars.
            // Decoupled from intermediate frame-by-frame innerPadding animations so WebView does NOT thrash layout
            // or trigger progressive space reclamation during scroll or address bar dismiss.
            val density = androidx.compose.ui.platform.LocalDensity.current
            val statusBarTopDp = with(density) { WindowInsets.statusBars.getTop(density).toDp() }
            val navBarBottomDp = with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }
            val imeBottomDp = with(density) { WindowInsets.ime.getBottom(density).toDp() }
            val areBarsVisible = isBarsVisible || isHome || isFindInPageActive || isAddressBarEditing

            val effectiveTopPadding = when {
                isFindInPageActive -> statusBarTopDp + 72.dp
                toolbarPosition == ToolbarPosition.TOP -> if (areBarsVisible) statusBarTopDp + 56.dp else statusBarTopDp
                else -> statusBarTopDp
            }
            val barBottomPadding = when {
                toolbarPosition == ToolbarPosition.BOTTOM -> if (areBarsVisible && !isFindInPageActive) navBarBottomDp + 56.dp else 0.dp
                toolbarPosition == ToolbarPosition.TOP -> if (areBarsVisible) navBarBottomDp + 48.dp else 0.dp
                else -> 0.dp
            }
            // Edge-to-edge + adjustResize does not resize Compose content, so
            // without this the soft keyboard draws over the WebView and hides
            // bottom-anchored page inputs (position: fixed; bottom: 0).
            // Padding the content by the IME height shrinks the WebView
            // viewport above the keyboard, so fixed bottom elements move up
            // with it. The browser bottom bar itself stays in place (behind
            // the keyboard) while typing into a page; in bottom-toolbar mode
            // it already floats above the IME while the address bar is edited.
            val effectiveBottomPadding = maxOf(barBottomPadding, imeBottomDp)

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = effectiveTopPadding, bottom = effectiveBottomPadding)
                    .background(MaterialTheme.colorScheme.background)
            ) {
                // Retain all open tabs in memory with View.GONE when inactive so page state,
                // video playback, and scroll positions are never lost or refreshed on tab switch.
                for (tab in openTabs) {
                    val isActive = (tab.id == activeTabId && !isHome)
                    // The tab's own profile, not whichever profile is current
                    // now: during a profile switch, retained WebViews of the
                    // old profile must not adopt the new profile's identity,
                    // cookie jar, or settings. Keying by profileId too makes
                    // Compose recreate the container if a tab ever changes
                    // profile instead of reusing the wrong WebView.
                    val tabProfile = profiles.firstOrNull { it.id == tab.profileId }
                    val tabIsCurrentProfile = tab.profileId == currentProfile?.id
                    key(tab.id, tab.profileId) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .zIndex(if (isActive) 1f else 0f)
                                .then(
                                    if (!isActive) Modifier.pointerInput(Unit) {} else Modifier
                                )
                        ) {
                                WebViewContainer(
                                    tabId = tab.id,
                                    initialUrl = tab.url,
                                    isDesktopMode = tab.isDesktopMode,
                                    isAdBlockEnabled = if (tab.isPrivate || tabIsCurrentProfile) {
                                        isAdBlockEnabled
                                    } else {
                                        tabProfile?.adBlockEnabled ?: isAdBlockEnabled
                                    },
                                    whitelistedDomains = whitelistByProfile[tab.profileId] ?: emptySet(),
                                    blockThirdPartyCookies = if (tab.isPrivate || tabIsCurrentProfile) {
                                        blockThirdPartyCookies
                                    } else {
                                        tabProfile?.blockThirdPartyCookies ?: blockThirdPartyCookies
                                    },
                                    enableBackgroundPlay = if (tab.isPrivate || tabIsCurrentProfile) {
                                        enableBackgroundPlay
                                    } else {
                                        tabProfile?.backgroundPlayEnabled ?: enableBackgroundPlay
                                    },
                                    httpsMode = httpsMode,
                                    isDarkTheme = isDarkTheme,
                                    currentProfile = tabProfile,
                                    tabProfileId = tab.profileId,
                                    privateFingerprintSeed = privateFingerprintSeed,
                                    viewModel = viewModel,
                                    actions = viewModel.webViewActionEvent,
                                    isActive = isActive,
                                    isPrivate = tab.isPrivate,
                                    profileIdentityVersion = profileIdentityVersion,
                                    stripTrackingParams = stripTrackingParams,
                                    sendPrivacySignals = sendPrivacySignals,
                                    hideCookieBanners = hideCookieBanners,
                                    pageTextZoom = pageTextZoom,
                                    isAddressBarEditing = isAddressBarEditing,
                                    onDismissAddressBar = {
                                        if (isAddressBarEditing) {
                                            isAddressBarEditing = false
                                            focusManager.clearFocus(force = true)
                                        }
                                    }
                            )
                        }
                    }
                }

                if (isHome) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .zIndex(10f)
                            .background(MaterialTheme.colorScheme.background)
                    ) {
                        NewTabPage(
                            currentProfile = currentProfile,
                            isPrivateMode = isPrivateMode,
                            searchEngine = searchEngine,
                            bookmarks = if (isPrivateMode) emptyList() else bookmarks,
                            shortcuts = if (isPrivateMode) emptyList() else quickShortcuts,
                            newTabStyle = newTabStyle,
                            weatherState = weatherUiState,
                            isWeatherEnabled = isWeatherEnabled && !isPrivateMode,
                            isWeatherFahrenheit = isWeatherFahrenheit,
                            onRefreshWeather = { viewModel.refreshWeather(forceNetwork = true) },
                            onNavigate = { viewModel.navigateTo(it) },
                            onAddShortcut = { title, url -> viewModel.addQuickShortcut(title, url) },
                            onEditShortcut = { id, title, url -> viewModel.editQuickShortcut(id, title, url) },
                            onRemoveShortcut = { id -> viewModel.removeQuickShortcut(id) },
                            onOpenProfiles = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.PROFILES) },
                            onOpenPrivacyShield = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.PRIVACY_SHIELD) },
                            onOpenBookmarks = { viewModel.openSheet(ActiveSheet.BOOKMARKS) },
                            onOpenHistory = { viewModel.openSheet(ActiveSheet.HISTORY) },
                            onOpenDownloads = { viewModel.openSheet(ActiveSheet.DOWNLOADS) }
                        )
                    }
                }
            }
        }

        // Full Screen Overlay Sheets (Keeps underlying WebViews alive and unpaused)
        AnimatedVisibility(
            visible = activeSheet == ActiveSheet.TABS,
            enter = fadeIn(tween(200)) + slideInVertically(tween(250)) { it / 4 },
            exit = fadeOut(tween(150)) + slideOutVertically(tween(200)) { it / 4 }
        ) {
            BackHandler(enabled = true) {
                viewModel.dismissSheet()
            }
            TabsManagerScreen(
                tabs = currentTabs,
                activeTabId = activeTabState?.id ?: "",
                currentProfile = currentProfile,
                isPrivateMode = isPrivateMode,
                profiles = profiles,
                onSelectProfile = { viewModel.switchProfile(it) },
                onSelectTab = { viewModel.selectTab(it) },
                onCloseTab = { viewModel.closeTab(it) },
                onNewTab = { viewModel.createNewTab() },
                onCloseAllTabs = { viewModel.closeAllTabs() },
                onTogglePrivateMode = { viewModel.togglePrivateMode() },
                canReopenClosedTab = canReopenClosedTab,
                onReopenClosedTab = { viewModel.reopenLastClosedTab() },
                onDismiss = { viewModel.dismissSheet() },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Settings in its own composable: it collects the settings flows
        // itself and receives only stable params, so BrowserScreen root
        // recompositions (tab progress, downloads, media, ~35 flows) skip
        // it entirely instead of recomposing the whole Settings list.
        SettingsOverlay(
            viewModel = viewModel,
            visible = activeSheet == ActiveSheet.SETTINGS,
            onOpenClearData = remember { { showClearDataDialog = true } }
        )

        AnimatedVisibility(
            visible = activeSheet == ActiveSheet.BOOKMARKS,
            enter = fadeIn(tween(200)) + slideInVertically(tween(250)) { it / 4 },
            exit = fadeOut(tween(150)) + slideOutVertically(tween(200)) { it / 4 }
        ) {
            BackHandler(enabled = true) {
                viewModel.dismissSheet()
            }
            BookmarksScreen(
                bookmarks = bookmarks,
                profileName = currentProfile?.displayName ?: "Personal",
                onNavigate = {
                    viewModel.navigateTo(it)
                    viewModel.dismissSheet()
                },
                onDeleteBookmark = { viewModel.deleteBookmark(it) },
                onUpdateBookmark = { viewModel.updateBookmark(it) },
                onExportBookmarks = {
                    viewModel.exportBookmarksHtml(currentProfile?.displayName ?: "Sky")
                },
                onImportBookmarks = { content ->
                    viewModel.importBookmarks(content) { count ->
                        val message = when {
                            count < 0 -> "Import failed: file too large"
                            count == 0 -> "No new bookmarks (all duplicates)"
                            else -> "Imported $count new bookmarks"
                        }
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    }
                },
                onSearchBookmarks = { viewModel.searchBookmarks(it) },
                onDismiss = { viewModel.dismissSheet() },
                modifier = Modifier.fillMaxSize()
            )
        }

        AnimatedVisibility(
            visible = activeSheet == ActiveSheet.HISTORY,
            enter = fadeIn(tween(200)) + slideInVertically(tween(250)) { it / 4 },
            exit = fadeOut(tween(150)) + slideOutVertically(tween(200)) { it / 4 }
        ) {
            BackHandler(enabled = true) {
                viewModel.dismissSheet()
            }
            HistoryScreen(
                history = history,
                profileName = currentProfile?.displayName ?: "Personal",
                onNavigate = {
                    viewModel.navigateTo(it)
                    viewModel.dismissSheet()
                },
                onDeleteHistoryItem = { viewModel.deleteHistoryItem(it) },
                onClearAllHistory = { viewModel.clearAllHistory() },
                onSearchHistory = { viewModel.searchHistory(it) },
                onDismiss = { viewModel.dismissSheet() },
                modifier = Modifier.fillMaxSize()
            )
        }

        AnimatedVisibility(
            visible = activeSheet == ActiveSheet.DOWNLOADS,
            enter = fadeIn(tween(200)) + slideInVertically(tween(250)) { it / 4 },
            exit = fadeOut(tween(150)) + slideOutVertically(tween(200)) { it / 4 }
        ) {
            BackHandler(enabled = true) {
                viewModel.dismissSheet()
            }
            DownloadsScreen(
                downloads = downloads,
                onOpenFile = { viewModel.openDownloadedFile(it) },
                onDeleteDownload = { viewModel.deleteDownloadItem(it) },
                downloadProgress = downloadProgress,
                onCancelDownload = { viewModel.cancelDownloadItem(it) },
                onDismiss = { viewModel.dismissSheet() },
                modifier = Modifier.fillMaxSize()
            )
        }

        AnimatedVisibility(
            visible = activeSheet == ActiveSheet.READER_MODE,
            enter = fadeIn(tween(200)) + slideInVertically(tween(250)) { it / 4 },
            exit = fadeOut(tween(150)) + slideOutVertically(tween(200)) { it / 4 }
        ) {
            BackHandler(enabled = true) {
                viewModel.dismissSheet()
            }
            ReaderModeSheet(
                article = readerArticle,
                theme = readerTheme,
                fontSize = readerFontSize,
                isSerif = readerIsSerif,
                onThemeChange = { viewModel.setReaderTheme(it) },
                onFontSizeChange = { viewModel.setReaderFontSize(it) },
                onSerifChange = { viewModel.setReaderIsSerif(it) },
                onDismiss = { viewModel.dismissSheet() },
                modifier = Modifier.fillMaxSize()
            )
        }

        AnimatedVisibility(
            visible = activeSheet == ActiveSheet.USER_SCRIPTS,
            enter = fadeIn(tween(200)) + slideInVertically(tween(250)) { it / 4 },
            exit = fadeOut(tween(150)) + slideOutVertically(tween(200)) { it / 4 }
        ) {
            BackHandler(enabled = true) {
                viewModel.dismissSheet()
            }
            UserScriptsScreen(
                onDismiss = { viewModel.dismissSheet() },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Bottom Dialogs
        if (activeSheet == ActiveSheet.PROFILES) {
            ProfileManagerDialog(
                profiles = profiles,
                currentProfileId = viewModel.currentProfileId.collectAsStateWithLifecycle().value,
                onSelectProfile = { viewModel.switchProfile(it) },
                onCreateProfile = { name, icon, color, preset -> viewModel.createNewProfile(name, icon, color, preset) },
                onUpdateProfile = { viewModel.updateProfile(it) },
                onDeleteProfile = { viewModel.deleteProfile(it) },
                onClearProfileData = { viewModel.clearProfileData(it) },
                onRequestEditProfile = { profile, openEditor ->
                    viewModel.requestProfileAuth(profile, "edit", openEditor)
                },
                onDismiss = { viewModel.dismissSheet() }
            )
        } else if (activeSheet == ActiveSheet.PRIVACY_SHIELD) {
            PrivacyShieldDialog(
                activeTab = activeTabState,
                isGlobalBlockerEnabled = isAdBlockEnabled,
                isSiteWhitelisted = isSiteWhitelisted,
                stripTrackingParams = stripTrackingParams,
                onToggleStripTrackingParams = { viewModel.setStripTrackingParams(it) },
                hideCookieBanners = hideCookieBanners,
                onToggleHideCookieBanners = { viewModel.setHideCookieBanners(it) },
                onToggleGlobalBlocker = { viewModel.setAdBlockEnabled(it) },
                onToggleSiteException = { viewModel.toggleCurrentSiteAdBlockException() },
                onDismiss = { viewModel.dismissSheet() }
            )
        }
    }

    // Context Menu for Link / Image Long-Press
    contextMenuData?.let { menuData ->
        ContextMenuSheet(
            data = menuData,
            onOpenInNewTab = { url ->
                // Stay in the originating tab's mode (private stays private).
                viewModel.openLinkInNewTab(
                    url = url, openInBackground = false, isPrivate = menuData.isPrivate
                )
            },
            onOpenInBackground = { url ->
                viewModel.openLinkInNewTab(
                    url = url, openInBackground = true, isPrivate = menuData.isPrivate
                )
                android.widget.Toast.makeText(context, "Opened in background tab", android.widget.Toast.LENGTH_SHORT).show()
            },
            onOpenInPrivateTab = { url ->
                viewModel.openLinkInNewTab(url = url, openInBackground = false, isPrivate = true)
            },
            onCopyLinkAddress = { url ->
                val cleanUrl = com.sky.browser.privacy.UrlSanitizer.sanitize(url, stripTrackingParams)
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("URL", cleanUrl))
                android.widget.Toast.makeText(context, "Link address copied", android.widget.Toast.LENGTH_SHORT).show()
            },
            onCopyLinkText = { text ->
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Link Text", text))
                android.widget.Toast.makeText(context, "Link text copied", android.widget.Toast.LENGTH_SHORT).show()
            },
            onShareLink = { url ->
                val cleanUrl = com.sky.browser.privacy.UrlSanitizer.sanitize(url, stripTrackingParams)
                val shareIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_TEXT, cleanUrl)
                }
                context.startActivity(android.content.Intent.createChooser(shareIntent, "Share link"))
            },
            onShowQrCode = { url, title ->
                val cleanUrl = com.sky.browser.privacy.UrlSanitizer.sanitize(url, stripTrackingParams)
                qrCodePayload = cleanUrl to title
            },
            onOpenImageInNewTab = { imageUrl ->
                viewModel.openLinkInNewTab(
                    url = imageUrl, openInBackground = false, isPrivate = menuData.isPrivate
                )
            },
            onDownloadImage = { imageUrl ->
                // Real UA + originating tab/profile/private attribution;
                // data:/blob: images are handled inside the ViewModel.
                viewModel.handleDownloadRequest(
                    url = imageUrl,
                    userAgent = menuData.userAgent,
                    contentDisposition = "",
                    mimetype = "image/*",
                    contentLength = 0L,
                    originatingTabId = menuData.tabId,
                    originatingProfileId = menuData.profileId,
                    isPrivateOrigin = menuData.isPrivate
                )
            },
            onCopyImageAddress = { imageUrl ->
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Image URL", imageUrl))
                android.widget.Toast.makeText(context, "Image address copied", android.widget.Toast.LENGTH_SHORT).show()
            },
            onShareImage = { imageUrl ->
                val shareIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_TEXT, imageUrl)
                }
                context.startActivity(android.content.Intent.createChooser(shareIntent, "Share image"))
            },
            onCopyImage = { imageUrl -> viewModel.copyImageToClipboard(imageUrl) },
            onOpenExternal = { url -> viewModel.openExternalScheme(url) },
            onDismiss = { viewModel.dismissContextMenu() }
        )
    }

    // Overlays / Sheets
    if (showMenuSheet) {
        BrowserMenuSheet(
            isDesktopMode = activeTabState?.isDesktopMode == true,
            isBookmarked = isBookmarked,
            isPrivateMode = isPrivateMode,
            hasActiveUrl = !isHome,
            canReopenClosedTab = canReopenClosedTab,
            onNewTab = { viewModel.createNewTab() },
            onNewPrivateTab = { viewModel.togglePrivateMode() },
            onReopenClosedTab = { viewModel.reopenLastClosedTab() },
            onOpenProfiles = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.PROFILES) },
            onOpenReaderMode = { viewModel.openReaderMode() },
            onToggleBookmark = { viewModel.toggleBookmarkCurrentUrl() },
            onOpenBookmarks = { viewModel.openSheet(ActiveSheet.BOOKMARKS) },
            onOpenHistory = { viewModel.openSheet(ActiveSheet.HISTORY) },
            onOpenDownloads = { viewModel.openSheet(ActiveSheet.DOWNLOADS) },
            onStartFindInPage = { viewModel.startFindInPage() },
            onToggleDesktopMode = { viewModel.toggleDesktopMode() },
            onSharePage = { viewModel.shareCurrentPage() },
            onShowQrCode = {
                val cleanUrl = com.sky.browser.privacy.UrlSanitizer.sanitize(currentUrl, stripTrackingParams)
                if (cleanUrl.isNotBlank()) {
                    qrCodePayload = cleanUrl to (activeTabState?.title ?: "")
                }
            },
            onPrintPage = { viewModel.printCurrentPage() },
            onSaveOfflinePage = { viewModel.saveCurrentPageOffline() },
            onAddToHomeScreen = { viewModel.addCurrentPageToHomeScreen() },
            pageTextZoom = pageTextZoom,
            onPageTextZoomChange = { viewModel.setPageTextZoom(it) },
            onOpenPrivacyShield = { dismissAddressBar(); viewModel.openSheet(ActiveSheet.PRIVACY_SHIELD) },
            onOpenClearData = { showClearDataDialog = true },
            onOpenSettings = { viewModel.openSheet(ActiveSheet.SETTINGS) },
            onOpenUserScripts = { viewModel.openSheet(ActiveSheet.USER_SCRIPTS) },
            onExitBrowser = {
                // Exit means fully kill the app (Xi): stop every
                // foreground service and turn their toggles off so
                // nothing (MCP, Keep run Foreground, media) keeps the
                // process alive or restarts it. finishAndRemoveTask
                // alone left services + process running.
                MediaSessionManager.stopPlayback(context)
                runCatching {
                    com.sky.browser.mcp.McpSettings.init(context)
                    com.sky.browser.mcp.McpSettings.setEnabled(false)
                    com.sky.browser.mcp.McpService.stop(context)
                }
                runCatching {
                    com.sky.browser.foreground.KeepRunForegroundSettings.init(context)
                    com.sky.browser.foreground.KeepRunForegroundSettings.setEnabled(false)
                    com.sky.browser.foreground.KeepRunForegroundService.stop(context)
                }
                runCatching {
                    context.stopService(
                        android.content.Intent(
                            context,
                            com.sky.browser.media.MediaPlaybackService::class.java
                        )
                    )
                }
                val activity = context as? android.app.Activity
                // Clear the private jar/rows before finishing so exiting
                // from private mode leaves nothing behind.
                viewModel.exitBrowser {
                    activity?.finishAndRemoveTask()
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            },
            onDismiss = { showMenuSheet = false }
        )
    }

    qrCodePayload?.let { (qrUrl, qrTitle) ->
        QrCodeDialog(
            url = qrUrl,
            title = qrTitle,
            onDismiss = { qrCodePayload = null }
        )
    }

    if (showClearDataDialog) {
        ClearBrowsingDataDialog(
            activeProfileName = currentProfile?.displayName ?: "Active Profile",
            onConfirm = { history, cookies, cache, siteData, downloads, currentProfileOnly ->
                viewModel.executeClearData(history, cookies, cache, siteData, downloads, currentProfileOnly)
                showClearDataDialog = false
            },
            onDismiss = { showClearDataDialog = false }
        )
    }
}

/**
 * Settings sheet, isolated from [BrowserScreen] root state collection.
 * Collects only the flows Settings renders; callbacks are remembered so
 * [SettingsScreen] (all-stable params) is skippable when nothing it shows
 * changed — root recompositions no longer cascade into the Settings list.
 */
@Composable
private fun SettingsOverlay(
    viewModel: BrowserViewModel,
    visible: Boolean,
    onOpenClearData: () -> Unit
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200)) + slideInVertically(tween(250)) { it / 4 },
        exit = fadeOut(tween(150)) + slideOutVertically(tween(200)) { it / 4 }
    ) {
        BackHandler(enabled = true) { viewModel.dismissSheet() }
        val searchEngine by viewModel.searchEngine.collectAsStateWithLifecycle()
        val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
        val useMaterialYou by viewModel.useMaterialYou.collectAsStateWithLifecycle()
        val newTabStyle by viewModel.newTabStyle.collectAsStateWithLifecycle()
        val toolbarPosition by viewModel.toolbarPosition.collectAsStateWithLifecycle()
        val isWeatherEnabled by viewModel.isWeatherOnNewTab.collectAsStateWithLifecycle()
        val isWeatherFahrenheit by viewModel.isWeatherFahrenheit.collectAsStateWithLifecycle()
        val isAdBlockEnabled by viewModel.isAdBlockEnabled.collectAsStateWithLifecycle()
        val blockThirdPartyCookies by viewModel.blockThirdPartyCookies.collectAsStateWithLifecycle()
        val httpsMode by viewModel.httpsMode.collectAsStateWithLifecycle()
        val enableBackgroundPlay by viewModel.enableBackgroundPlay.collectAsStateWithLifecycle()
        val downloadProvider by viewModel.downloadProvider.collectAsStateWithLifecycle()
        val stripTrackingParams by viewModel.stripTrackingParams.collectAsStateWithLifecycle()
        val sendPrivacySignals by viewModel.sendPrivacySignals.collectAsStateWithLifecycle()
        val hideCookieBanners by viewModel.hideCookieBanners.collectAsStateWithLifecycle()
        val pageTextZoom by viewModel.pageTextZoom.collectAsStateWithLifecycle()
        SettingsScreen(
            searchEngine = searchEngine,
            onSearchEngineChange = remember(viewModel) { { viewModel.setSearchEngine(it) } },
            themeMode = themeMode,
            onThemeModeChange = remember(viewModel) { { viewModel.setThemeMode(it) } },
            useMaterialYou = useMaterialYou,
            onToggleMaterialYou = remember(viewModel) { { viewModel.setUseMaterialYou(it) } },
            newTabStyle = newTabStyle,
            onNewTabStyleChange = remember(viewModel) { { viewModel.setNewTabStyle(it) } },
            toolbarPosition = toolbarPosition,
            onToolbarPositionChange = remember(viewModel) { { viewModel.setToolbarPosition(it) } },
            isWeatherEnabled = isWeatherEnabled,
            onToggleWeather = remember(viewModel) { { viewModel.setWeatherOnNewTab(it) } },
            isWeatherFahrenheit = isWeatherFahrenheit,
            onToggleWeatherFahrenheit = remember(viewModel) { { viewModel.setWeatherFahrenheit(it) } },
            isAdBlockEnabled = isAdBlockEnabled,
            onToggleAdBlock = remember(viewModel) { { viewModel.setAdBlockEnabled(it) } },
            blockThirdPartyCookies = blockThirdPartyCookies,
            onToggleBlockThirdPartyCookies = remember(viewModel) { { viewModel.setBlockThirdPartyCookies(it) } },
            httpsMode = httpsMode,
            onHttpsModeChange = remember(viewModel) { { viewModel.setHttpsMode(it) } },
            enableBackgroundPlay = enableBackgroundPlay,
            onToggleBackgroundPlay = remember(viewModel) { { viewModel.setBackgroundPlay(it) } },
            downloadProvider = downloadProvider,
            onDownloadProviderChange = remember(viewModel) { { viewModel.setDownloadProvider(it) } },
            stripTrackingParams = stripTrackingParams,
            onToggleStripTrackingParams = remember(viewModel) { { viewModel.setStripTrackingParams(it) } },
            sendPrivacySignals = sendPrivacySignals,
            onToggleSendPrivacySignals = remember(viewModel) { { viewModel.setSendPrivacySignals(it) } },
            hideCookieBanners = hideCookieBanners,
            onToggleHideCookieBanners = remember(viewModel) { { viewModel.setHideCookieBanners(it) } },
            pageTextZoom = pageTextZoom,
            onPageTextZoomChange = remember(viewModel) { { viewModel.setPageTextZoom(it) } },
            onOpenRepository = remember(viewModel) {
                {
                    val repoUrl = "https://github.com/skynight137/sky-browser"
                    viewModel.dismissSheet()
                    val url = viewModel.activeTabState.value?.url
                    if (url.isNullOrBlank() || url == "about:blank") {
                        viewModel.navigateTo(repoUrl)
                    } else {
                        viewModel.openLinkInNewTab(
                            url = repoUrl, openInBackground = false,
                            isPrivate = viewModel.isPrivateMode.value
                        )
                    }
                }
            },
            onOpenClearData = onOpenClearData,
            onDismiss = remember(viewModel) { { viewModel.dismissSheet() } },
            modifier = Modifier.fillMaxSize()
        )
    }
}

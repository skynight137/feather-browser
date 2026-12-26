package com.sky.browser.ui.components

import android.os.Build
import android.webkit.WebView
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sky.browser.browser.*
import kotlinx.coroutines.launch
import androidx.compose.ui.layout.onSizeChanged
import com.sky.browser.diagnostics.Diagnostics

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    searchEngine: SearchEngine,
    onSearchEngineChange: (SearchEngine) -> Unit,
    themeMode: AppThemeMode,
    onThemeModeChange: (AppThemeMode) -> Unit,
    useMaterialYou: Boolean,
    onToggleMaterialYou: (Boolean) -> Unit,
    newTabStyle: NewTabStyle,
    onNewTabStyleChange: (NewTabStyle) -> Unit,
    toolbarPosition: ToolbarPosition = ToolbarPosition.BOTTOM,
    onToolbarPositionChange: (ToolbarPosition) -> Unit = {},
    isWeatherEnabled: Boolean = true,
    onToggleWeather: (Boolean) -> Unit = {},
    isWeatherFahrenheit: Boolean = false,
    onToggleWeatherFahrenheit: (Boolean) -> Unit = {},
    isAdBlockEnabled: Boolean,
    onToggleAdBlock: (Boolean) -> Unit,
    blockThirdPartyCookies: Boolean,
    onToggleBlockThirdPartyCookies: (Boolean) -> Unit,
    httpsMode: HttpsMode,
    onHttpsModeChange: (HttpsMode) -> Unit,
    enableBackgroundPlay: Boolean,
    onToggleBackgroundPlay: (Boolean) -> Unit,
    downloadProvider: DownloadProvider,
    onDownloadProviderChange: (DownloadProvider) -> Unit,
    stripTrackingParams: Boolean = true,
    onToggleStripTrackingParams: (Boolean) -> Unit = {},
    sendPrivacySignals: Boolean = true,
    onToggleSendPrivacySignals: (Boolean) -> Unit = {},
    hideCookieBanners: Boolean = true,
    onToggleHideCookieBanners: (Boolean) -> Unit = {},
    pageTextZoom: Int = 100,
    onPageTextZoomChange: (Int) -> Unit = {},
    onOpenRepository: () -> Unit = {},
    onOpenClearData: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    val webViewInfo = remember {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val pkg = WebView.getCurrentWebViewPackage()
                "${pkg?.packageName ?: "Android System WebView"} (${pkg?.versionName ?: "Standard"})"
            } else {
                "Android System WebView"
            }
        } catch (e: Exception) {
            "Android System WebView"
        }
    }

    val supportsMaterialYou = remember {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    }
    // MCP state collected once here (audit stripped in the holder) so the
    // MCP blocks below can be separate LazyColumn items.
    val mcpHolder = rememberMcpSettingsHolder()

    // Settings clean look: search + collapsible advanced group.
    var settingsQuery by rememberSaveable { mutableStateOf("") }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    val searching = settingsQuery.isNotBlank()
    fun matches(keywords: String) = settingsQueryMatches(settingsQuery, keywords)
    val showQuick = matches(
        "quick toggles ad tracker blocker background play mcp server keep run foreground experimental"
    )
    val showSearch = matches("search engine default google duckduckgo bing brave")
    val showAppearance = matches(
        "appearance theme mode light dark amoled material you dynamic colors toolbar position text zoom"
    )
    val showNewTab = matches("new tab page layout style weather temperature celsius fahrenheit home")
    val showMedia = matches("media background playback play youtube audio video")
    val showDownloads = matches("downloads download provider external manager 1dm adm idm")
    val showDefaultBrowser = matches("default browser open links role")
    val showPrivacy1 = matches("privacy security ad tracker blocker block third party cookies")
    val showPrivacy2 = matches(
        "privacy tracking consent strip link parameters utm fbclid gclid global privacy control gpc " +
            "do not track dnt cookie consent popups banners hide"
    )
    val showPrivacy3 = matches("privacy https enforcement prefer only clear browsing data cache delete")
    val showUpdates = matches("updates update source stable beta check automatically version download install")
    val showAbout = matches("about engine version webview source code github developer")
    val showKeepFg = matches("keep run foreground experimental background notification preview render")
    val showMcp = matches(
        "mcp server pairing token qr evaluate_js javascript cookies private tabs profile scope audit log endpoint port"
    )
    val showDiagnostics = matches("diagnostics export freeze stall frame timings clear stalls")
    val showBrowserCategory =
        showSearch || showAppearance || showNewTab || showMedia || showDownloads || showDefaultBrowser
    val showPrivacyCategory = showPrivacy1 || showPrivacy2 || showPrivacy3
    val showSystemCategory = showUpdates || showAbout
    val showAdvancedHeader = showKeepFg || showMcp || showDiagnostics
    // Searching forces the advanced group open: a match must never stay
    // hidden behind the collapsed header.
    val showAdvancedChildren = advancedExpanded || searching
    val anySettingsVisible = showQuick || showBrowserCategory || showPrivacyCategory ||
        showSystemCategory || showAdvancedHeader

    // Freeze diagnostics: frame timing while Settings is on screen.
    DisposableEffect(Unit) {
        Diagnostics.startFrameRecording()
        onDispose { Diagnostics.stopFrameRecording() }
    }
    val diagnosticsScope = rememberCoroutineScope()
    val diagnosticsExportLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            diagnosticsScope.launch {
                val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        val extra = org.json.JSONObject()
                            .put("mcpAuditEntries", com.sky.browser.mcp.McpSettings.auditCount())
                        context.contentResolver.openOutputStream(uri)?.use {
                            it.write(Diagnostics.exportJson(extra).toByteArray(Charsets.UTF_8))
                        } ?: error("no output stream")
                    }.isSuccess
                }
                android.widget.Toast.makeText(
                    context,
                    if (ok) "Diagnostics exported" else "Diagnostics export failed",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    Scaffold(
        topBar = {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                tonalElevation = 4.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.statusBars)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 10.dp)
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back to Browser",
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Settings",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    OutlinedTextField(
                        value = settingsQuery,
                        onValueChange = { settingsQuery = it },
                        singleLine = true,
                        placeholder = { Text("Search settings") },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = null
                            )
                        },
                        trailingIcon = if (settingsQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { settingsQuery = "" }) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Clear search"
                                    )
                                }
                            }
                        } else null,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                    )
                }
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
        modifier = modifier.fillMaxSize()
    ) { innerPadding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = innerPadding.calculateTopPadding() + 16.dp,
                bottom = innerPadding.calculateBottomPadding() + 32.dp
            ),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            // Clean look (Xi, 2026-12-26): quick toggles on top, then

            // grouped categories; Advanced & Experimental collapsed by

            // default. Search filters sections by keyword and forces

            // the advanced group open so matches are never hidden.

            if (showQuick) {
                item(key = "quick_toggles") {
                    val keepFgContext = LocalContext.current
                    remember { com.sky.browser.foreground.KeepRunForegroundSettings.init(keepFgContext) }
                    val keepFgEnabled by com.sky.browser.foreground.KeepRunForegroundSettings.enabled.collectAsState()
                    val mcpState = mcpHolder.state.value
                    GlassySettingsCard(
                        title = "QUICK TOGGLES",
                        icon = Icons.Default.Tune
                    ) {
                        QuickToggleRow(
                            title = "Ad & Tracker Blocker",
                            subtitle = "Blocks ads, tracking beacons & telemetry",
                            checked = isAdBlockEnabled,
                            onChange = onToggleAdBlock
                        )
                        QuickToggleDivider()
                        QuickToggleRow(
                            title = "Background Play",
                            subtitle = "Keep media playing when switching tabs or minimizing",
                            checked = enableBackgroundPlay,
                            onChange = onToggleBackgroundPlay
                        )
                        QuickToggleDivider()
                        QuickToggleRow(
                            title = "MCP server",
                            subtitle = if (mcpState.running) "Running at ${mcpHolder.endpoint}"
                            else "Stopped — details in Advanced & Experimental",
                            checked = mcpState.enabled,
                            onChange = { mcpHolder.setMcpEnabled(it) }
                        )
                        QuickToggleDivider()
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "Keep run Foreground",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = MaterialTheme.colorScheme.tertiaryContainer
                                    ) {
                                        Text(
                                            text = "Experimental",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = "Background page preview in a notification",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = keepFgEnabled,
                                onCheckedChange = {
                                    com.sky.browser.foreground.KeepRunForegroundSettings.setEnabled(it)
                                    com.sky.browser.foreground.KeepRunForegroundService.sync(keepFgContext)
                                }
                            )
                        }
                    }
                }
            }

            if (showBrowserCategory) {
                item(key = "cat_browser") { SettingsCategoryHeader("BROWSER") }
            }

            if (showSearch) {
                item(key = "search_section") {
                    GlassySettingsCard(
                        title = "SEARCH & GENERAL",
                        icon = Icons.Default.Search
                    ) {
                        Text(
                            text = "Default Search Engine",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        SearchEngine.entries.forEach { engine ->
                            val isSelected = searchEngine == engine
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSearchEngineChange(engine) }
                                    .padding(vertical = 2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                ) {
                                    RadioButton(
                                        selected = isSelected,
                                        onClick = { onSearchEngineChange(engine) }
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = engine.displayName,
                                        fontSize = 14.sp,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (showAppearance) {
                item(key = "appearance_section") {
                    GlassySettingsCard(
                        title = "APPEARANCE & THEME",
                        icon = Icons.Default.Palette
                    ) {
                        Text(
                            text = "Theme Mode",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Light, Dark, or AMOLED pitch black",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                listOf(AppThemeMode.SYSTEM, AppThemeMode.LIGHT).forEach { mode ->
                                    val isSelected = themeMode == mode
                                    FilterChip(
                                        selected = isSelected,
                                        onClick = { onThemeModeChange(mode) },
                                        shape = RoundedCornerShape(10.dp),
                                        label = {
                                            Box(
                                                modifier = Modifier.fillMaxWidth(),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = if (mode == AppThemeMode.SYSTEM) "System Default" else "Light Theme",
                                                    fontSize = 12.sp,
                                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                                )
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                listOf(AppThemeMode.DARK, AppThemeMode.AMOLED).forEach { mode ->
                                    val isSelected = themeMode == mode
                                    FilterChip(
                                        selected = isSelected,
                                        onClick = { onThemeModeChange(mode) },
                                        shape = RoundedCornerShape(10.dp),
                                        label = {
                                            Box(
                                                modifier = Modifier.fillMaxWidth(),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = if (mode == AppThemeMode.DARK) "Dark Theme" else "AMOLED Black",
                                                    fontSize = 12.sp,
                                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                                )
                                            }
                                        },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }

                        if (supportsMaterialYou) {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 12.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                            )

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Material You Dynamic Colors",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "Accent colors from your wallpaper",
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = useMaterialYou,
                                    onCheckedChange = onToggleMaterialYou
                                )
                            }
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)
                        )

                        Text(
                            text = "Toolbar Position",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Floating dock or classic top bar",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ToolbarPosition.entries.forEach { pos ->
                                val isSelected = toolbarPosition == pos
                                FilterChip(
                                    selected = isSelected,
                                    onClick = { onToolbarPositionChange(pos) },
                                    shape = RoundedCornerShape(10.dp),
                                    border = FilterChipDefaults.filterChipBorder(
                                        enabled = true,
                                        selected = isSelected,
                                        borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f),
                                        selectedBorderColor = MaterialTheme.colorScheme.primary,
                                        borderWidth = 1.dp,
                                        selectedBorderWidth = 1.5.dp
                                    ),
                                    colors = FilterChipDefaults.filterChipColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                        labelColor = MaterialTheme.colorScheme.onSurface,
                                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                    ),
                                    label = {
                                        Box(
                                            modifier = Modifier.fillMaxWidth(),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = pos.displayName,
                                                fontSize = 12.sp,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                            )
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Default Web Page Text Zoom",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Text scale across websites ($pageTextZoom%)",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (pageTextZoom != 100) {
                                TextButton(onClick = { onPageTextZoomChange(100) }) {
                                    Text("Reset", fontSize = 12.sp)
                                }
                            }
                        }
                        // Local drag state: committing per tick wrote prefs and
                        // re-zoomed every WebView on the main thread mid-scroll.
                        var zoomDrag by remember(pageTextZoom) { mutableStateOf(pageTextZoom.toFloat()) }
                        Slider(
                            value = zoomDrag,
                            onValueChange = { raw ->
                                zoomDrag = ((raw / 10f).toInt() * 10).coerceIn(50, 200).toFloat()
                            },
                            onValueChangeFinished = { onPageTextZoomChange(zoomDrag.toInt()) },
                            valueRange = 50f..200f,
                            steps = 14
                        )
                    }
                }
            }

            if (showNewTab) {
                item(key = "new_tab_section") {
                    GlassySettingsCard(
                        title = "NEW TAB PAGE",
                        icon = Icons.Default.Tab
                    ) {
                        Text(
                            text = "Layout Style",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Look and density of the home tab",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            NewTabStyle.entries.forEach { style ->
                                FilterChip(
                                    selected = newTabStyle == style,
                                    onClick = { onNewTabStyleChange(style) },
                                    label = { Text(style.displayName, fontSize = 12.sp) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                        )

                        // Weather on New Tab toggle
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Local Weather Widget",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Real-time weather on the home tab, no location permission",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = isWeatherEnabled,
                                onCheckedChange = onToggleWeather
                            )
                        }

                        if (isWeatherEnabled) {
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 12.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                            )

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Temperature Unit",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = if (isWeatherFahrenheit) "Displaying in Fahrenheit (°F)" else "Displaying in Celsius (°C)",
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                FilterChip(
                                    selected = isWeatherFahrenheit,
                                    onClick = { onToggleWeatherFahrenheit(!isWeatherFahrenheit) },
                                    label = { Text(if (isWeatherFahrenheit) "°F" else "°C", fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                                )
                            }
                        }
                    }
                }
            }

            if (showMedia) {
                item(key = "media_section") {
                    GlassySettingsCard(
                        title = "MEDIA & BACKGROUND PLAYBACK",
                        icon = Icons.Default.PlayCircle
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Background Play (YouTube & Media)",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Keep playing when switching tabs or minimizing",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = enableBackgroundPlay,
                                onCheckedChange = onToggleBackgroundPlay
                            )
                        }
                    }
                }
            }

            if (showDownloads) {
                item(key = "downloads_section") {
                    GlassySettingsCard(
                        title = "DOWNLOADS & EXTERNAL TOOLS",
                        icon = Icons.Default.Download
                    ) {
                        Text(
                            text = "Download Provider",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Built-in manager or your external download app (1DM, ADM, IDM)",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        DownloadProvider.entries.forEach { provider ->
                            val isSelected = downloadProvider == provider
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onDownloadProviderChange(provider) }
                                    .padding(vertical = 2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                ) {
                                    RadioButton(
                                        selected = isSelected,
                                        onClick = { onDownloadProviderChange(provider) }
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column {
                                        Text(
                                            text = provider.displayName,
                                            fontSize = 14.sp,
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = provider.description,
                                            fontSize = 11.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (showDefaultBrowser) {
                item(key = "default_browser_section") {
                    GlassySettingsCard(
                        title = "DEFAULT BROWSER",
                        icon = Icons.Default.Public
                    ) {
                        var isDefaultBrowser by remember { mutableStateOf(false) }
                        var roleAvailable by remember { mutableStateOf(false) }
                        val roleScope = rememberCoroutineScope()
                        // RoleManager is a binder call into system_server; keep
                        // it off the main thread so it cannot stall scroll when
                        // this item is prefetched.
                        suspend fun refreshRoleState() {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                val (available, held) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    val rm = context.getSystemService(android.app.role.RoleManager::class.java)
                                    (rm?.isRoleAvailable(android.app.role.RoleManager.ROLE_BROWSER) == true) to
                                        (rm?.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER) == true)
                                }
                                roleAvailable = available
                                isDefaultBrowser = held
                            }
                        }
                        val roleLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
                            contract = androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
                        ) { roleScope.launch { refreshRoleState() } }
                        LaunchedEffect(Unit) { refreshRoleState() }
                        Text(
                            text = when {
                                isDefaultBrowser -> "Sky is your default browser"
                                roleAvailable -> "Open links from other apps in Sky"
                                else -> "Set Sky as the default browser in system settings"
                            },
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = {
                                try {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && roleAvailable && !isDefaultBrowser) {
                                        roleScope.launch {
                                            val intent = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                val rm = context.getSystemService(android.app.role.RoleManager::class.java)
                                                rm?.createRequestRoleIntent(android.app.role.RoleManager.ROLE_BROWSER)
                                            }
                                            if (intent != null) roleLauncher.launch(intent)
                                        }
                                    } else {
                                        context.startActivity(
                                            android.content.Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                                        )
                                    }
                                } catch (e: Exception) {
                                    android.widget.Toast.makeText(
                                        context,
                                        "Unable to open default browser settings",
                                        android.widget.Toast.LENGTH_SHORT
                                    ).show()
                                }
                            },
                            enabled = !isDefaultBrowser,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Default.Public,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (isDefaultBrowser) "Default Browser" else "Set as Default Browser")
                        }
                    }
                }
            }

            if (showPrivacyCategory) {
                item(key = "cat_privacy") { SettingsCategoryHeader("PRIVACY & SECURITY") }
            }

            if (showPrivacy1) {
                item(key = "privacy_section") {
                    GlassySettingsCard(
                        title = "PRIVACY & SECURITY",
                        icon = Icons.Default.Shield
                    ) {
                        // Ad & Tracker Blocker
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Ad & Tracker Blocker",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Blocks ads, tracking beacons & telemetry",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = isAdBlockEnabled,
                                onCheckedChange = onToggleAdBlock
                            )
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                        )

                        // 3rd-Party Cookies
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Block 3rd-Party Cookies",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Prevents cross-site tracking and profiling",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        Switch(
                            checked = blockThirdPartyCookies,
                            onCheckedChange = onToggleBlockThirdPartyCookies
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 12.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                    )

                    }
                }
            }

            if (showPrivacy2) {
                item(key = "privacy_section_2") {
                    GlassySettingsCard(
                        title = "TRACKING & CONSENT",
                        icon = Icons.Default.Shield
                    ) {
                    // Strip Tracking Parameters
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Strip Link Tracking Parameters",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Removes utm_*, fbclid, gclid and similar tokens from URLs",
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = stripTrackingParams,
                            onCheckedChange = onToggleStripTrackingParams
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 12.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                    )

                    // Global Privacy Control (GPC) & Do Not Track
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Global Privacy Control (GPC) & DNT",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Ask sites not to sell or share your data (GPC + DNT)",
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = sendPrivacySignals,
                            onCheckedChange = onToggleSendPrivacySignals
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 12.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                    )

                    // Cookie Consent Banner Auto-Decliner
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Hide Cookie Consent Popups",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Auto-declines non-essential cookie banners, hides overlays",
                                fontSize = 11.5.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = hideCookieBanners,
                            onCheckedChange = onToggleHideCookieBanners
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 12.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                    )

                    }
                }
            }

            if (showPrivacy3) {
                item(key = "privacy_section_3") {
                    GlassySettingsCard(
                        title = "HTTPS & DATA",
                        icon = Icons.Default.Shield
                    ) {
                    // HTTPS Enforcement
                        Text(
                            text = "HTTPS Enforcement",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(
                                HttpsMode.PREFER_HTTPS to "Prefer HTTPS",
                                HttpsMode.HTTPS_ONLY to "HTTPS Only",
                                HttpsMode.NORMAL to "Standard"
                            ).forEach { (mode, label) ->
                                val isSelected = httpsMode == mode
                                FilterChip(
                                    selected = isSelected,
                                    onClick = { onHttpsModeChange(mode) },
                                    shape = RoundedCornerShape(10.dp),
                                    label = {
                                        Box(
                                            modifier = Modifier.fillMaxWidth(),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = label,
                                                fontSize = 11.5.sp,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                            )
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                        )

                        // Clear data button
                        OutlinedButton(
                            onClick = onOpenClearData,
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Clear Browsing Data & Cache", fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }

            if (showSystemCategory) {
                item(key = "cat_system") { SettingsCategoryHeader("SYSTEM") }
            }

            if (showUpdates) {
                updateItems()
            }

            if (showAbout) {
                item(key = "about_section") {
                    GlassySettingsCard(
                        title = "ABOUT & ENGINE",
                        icon = Icons.Default.Info
                    ) {
                        Text(
                            text = "Sky Browser",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Sky Browser — our browser, built our way",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "Version ${com.sky.browser.BuildConfig.VERSION_NAME} • Jetpack Compose M3 • Multi-Profile Identities & Adblock",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Engine Info:",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = webViewInfo,
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                        )

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(onClick = onOpenRepository)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Code,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "About Developer & Source Code",
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "skynight137/sky-browser on GitHub",
                                        fontSize = 11.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = "Open GitHub Repository",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (showAdvancedHeader) {
                item(key = "advanced_header") {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 2.dp,
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.85f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(enabled = !searching) { advancedExpanded = !advancedExpanded }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Science,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "ADVANCED & EXPERIMENTAL",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.9.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = "MCP server · Keep run Foreground · Diagnostics",
                                    fontSize = 11.5.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (!searching) {
                                Icon(
                                    imageVector = if (showAdvancedChildren)
                                        Icons.Default.KeyboardArrowUp
                                    else Icons.Default.KeyboardArrowDown,
                                    contentDescription = if (showAdvancedChildren)
                                        "Collapse advanced settings"
                                    else "Expand advanced settings",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            if (showAdvancedChildren && showKeepFg) {
                keepRunForegroundItems()
            }

            if (showAdvancedChildren && showMcp) {
                mcpSettingsItems(mcpHolder, mcpHolder.state.value.enabled)
            }

            if (showAdvancedChildren && showDiagnostics) {
                item(key = "diagnostics_section") {
                    GlassySettingsCard(
                        title = "DIAGNOSTICS",
                        icon = Icons.Default.BugReport
                    ) {
                        Text(
                            text = "Scroll Settings, then export sky-diagnostics.json and send it back. " +
                                "Frame timings + stall traces only — no browsing data, cookies, or tokens.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row {
                            Button(onClick = { diagnosticsExportLauncher.launch("sky-diagnostics.json") }) {
                                Text("Export diagnostics")
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedButton(onClick = {
                                Diagnostics.clearStalls()
                                android.widget.Toast.makeText(
                                    context, "Stall records cleared", android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }) { Text("Clear stalls") }
                        }
                    }
                }
            }

            if (!anySettingsVisible) {
                item(key = "settings_no_results") {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp)
                    ) {
                        Text(
                            text = "No settings match \"$settingsQuery\"",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        TextButton(onClick = { settingsQuery = "" }) {
                            Text("Clear search")
                        }
                    }
                }
            }
        }
    }
}

/**
 * Elevated Settings Card Container with solid surface, crisp borders, and soft ambient shadow for pristine light mode distinction.
 */
@Composable
internal fun GlassySettingsCard(
    title: String,
    icon: ImageVector,
    content: @Composable ColumnScope.() -> Unit
) {
    val composeStartNanos = remember { System.nanoTime() }
    var timingRecorded by remember { mutableStateOf(false) }
    SideEffect {
        if (!timingRecorded) {
            timingRecorded = true
            Diagnostics.recordSection(
                title, (System.nanoTime() - composeStartNanos) / 1_000_000, 0
            )
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth().onSizeChanged {
            Diagnostics.recordSection(title, 0, it.height)
        }
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp)
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = title,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.9.sp,
                color = MaterialTheme.colorScheme.primary
            )
        }

        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            border = BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.85f)
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                content = content
            )
        }
    }
}

/**
 * Settings search matching: every whitespace-separated query token must
 * appear in the section keywords (case-insensitive). Blank query matches
 * everything. Pure so it is unit-testable.
 */
internal fun settingsQueryMatches(query: String, keywords: String): Boolean {
    val tokens = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return true
    val haystack = keywords.lowercase()
    return tokens.all { it in haystack }
}

/** Small category label above a group of settings cards. */
@Composable
internal fun SettingsCategoryHeader(title: String) {
    Text(
        text = title,
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp)
    )
}

@Composable
private fun QuickToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun QuickToggleDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = 10.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
    )
}

@Composable
fun ClearBrowsingDataDialog(
    activeProfileName: String = "Active Profile",
    onConfirm: (
        clearHistory: Boolean,
        clearCookies: Boolean,
        clearCache: Boolean,
        clearSiteData: Boolean,
        clearDownloads: Boolean,
        currentProfileOnly: Boolean
    ) -> Unit,
    onDismiss: () -> Unit
) {
    var clearHistory by remember { mutableStateOf(true) }
    var clearCookies by remember { mutableStateOf(true) }
    var clearCache by remember { mutableStateOf(true) }
    var clearSiteData by remember { mutableStateOf(true) }
    var clearDownloads by remember { mutableStateOf(false) }
    var currentProfileOnly by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clear Browsing Data", fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text(
                    text = "Profile scope:",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = currentProfileOnly,
                        onClick = { currentProfileOnly = true },
                        label = { Text(activeProfileName, fontSize = 12.sp, maxLines = 1) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = !currentProfileOnly,
                        onClick = { currentProfileOnly = false },
                        label = { Text("All Profiles", fontSize = 12.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Select the data categories you would like to purge:",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { clearHistory = !clearHistory }
                        .padding(vertical = 4.dp)
                ) {
                    Checkbox(checked = clearHistory, onCheckedChange = { clearHistory = it })
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Browsing History", fontSize = 14.sp)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            val next = !clearCookies
                            clearCookies = next
                            clearSiteData = next
                        }
                        .padding(vertical = 4.dp)
                ) {
                    Checkbox(
                        checked = clearCookies,
                        onCheckedChange = {
                            clearCookies = it
                            clearSiteData = it
                        }
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Cookies & Site Storage", fontSize = 14.sp)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { clearCache = !clearCache }
                        .padding(vertical = 4.dp)
                ) {
                    Checkbox(checked = clearCache, onCheckedChange = { clearCache = it })
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Cached Images & Files", fontSize = 14.sp)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { clearDownloads = !clearDownloads }
                        .padding(vertical = 4.dp)
                ) {
                    Checkbox(checked = clearDownloads, onCheckedChange = { clearDownloads = it })
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Downloads & Offline Archives", fontSize = 14.sp)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(
                        clearHistory,
                        clearCookies,
                        clearCache,
                        clearSiteData,
                        clearDownloads,
                        currentProfileOnly
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            ) {
                Text("Clear Data")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

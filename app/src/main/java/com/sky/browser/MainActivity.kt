package com.sky.browser

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sky.browser.browser.BrowserViewModel
import com.sky.browser.media.MediaSessionManager
import com.sky.browser.ui.BrowserScreen
import com.sky.browser.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {

    private val viewModel: BrowserViewModel by viewModels()
    private var notificationPermissionRequested = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // No action needed; notification is posted only when media actively begins playing
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.sky.browser.mcp.McpRegistry.registerViewModel(viewModel)
        com.sky.browser.mcp.McpService.sync(this)
        com.sky.browser.foreground.KeepRunForegroundService.sync(this)
        com.sky.browser.update.UpdateManager.init(this)
        com.sky.browser.update.UpdateManager.checkOnLaunch(this)
        enableEdgeToEdge()
        enableHighRefreshRate()

        handleIntent(intent)

        setContent {
            val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
            val useMaterialYou by viewModel.useMaterialYou.collectAsStateWithLifecycle()
            val isPrivateMode by viewModel.isPrivateMode.collectAsStateWithLifecycle()
            val playbackState by MediaSessionManager.playbackState.collectAsStateWithLifecycle()

            LaunchedEffect(playbackState) {
                if (playbackState == com.sky.browser.media.BrowserPlaybackState.PLAYING ||
                    playbackState == com.sky.browser.media.BrowserPlaybackState.BUFFERING
                ) {
                    requestNotificationPermissionIfNeeded()
                }
            }

            MyApplicationTheme(
                themeMode = themeMode,
                useMaterialYou = useMaterialYou,
                isPrivateMode = isPrivateMode
            ) {
                BrowserScreen(
                    viewModel = viewModel,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !notificationPermissionRequested &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionRequested = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun enableHighRefreshRate() {
        if (com.sky.browser.browser.DeviceUtils.isEmulator) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val currentDisplay = display
                val maxRefresh = currentDisplay?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 0f
                if (maxRefresh > 60f) {
                    val params = window.attributes
                    params.preferredRefreshRate = maxRefresh
                    window.attributes = params
                }
            } else {
                @Suppress("DEPRECATION")
                val currentDisplay = windowManager.defaultDisplay
                val maxRefresh = currentDisplay?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 0f
                if (maxRefresh > 60f) {
                    val params = window.attributes
                    params.preferredRefreshRate = maxRefresh
                    window.attributes = params
                }
            }
        } catch (e: Throwable) {
            // Safe fallback if display mode adjustment is restricted by system
        }
    }

    override fun onResume() {
        super.onResume()
        com.sky.browser.mcp.McpRegistry.setActivityResumed(true)
    }

    override fun onPause() {
        com.sky.browser.mcp.McpRegistry.setActivityResumed(false)
        // Capture the page frame while the window/compositor is still
        // alive; after backgrounding Chromium pauses it and offscreen
        // draws come back blank on real devices.
        com.sky.browser.foreground.KeepRunForegroundService.poke(this)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val action = intent?.action
        val data = intent?.dataString
        when (action) {
            Intent.ACTION_VIEW -> if (!data.isNullOrBlank()) {
                viewModel.openExternalUrl(data)
                intent.data = null
            }
            Intent.ACTION_SEND -> {
                val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                if (!shared.isNullOrBlank()) {
                    // Shared text often wraps the link in prose; prefer the first URL.
                    val url = Regex("https?://\\S+").find(shared)?.value?.trimEnd('.', ',', ')', ']')
                    viewModel.openExternalUrl(url ?: shared)
                    intent.removeExtra(Intent.EXTRA_TEXT)
                }
            }
            Intent.ACTION_WEB_SEARCH -> {
                val query = intent.getStringExtra(android.app.SearchManager.QUERY)?.trim()
                if (!query.isNullOrBlank()) {
                    viewModel.openExternalUrl(query)
                    intent.removeExtra(android.app.SearchManager.QUERY)
                }
            }
        }

        // Tapping the media notification / lock screen player should land on the tab that is
        // playing, not on whatever tab happened to be active last.
        val mediaTabId = intent?.getStringExtra(com.sky.browser.media.MediaPlaybackService.EXTRA_MEDIA_TAB_ID)
        if (!mediaTabId.isNullOrBlank()) {
            intent.removeExtra(com.sky.browser.media.MediaPlaybackService.EXTRA_MEDIA_TAB_ID)
            viewModel.openMediaTab(mediaTabId)
        }

        // Tapping the update notification downloads the pending build
        // and opens the system install prompt.
        if (intent?.getBooleanExtra(
                com.sky.browser.update.UpdateManager.EXTRA_UPDATE_ACTION, false
            ) == true
        ) {
            intent.removeExtra(com.sky.browser.update.UpdateManager.EXTRA_UPDATE_ACTION)
            com.sky.browser.update.UpdateManager.downloadAndInstall(this)
        }
    }
}

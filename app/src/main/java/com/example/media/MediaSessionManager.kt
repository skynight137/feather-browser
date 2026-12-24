package com.example.media

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class BrowserMediaMetadata(
    val title: String,
    val artist: String,
    val album: String = "",
    val artworkUrl: String = "",
    val tabId: String = "",
    val durationMs: Long = 0L,
    /** Private-tab media: notification/lock screen must not show its title/artwork. */
    val isPrivate: Boolean = false
)

enum class MediaControlAction {
    PLAY,
    PAUSE,
    TOGGLE_PLAY_PAUSE,
    NEXT,
    PREVIOUS,
    STOP
}

enum class BrowserPlaybackState {
    IDLE,
    BUFFERING,
    PLAYING,
    PAUSED,
    ENDED
}

object MediaSessionManager {

    private val scope = CoroutineScope(Dispatchers.Main.immediate)

    private val _currentMetadata = MutableStateFlow<BrowserMediaMetadata?>(null)
    val currentMetadata = _currentMetadata.asStateFlow()

    private val _playbackState = MutableStateFlow(BrowserPlaybackState.IDLE)
    val playbackState = _playbackState.asStateFlow()

    private val _activeMediaTabId = MutableStateFlow<String?>(null)
    val activeMediaTabId = _activeMediaTabId.asStateFlow()

    private val _currentPositionMs = MutableStateFlow(0L)
    val currentPositionMs = _currentPositionMs.asStateFlow()

    /** Playback speed reported by the page, surfaced in the system media player. */
    private val _currentPlaybackRate = MutableStateFlow(1f)
    val currentPlaybackRate = _currentPlaybackRate.asStateFlow()

    private val _controlActions = MutableSharedFlow<MediaControlAction>(extraBufferCapacity = 16)
    val controlActions = _controlActions.asSharedFlow()

    // Strong/weak registry of WebViews per tabId so background commands can be directly dispatched
    private val webViewRegistry = java.util.concurrent.ConcurrentHashMap<String, java.lang.ref.WeakReference<android.webkit.WebView>>()

    @Volatile
    private var isServiceActive = false

    fun registerWebView(tabId: String, webView: android.webkit.WebView) {
        webViewRegistry[tabId] = java.lang.ref.WeakReference(webView)
    }

    fun unregisterWebView(tabId: String) {
        webViewRegistry.remove(tabId)
    }

    fun updateMetadata(
        context: Context,
        tabId: String,
        title: String,
        artist: String,
        album: String = "",
        artworkUrl: String = "",
        durationMs: Long = 0L,
        isPrivate: Boolean = false
    ) {
        // Steal guard: a tab that does not own the session may only take it
        // over by actually playing (updatePlaybackState PLAYING claims
        // ownership first; the page script reports state before metadata).
        // A paused preload in another tab must not replace the notification.
        val ownerTabId = _activeMediaTabId.value
        if (ownerTabId != null && ownerTabId != tabId) {
            return
        }
        val cleanTitle = title.trim().ifBlank { "Playing Audio" }
        val cleanArtist = artist.trim().ifBlank { "Feather Browser" }
        val current = _currentMetadata.value
        val isSameTrack = current?.tabId == tabId &&
            current.title == cleanTitle &&
            current.artist == cleanArtist &&
            (artworkUrl.isBlank() || current.artworkUrl.isBlank() || current.artworkUrl == artworkUrl)
        val effectiveArtworkUrl = if (artworkUrl.isNotBlank()) {
            artworkUrl
        } else if (isSameTrack && current.artworkUrl.isNotBlank()) {
            current.artworkUrl
        } else {
            ""
        }
        // Never carry the previous video's duration into a new track. That was the cause of
        // the notification seek bar briefly showing the old length (or the ad's length).
        val effectiveDuration = when {
            durationMs > 0L -> durationMs
            isSameTrack -> current?.durationMs ?: 0L
            else -> 0L
        }
        val meta = BrowserMediaMetadata(
            title = cleanTitle,
            artist = cleanArtist,
            album = album,
            artworkUrl = effectiveArtworkUrl,
            tabId = tabId,
            durationMs = effectiveDuration,
            isPrivate = isPrivate
        )
        _currentMetadata.value = meta
        _activeMediaTabId.value = tabId

        // Only start or update service if media is currently playing or service is already active
        if (_playbackState.value == BrowserPlaybackState.PLAYING || _playbackState.value == BrowserPlaybackState.BUFFERING || isServiceActive) {
            startOrUpdateService(context)
        }
    }

    fun updatePlaybackState(
        context: Context,
        tabId: String,
        state: BrowserPlaybackState,
        isPrivate: Boolean = false
    ) {
        val isCurrentlyActive = _playbackState.value == BrowserPlaybackState.PLAYING || _playbackState.value == BrowserPlaybackState.BUFFERING
        val isNewActive = state == BrowserPlaybackState.PLAYING || state == BrowserPlaybackState.BUFFERING

        // PAUSED/ENDED from a tab that does not own the session is noise
        // (e.g. the previous tab pausing after being replaced, or a preload
        // in a background tab): it must not pause/end the owner's session.
        val ownerTabId = _activeMediaTabId.value
        if (!isNewActive && ownerTabId != null && ownerTabId != tabId) {
            return
        }

        if (!isNewActive && !isCurrentlyActive && !isServiceActive) {
            return
        }

        if (isNewActive) {
            val prevTabId = _activeMediaTabId.value
            if (prevTabId != null && prevTabId != tabId) {
                // Another tab has started playing media! Pause the previous tab so sound sources don't overlap
                val prevWebView = webViewRegistry[prevTabId]?.get()
                prevWebView?.post {
                    prevWebView.evaluateJavascript(
                        "if (typeof window.__feather_media_pause === 'function') { window.__feather_media_pause(); }",
                        null
                    )
                }
            }
        }

        _playbackState.value = state
        _activeMediaTabId.value = tabId

        if (state == BrowserPlaybackState.ENDED) {
            onMediaEnded(context, tabId)
            return
        }

        if (isNewActive) {
            if (_currentMetadata.value == null) {
                _currentMetadata.value = BrowserMediaMetadata(
                    title = "YouTube Video",
                    artist = "YouTube",
                    album = "Feather Browser",
                    artworkUrl = "",
                    tabId = tabId,
                    isPrivate = isPrivate
                )
            } else if (_currentMetadata.value?.tabId != tabId) {
                // Claiming ownership from another tab: drop its metadata so
                // the notification never shows the previous tab's track
                // (or its private flag) under the new owner.
                _currentMetadata.value = BrowserMediaMetadata(
                    title = "YouTube Video",
                    artist = "YouTube",
                    album = "Feather Browser",
                    artworkUrl = "",
                    tabId = tabId,
                    isPrivate = isPrivate
                )
            }
            startOrUpdateService(context)
        } else if (isServiceActive) {
            startOrUpdateService(context)
        }
    }

    /**
     * Runs [script] on the WebView that owns the media session, on the main
     * thread, so controls keep working while the app is in the background.
     * There is deliberately no fallback to an arbitrary live WebView: media
     * controls must never play/pause/seek a tab that does not own the session.
     */
    private fun evaluateOnMediaWebView(tabId: String?, script: String) {
        val targetTabId = tabId?.takeIf { it.isNotBlank() } ?: _activeMediaTabId.value
        if (targetTabId == null || targetTabId != _activeMediaTabId.value) return
        val webView = webViewRegistry[targetTabId]?.get() ?: return
        webView.post {
            try {
                webView.evaluateJavascript(script, null)
            } catch (e: Throwable) { }
        }
    }

    fun dispatchAction(action: MediaControlAction) {
        when (action) {
            MediaControlAction.PLAY -> _playbackState.value = BrowserPlaybackState.PLAYING
            MediaControlAction.PAUSE -> _playbackState.value = BrowserPlaybackState.PAUSED
            MediaControlAction.TOGGLE_PLAY_PAUSE -> { if (_playbackState.value == BrowserPlaybackState.PLAYING) _playbackState.value = BrowserPlaybackState.PAUSED else _playbackState.value = BrowserPlaybackState.PLAYING }
            MediaControlAction.STOP -> _playbackState.value = BrowserPlaybackState.PAUSED
            else -> {}
        }
        scope.launch {
            _controlActions.emit(action)
        }
        // Also execute directly on the registered WebView on the Main thread to ensure background execution succeeds
        val targetTabId = _activeMediaTabId.value
        val webView = targetTabId?.let { webViewRegistry[it]?.get() }

        if (webView != null) {
            webView.post {
                val script = when (action) {
                    MediaControlAction.PLAY -> {
                        "if (window.__feather_media_play) window.__feather_media_play(); else document.querySelector('video, audio')?.play();"
                    }
                    MediaControlAction.PAUSE -> {
                        "if (window.__feather_media_pause) window.__feather_media_pause(); else document.querySelector('video, audio')?.pause();"
                    }
                    MediaControlAction.TOGGLE_PLAY_PAUSE -> {
                        "if (window.__feather_media_toggle) window.__feather_media_toggle(); else if (window.__feather_media_play) window.__feather_media_play(); else document.querySelector('video, audio')?.play();"
                    }
                    MediaControlAction.NEXT -> {
                        "if (window.__feather_media_next) window.__feather_media_next();"
                    }
                    MediaControlAction.PREVIOUS -> {
                        "if (window.__feather_media_prev) window.__feather_media_prev();"
                    }
                    MediaControlAction.STOP -> {
                        "if (window.__feather_media_pause) window.__feather_media_pause(); else document.querySelector('video, audio')?.pause();"
                    }
                }
                try {
                    webView.evaluateJavascript(script, null)
                } catch (e: Throwable) {}
            }
        }
    }

    fun onMediaEnded(context: Context, tabId: String) {
        if (_activeMediaTabId.value == tabId || _activeMediaTabId.value == null) {
            scope.launch {
                // Grace period: YouTube SPA playlist/next-video transitions (and the end of a
                // skipped ad) briefly report ENDED before the next source starts. Being too
                // eager here stopped and restarted the notification, which looked like a
                // flicker in the lock-screen player.
                kotlinx.coroutines.delay(1500)
                val isActive = _playbackState.value == BrowserPlaybackState.PLAYING || _playbackState.value == BrowserPlaybackState.BUFFERING
                if (!isActive && (_activeMediaTabId.value == tabId || _activeMediaTabId.value == null)) {
                    stopPlayback(context)
                }
            }
        }
    }

    /**
     * Clears the session. [notifyService] must be false when called from
     * MediaPlaybackService itself (its ACTION_STOP handler): stopService()
     * would start the service again with ACTION_STOP, recursing.
     */
    fun stopPlayback(context: Context, notifyService: Boolean = true) {
        _playbackState.value = BrowserPlaybackState.IDLE
        _currentMetadata.value = null
        _activeMediaTabId.value = null
        _currentPositionMs.value = 0L
        _currentPlaybackRate.value = 1f
        isServiceActive = false
        if (notifyService) {
            stopService(context)
        }
    }

    /** Refreshes the media notification / lock screen player with the current state. */
    fun refreshNotification(context: Context) {
        if (_currentMetadata.value != null) {
            startOrUpdateService(context)
        }
    }

    /** Human-readable snapshot for logs / debugging the notification pipeline. */
    fun describeState(): String {
        val meta = _currentMetadata.value
        return "state=${_playbackState.value} tab=${_activeMediaTabId.value ?: "-"} " +
            "title='${meta?.title ?: "-"}' artwork=${!meta?.artworkUrl.isNullOrBlank()} " +
            "duration=${meta?.durationMs ?: 0} position=${_currentPositionMs.value} " +
            "rate=${_currentPlaybackRate.value} serviceActive=$isServiceActive"
    }

    fun updateProgress(context: Context, tabId: String, positionMs: Long, durationMs: Long) {
        // Ignore keep-alive reports from pages that do not own the media session at all.
        if (_activeMediaTabId.value != null && _activeMediaTabId.value != tabId) {
            return
        }
        if (_activeMediaTabId.value == null && _currentMetadata.value == null &&
            _playbackState.value != BrowserPlaybackState.PLAYING &&
            _playbackState.value != BrowserPlaybackState.BUFFERING
        ) {
            return
        }
        val current = _currentMetadata.value
        val effectiveDuration = when {
            durationMs > 0L -> durationMs
            current?.tabId == tabId -> current.durationMs
            else -> 0L
        }
        if (positionMs >= 0) {
            _currentPositionMs.value = if (effectiveDuration > 0L) {
                positionMs.coerceIn(0L, effectiveDuration)
            } else {
                positionMs
            }
        }
        var durationChanged = false
        if (current != null && current.tabId == tabId) {
            if (effectiveDuration > 0L && current.durationMs != effectiveDuration) {
                _currentMetadata.value = current.copy(durationMs = effectiveDuration)
                durationChanged = true
            }
        } else if (effectiveDuration > 0L) {
            _currentMetadata.value = BrowserMediaMetadata(
                title = "YouTube Video",
                artist = "YouTube",
                album = "Feather Browser",
                artworkUrl = "",
                tabId = tabId,
                durationMs = effectiveDuration
            )
            durationChanged = true
            _activeMediaTabId.value = tabId
        }
        val isActive = _playbackState.value == BrowserPlaybackState.PLAYING || _playbackState.value == BrowserPlaybackState.BUFFERING
        // Duration changes are rare (one per video) and must reach the running service so
        // its seek bar and metadata are rebuilt. Ordinary position ticks are read by the
        // service's own ticker, so they do not post an intent.
        if ((!isServiceActive && isActive && _currentMetadata.value != null) ||
            (isServiceActive && durationChanged)
        ) {
            startOrUpdateService(context)
        }
    }

    fun seekTo(context: Context, tabId: String, positionMs: Long) {
        if (_activeMediaTabId.value != null && _activeMediaTabId.value != tabId) return
        if (positionMs >= 0) {
            _currentPositionMs.value = positionMs
        }
        evaluateOnMediaWebView(
            tabId,
            "if (window.__feather_media_seek) window.__feather_media_seek($positionMs);"
        )
        val isActive = _playbackState.value == BrowserPlaybackState.PLAYING || _playbackState.value == BrowserPlaybackState.BUFFERING
        if (isServiceActive || isActive) {
            startOrUpdateService(context)
        }
    }

    /**
     * Relative seek for the system media player's skip buttons (the same 10 second steps
     * Chromium based browsers expose). The reported position is moved optimistically so the
     * seek bar follows the button press immediately.
     */
    fun seekBy(context: Context, tabId: String, deltaSeconds: Double) {
        if (_activeMediaTabId.value != null && _activeMediaTabId.value != tabId) return
        val deltaMs = (deltaSeconds * 1000.0).toLong()
        val durationMs = _currentMetadata.value?.durationMs ?: 0L
        var target = _currentPositionMs.value + deltaMs
        if (target < 0L) target = 0L
        if (durationMs > 0L && target > durationMs) target = durationMs
        _currentPositionMs.value = target
        evaluateOnMediaWebView(
            tabId,
            "if (window.__feather_media_seek_by) window.__feather_media_seek_by($deltaSeconds);"
        )
        val isActive = _playbackState.value == BrowserPlaybackState.PLAYING || _playbackState.value == BrowserPlaybackState.BUFFERING
        if (isServiceActive || isActive) {
            startOrUpdateService(context)
        }
    }

    /** Playback speed reported by the page (used for the system media player's speed chip). */
    fun updatePlaybackRate(context: Context, tabId: String, rate: Float) {
        if (_activeMediaTabId.value != null && _activeMediaTabId.value != tabId) return
        if (rate > 0f && rate.isFinite()) {
            _currentPlaybackRate.value = rate
        }
    }

    /** Applies a new playback speed from the system media player. */
    fun setPlaybackRate(context: Context, rate: Float) {
        val value = if (rate > 0f && rate.isFinite()) rate else 1f
        _currentPlaybackRate.value = value
        evaluateOnMediaWebView(
            _activeMediaTabId.value,
            "if (window.__feather_media_set_rate) window.__feather_media_set_rate($value);"
        )
        if (isServiceActive) {
            startOrUpdateService(context)
        }
    }

    /** Ducks (or restores) the page volume while another app temporarily owns audio focus. */
    fun duckMedia(context: Context, duck: Boolean) {
        evaluateOnMediaWebView(
            _activeMediaTabId.value,
            "if (window.__feather_media_duck) window.__feather_media_duck($duck);"
        )
    }

    private fun startOrUpdateService(context: Context) {
        val isActive = _playbackState.value == BrowserPlaybackState.PLAYING || _playbackState.value == BrowserPlaybackState.BUFFERING
        if (!isActive && _currentMetadata.value == null) {
            return
        }
        try {
            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = MediaPlaybackService.ACTION_UPDATE_STATE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            // Only claim the service is active once the start actually
            // succeeded; a background-start rejection must not leave the
            // manager believing a notification exists.
            isServiceActive = true
        } catch (e: Exception) {
            isServiceActive = false
            android.util.Log.w("MediaSessionManager", "Media service start failed", e)
        }
    }

    private fun stopService(context: Context) {
        try {
            isServiceActive = false
            val intent = Intent(context, MediaPlaybackService::class.java).apply {
                action = MediaPlaybackService.ACTION_STOP
            }
            context.startService(intent)
        } catch (e: Exception) {
            // If the service isn't running (or background start limits apply), there is
            // nothing to stop; make sure a stale notification can't linger.
            try {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                manager?.cancel(MediaPlaybackService.NOTIFICATION_ID)
            } catch (ex: Exception) { }
        }
    }
}

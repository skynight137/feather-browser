package com.sky.browser.foreground

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import androidx.core.graphics.scale
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sky.browser.MainActivity
import com.sky.browser.R
import com.sky.browser.mcp.McpRegistry
import com.sky.browser.mcp.McpSettings

/**
 * Keep run Foreground: independent of MCP. While ON, this foreground
 * service keeps WebViews alive backgrounded, renders the active tab
 * offscreen adaptively (on page change, downscaled), and shows it
 * as the notification BigPicture with
 * a Stop action — like an in-app browser preview. The MCP screenshot
 * tool reuses the same fresh render when available.
 *
 * Honest limits: dataSync FGS cap (~6h/day on Android 15, then honest
 * stop + toggle off), Doze/battery, WebGL/video may render blank,
 * force-stop kills it. Private tabs are never previewed.
 */
class KeepRunForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private var loopRunning = false

    // Adaptive cadence: a full offscreen draw every 2s made background
    // pages feel heavy and once crashed SystemUI with big bitmaps.
    // Render only when the page actually changed (url/title/scroll),
    // at most every MIN_INTERVAL, with a slow heartbeat otherwise;
    // pause entirely while the screen is off; never push a half-loaded
    // (blank) frame over the last good preview.
    private var lastSignature: String? = null
    private var lastRenderAtMs = 0L
    // Last good preview: poke/startForeground must reuse it, never
    // overwrite the BigPicture with a generic notification (flapping
    // preview defect, emulator e2e 2026-12-26).
    private var lastPreview: Bitmap? = null
    private var lastTitle: String? = null
    private var lastUrl: String? = null

    private val renderTick = object : Runnable {
        override fun run() {
            if (!KeepRunForegroundSettings.enabled.value) {
                stopSelfClean()
                return
            }
            acquireWakeLock() // renew bounded wakelock while running
            handler.postDelayed(this, renderActiveTab())
        }
    }

    /** Returns delay until next tick. */
    private fun renderActiveTab(): Long {
        // Optimization must never pause the render chain while ON
        // (Xi diagnosis): notification preview and MCP screenshot are
        // the same chain — when rendering pauses, both go blank.
        // No screen-off pause, no signature dedup skip.
        val vm = McpRegistry.viewModel() ?: return IDLE_INTERVAL_MS
        val tabId = vm.activeTabId.value
        if (tabId.isBlank()) return IDLE_INTERVAL_MS
        val entry = McpRegistry.tab(tabId) ?: return IDLE_INTERVAL_MS
        if (entry.isPrivate) return IDLE_INTERVAL_MS
        val webView = entry.webView() ?: return IDLE_INTERVAL_MS
        // No progress gate: background navigations on a real device can
        // stall progress below 100 indefinitely (throttled subresources),
        // which starved this loop forever — notification never rendered,
        // cache never filled, screenshot cold-drew blank. PageRender
        // already refuses blank frames, so rendering a partial page is
        // safe and strictly better than rendering nothing.
        val signature = "$tabId|${webView.url}|${webView.title}|${webView.scrollY}"
        val now = System.currentTimeMillis()
        // Until the first good frame for this signature lands, retry
        // fast: a backgrounded hardware WebView may need several
        // invalidate/draw cycles before Chromium replays its display
        // list into the software canvas.
        val bitmap = PageRender.render(webView, tabId, maxWidth = 640) ?: return RETRY_INTERVAL_MS
        lastSignature = signature
        lastRenderAtMs = now
        // Notification gets a downscaled copy: BigPicture at full
        // render size is what stresses SystemUI.
        val preview = if (bitmap.width > NOTIFICATION_MAX_WIDTH) {
            val h = (bitmap.height.toFloat() * NOTIFICATION_MAX_WIDTH / bitmap.width).toInt().coerceAtLeast(1)
            bitmap.scale(NOTIFICATION_MAX_WIDTH, h)
        } else bitmap
        lastPreview = preview
        lastTitle = webView.title
        lastUrl = webView.url
        val manager = getSystemService(NotificationManager::class.java) ?: return IDLE_INTERVAL_MS
        runCatching {
            manager.notify(NOTIFICATION_ID, buildNotification(preview, webView.title, webView.url))
        }
        // Do not recycle preview: SystemUI may still hold it for the
        // expanded notification; recycling froze the preview image.
        return MIN_INTERVAL_MS
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        KeepRunForegroundSettings.init(this)
        McpSettings.init(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RENDER && KeepRunForegroundSettings.enabled.value) {
            // Poke from MainActivity.onPause/onStop: grab the frame
            // while the window/compositor is still alive, before
            // backgrounding pauses it. Force past signature dedup.
            lastSignature = null
            // startForegroundService contract: must call startForeground
            // promptly even on the poke path (service may not be running).
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            McpRegistry.setForegroundKeepAlive(true)
            acquireWakeLock()
            loopRunning = true
            handler.removeCallbacks(renderTick)
            handler.post(renderTick)
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP || !KeepRunForegroundSettings.enabled.value) {
            KeepRunForegroundSettings.setEnabled(false)
            stopSelfClean()
            return START_NOT_STICKY
        }
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        McpRegistry.setForegroundKeepAlive(true)
        acquireWakeLock()
        if (!loopRunning) {
            loopRunning = true
            handler.post(renderTick)
        }
        return START_STICKY
    }

    /** Android 15 dataSync FGS time cap: stop honestly, toggle off. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        KeepRunForegroundSettings.setEnabled(false)
        stopSelfClean()
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun stopSelfClean() {
        teardown()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun teardown() {
        loopRunning = false
        handler.removeCallbacks(renderTick)
        PageRender.clearCache()
        McpRegistry.setForegroundKeepAlive(false)
        releaseWakeLock()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sky:keep-run-foreground").apply {
            setReferenceCounted(false)
            acquire(10 * 60 * 1000L) // bounded; service re-acquires while running
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Keep run Foreground", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows the active page while Sky keeps running in the background"
                }
            )
        }
    }

    private fun buildNotification(
        preview: Bitmap? = lastPreview,
        pageTitle: String? = lastTitle,
        pageUrl: String? = lastUrl
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, KeepRunForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(pageTitle?.takeIf { it.isNotBlank() } ?: "Sky is running in the background")
            .setContentText(pageUrl?.takeIf { it.isNotBlank() } ?: "Keep run Foreground")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .apply {
                if (preview != null && !preview.isRecycled) {
                    setStyle(
                        NotificationCompat.BigPictureStyle()
                            .bigPicture(preview)
                            .bigLargeIcon(null as Bitmap?)
                    )
                }
            }
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "keep_run_foreground"
        private const val NOTIFICATION_ID = 8766
        const val ACTION_STOP = "com.sky.browser.foreground.STOP"
        const val ACTION_RENDER = "com.sky.browser.foreground.RENDER"
        private const val MIN_INTERVAL_MS = 3_000L
        private const val IDLE_INTERVAL_MS = 5_000L
        private const val RETRY_INTERVAL_MS = 2_000L
        private const val NOTIFICATION_MAX_WIDTH = 480

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, KeepRunForegroundService::class.java)
            )
        }

        @Volatile private var lastPokeMs = 0L

        /** Immediate render poke (app backgrounding / page scroll); no-op when OFF. Throttled: scroll fires continuously. */
        fun poke(context: Context) {
            KeepRunForegroundSettings.init(context)
            if (!KeepRunForegroundSettings.enabled.value) return
            val now = System.currentTimeMillis()
            if (now - lastPokeMs < 1_000) return
            lastPokeMs = now
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, KeepRunForegroundService::class.java).setAction(ACTION_RENDER)
                )
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, KeepRunForegroundService::class.java))
        }

        /** Reconcile service with the persisted toggle (app start / toggle flip). */
        fun sync(context: Context) {
            KeepRunForegroundSettings.init(context)
            if (KeepRunForegroundSettings.enabled.value) start(context) else stop(context)
        }
    }
}

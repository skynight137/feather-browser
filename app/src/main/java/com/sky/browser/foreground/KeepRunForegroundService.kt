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
 * offscreen every 2s, and shows it as the notification BigPicture with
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

    private val renderTick = object : Runnable {
        override fun run() {
            if (!KeepRunForegroundSettings.enabled.value) {
                stopSelfClean()
                return
            }
            renderActiveTab()
            handler.postDelayed(this, RENDER_INTERVAL_MS)
        }
    }

    private fun renderActiveTab() {
        val vm = McpRegistry.viewModel() ?: return
        val tabId = vm.activeTabId.value
        if (tabId.isBlank()) return
        val entry = McpRegistry.tab(tabId) ?: return
        if (entry.isPrivate) return
        val webView = entry.webView() ?: return
        val bitmap = PageRender.render(webView, tabId) ?: return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.notify(NOTIFICATION_ID, buildNotification(bitmap, webView.title, webView.url))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        KeepRunForegroundSettings.init(this)
        McpSettings.init(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
            acquire()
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
        preview: Bitmap? = null,
        pageTitle: String? = null,
        pageUrl: String? = null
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
        private const val RENDER_INTERVAL_MS = 2_000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, KeepRunForegroundService::class.java)
            )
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

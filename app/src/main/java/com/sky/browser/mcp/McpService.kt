package com.sky.browser.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sky.browser.MainActivity
import com.sky.browser.R

/**
 * Foreground service that owns the MCP listener. Running it is the visible
 * signal that the browser is remotely controllable: persistent notification
 * with a Stop action while the server is up. Server OFF = no listener.
 */
class McpService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Keep-run-Foreground render loop (opt-in, default off): every 2s
     * render the active tab offscreen and show it as the notification
     * BigPicture, like an in-app browser preview while backgrounded.
     * Off = no loop, no render, plain MCP notification.
     */
    private val handler = Handler(Looper.getMainLooper())
    private var renderLoopRunning = false
    private val renderTick = object : Runnable {
        override fun run() {
            if (!McpSettings.state.value.keepRunForeground || !McpSettings.state.value.enabled) {
                renderLoopRunning = false
                McpRender.clearCache()
                updateNotification(null, null, null)
                return
            }
            renderActiveTab()
            handler.postDelayed(this, RENDER_INTERVAL_MS)
        }
    }

    private fun startRenderLoop() {
        if (renderLoopRunning) return
        if (!McpSettings.state.value.keepRunForeground) return
        renderLoopRunning = true
        handler.post(renderTick)
    }

    private fun stopRenderLoop() {
        renderLoopRunning = false
        handler.removeCallbacks(renderTick)
        McpRender.clearCache()
    }

    private fun renderActiveTab() {
        val vm = McpRegistry.viewModel() ?: return
        val tabId = vm.activeTabId.value
        if (tabId.isBlank()) return
        val entry = McpRegistry.tab(tabId) ?: return
        if (entry.isPrivate && !McpSettings.state.value.allowPrivateTabs) return
        if (!McpSettings.profileInScope(entry.profileId)) return
        val webView = entry.webView() ?: return
        val bitmap = McpRender.render(webView, tabId) ?: return
        updateNotification(bitmap, webView.title, webView.url)
    }

    private fun updateNotification(bitmap: Bitmap?, title: String?, url: String?) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(bitmap, title, url)) }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sky:mcp-background").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        McpSettings.init(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH) {
            // Keep-run-Foreground toggled while running: start/stop loop.
            if (McpSettings.state.value.keepRunForeground) startRenderLoop()
            else { stopRenderLoop(); updateNotification(null, null, null) }
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            McpSettings.setEnabled(false)
            stopServerAndSelf()
            return START_NOT_STICKY
        }
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        McpRegistry.setMcpKeepAlive(true)
        acquireWakeLock()
        if (!McpServer.start()) {
            android.widget.Toast.makeText(
                this,
                "MCP server could not bind port ${McpSettings.PORT} (in use?)",
                android.widget.Toast.LENGTH_LONG
            ).show()
            McpSettings.setEnabled(false)
            McpRegistry.setMcpKeepAlive(false)
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        startRenderLoop()
        return START_STICKY
    }

    /** Android 15 dataSync FGS time cap: stop honestly, toggle off. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        McpSettings.setEnabled(false)
        stopServerAndSelf()
    }

    override fun onDestroy() {
        stopRenderLoop()
        McpRegistry.setMcpKeepAlive(false)
        releaseWakeLock()
        McpServer.stop()
        super.onDestroy()
    }

    private fun stopServerAndSelf() {
        stopRenderLoop()
        McpRegistry.setMcpKeepAlive(false)
        releaseWakeLock()
        McpServer.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "MCP server", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while the MCP server is accepting connections"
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
            Intent(this, McpService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val keepRun = McpSettings.state.value.keepRunForeground
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(
                if (keepRun && !pageTitle.isNullOrBlank()) pageTitle
                else "Sky MCP server running"
            )
            .setContentText(
                if (keepRun && !pageUrl.isNullOrBlank()) pageUrl
                else "Background control on :${McpSettings.PORT}${McpSettings.PATH} — token holder controls this browser"
            )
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
        private const val CHANNEL_ID = "mcp_server"
        private const val NOTIFICATION_ID = 8765
        const val ACTION_STOP = "com.sky.browser.mcp.STOP"
        const val ACTION_REFRESH = "com.sky.browser.mcp.REFRESH"
        private const val RENDER_INTERVAL_MS = 2_000L

        /** Apply a Keep-run-Foreground toggle flip to the running service. */
        fun refresh(context: Context) {
            McpSettings.init(context)
            if (!McpSettings.state.value.enabled) return
            runCatching {
                context.startService(
                    Intent(context, McpService::class.java).setAction(ACTION_REFRESH)
                )
            }
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, McpService::class.java)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, McpService::class.java))
            McpServer.stop()
        }

        /** Reconcile service with the persisted toggle (app start / toggle flip). */
        fun sync(context: Context) {
            McpSettings.init(context)
            if (McpSettings.state.value.enabled) start(context) else stop(context)
        }
    }
}

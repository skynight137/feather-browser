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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.sky.browser.MainActivity
import com.sky.browser.R

/**
 * Foreground service that owns the MCP listener. Running it is the visible
 * signal that the browser is remotely controllable: persistent notification
 * with a Stop action while the server is up. Server OFF = no listener.
 *
 * The notification is also the background activity tracker (Xi,
 * 2026-12-26): every MCP tool call updates it with the last tool,
 * result, time, and foreground/background state, so MCP use stays
 * visible/trackable from the shade while Sky is backgrounded — MCP
 * tools keep working in the background even when screenshot cannot
 * (see TODO in McpTools.screenshot). Page domain + title are shown;
 * tool arguments never are (full URLs/scripts/cookies stay out).
 */
class McpService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private val wakeLockHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val wakeLockRenewal = object : Runnable {
        override fun run() {
            acquireWakeLock()
            wakeLockHandler.postDelayed(this, 9 * 60 * 1000L)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sky:mcp-background").apply {
            setReferenceCounted(false)
            acquire(10 * 60 * 1000L) // bounded; service re-acquires while running
        }
    }

    private fun releaseWakeLock() {
        wakeLockHandler.removeCallbacks(wakeLockRenewal)
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        McpSettings.init(this)
        com.sky.browser.foreground.KeepRunForegroundSettings.init(this)
        ensureChannel()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        wakeLockHandler.removeCallbacks(wakeLockRenewal)
        wakeLockHandler.postDelayed(wakeLockRenewal, 9 * 60 * 1000L)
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
        return START_STICKY
    }

    /** Android 15 dataSync FGS time cap: stop honestly, toggle off. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        McpSettings.setEnabled(false)
        stopServerAndSelf()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        McpRegistry.setMcpKeepAlive(false)
        releaseWakeLock()
        McpServer.stop()
        super.onDestroy()
    }

    private fun stopServerAndSelf() {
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

    private fun buildNotification(): Notification {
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
        val status = statusLine()
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Sky MCP server running")
            .setContentText(status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "Background control on :${McpSettings.PORT}${McpSettings.PATH} — token holder controls this browser\n" +
                    status + "\n" +
                    pageLine() +
                    "App: ${if (McpRegistry.activityResumed) "foreground" else "background"} · " +
                    "Keep run Foreground (Experimental): " +
                    if (com.sky.browser.foreground.KeepRunForegroundSettings.enabled.value) "ON" else "OFF"
            ))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop MCP", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "mcp_server"
        private const val NOTIFICATION_ID = 8765
        const val ACTION_STOP = "com.sky.browser.mcp.STOP"

        @Volatile private var instance: McpService? = null
        @Volatile private var lastTool: String? = null
        @Volatile private var lastOk: Boolean = true
        @Volatile private var lastDetail: String? = null
        @Volatile private var lastAtMs: Long = 0L
        @Volatile private var callCount: Int = 0
        @Volatile private var lastDomain: String? = null
        @Volatile private var lastTitle: String? = null

        private fun pageLine(): String {
            val domain = lastDomain ?: return ""
            val title = lastTitle?.let { " — $it" } ?: ""
            return "Page: $domain$title\n"
        }

        private fun statusLine(): String {
            val tool = lastTool ?: return "No MCP calls yet this session"
            val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(lastAtMs))
            val mark = if (lastOk) "✓" else "✗"
            val detail = lastDetail?.takeIf { it.isNotBlank() }?.let { " — $it" } ?: ""
            return "Last: $tool $mark $time (#$callCount)$detail"
        }

        /**
         * Record one MCP tool call in the persistent notification.
         * Called from server threads; notify() is thread-safe. No-op
         * when the service is not running. Detail is the tool result
         * summary/error only — never arguments.
         */
        fun reportToolCall(
            name: String, ok: Boolean, detail: String? = null,
            domain: String? = null, title: String? = null
        ) {
            lastTool = name
            lastOk = ok
            lastDomain = domain
            lastTitle = title
            lastDetail = detail?.replace(Regex("\\s+"), " ")?.take(120)
            lastAtMs = System.currentTimeMillis()
            callCount++
            val svc = instance ?: return
            runCatching {
                val manager = svc.getSystemService(NotificationManager::class.java)
                manager?.notify(NOTIFICATION_ID, svc.buildNotification())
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

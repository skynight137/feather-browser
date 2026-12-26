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
 */
class McpService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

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
        return START_STICKY
    }

    /** Android 15 dataSync FGS time cap: stop honestly, toggle off. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        McpSettings.setEnabled(false)
        stopServerAndSelf()
    }

    override fun onDestroy() {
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
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Sky MCP server running")
            .setContentText("Background control on :${McpSettings.PORT}${McpSettings.PATH} — token holder controls this browser")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "mcp_server"
        private const val NOTIFICATION_ID = 8765
        const val ACTION_STOP = "com.sky.browser.mcp.STOP"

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

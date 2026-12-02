package io.github.ccch1mneyyy.dsh_app.mcp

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
import io.github.ccch1mneyyy.dsh_app.MainActivity
import io.github.ccch1mneyyy.dsh_app.R
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl
import java.util.concurrent.CopyOnWriteArraySet

class McpForegroundService : Service() {
    private var server: McpHttpServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_TASK -> {
                PhoneControl.peek()?.stopAllTasks()
                refreshNotification()
                return START_NOT_STICKY
            }
            ACTION_STOP_SERVER -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        ensureChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        startOrRestartServer()
        return START_STICKY
    }

    private fun startOrRestartServer() {
        val control = PhoneControl.get(this)
        val cfg = McpConfig.load(this)
        val oauth = McpOAuthStore.get(this)
        server?.stop()
        server = null
        try {
            val s = McpHttpServer(applicationContext, control, cfg, oauth) { notifyStateListeners() }
            s.start()
            server = s
            control.setServerRunning(true)
            isRunning = true
            lastError = null
            activeEndpoint = cfg.endpointUrl()
            refreshNotification()
            notifyStateListeners()
        } catch (t: Throwable) {
            isRunning = false
            lastError = t.message ?: t.javaClass.simpleName
            activeEndpoint = null
            control.setServerRunning(false)
            notifyStateListeners()
            stopSelf()
        }
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        isRunning = false
        activeEndpoint = null
        PhoneControl.peek()?.setServerRunning(false)
        notifyStateListeners()
        super.onDestroy()
    }

    private fun refreshNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.mcp_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.mcp_channel_desc)
            },
        )
    }

    private fun buildNotification(): Notification {
        val cfg = McpConfig.load(this)
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopServerIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, McpForegroundService::class.java).setAction(ACTION_STOP_SERVER),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopTaskIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, McpForegroundService::class.java).setAction(ACTION_STOP_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val live = PhoneControl.peek()?.foregroundLine()
        val contentText = live ?: "${cfg.endpointUrl()} · sessions=${server?.activeSessions ?: 0}"

        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        b.setSmallIcon(R.drawable.ic_stat_dsh)
            .setContentTitle(getString(R.string.mcp_notif_title))
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.mcp_notif_stop_server), stopServerIntent).build())
        if (live != null) {
            b.addAction(Notification.Action.Builder(null, getString(R.string.mcp_notif_stop_task), stopTaskIntent).build())
        }
        return b.build()
    }

    companion object {
        private const val CHANNEL_ID = "phone_mcp_server"
        private const val NOTIF_ID = 4201
        private const val ACTION_STOP_SERVER = "io.github.rxiet.phonemcp.STOP_SERVER"
        private const val ACTION_STOP_TASK = "io.github.rxiet.phonemcp.STOP_TASK"

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var lastError: String? = null
            private set
        @Volatile var activeEndpoint: String? = null
            private set

        private val listeners = CopyOnWriteArraySet<() -> Unit>()

        fun addListener(listener: () -> Unit) {
            listeners += listener
        }

        fun removeListener(listener: () -> Unit) {
            listeners -= listener
        }

        private fun notifyStateListeners() {
            listeners.forEach { runCatching { it() } }
        }

        fun start(context: Context) {
            val intent = Intent(context.applicationContext, McpForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.applicationContext.startForegroundService(intent)
            } else {
                context.applicationContext.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.applicationContext.stopService(Intent(context.applicationContext, McpForegroundService::class.java))
        }

        fun updateNotification(context: Context) {
            if (!isRunning) return
            val nm = context.applicationContext.getSystemService(NotificationManager::class.java)
            val cfg = McpConfig.load(context)
            val live = PhoneControl.peek()?.foregroundLine() ?: cfg.endpointUrl()
            val openIntent = PendingIntent.getActivity(
                context.applicationContext,
                0,
                Intent(context.applicationContext, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val stopServerIntent = PendingIntent.getService(
                context.applicationContext,
                1,
                Intent(context.applicationContext, McpForegroundService::class.java).setAction(ACTION_STOP_SERVER),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(context.applicationContext, CHANNEL_ID)
            else @Suppress("DEPRECATION") Notification.Builder(context.applicationContext)
            b.setSmallIcon(R.drawable.ic_stat_dsh)
                .setContentTitle(context.getString(R.string.mcp_notif_title))
                .setContentText(live)
                .setContentIntent(openIntent)
                .setOngoing(true)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.mcp_notif_stop_server), stopServerIntent).build())
            nm.notify(NOTIF_ID, b.build())
        }
    }
}

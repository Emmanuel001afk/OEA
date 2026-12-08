package com.oea.launcher.hns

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
import com.oea.launcher.R

/**
 * Lightweight foreground keep-alive service active ONLY while one or more H&S
 * floating windows are open above other apps, so Android Go / OEM memory managers
 * do not kill OEA's process while the user is typing in a floating window over
 * another app. Stops itself immediately when the last floating window closes.
 */
class OeaHnsKeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE_ALL) {
            OeaHnsFloatManager.closeAll(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel()
        val count = OeaHnsFloatManager.count().coerceAtLeast(1)
        val notif = buildNotification(count)
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }.onFailure {
            stopSelf()
        }
        if (OeaHnsFloatManager.count() == 0 && intent?.getBooleanExtra(EXTRA_STARTING, false) != true) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "OEA Floating Windows", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Keeps active OEA floating windows running above other apps."
            }
        )
    }

    private fun buildNotification(count: Int): Notification {
        val stopPending = PendingIntent.getService(
            this,
            1,
            Intent(this, OeaHnsKeepAliveService::class.java).setAction(ACTION_CLOSE_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val action = Notification.Action.Builder(
            null,
            "Close all",
            stopPending
        ).build()
        return builder
            .setSmallIcon(R.drawable.ic_oea_launcher_monochrome)
            .setContentTitle("OEA Floating Windows ($count active)")
            .setContentText("Running above apps • Tap Close all to dismiss")
            .setOngoing(true)
            .addAction(action)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "oea_hns_floating"
        private const val NOTIFICATION_ID = 0x0EA9
        private const val ACTION_CLOSE_ALL = "com.oea.launcher.hns.CLOSE_ALL_FLOATS"
        private const val EXTRA_STARTING = "starting"

        fun sync(context: Context, starting: Boolean = false) {
            val app = context.applicationContext
            val active = OeaHnsFloatManager.count() > 0 || starting
            val intent = Intent(app, OeaHnsKeepAliveService::class.java).putExtra(EXTRA_STARTING, starting)
            if (active) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent)
                    else app.startService(intent)
                }
            } else {
                runCatching { app.stopService(Intent(app, OeaHnsKeepAliveService::class.java)) }
            }
        }
    }
}

package com.mk.gpv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import ua.mk.gpv.obl.GpvFirebaseMessagingService
import ua.mk.gpv.obl.GpvTopicManager
import ua.mk.gpv.obl.R
import java.util.concurrent.Executors

class BgMonitorService : Service() {

    companion object {
        private const val INTERVAL_MS = 60_000L
        private const val FG_CHANNEL_ID = "gpv_bg_monitor_v1"
        private const val FG_NOTIF_ID = 4401

        fun start(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, BgMonitorService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            } catch (_: Exception) {
                try {
                    appCtx.startService(intent)
                } catch (_: Exception) {
                }
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            try {
                appCtx.stopService(Intent(appCtx, BgMonitorService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!executor.isShutdown) {
                executor.execute {
                    try {
                        MinuteCheckReceiver.performFullCheck(applicationContext)
                    } catch (_: Exception) {
                    }
                }
            }
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    private fun ensureForegroundChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(FG_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                FG_CHANNEL_ID,
                "ГПВ Фоновий моніторинг",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Підтримка фонового моніторингу та сповіщень ГПВ"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        ensureForegroundChannel()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            FG_NOTIF_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, FG_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Фоновий моніторинг активний")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun promoteToForeground() {
        val notif = buildForegroundNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    FG_NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(FG_NOTIF_ID, notif)
            } else {
                startForeground(FG_NOTIF_ID, notif)
            }
        } catch (_: Exception) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        GpvFirebaseMessagingService.ensureChannels(applicationContext)
        promoteToForeground()
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        GpvFirebaseMessagingService.ensureChannels(applicationContext)
        GpvTopicManager.syncSubscriptions(applicationContext)

        val prefs = getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
        val rawCfg = prefs.getString("monitor_config", null)
        val autoRefresh = if (rawCfg != null) {
            try {
                JSONObject(rawCfg).optBoolean("autoRefresh", true)
            } catch (_: Exception) {
                true
            }
        } else {
            true
        }

        if (!autoRefresh) {
            MinuteCheckReceiver.cancelScheduled(applicationContext)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            } catch (_: Exception) {
            }
            stopSelf()
            return START_NOT_STICKY
        }

        promoteToForeground()
        MinuteCheckReceiver.scheduleNext(applicationContext, INTERVAL_MS)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        MinuteCheckReceiver.scheduleNext(applicationContext, 5_000L)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        try {
            executor.shutdownNow()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

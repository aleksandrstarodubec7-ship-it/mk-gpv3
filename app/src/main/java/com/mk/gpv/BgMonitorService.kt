package com.mk.gpv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.util.concurrent.Executors

class BgMonitorService : Service() {

    companion object {
        const val SERVICE_CHANNEL_ID = "gpv_bg_service_silent"
        const val SERVICE_NOTIF_ID = 4401
        private const val INTERVAL_MS = 60_000L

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
    private var wakeLock: PowerManager.WakeLock? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            executor.execute {
                try {
                    MinuteCheckReceiver.performFullCheck(applicationContext)
                } catch (_: Exception) {
                }
            }
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createSilentChannel()
        startForeground(SERVICE_NOTIF_ID, buildSilentNotification())

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mk_gpv:service_lock")?.apply {
            setReferenceCounted(false)
            acquire()
        }

        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
            stopSelf()
            return START_NOT_STICKY
        }

        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        MinuteCheckReceiver.scheduleNext(applicationContext, 5_000L)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createSilentChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            SERVICE_CHANNEL_ID,
            "Фоновий моніторинг ГПВ (щохвилини)",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Тихий фоновий контроль змін графіка та аварійних робіт"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildSilentNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            4402,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, SERVICE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_def_app_icon)
            .setContentTitle("Моніторинг ГПВ активний")
            .setContentText("Перевірка графіка та робіт кожну хвилину")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()
    }
}

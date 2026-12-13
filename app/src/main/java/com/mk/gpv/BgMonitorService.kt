package com.mk.gpv

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat

class BgMonitorService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MainActivity.ensureNotificationChannels(applicationContext)
        MinuteCheckReceiver.scheduleNext(applicationContext, 10_000L)

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            4001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif: Notification = NotificationCompat.Builder(this, MainActivity.CHANNEL_INFO)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("ГПВ Миколаїв Обл-Енерго")
            .setContentText("Фоновий моніторинг активний")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(false)
            .setContentIntent(pending)
            .build()

        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.notify(4001, notif)
        stopSelf(startId)
        return START_NOT_STICKY
    }
}

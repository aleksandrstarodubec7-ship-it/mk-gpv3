package com.mk.gpv

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

class BgMonitorService : Service() {

    companion object {
        fun start(context: Context) {
            MinuteCheckReceiver.scheduleNext(context.applicationContext, 15_000L)
        }

        fun stop(context: Context) {
            MinuteCheckReceiver.cancelScheduled(context.applicationContext)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        MinuteCheckReceiver.scheduleNext(applicationContext, 15_000L)
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

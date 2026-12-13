package com.mk.gpv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        BgMonitorService.start(appCtx)
        MinuteCheckReceiver.scheduleNext(appCtx, 10_000L)
    }
}

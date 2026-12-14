package com.mk.gpv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ua.mk.gpv.obl.GpvFirebaseMessagingService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (
            action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            val appCtx = context.applicationContext
            GpvFirebaseMessagingService.ensureChannels(appCtx)
            BgMonitorService.start(appCtx)
            MinuteCheckReceiver.scheduleNext(appCtx, 5_000L)
        }
    }
}

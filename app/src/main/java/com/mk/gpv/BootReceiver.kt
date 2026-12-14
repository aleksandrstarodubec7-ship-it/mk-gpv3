package com.mk.gpv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import ua.mk.gpv.obl.GpvFirebaseMessagingService
import ua.mk.gpv.obl.GpvTopicManager

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (
            action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            val appCtx = context.applicationContext
            try {
                GpvFirebaseMessagingService.ensureChannels(appCtx)
            } catch (_: Exception) {
            }
            try {
                GpvTopicManager.syncSubscriptions(appCtx)
            } catch (_: Exception) {
            }
            try {
                BgMonitorService.start(appCtx)
            } catch (_: Exception) {
            }
            try {
                MinuteCheckReceiver.scheduleNext(appCtx, 5_000L)
            } catch (_: Exception) {
            }
        }
    }
}

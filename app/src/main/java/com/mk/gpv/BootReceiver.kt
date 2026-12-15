package com.mk.gpv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import ua.mk.gpv.obl.GpvFirebaseMessagingService
import ua.mk.gpv.obl.GpvTopicManager
import java.util.concurrent.Executors

class BootReceiver : BroadcastReceiver() {

    companion object {
        private val bootExecutor = Executors.newSingleThreadExecutor()
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (
            action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            val appCtx = context.applicationContext
            val pendingResult = goAsync()
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mk_gpv:boot_wake")?.apply {
                setReferenceCounted(false)
                acquire(20_000L)
            }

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

            bootExecutor.execute {
                try {
                    MinuteCheckReceiver.performFullCheck(appCtx)
                } catch (_: Exception) {
                } finally {
                    try {
                        if (wakeLock?.isHeld == true) wakeLock.release()
                    } catch (_: Exception) {
                    }
                    try {
                        pendingResult.finish()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}

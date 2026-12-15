package com.mk.gpv

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import org.json.JSONObject
import ua.mk.gpv.obl.GpvFirebaseMessagingService
import ua.mk.gpv.obl.GpvTopicManager
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class BgMonitorService : Service() {

    companion object {
        private const val INTERVAL_MS = 60_000L

        fun start(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, BgMonitorService::class.java)
            try {
                appCtx.startService(intent)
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
    private var executor: ExecutorService = Executors.newSingleThreadExecutor()

    private fun ensureExecutor(): ExecutorService {
        if (executor.isShutdown || executor.isTerminated) {
            executor = Executors.newSingleThreadExecutor()
        }
        return executor
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val exec = ensureExecutor()
            try {
                exec.execute {
                    try {
                        MinuteCheckReceiver.performFullCheck(applicationContext)
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
            handler.removeCallbacks(this)
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        GpvFirebaseMessagingService.ensureChannels(applicationContext)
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
            stopSelf()
            return START_NOT_STICKY
        }

        MinuteCheckReceiver.scheduleNext(applicationContext, 30_000L)
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, 2_000L)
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

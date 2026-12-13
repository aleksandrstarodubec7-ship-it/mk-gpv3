package com.mk.gpv

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import org.json.JSONObject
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
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

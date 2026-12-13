package com.mk.gpv

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    companion object {
        const val CHANNEL_OFF = "gpv_off_v7"
        const val CHANNEL_ON = "gpv_on_v7"
        const val CHANNEL_INFO = "gpv_info_v7"

        const val ACTION_DELAYED_TEST = "com.mk.gpv.ACTION_DELAYED_TEST"
        const val EXTRA_TEST_TITLE = "extra_test_title"
        const val EXTRA_TEST_BODY = "extra_test_body"
        const val EXTRA_TEST_KIND = "extra_test_kind"
        const val EXTRA_TEST_VOICE = "extra_test_voice"

        private var fgMediaPlayer: MediaPlayer? = null
        private var bgMediaPlayer: MediaPlayer? = null

        fun channelIdForKind(kind: String): String = when (kind) {
            "off" -> CHANNEL_OFF
            "on" -> CHANNEL_ON
            else -> CHANNEL_INFO
        }

        fun resolveVoiceResId(context: Context, voiceKey: String): Int {
            val cleanKey = voiceKey.trim().lowercase()
            if (cleanKey.isEmpty()) return 0

            val candidateNames = when {
                cleanKey.startsWith("off_") -> {
                    val suffix = cleanKey.removePrefix("off_")
                    val exactMins = suffix.toIntOrNull()
                    if (exactMins != null) {
                        val bucket = when {
                            exactMins <= 12 -> 10
                            exactMins <= 22 -> 15
                            exactMins <= 45 -> 30
                            else -> 60
                        }
                        listOf("voice_off_${exactMins}", "voice_off_${bucket}", "voice_off_soon")
                    } else {
                        listOf("voice_off_${suffix}", "voice_off_soon")
                    }
                }
                cleanKey.startsWith("on_") -> {
                    val suffix = cleanKey.removePrefix("on_")
                    val exactMins = suffix.toIntOrNull()
                    if (exactMins != null) {
                        val bucket = when {
                            exactMins <= 12 -> 10
                            exactMins <= 22 -> 15
                            exactMins <= 45 -> 30
                            else -> 60
                        }
                        listOf("voice_on_${exactMins}", "voice_on_${bucket}", "voice_on_soon")
                    } else {
                        listOf("voice_on_${suffix}", "voice_on_soon")
                    }
                }
                cleanKey == "changed" || cleanKey == "schedule_changed" ->
                    listOf("voice_schedule_changed")
                cleanKey == "tomorrow" || cleanKey == "tomorrow_added" ->
                    listOf("voice_tomorrow_added")
                cleanKey == "planned_work" || cleanKey == "planned" ->
                    listOf("voice_planned_work", "voice_work_updated")
                cleanKey == "emergency_work" || cleanKey == "emergency" ->
                    listOf("voice_emergency_work", "voice_work_updated")
                cleanKey == "work_updated" || cleanKey == "works" ->
                    listOf("voice_work_updated", "voice_planned_work")
                else ->
                    listOf(cleanKey.removeSuffix(".mp3"), cleanKey.removeSuffix(".wav"))
            }

            val res = context.resources
            val pkg = context.packageName
            for (resName in candidateNames) {
                val id = res.getIdentifier(resName, "raw", pkg)
                if (id != 0) return id
            }
            return 0
        }

        fun playVoiceClip(context: Context, voiceKey: String, isForeground: Boolean = false) {
            if (voiceKey.isBlank()) return
            try {
                val appCtx = context.applicationContext
                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am != null && am.ringerMode == AudioManager.RINGER_MODE_SILENT) return

                val resId = resolveVoiceResId(appCtx, voiceKey)
                if (resId == 0) return

                val delayMs = if (isForeground) 300L else 500L
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        if (isForeground) {
                            fgMediaPlayer?.release()
                            fgMediaPlayer = null
                        } else {
                            bgMediaPlayer?.release()
                            bgMediaPlayer = null
                        }

                        val mp = MediaPlayer.create(appCtx, resId) ?: return@postDelayed
                        mp.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        mp.setVolume(1.0f, 1.0f)
                        mp.setOnCompletionListener { player ->
                            try {
                                player.release()
                            } catch (_: Exception) {
                            }
                            if (isForeground && fgMediaPlayer === player) fgMediaPlayer = null
                            if (!isForeground && bgMediaPlayer === player) bgMediaPlayer = null
                        }
                        if (isForeground) {
                            fgMediaPlayer = mp
                        } else {
                            bgMediaPlayer = mp
                        }
                        mp.start()
                    } catch (_: Exception) {
                    }
                }, delayMs)
            } catch (_: Exception) {
            }
        }

        fun emitNotificationNow(
            context: Context,
            title: String,
            body: String,
            kind: String,
            speechText: String,
            isForegroundVoice: Boolean = true
        ) {
            val appCtx = context.applicationContext
            ensureNotificationChannels(appCtx)
            val channelId = channelIdForKind(kind)

            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                appCtx,
                3001,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(appCtx, channelId)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()

            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify((System.currentTimeMillis() % 100000).toInt(), notif)

            if (speechText.isNotBlank()) {
                playVoiceClip(appCtx, speechText, isForeground = isForegroundVoice)
            }
        }

        fun scheduleDelayedTest(
            context: Context,
            delayMs: Long,
            title: String,
            body: String,
            kind: String,
            speechText: String
        ) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

            val intent = Intent(appCtx, MinuteCheckReceiver::class.java).apply {
                action = ACTION_DELAYED_TEST
                putExtra(EXTRA_TEST_TITLE, title)
                putExtra(EXTRA_TEST_BODY, body)
                putExtra(EXTRA_TEST_KIND, kind)
                putExtra(EXTRA_TEST_VOICE, speechText)
            }
            val pending = PendingIntent.getBroadcast(
                appCtx,
                9099,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            am.cancel(pending)
            val triggerAt = System.currentTimeMillis() + delayMs

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                }
            } catch (_: Exception) {
                am.set(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
        }

        private fun generateToneWavBytes(freqs: DoubleArray, noteMs: Int): ByteArray {
            val sampleRate = 22050
            val samplesPerNote = (sampleRate * noteMs) / 1000
            val totalSamples = samplesPerNote * freqs.size
            val pcm = ByteArray(totalSamples * 2)
            var idx = 0

            for (freq in freqs) {
                for (i in 0 until samplesPerNote) {
                    val t = i.toDouble() / sampleRate
                    val env = when {
                        i < 300 -> i / 300.0
                        i > samplesPerNote - 400 -> (samplesPerNote - i) / 400.0
                        else -> 1.0
                    }.coerceIn(0.0, 1.0)
                    val sample = (sin(2.0 * PI * freq * t) * 28000.0 * env).toInt().coerceIn(-32767, 32767)
                    pcm[idx++] = (sample and 0xFF).toByte()
                    pcm[idx++] = ((sample shr 8) and 0xFF).toByte()
                }
            }

            val out = ByteArrayOutputStream()
            fun writeStr(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
            fun writeIntLE(v: Int) {
                out.write(v and 0xFF)
                out.write((v shr 8) and 0xFF)
                out.write((v shr 16) and 0xFF)
                out.write((v shr 24) and 0xFF)
            }
            fun writeShortLE(v: Int) {
                out.write(v and 0xFF)
                out.write((v shr 8) and 0xFF)
            }

            writeStr("RIFF")
            writeIntLE(36 + pcm.size)
            writeStr("WAVE")
            writeStr("fmt ")
            writeIntLE(16)
            writeShortLE(1)
            writeShortLE(1)
            writeIntLE(sampleRate)
            writeIntLE(sampleRate * 2)
            writeShortLE(2)
            writeShortLE(16)
            writeStr("data")
            writeIntLE(pcm.size)
            out.write(pcm)
            return out.toByteArray()
        }

        private fun getSoundUriForKind(context: Context, kind: String): Uri? {
            return try {
                val dir = File(context.cacheDir, "tones")
                if (!dir.exists()) dir.mkdirs()
                val fileName = when (kind) {
                    "off" -> "tone_off_v7.wav"
                    "on" -> "tone_on_v7.wav"
                    else -> "tone_info_v7.wav"
                }
                val file = File(dir, fileName)
                if (!file.exists() || file.length() == 0L) {
                    val bytes = when (kind) {
                        "off" -> generateToneWavBytes(doubleArrayOf(880.0, 0.0, 620.0, 440.0), 170)
                        "on" -> generateToneWavBytes(doubleArrayOf(523.25, 659.25, 784.0, 1046.5), 150)
                        else -> generateToneWavBytes(doubleArrayOf(660.0, 880.0), 140)
                    }
                    file.writeBytes(bytes)
                }
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } catch (_: Exception) {
                null
            }
        }

        fun ensureNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val audioAttrs = AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .build()

            val offChannel = NotificationChannel(
                CHANNEL_OFF,
                "Вимкнення світла та аварії (ГПВ)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Попередження про вимкнення електроенергії та аварійні роботи"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 300, 150, 400)
                getSoundUriForKind(context, "off")?.let { setSound(it, audioAttrs) }
            }

            val onChannel = NotificationChannel(
                CHANNEL_ON,
                "Увімкнення світла (ГПВ)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Попередження про відновлення електропостачання"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 180, 100, 180)
                getSoundUriForKind(context, "on")?.let { setSound(it, audioAttrs) }
            }

            val infoChannel = NotificationChannel(
                CHANNEL_INFO,
                "Оновлення графіка (ГПВ)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Зміни у графіку відключень"
                enableVibration(true)
                getSoundUriForKind(context, "info")?.let { setSound(it, audioAttrs) }
            }

            nm.createNotificationChannel(offChannel)
            nm.createNotificationChannel(onChannel)
            nm.createNotificationChannel(infoChannel)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        ensureNotificationChannels(applicationContext)
        requestNotificationPermissionIfNeeded()
        requestIgnoreBatteryOptimizationsIfNeeded()
        MonitorForegroundService.start(applicationContext)
        MinuteCheckReceiver.scheduleNext(applicationContext, 10_000L)

        webView = WebView(this)
        setContentView(webView)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.allowFileAccessFromFileURLs = true
        settings.allowUniversalAccessFromFileURLs = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

        webView.addJavascriptInterface(AndroidBridge(this), "AndroidBridge")

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("file:///android_asset/")) return false
                openExternal(url)
                return true
            }
        }

        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onDestroy() {
        try {
            fgMediaPlayer?.release()
            fgMediaPlayer = null
            bgMediaPlayer?.release()
            bgMediaPlayer = null
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        MonitorForegroundService.start(applicationContext)
        MinuteCheckReceiver.scheduleNext(applicationContext, 10_000L)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    101
                )
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun openExternal(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun sharePlainText(text: String) {
        try {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(sendIntent, "Поділитися графіком"))
        } catch (_: Exception) {
        }
    }

    private fun shareImageBase64(dataUrl: String, captionText: String) {
        try {
            val cleanBase64 = if (dataUrl.contains(",")) dataUrl.substringAfter(",") else dataUrl
            val bytes = Base64.decode(cleanBase64, Base64.DEFAULT)

            val shareDir = File(cacheDir, "shared_schedule")
            if (!shareDir.exists()) shareDir.mkdirs()
            shareDir.listFiles()?.forEach { oldFile ->
                try {
                    oldFile.delete()
                } catch (_: Exception) {
                }
            }

            val file = File(shareDir, "gpv_share_${System.currentTimeMillis()}.png")
            file.writeBytes(bytes)

            val imageUri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, imageUri)
                if (captionText.isNotBlank()) {
                    putExtra(Intent.EXTRA_TEXT, captionText)
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Поділитися графіком"))
        } catch (_: Exception) {
            sharePlainText(captionText)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    inner class AndroidBridge(private val ctx: Context) {

        @JavascriptInterface
        fun saveMonitorConfig(jsonStr: String) {
            val prefs = ctx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("monitor_config", jsonStr).apply()
            val autoRefresh = try {
                JSONObject(jsonStr).optBoolean("autoRefresh", true)
            } catch (_: Exception) {
                true
            }
            if (autoRefresh) {
                MonitorForegroundService.start(ctx.applicationContext)
                MinuteCheckReceiver.scheduleNext(ctx.applicationContext, 10_000L)
            } else {
                MonitorForegroundService.stop(ctx.applicationContext)
            }
        }

        @JavascriptInterface
        fun hasSavedConfig(): Boolean {
            val prefs = ctx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
            return !prefs.getString("monitor_config", null).isNullOrBlank()
        }

        @JavascriptInterface
        fun getPreliminaryTelegramSchedule(): String {
            val prefs = ctx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
            val text = prefs.getString(MinuteCheckReceiver.KEY_TG_PRELIMINARY_TEXT, "") ?: ""
            val title = prefs.getString(MinuteCheckReceiver.KEY_TG_PRELIMINARY_TITLE, "") ?: ""
            val slots = prefs.getString(MinuteCheckReceiver.KEY_TG_PRELIMINARY_SLOTS, "") ?: ""
            val time = prefs.getString(MinuteCheckReceiver.KEY_TG_PRELIMINARY_TIME, "") ?: ""
            if (text.isBlank() && slots.isBlank()) return ""
            return JSONObject().apply {
                put("text", text)
                put("title", title)
                put("slots", slots)
                put("time", time)
            }.toString()
        }

        @JavascriptInterface
        fun showNotification(title: String, body: String) {
            showNotificationWithVoice(title, body, "all", "")
        }

        @JavascriptInterface
        fun showNotificationWithVoice(title: String, body: String, kind: String, speechText: String) {
            emitNotificationNow(ctx.applicationContext, title, body, kind, speechText, isForegroundVoice = true)
        }

        @JavascriptInterface
        fun scheduleTestNotification(
            title: String,
            body: String,
            kind: String,
            speechText: String,
            delaySeconds: Int
        ) {
            val safeDelayMs = (delaySeconds.coerceIn(1, 300)) * 1000L
            scheduleDelayedTest(ctx.applicationContext, safeDelayMs, title, body, kind, speechText)
        }

        @JavascriptInterface
        fun shareText(text: String) {
            runOnUiThread { sharePlainText(text) }
        }

        @JavascriptInterface
        fun shareImage(dataUrl: String, captionText: String) {
            runOnUiThread { shareImageBase64(dataUrl, captionText) }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread { openExternal(url) }
        }
    }
}

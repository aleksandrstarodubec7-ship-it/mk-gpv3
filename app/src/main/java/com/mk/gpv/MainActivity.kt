package com.mk.gpv

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    companion object {
        const val CHANNEL_OFF = "gpv_off_v6"
        const val CHANNEL_ON = "gpv_on_v6"
        const val CHANNEL_INFO = "gpv_info_v6"

        fun channelIdForKind(kind: String): String = when (kind) {
            "off" -> CHANNEL_OFF
            "on" -> CHANNEL_ON
            else -> CHANNEL_INFO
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
                    "off" -> "tone_off_v6.wav"
                    "on" -> "tone_on_v6.wav"
                    else -> "tone_info_v6.wav"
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

        fun speakBackgroundText(context: Context, speechText: String) {
            if (speechText.isBlank()) return
            try {
                val appCtx = context.applicationContext
                val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am != null && am.ringerMode == AudioManager.RINGER_MODE_SILENT) return

                var engine: TextToSpeech? = null
                engine = TextToSpeech(appCtx) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        try {
                            configureUkrainianVoice(engine)
                            val params = Bundle().apply {
                                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_ALARM)
                                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                            }
                            Handler(Looper.getMainLooper()).postDelayed({
                                try {
                                    engine?.speak(
                                        speechText,
                                        TextToSpeech.QUEUE_FLUSH,
                                        params,
                                        "gpv_bg_${System.currentTimeMillis()}"
                                    )
                                } catch (_: Exception) {
                                }
                            }, 900L)

                            Handler(Looper.getMainLooper()).postDelayed({
                                try {
                                    engine?.stop()
                                    engine?.shutdown()
                                } catch (_: Exception) {
                                }
                            }, 9000L)
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        fun configureUkrainianVoice(engine: TextToSpeech?) {
            if (engine == null) return
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            engine.setAudioAttributes(audioAttrs)
            engine.setSpeechRate(0.98f)
            engine.setPitch(1.0f)

            val ukUa = Locale("uk", "UA")
            val res1 = engine.setLanguage(ukUa)
            if (res1 == TextToSpeech.LANG_MISSING_DATA || res1 == TextToSpeech.LANG_NOT_SUPPORTED) {
                val ukOnly = Locale("uk")
                val res2 = engine.setLanguage(ukOnly)
                if (res2 == TextToSpeech.LANG_MISSING_DATA || res2 == TextToSpeech.LANG_NOT_SUPPORTED) {
                    val ruFallback = Locale("ru", "RU")
                    val res3 = engine.setLanguage(ruFallback)
                    if (res3 == TextToSpeech.LANG_MISSING_DATA || res3 == TextToSpeech.LANG_NOT_SUPPORTED) {
                        engine.language = Locale.getDefault()
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        initTts()
        ensureNotificationChannels(applicationContext)
        requestNotificationPermissionIfNeeded()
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

    private fun initTts() {
        try {
            tts = TextToSpeech(applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    configureUkrainianVoice(tts)
                    ttsReady = true
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun speakNow(speechText: String) {
        if (speechText.isBlank()) return
        if (tts != null && ttsReady) {
            try {
                configureUkrainianVoice(tts)
                val params = Bundle().apply {
                    putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_ALARM)
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                }
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        tts?.speak(
                            speechText,
                            TextToSpeech.QUEUE_FLUSH,
                            params,
                            "gpv_fg_${System.currentTimeMillis()}"
                        )
                    } catch (_: Exception) {
                    }
                }, 850L)
                return
            } catch (_: Exception) {
            }
        }
        speakBackgroundText(applicationContext, speechText)
    }

    override fun onDestroy() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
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
            val fileName = "gpv_schedule_${System.currentTimeMillis()}.png"

            var imageUri: Uri? = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/GPV_Mykolaiv")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    imageUri = uri
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "GPV_Mykolaiv")
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, fileName)
                file.writeBytes(bytes)
                imageUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            }

            if (imageUri != null) {
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, imageUri)
                    if (captionText.isNotBlank()) {
                        putExtra(Intent.EXTRA_TEXT, captionText)
                    }
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(shareIntent, "Поділитися графіком"))
            } else {
                sharePlainText(captionText)
            }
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
            MinuteCheckReceiver.scheduleNext(ctx.applicationContext, 10_000L)
        }

        @JavascriptInterface
        fun hasSavedConfig(): Boolean {
            val prefs = ctx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
            return !prefs.getString("monitor_config", null).isNullOrBlank()
        }

        @JavascriptInterface
        fun showNotification(title: String, body: String) {
            showNotificationWithVoice(title, body, "all", "")
        }

        @JavascriptInterface
        fun showNotificationWithVoice(title: String, body: String, kind: String, speechText: String) {
            ensureNotificationChannels(ctx.applicationContext)
            val channelId = channelIdForKind(kind)

            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                ctx,
                3001,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(ctx, channelId)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()

            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify((System.currentTimeMillis() % 100000).toInt(), notif)

            runOnUiThread {
                speakNow(speechText)
            }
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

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
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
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
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    companion object {
        const val CHANNEL_ALERTS = "gpv_alerts_v4"

        fun playEventSoundAndVoice(context: Context, kind: String, speechText: String) {
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am?.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
                    val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
                    if (kind == "off") {
                        tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 420)
                    } else if (kind == "on") {
                        tg.startTone(ToneGenerator.TONE_PROP_ACK, 420)
                    } else {
                        tg.startTone(ToneGenerator.TONE_PROP_PROMPT, 350)
                    }
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        try {
                            tg.release()
                        } catch (_: Exception) {
                        }
                    }, 600L)
                }
            } catch (_: Exception) {
            }

            if (speechText.isBlank()) return
            try {
                val appCtx = context.applicationContext
                var engine: TextToSpeech? = null
                engine = TextToSpeech(appCtx) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        try {
                            val res = engine?.setLanguage(Locale("uk", "UA"))
                            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                                engine?.language = Locale.getDefault()
                            }
                            engine?.setSpeechRate(1.0f)
                            engine?.speak(speechText, TextToSpeech.QUEUE_ADD, null, "gpv_bg_${System.currentTimeMillis()}")
                            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                                try {
                                    engine?.stop()
                                    engine?.shutdown()
                                } catch (_: Exception) {
                                }
                            }, 7500L)
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        initTts()
        createNotificationChannel()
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
                    val res = tts?.setLanguage(Locale("uk", "UA"))
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts?.language = Locale.getDefault()
                    }
                    ttsReady = true
                }
            }
        } catch (_: Exception) {
        }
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

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ALERTS,
                "Сповіщення ГПВ Миколаїв Обл-Енерго",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Зміни графіка, голосові попередження, аварійні та заплановані відключення"
                enableVibration(true)
            }
            nm.createNotificationChannel(channel)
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
                imageUri = Uri.fromFile(file)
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
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                ctx,
                3001,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(ctx, CHANNEL_ALERTS)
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
                playEventSoundAndVoice(ctx, kind, speechText)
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

package com.mk.gpv

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import ua.mk.gpv.obl.GpvChangelogStore
import ua.mk.gpv.obl.GpvFirebaseMessagingService
import ua.mk.gpv.obl.GpvTopicManager
import ua.mk.gpv.obl.R
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private var isAlertReceiverRegistered = false

    private val alertSavedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (::webView.isInitialized) {
                runOnUiThread {
                    webView.evaluateJavascript(
                        "if(window.syncNativeChangelog){window.syncNativeChangelog();}if(window.refreshBatteryStatusUi){window.refreshBatteryStatusUi();}",
                        null
                    )
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        applyTaskDescription()
        cleanupTempShareImage()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }

        GpvFirebaseMessagingService.ensureChannels(this)
        GpvTopicManager.syncSubscriptions(this)
        MinuteCheckReceiver.scheduleNext(this, 20_000L)
        bgExecutor.execute {
            try {
                MinuteCheckReceiver.performFullCheck(applicationContext)
            } catch (_: Exception) {
            }
        }

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.allowFileAccessFromFileURLs = true
            settings.allowUniversalAccessFromFileURLs = true
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

            setNetworkAvailable(true)

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    consoleMessage?.let {
                        Log.d(
                            "WebViewConsole",
                            "${it.message()} (${it.sourceId()}:${it.lineNumber()})"
                        )
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: ""
                    return if (scheme == "http" || scheme == "https") {
                        false
                    } else {
                        try {
                            val action = if (scheme == "tel") Intent.ACTION_DIAL else Intent.ACTION_VIEW
                            startActivity(Intent(action, uri))
                        } catch (_: Exception) {
                        }
                        true
                    }
                }
            }

            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        }

        setContentView(webView)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    moveTaskToBack(true)
                }
            }
        })

        val assetIndex = File(filesDir, "index.html")
        if (assetIndex.exists()) {
            webView.loadUrl("file://${assetIndex.absolutePath}")
        } else {
            webView.loadUrl("file:///android_asset/index.html")
        }
    }

    private fun cleanupTempShareImage() {
        try {
            val imgDir = File(cacheDir, "images")
            val file = File(imgDir, "gpv_schedule.png")
            if (file.exists()) {
                file.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun applyTaskDescription() {
        try {
            val label = getString(R.string.app_name)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val icon = BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)
                setTaskDescription(ActivityManager.TaskDescription(label, R.mipmap.ic_launcher))
                if (icon != null) {
                    @Suppress("DEPRECATION")
                    setTaskDescription(ActivityManager.TaskDescription(label, icon))
                }
            } else {
                @Suppress("DEPRECATION")
                val icon = BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)
                @Suppress("DEPRECATION")
                setTaskDescription(ActivityManager.TaskDescription(label, icon))
            }
        } catch (_: Exception) {
        }
    }

    override fun onResume() {
        super.onResume()
        applyTaskDescription()

        if (!isAlertReceiverRegistered) {
            try {
                ContextCompat.registerReceiver(
                    this,
                    alertSavedReceiver,
                    IntentFilter(GpvFirebaseMessagingService.ACTION_ALERT_SAVED),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                isAlertReceiverRegistered = true
            } catch (_: Exception) {
            }
        }

        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
            webView.setNetworkAvailable(true)
            webView.evaluateJavascript(
                "if(window.syncNativeChangelog){window.syncNativeChangelog();}if(window.refreshBatteryStatusUi){window.refreshBatteryStatusUi();}",
                null
            )
        }
        GpvFirebaseMessagingService.ensureChannels(this)
        GpvTopicManager.syncSubscriptions(this)
        MinuteCheckReceiver.scheduleNext(this, 60_000L)
    }

    override fun onPause() {
        super.onPause()
        if (isAlertReceiverRegistered) {
            try {
                unregisterReceiver(alertSavedReceiver)
            } catch (_: Exception) {
            }
            isAlertReceiverRegistered = false
        }
        if (::webView.isInitialized) {
            webView.onPause()
        }
    }

    override fun onDestroy() {
        cleanupTempShareImage()
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    private inner class AndroidBridge {

        @JavascriptInterface
        fun saveMonitorConfig(jsonConfig: String) {
            getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("monitor_config", jsonConfig)
                .apply()

            try {
                val obj = JSONObject(jsonConfig)
                val q = obj.optString("queue", "")
                val arr = obj.optJSONArray("addresses")
                if (arr != null && arr.length() > 0 && q.isNotEmpty()) {
                    GpvTopicManager.saveSubqueueAndSubscribe(applicationContext, q)
                } else {
                    GpvTopicManager.syncSubscriptions(applicationContext)
                }
            } catch (_: Exception) {
                GpvTopicManager.syncSubscriptions(applicationContext)
            }

            MinuteCheckReceiver.scheduleNext(applicationContext, 30_000L)
            bgExecutor.execute {
                try {
                    MinuteCheckReceiver.performFullCheck(applicationContext)
                    if (::webView.isInitialized) {
                        runOnUiThread {
                            webView.evaluateJavascript(
                                "if(window.refreshBatteryStatusUi){window.refreshBatteryStatusUi();}",
                                null
                            )
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun syncScheduleFromWeb(todayJson: String, tomorrowJson: String, hasTomorrow: Boolean) {
            MinuteCheckReceiver.syncScheduleFromWeb(applicationContext, todayJson, tomorrowJson, hasTomorrow)
        }

        @JavascriptInterface
        fun getNextAlarmStatus(): String {
            return MinuteCheckReceiver.getNextAlarmInfo(applicationContext)
        }

        @JavascriptInterface
        fun canScheduleExactAlarms(): Boolean {
            return MinuteCheckReceiver.canScheduleExactAlarms(applicationContext)
        }

        @JavascriptInterface
        fun requestExactAlarmPermission() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runOnUiThread {
                    try {
                        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        @JavascriptInterface
        fun getChangelog(): String {
            return GpvChangelogStore.getEntriesJson(applicationContext)
        }

        @JavascriptInterface
        fun clearChangelog() {
            GpvChangelogStore.clear(applicationContext)
        }

        @JavascriptInterface
        fun addChangelogEntry(title: String, body: String, kind: String) {
            GpvChangelogStore.addEntry(applicationContext, title, body, kind)
        }

        @JavascriptInterface
        fun isBatteryOptimizationIgnored(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
            return try {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
                pm.isIgnoringBatteryOptimizations(packageName)
            } catch (_: Exception) {
                true
            }
        }

        @JavascriptInterface
        fun requestIgnoreBatteryOptimization() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            runOnUiThread {
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                        @SuppressLint("BatteryLife")
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } else {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    }
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                    }
                }
            }
        }

        @JavascriptInterface
        fun getPreliminaryTelegramSchedule(): String {
            val prefs = getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
            try {
                val rawCfg = prefs.getString("monitor_config", null)
                if (!rawCfg.isNullOrBlank() && !JSONObject(rawCfg).optBoolean("tgExperimentalOverlay", true)) {
                    return ""
                }
            } catch (_: Exception) {
            }

            val isTomorrow = prefs.getBoolean(MinuteCheckReceiver.KEY_TG_PRELIMINARY_IS_TOMORROW, false)
            val savedDate = prefs.getString(MinuteCheckReceiver.KEY_TG_PRELIMINARY_DATE, "") ?: ""

            val kyivZone = TimeZone.getTimeZone("Europe/Kyiv")
            val now = Calendar.getInstance(kyivZone)
            val tomorrowCal = (now.clone() as Calendar).apply {
                add(Calendar.DAY_OF_YEAR, 1)
            }
            val expectedTomorrowDdMm = String.format(
                Locale.US,
                "%02d.%02d",
                tomorrowCal.get(Calendar.DAY_OF_MONTH),
                tomorrowCal.get(Calendar.MONTH) + 1
            )

            if (!isTomorrow || savedDate.isBlank() || savedDate != expectedTomorrowDdMm) {
                prefs.edit()
                    .putBoolean(MinuteCheckReceiver.KEY_TG_PRELIMINARY_IS_TOMORROW, false)
                    .remove(MinuteCheckReceiver.KEY_TG_PRELIMINARY_SLOTS)
                    .remove(MinuteCheckReceiver.KEY_TG_PRELIMINARY_SLOTS_MAP)
                    .apply()
                return ""
            }

            val text = prefs.getString(MinuteCheckReceiver.KEY_TG_PRELIMINARY_TEXT, "") ?: ""
            val title = prefs.getString(MinuteCheckReceiver.KEY_TG_PRELIMINARY_TITLE, "") ?: ""
            val slots = prefs.getString(MinuteCheckReceiver.KEY_TG_PRELIMINARY_SLOTS, "") ?: ""
            val slotsMap = prefs.getString(MinuteCheckReceiver.KEY_TG_PRELIMINARY_SLOTS_MAP, "") ?: ""
            val time = prefs.getString(MinuteCheckReceiver.KEY_TG_PRELIMINARY_TIME, "") ?: ""
            if (text.isEmpty() && slots.isEmpty() && slotsMap.isEmpty()) return ""

            val obj = JSONObject().apply {
                put("title", title)
                put("text", text)
                put("slots", slots)
                put("slotsMap", slotsMap)
                put("time", time)
                put("date", savedDate)
                put("isTomorrow", true)
            }
            return obj.toString()
        }

        @JavascriptInterface
        fun getTelegramLiveOverrides(): String {
            val prefs = getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
            try {
                val rawCfg = prefs.getString("monitor_config", null)
                if (!rawCfg.isNullOrBlank() && !JSONObject(rawCfg).optBoolean("tgExperimentalOverlay", true)) {
                    return ""
                }
            } catch (_: Exception) {
            }

            val raw = prefs.getString(MinuteCheckReceiver.KEY_TG_LIVE_OVERRIDES, "") ?: ""
            if (raw.isBlank()) return ""

            return try {
                val obj = JSONObject(raw)
                val kyivZone = TimeZone.getTimeZone("Europe/Kyiv")
                val now = Calendar.getInstance(kyivZone)
                val todayKey = String.format(
                    Locale.US,
                    "%04d-%02d-%02d",
                    now.get(Calendar.YEAR),
                    now.get(Calendar.MONTH) + 1,
                    now.get(Calendar.DAY_OF_MONTH)
                )
                if (obj.optString("dayKey", "") != todayKey) {
                    prefs.edit().remove(MinuteCheckReceiver.KEY_TG_LIVE_OVERRIDES).apply()
                    ""
                } else {
                    raw
                }
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun selectSubqueue(subqueue: String) {
            runOnUiThread {
                GpvTopicManager.saveSubqueueAndSubscribe(applicationContext, subqueue)
            }
        }

        @JavascriptInterface
        fun getSelectedSubqueue(): String {
            return GpvTopicManager.getSavedSubqueue(applicationContext)
        }

        @JavascriptInterface
        fun getSubscribedTopic(): String {
            val sq = GpvTopicManager.getSavedSubqueue(applicationContext).replace(".", "_")
            return if (sq.isNotEmpty()) "subqueue_$sq" else "subqueue_1_1"
        }

        @JavascriptInterface
        fun httpGet(urlStr: String): String {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                    )
                    setRequestProperty("Accept", "application/json, text/plain, */*")
                }
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    ""
                }
            } catch (_: Exception) {
                ""
            } finally {
                conn?.disconnect()
            }
        }

        @JavascriptInterface
        fun httpPostJson(urlStr: String, jsonBody: String): String {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json, text/plain, */*")
                    setRequestProperty(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                    )
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    ""
                }
            } catch (_: Exception) {
                ""
            } finally {
                conn?.disconnect()
            }
        }

        @JavascriptInterface
        fun showNotification(title: String, body: String) {
            runOnUiThread {
                GpvFirebaseMessagingService.handleIncomingAlert(
                    applicationContext,
                    title,
                    body,
                    kind = "info",
                    voiceKey = ""
                )
            }
        }

        @JavascriptInterface
        fun showNotificationWithVoice(title: String, body: String, kind: String, voiceKey: String) {
            runOnUiThread {
                GpvFirebaseMessagingService.handleIncomingAlert(
                    applicationContext,
                    title,
                    body,
                    kind = kind,
                    voiceKey = voiceKey
                )
            }
        }

        @JavascriptInterface
        fun shareText(text: String) {
            runOnUiThread {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                startActivity(Intent.createChooser(intent, getString(R.string.app_name)))
            }
        }

        @JavascriptInterface
        fun shareImage(dataUrl: String, caption: String) {
            runOnUiThread {
                try {
                    val base64Part = dataUrl.substringAfter("base64,", "")
                    if (base64Part.isEmpty()) {
                        shareText(caption)
                        return@runOnUiThread
                    }
                    val bytes = Base64.decode(base64Part, Base64.DEFAULT)
                    val imgCacheDir = File(cacheDir, "images").apply { mkdirs() }
                    val nomedia = File(imgCacheDir, ".nomedia")
                    if (!nomedia.exists()) {
                        try {
                            nomedia.createNewFile()
                        } catch (_: Exception) {
                        }
                    }
                    val file = File(imgCacheDir, "gpv_schedule.png")
                    FileOutputStream(file).use { out ->
                        out.write(bytes)
                    }

                    val uri: Uri = FileProvider.getUriForFile(
                        applicationContext,
                        "${applicationContext.packageName}.fileprovider",
                        file
                    )
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_TEXT, caption)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, getString(R.string.app_name)))
                } catch (_: Exception) {
                    shareText(caption)
                }
            }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread {
                try {
                    val trimmed = url.trim()
                    if (trimmed.isEmpty()) return@runOnUiThread
                    val normalized = if (trimmed.matches(Regex("^\\+?\\d[\\d\\s\\-()]{6,}$"))) {
                        "tel:" + trimmed.replace(Regex("[^\\d+]"), "")
                    } else {
                        trimmed
                    }
                    val uri = Uri.parse(normalized)
                    val action = if (uri.scheme?.lowercase() == "tel") {
                        Intent.ACTION_DIAL
                    } else {
                        Intent.ACTION_VIEW
                    }
                    startActivity(Intent(action, uri))
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun setViewVisibility(viewIdName: String, visible: Boolean) {
            runOnUiThread {
                val resId = resources.getIdentifier(viewIdName, "id", packageName)
                if (resId != 0) {
                    findViewById<View>(resId)?.visibility =
                        if (visible) View.VISIBLE else View.GONE
                }
            }
        }
    }
}

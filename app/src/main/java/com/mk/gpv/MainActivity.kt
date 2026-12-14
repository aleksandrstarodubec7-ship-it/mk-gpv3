package com.mk.gpv

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import ua.mk.gpv.obl.GpvFirebaseMessagingService
import ua.mk.gpv.obl.GpvTopicManager
import ua.mk.gpv.obl.R
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled", "Deprecation")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }

        GpvFirebaseMessagingService.ensureChannel(this)
        GpvTopicManager.syncSubscriptions(this)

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

            webChromeClient = WebChromeClient()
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
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (_: Exception) {
                        }
                        true
                    }
                }
            }

            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        }

        setContentView(webView)

        val assetIndex = File(filesDir, "index.html")
        if (assetIndex.exists()) {
            webView.loadUrl("file://${assetIndex.absolutePath}")
        } else {
            webView.loadUrl("file:///android_asset/index.html")
        }
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            webView.setNetworkAvailable(true)
        }
        GpvTopicManager.syncSubscriptions(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private inner class AndroidBridge {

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
                GpvFirebaseMessagingService.wakeDeviceScreen(applicationContext)
                GpvFirebaseMessagingService.showHighAlertNotification(applicationContext, title, body)
            }
        }

        @JavascriptInterface
        fun showNotificationWithVoice(title: String, body: String) {
            runOnUiThread {
                GpvFirebaseMessagingService.wakeDeviceScreen(applicationContext)
                GpvFirebaseMessagingService.showHighAlertNotification(applicationContext, title, body)
                GpvFirebaseMessagingService.speakUkrainian(applicationContext, "$title. $body")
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
        fun shareCurrentScreen() {
            runOnUiThread {
                try {
                    val bitmap = Bitmap.createBitmap(
                        webView.width.coerceAtLeast(1),
                        webView.height.coerceAtLeast(1),
                        Bitmap.Config.ARGB_8888
                    )
                    val canvas = Canvas(bitmap)
                    webView.draw(canvas)

                    val cacheDir = File(cacheDir, "images").apply { mkdirs() }
                    val file = File(cacheDir, "gpv_screen.png")
                    FileOutputStream(file).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
                    }

                    val uri: Uri = FileProvider.getUriForFile(
                        applicationContext,
                        "${applicationContext.packageName}.fileprovider",
                        file
                    )
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, getString(R.string.app_name)))
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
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

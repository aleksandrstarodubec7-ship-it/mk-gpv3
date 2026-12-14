package ua.mk.gpv.obl

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

class GpvFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        GpvTopicManager.syncSubscriptions(applicationContext)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)

        val title = remoteMessage.data["title"]
            ?: remoteMessage.notification?.title
            ?: getString(R.string.app_name)

        val body = remoteMessage.data["body"]
            ?: remoteMessage.notification?.body
            ?: "Оновлено інформацію щодо графіків відключень"

        wakeDeviceScreen(applicationContext)
        showHighAlertNotification(applicationContext, title, body)

        if (shouldSpeakVoice(applicationContext)) {
            speakUkrainian(applicationContext, "$title. $body")
        }
    }

    companion object {
        const val CHANNEL_ID = "gpv_voice_alerts_v1"
        private const val PREFS_NAME = "gpv_prefs"
        private const val KEY_CONFIG_JSON = "monitor_config"

        @Volatile
        private var ttsInstance: TextToSpeech? = null

        @Volatile
        private var ttsReady = false

        @Volatile
        private var pendingUtterance: String? = null

        private val mainHandler = Handler(Looper.getMainLooper())

        private fun readConfig(context: Context): JSONObject? {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val raw = prefs.getString(KEY_CONFIG_JSON, null) ?: return null
                JSONObject(raw)
            } catch (_: Exception) {
                null
            }
        }

        private fun parseMinutes(hhmm: String?, fallback: Int): Int {
            if (hhmm.isNullOrBlank()) return fallback
            val parts = hhmm.trim().split(":")
            if (parts.size < 2) return fallback
            val h = parts[0].toIntOrNull() ?: return fallback
            val m = parts[1].toIntOrNull() ?: 0
            return (h.coerceIn(0, 23) * 60) + m.coerceIn(0, 59)
        }

        fun isQuietTimeNow(context: Context): Boolean {
            val cfg = readConfig(context) ?: return false
            if (!cfg.optBoolean("quietEnabled", false)) return false

            val startMins = parseMinutes(cfg.optString("quietStart", "22:00"), 22 * 60)
            val endMins = parseMinutes(cfg.optString("quietEnd", "08:00"), 8 * 60)
            if (startMins == endMins) return true

            val cal = Calendar.getInstance()
            val curMins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

            return if (startMins < endMins) {
                curMins in startMins..endMins
            } else {
                curMins >= startMins || curMins <= endMins
            }
        }

        fun shouldSpeakVoice(context: Context): Boolean {
            val cfg = readConfig(context)
            val voiceEnabled = cfg?.optBoolean("voiceEnabled", true) ?: true
            if (!voiceEnabled) return false
            if (isQuietTimeNow(context)) return false
            return true
        }

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.channel_alerts_name),
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = context.getString(R.string.channel_alerts_desc)
                        enableVibration(true)
                        vibrationPattern = longArrayOf(0, 400, 200, 400)
                        setSound(null, null)
                        lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                    }
                    manager.createNotificationChannel(channel)
                }
            }
        }

        @Suppress("DEPRECATION")
        fun wakeDeviceScreen(context: Context) {
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val wakeLock = pm.newWakeLock(
                    PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                    "mk_gpv_obl:alert_wake_lock"
                )
                wakeLock.setReferenceCounted(false)
                wakeLock.acquire(6_000L)
            } catch (_: Exception) {
            }
        }

        fun showHighAlertNotification(context: Context, title: String, body: String) {
            ensureChannel(context)

            val launchIntent = Intent(context, com.mk.gpv.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                1001,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSound(null)
                .setVibrate(longArrayOf(0, 400, 200, 400))
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify((System.currentTimeMillis() % 100000).toInt(), notification)
        }

        private fun dispatchSpeech(engine: TextToSpeech, text: String) {
            try {
                val params = Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                }
                engine.speak(
                    text,
                    TextToSpeech.QUEUE_FLUSH,
                    params,
                    "gpv_alert_utt_${System.currentTimeMillis()}"
                )
            } catch (_: Exception) {
            }
        }

        fun speakUkrainian(context: Context, text: String) {
            val cleanText = text.replace(Regex("\\s+"), " ").trim()
            if (cleanText.isEmpty()) return

            val appCtx = context.applicationContext
            mainHandler.post {
                val existing = ttsInstance
                if (existing != null && ttsReady) {
                    dispatchSpeech(existing, cleanText)
                    return@post
                }

                pendingUtterance = cleanText

                if (existing == null) {
                    ttsReady = false
                    ttsInstance = TextToSpeech(appCtx) { status ->
                        mainHandler.post {
                            val engine = ttsInstance ?: return@post
                            if (status == TextToSpeech.SUCCESS) {
                                val ukLocale = Locale("uk", "UA")
                                val langResult = engine.setLanguage(ukLocale)
                                if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                                    val ukNoCountry = engine.setLanguage(Locale("uk"))
                                    if (ukNoCountry == TextToSpeech.LANG_MISSING_DATA || ukNoCountry == TextToSpeech.LANG_NOT_SUPPORTED) {
                                        engine.setLanguage(Locale.getDefault())
                                    }
                                }

                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                    val attrs = AudioAttributes.Builder()
                                        .setUsage(AudioAttributes.USAGE_ALARM)
                                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                        .build()
                                    engine.setAudioAttributes(attrs)
                                }

                                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                    override fun onStart(utteranceId: String?) {}
                                    override fun onDone(utteranceId: String?) {}

                                    @Deprecated("Deprecated in Java")
                                    override fun onError(utteranceId: String?) {}
                                })

                                ttsReady = true
                                val toSay = pendingUtterance
                                pendingUtterance = null
                                if (!toSay.isNullOrBlank()) {
                                    dispatchSpeech(engine, toSay)
                                }
                            } else {
                                ttsReady = false
                            }
                        }
                    }
                }
            }
        }
    }
}

package ua.mk.gpv.obl

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.util.Locale

class GpvFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        GpvTopicManager.syncSubscriptions(applicationContext)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)

        val title = remoteMessage.notification?.title
            ?: remoteMessage.data["title"]
            ?: getString(R.string.app_name)

        val body = remoteMessage.notification?.body
            ?: remoteMessage.data["body"]
            ?: "Оновлено інформацію щодо графіків відключень"

        wakeDeviceScreen(applicationContext)
        showHighAlertNotification(applicationContext, title, body)
        speakUkrainian(applicationContext, "$title. $body")
    }

    companion object {
        const val CHANNEL_ID = "gpv_alerts_high"
        private var ttsInstance: TextToSpeech? = null
        private var ttsReady = false

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                    val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

                    val audioAttrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()

                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.channel_alerts_name),
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = context.getString(R.string.channel_alerts_desc)
                        enableVibration(true)
                        vibrationPattern = longArrayOf(0, 600, 250, 600, 250, 800)
                        setSound(soundUri, audioAttrs)
                        lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                    }
                    manager.createNotificationChannel(channel)
                }
            }
        }

        fun wakeDeviceScreen(context: Context) {
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "mk_gpv_obl:alert_wake_lock"
                )
                wakeLock.acquire(5_000L)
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

            val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSound(alarmSound)
                .setVibrate(longArrayOf(0, 600, 250, 600, 250, 800))
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify((System.currentTimeMillis() % 100000).toInt(), notification)
        }

        fun speakUkrainian(context: Context, text: String) {
            val cleanText = text.replace(Regex("\\s+"), " ").trim()
            if (cleanText.isEmpty()) return

            if (ttsInstance == null) {
                ttsInstance = TextToSpeech(context.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val ukLocale = Locale("uk", "UA")
                        val res = ttsInstance?.setLanguage(ukLocale)
                        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                            ttsInstance?.setLanguage(Locale.getDefault())
                        }
                        ttsReady = true
                        ttsInstance?.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, "gpv_alert_utt")
                    }
                }
            } else if (ttsReady) {
                ttsInstance?.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, "gpv_alert_utt")
            }
        }
    }
}

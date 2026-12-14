package ua.mk.gpv.obl

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.atomic.AtomicInteger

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

        val kind = remoteMessage.data["kind"] ?: remoteMessage.data["type"] ?: "info"
        val voiceKey = remoteMessage.data["voiceKey"] ?: remoteMessage.data["voice_key"] ?: kind
        val subqueue = remoteMessage.data["subqueue"] ?: ""

        handleIncomingAlert(applicationContext, title, body, kind, voiceKey, subqueue)
    }

    companion object {
        const val CHANNEL_VOICE_ID = "gpv_voice_alerts_v5"
        const val CHANNEL_SOUND_ID = "gpv_sound_alerts_v5"
        const val CHANNEL_SILENT_ID = "gpv_silent_alerts_v5"

        private const val PREFS_NAME = "gpv_prefs"
        private const val KEY_CONFIG_JSON = "monitor_config"
        private const val DEDUP_PREFS_NAME = "gpv_push_dedup"
        private const val DEDUP_WINDOW_MS = 12 * 60 * 1000L

        private val mainHandler = Handler(Looper.getMainLooper())
        private val notifIdCounter = AtomicInteger(1000)

        @Volatile
        private var activePlayer: MediaPlayer? = null

        @Volatile
        private var voiceWakeLock: PowerManager.WakeLock? = null

        private fun nextNotifId(): Int {
            val next = notifIdCounter.incrementAndGet()
            if (next > 900_000) notifIdCounter.set(1000)
            return next
        }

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

        fun isVoiceEnabled(context: Context): Boolean {
            val cfg = readConfig(context)
            return cfg?.optBoolean("voiceEnabled", true) ?: true
        }

        private fun isDuplicateMessage(context: Context, kind: String, subqueue: String, body: String): Boolean {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(DEDUP_PREFS_NAME, Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                val sig = "${kind.trim().lowercase()}|${subqueue.trim().lowercase()}|${body.trim().hashCode()}"
                val prevSig = prefs.getString("last_sig", null)
                val prevAt = prefs.getLong("last_at", 0L)
                if (sig == prevSig && (now - prevAt) < DEDUP_WINDOW_MS) {
                    return true
                }
                prefs.edit()
                    .putString("last_sig", sig)
                    .putLong("last_at", now)
                    .apply()
                false
            } catch (_: Exception) {
                false
            }
        }

        private fun wakeScreenBriefly(context: Context) {
            try {
                val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                @Suppress("DEPRECATION")
                val wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "mk_gpv_obl:screen_wake_lock"
                )
                wl.setReferenceCounted(false)
                wl.acquire(5_000L)
            } catch (_: Exception) {
            }
        }

        private fun vibrateAlert(context: Context) {
            try {
                val pattern = longArrayOf(0, 400, 200, 400)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = context.applicationContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    val vib = context.applicationContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vib?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                    } else {
                        @Suppress("DEPRECATION")
                        vib?.vibrate(pattern, -1)
                    }
                }
            } catch (_: Exception) {
            }
        }

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            if (manager.getNotificationChannel(CHANNEL_SILENT_ID) == null) {
                val silentChannel = NotificationChannel(
                    CHANNEL_SILENT_ID,
                    "ГПВ Тихий режим (тільки текст)",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Сповіщення без звуку, без вібрації та без голосу"
                    enableVibration(false)
                    vibrationPattern = null
                    setSound(null, null)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(silentChannel)
            }

            if (manager.getNotificationChannel(CHANNEL_VOICE_ID) == null) {
                val voiceChannel = NotificationChannel(
                    CHANNEL_VOICE_ID,
                    "ГПВ Голосові сповіщення",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.channel_alerts_desc)
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 400, 200, 400)
                    setSound(null, null)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(voiceChannel)
            }

            if (manager.getNotificationChannel(CHANNEL_SOUND_ID) == null) {
                val defaultSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val soundChannel = NotificationChannel(
                    CHANNEL_SOUND_ID,
                    "ГПВ Звуковий сигнал",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Звуковий сигнал сповіщення без голосової доріжки"
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 300, 150, 300)
                    setSound(defaultSoundUri, audioAttrs)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(soundChannel)
            }
        }

        private fun resolveVoiceResId(keyOrKind: String): Int {
            val raw = keyOrKind.lowercase().trim()
            return when {
                raw == "off_10" || raw == "voice_off_10" -> R.raw.voice_off_10
                raw == "off_15" || raw == "voice_off_15" -> R.raw.voice_off_15
                raw == "off_30" || raw == "voice_off_30" -> R.raw.voice_off_30
                raw == "off_60" || raw == "voice_off_60" -> R.raw.voice_off_60
                raw.startsWith("off") || raw.contains("warn_off") -> R.raw.voice_off_soon

                raw == "on_10" || raw == "voice_on_10" -> R.raw.voice_on_10
                raw == "on_15" || raw == "voice_on_15" -> R.raw.voice_on_15
                raw == "on_30" || raw == "voice_on_30" -> R.raw.voice_on_30
                raw == "on_60" || raw == "voice_on_60" -> R.raw.voice_on_60
                raw.startsWith("on") || raw.contains("warn_on") -> R.raw.voice_on_soon

                raw.contains("emerg") -> R.raw.voice_emergency_work
                raw.contains("plan") -> R.raw.voice_planned_work
                raw.contains("work_upd") || raw.contains("work") -> R.raw.voice_work_updated
                raw.contains("tomorr") -> R.raw.voice_tomorrow_added
                raw.contains("chang") -> R.raw.voice_schedule_changed
                else -> R.raw.voice_schedule_changed
            }
        }

        private fun releaseVoiceWakeLock() {
            try {
                if (voiceWakeLock?.isHeld == true) {
                    voiceWakeLock?.release()
                }
            } catch (_: Exception) {
            } finally {
                voiceWakeLock = null
            }
        }

        private fun stopActiveAudio() {
            try {
                activePlayer?.let { mp ->
                    if (mp.isPlaying) mp.stop()
                    mp.release()
                }
            } catch (_: Exception) {
            } finally {
                activePlayer = null
                releaseVoiceWakeLock()
            }
        }

        fun playVoiceTrack(context: Context, keyOrKind: String): Boolean {
            val resId = resolveVoiceResId(keyOrKind)
            mainHandler.post {
                stopActiveAudio()
                try {
                    val appCtx = context.applicationContext
                    val audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    val notifVol = audioManager?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: 0
                    val notifMax = audioManager?.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION)?.coerceAtLeast(1) ?: 1

                    if (notifVol <= 0) {
                        releaseVoiceWakeLock()
                        return@post
                    }

                    val ratio = (notifVol.toFloat() / notifMax.toFloat()).coerceIn(0.15f, 1f)

                    val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    voiceWakeLock = pm?.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "mk_gpv_obl:voice_playback_lock"
                    )?.apply {
                        setReferenceCounted(false)
                        acquire(15_000L)
                    }

                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()

                    val mp = MediaPlayer().apply {
                        setAudioAttributes(attrs)
                        @Suppress("DEPRECATION")
                        setAudioStreamType(AudioManager.STREAM_NOTIFICATION)
                        val afd = appCtx.resources.openRawResourceFd(resId) ?: run {
                            releaseVoiceWakeLock()
                            return@post
                        }
                        afd.use { fd ->
                            setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
                        }
                        setVolume(ratio, ratio)
                        setOnPreparedListener { player ->
                            activePlayer = player
                            player.start()
                        }
                        setOnCompletionListener { player ->
                            try {
                                player.release()
                            } catch (_: Exception) {
                            }
                            if (activePlayer === player) {
                                activePlayer = null
                            }
                            releaseVoiceWakeLock()
                        }
                        setOnErrorListener { player, _, _ ->
                            try {
                                player.release()
                            } catch (_: Exception) {
                            }
                            if (activePlayer === player) {
                                activePlayer = null
                            }
                            releaseVoiceWakeLock()
                            true
                        }
                        prepareAsync()
                    }
                    activePlayer = mp
                } catch (_: Exception) {
                    stopActiveAudio()
                }
            }
            return true
        }

        fun handleIncomingAlert(
            context: Context,
            title: String,
            body: String,
            kind: String = "info",
            voiceKey: String = "info",
            subqueue: String = ""
        ) {
            if (isDuplicateMessage(context, kind, subqueue, body)) {
                return
            }

            ensureChannels(context)

            val quiet = isQuietTimeNow(context)
            val voiceOn = isVoiceEnabled(context)

            val launchIntent = Intent(context, com.mk.gpv.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val notifId = nextNotifId()
            val pendingIntent = PendingIntent.getActivity(
                context,
                notifId,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            if (quiet) {
                stopActiveAudio()
                val silentNotif = NotificationCompat.Builder(context, CHANNEL_SILENT_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setSilent(true)
                    .setSound(null)
                    .setVibrate(null)
                    .setAutoCancel(true)
                    .setContentIntent(pendingIntent)
                    .build()

                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.notify(notifId, silentNotif)
                return
            }

            wakeScreenBriefly(context)
            vibrateAlert(context)

            if (voiceOn) {
                val voiceNotif = NotificationCompat.Builder(context, CHANNEL_VOICE_ID)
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
                manager.notify(notifId, voiceNotif)

                val keyToPlay = if (voiceKey.isNotBlank()) voiceKey else kind
                playVoiceTrack(context, keyToPlay)
            } else {
                stopActiveAudio()
                val defaultSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                val soundNotif = NotificationCompat.Builder(context, CHANNEL_SOUND_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setSound(defaultSoundUri)
                    .setVibrate(longArrayOf(0, 300, 150, 300))
                    .setAutoCancel(true)
                    .setContentIntent(pendingIntent)
                    .build()

                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.notify(notifId, soundNotif)
            }
        }
    }
}

package ua.mk.gpv.obl

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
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
import com.mk.gpv.MinuteCheckReceiver
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone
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
        val eventKey = remoteMessage.data["eventKey"] ?: ""

        if (kind.equals("app_update", ignoreCase = true)) {
            showAppUpdateNotification(applicationContext, title, body)
            try {
                applicationContext.sendBroadcast(
                    Intent(ACTION_CHECK_APP_UPDATE).setPackage(applicationContext.packageName)
                )
            } catch (_: Exception) {
            }
            return
        }

        if (!shouldDeliverPushForConfig(applicationContext, kind, subqueue)) {
            return
        }

        handleIncomingAlert(
            context = applicationContext,
            title = title,
            body = body,
            kind = kind,
            voiceKey = voiceKey,
            subqueue = subqueue,
            eventKey = eventKey
        )

        if (kind == "changed" || kind == "schedule_change" || kind == "tomorrow" || kind == "forecast" || kind == "tg_live") {
            MinuteCheckReceiver.refreshFromPushAsync(applicationContext)
        }
    }

    companion object {
        const val ACTION_ALERT_SAVED = "ua.mk.gpv.obl.ACTION_ALERT_SAVED"
        const val ACTION_CHECK_APP_UPDATE = "ua.mk.gpv.obl.ACTION_CHECK_APP_UPDATE"

        const val CHANNEL_VOICE_ID = "gpv_voice_alerts_v6"
        const val CHANNEL_SOUND_ID = "gpv_sound_alerts_v6"
        const val CHANNEL_TEXT_WAKE_ID = "gpv_text_wake_v6"
        const val CHANNEL_SILENT_ID = "gpv_silent_alerts_v6"

        private const val NOTIF_ID_APP_UPDATE = 9901
        private const val PREFS_NAME = "gpv_prefs"
        private const val KEY_CONFIG_JSON = "monitor_config"
        private const val DEDUP_PREFS_NAME = "gpv_push_dedup"
        private const val SHORT_DEDUP_WINDOW_MS = 10 * 60 * 1000L
        private const val LONG_DEDUP_WINDOW_MS = 24 * 60 * 60 * 1000L

        private val mainHandler = Handler(Looper.getMainLooper())
        private val notifIdCounter = AtomicInteger(1000)

        @Volatile
        private var activePlayer: MediaPlayer? = null

        @Volatile
        private var voiceWakeLock: PowerManager.WakeLock? = null

        @Volatile
        private var activeAudioFocusRequest: Any? = null

        @Volatile
        private var legacyFocusListener: AudioManager.OnAudioFocusChangeListener? = null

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

        private fun isNowInRange(startStr: String, endStr: String): Boolean {
            val startMins = parseMinutes(startStr, 0)
            val endMins = parseMinutes(endStr, 0)
            if (startMins == endMins) return true
            val cal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Kyiv"))
            val curMins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            return if (startMins < endMins) {
                curMins in startMins..endMins
            } else {
                curMins >= startMins || curMins <= endMins
            }
        }

        private fun shouldDeliverPushForConfig(context: Context, kind: String, subqueue: String): Boolean {
            val cfg = readConfig(context) ?: return false
            val arr = cfg.optJSONArray("addresses") ?: return false
            if (arr.length() == 0) return false

            val lowerKind = kind.lowercase().trim()
            if (lowerKind == "forecast" || lowerKind == "tg_live" || lowerKind == "tg_tomorrow") {
                if (!cfg.optBoolean("tgExperimentalOverlay", true)) {
                    return false
                }
            }

            val cleanSq = subqueue.trim()
            var anyActiveTab = false
            var matchedActiveTab = false

            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (!item.optBoolean("tabEnabled", true)) continue
                if (item.optBoolean("useInterval", false)) {
                    val s = item.optString("intervalStart", "08:30")
                    val e = item.optString("intervalEnd", "17:30")
                    if (!isNowInRange(s, e)) continue
                }
                anyActiveTab = true
                val gpv = item.optString("gpv", "").trim()
                if (cleanSq.isEmpty() || gpv == cleanSq) {
                    matchedActiveTab = true
                    break
                }
            }

            return if (cleanSq.isNotEmpty()) matchedActiveTab else anyActiveTab
        }

        fun isQuietTimeNow(context: Context): Boolean {
            val cfg = readConfig(context) ?: return false
            if (!cfg.optBoolean("quietEnabled", false)) return false
            val startStr = cfg.optString("quietStart", "22:00")
            val endStr = cfg.optString("quietEnd", "08:00")
            return isNowInRange(startStr, endStr)
        }

        fun getAlertMode(context: Context): String {
            val cfg = readConfig(context) ?: return "voice"
            val explicit = cfg.optString("alertMode", "").trim().lowercase()
            if (explicit == "text" || explicit == "sound" || explicit == "voice") {
                return explicit
            }
            return if (cfg.optBoolean("voiceEnabled", true)) "voice" else "sound"
        }

        @Synchronized
        private fun isDuplicateMessage(
            context: Context,
            kind: String,
            subqueue: String,
            body: String,
            eventKey: String
        ): Boolean {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(DEDUP_PREFS_NAME, Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                val editor = prefs.edit()

                val cleanEvent = eventKey.trim()
                if (cleanEvent.isNotEmpty()) {
                    val ttlMs = if (
                        cleanEvent.startsWith("warn_") ||
                        cleanEvent.startsWith("tomorrow_") ||
                        cleanEvent.startsWith("forecast_") ||
                        cleanEvent.startsWith("possible_")
                    ) {
                        LONG_DEDUP_WINDOW_MS
                    } else {
                        SHORT_DEDUP_WINDOW_MS
                    }
                    val evPref = "ev_$cleanEvent"
                    val prevEvAt = prefs.getLong(evPref, 0L)
                    if (prevEvAt > 0L && (now - prevEvAt) < ttlMs) {
                        return true
                    }
                    editor.putLong(evPref, now)
                }

                val sig = "${kind.trim().lowercase()}|${subqueue.trim().lowercase()}|${body.trim().hashCode()}"
                val prevAt = prefs.getLong("sig_$sig", 0L)
                if (prevAt > 0L && (now - prevAt) < SHORT_DEDUP_WINDOW_MS) {
                    return true
                }
                editor.putLong("sig_$sig", now)

                if (prefs.all.size > 60) {
                    for ((k, v) in prefs.all) {
                        if (v is Long && (now - v) > LONG_DEDUP_WINDOW_MS) {
                            editor.remove(k)
                        }
                    }
                }
                editor.apply()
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
                wl.acquire(1_800L)
            } catch (_: Exception) {
            }
        }

        private fun vibrateAlert(context: Context) {
            try {
                val pattern = longArrayOf(0, 350, 180, 350)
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
                    description = "Сповіщення під час сну без звуку, вібрації та пробудження екрану"
                    enableVibration(false)
                    vibrationPattern = null
                    setSound(null, null)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(silentChannel)
            }

            if (manager.getNotificationChannel(CHANNEL_TEXT_WAKE_ID) == null) {
                val textWakeChannel = NotificationChannel(
                    CHANNEL_TEXT_WAKE_ID,
                    "ГПВ Текстові сповіщення",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Текстові сповіщення з підсвіткою екрану без звуку"
                    enableVibration(false)
                    vibrationPattern = null
                    setSound(null, null)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                }
                manager.createNotificationChannel(textWakeChannel)
            }

            if (manager.getNotificationChannel(CHANNEL_VOICE_ID) == null) {
                val voiceChannel = NotificationChannel(
                    CHANNEL_VOICE_ID,
                    "ГПВ Голосові сповіщення",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.channel_alerts_desc)
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 350, 180, 350)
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

        fun showAppUpdateNotification(context: Context, title: String, body: String) {
            val appCtx = context.applicationContext
            ensureChannels(appCtx)

            val launchIntent = Intent(appCtx, com.mk.gpv.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("check_app_update", true)
            }
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                NOTIF_ID_APP_UPDATE,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val quiet = isQuietTimeNow(appCtx)
            val mode = getAlertMode(appCtx)

            val channelId = when {
                quiet -> CHANNEL_SILENT_ID
                mode == "text" -> CHANNEL_TEXT_WAKE_ID
                else -> CHANNEL_SOUND_ID
            }

            val builder = NotificationCompat.Builder(appCtx, channelId)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)

            if (quiet) {
                builder.setPriority(NotificationCompat.PRIORITY_LOW)
                    .setSilent(true)
                    .setSound(null)
                    .setVibrate(null)
            } else {
                builder.setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                if (mode == "text") {
                    builder.setSound(null).setVibrate(null)
                } else {
                    val defaultSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    builder.setSound(defaultSoundUri)
                }
            }

            manager.notify(NOTIF_ID_APP_UPDATE, builder.build())
        }

        private fun resolveVoiceResId(keyOrKind: String): Int {
            val raw = keyOrKind.lowercase().trim()
            return when {
                raw == "possible_off_start" || raw == "voice_possible_off_start" -> R.raw.voice_possible_off_start
                raw == "possible_off_end" || raw == "voice_possible_off_end" -> R.raw.voice_possible_off_end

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

        private fun requestDuckAudioFocus(audioManager: AudioManager?, attrs: AudioAttributes) {
            if (audioManager == null) return
            try {
                val listener = AudioManager.OnAudioFocusChangeListener { }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(listener)
                        .build()
                    audioManager.requestAudioFocus(req)
                    activeAudioFocusRequest = req
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.requestAudioFocus(
                        listener,
                        AudioManager.STREAM_NOTIFICATION,
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                    )
                    legacyFocusListener = listener
                }
            } catch (_: Exception) {
            }
        }

        private fun abandonDuckAudioFocus(context: Context?) {
            if (context == null) return
            try {
                val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    (activeAudioFocusRequest as? AudioFocusRequest)?.let {
                        am.abandonAudioFocusRequest(it)
                    }
                    activeAudioFocusRequest = null
                } else {
                    legacyFocusListener?.let {
                        @Suppress("DEPRECATION")
                        am.abandonAudioFocus(it)
                    }
                    legacyFocusListener = null
                }
            } catch (_: Exception) {
            }
        }

        private fun stopActiveAudio(context: Context? = null) {
            try {
                activePlayer?.let { mp ->
                    if (mp.isPlaying) mp.stop()
                    mp.release()
                }
            } catch (_: Exception) {
            } finally {
                activePlayer = null
                abandonDuckAudioFocus(context)
                releaseVoiceWakeLock()
            }
        }

        fun playVoiceTrack(context: Context, keyOrKind: String): Boolean {
            val resId = resolveVoiceResId(keyOrKind)
            val appCtx = context.applicationContext
            mainHandler.post {
                stopActiveAudio(appCtx)
                try {
                    val audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    val notifVol = audioManager?.getStreamVolume(AudioManager.STREAM_NOTIFICATION) ?: 0
                    val notifMax = audioManager?.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION)?.coerceAtLeast(1) ?: 1

                    if (notifVol <= 0) {
                        releaseVoiceWakeLock()
                        return@post
                    }

                    val ratio = (notifVol.toFloat() / notifMax.toFloat()).coerceIn(0.2f, 1f)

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

                    requestDuckAudioFocus(audioManager, attrs)

                    val mp = MediaPlayer().apply {
                        setAudioAttributes(attrs)
                        val afd = appCtx.resources.openRawResourceFd(resId) ?: run {
                            abandonDuckAudioFocus(appCtx)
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
                            abandonDuckAudioFocus(appCtx)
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
                            abandonDuckAudioFocus(appCtx)
                            releaseVoiceWakeLock()
                            true
                        }
                        prepareAsync()
                    }
                    activePlayer = mp
                } catch (_: Exception) {
                    stopActiveAudio(appCtx)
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
            subqueue: String = "",
            eventKey: String = ""
        ) {
            val appCtx = context.applicationContext
            if (isDuplicateMessage(appCtx, kind, subqueue, body, eventKey)) {
                return
            }

            GpvChangelogStore.addEntry(appCtx, title, body, kind)
            try {
                appCtx.sendBroadcast(Intent(ACTION_ALERT_SAVED).setPackage(appCtx.packageName))
            } catch (_: Exception) {
            }

            ensureChannels(appCtx)

            val quiet = isQuietTimeNow(appCtx)
            val mode = getAlertMode(appCtx)
            val lowerKind = kind.lowercase().trim()
            val isTelegramEvent = lowerKind == "forecast" ||
                lowerKind == "tg_live" ||
                lowerKind == "tg_tomorrow"

            val allowVoice = voiceKey.isNotBlank() &&
                !voiceKey.equals("none", ignoreCase = true) &&
                !isTelegramEvent

            val effectiveMode = if (mode == "voice" && !allowVoice) "sound" else mode

            val launchIntent = Intent(appCtx, com.mk.gpv.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val notifId = nextNotifId()
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                notifId,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            if (quiet) {
                stopActiveAudio(appCtx)
                val silentNotif = NotificationCompat.Builder(appCtx, CHANNEL_SILENT_ID)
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

                manager.notify(notifId, silentNotif)
                return
            }

            // Повідомлення з Telegram не пробуджують екран
            if (!isTelegramEvent) {
                wakeScreenBriefly(appCtx)
            }

            when (effectiveMode) {
                "text" -> {
                    stopActiveAudio(appCtx)
                    val channelId = if (isTelegramEvent) CHANNEL_SILENT_ID else CHANNEL_TEXT_WAKE_ID
                    val prio = if (isTelegramEvent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH
                    val textNotif = NotificationCompat.Builder(appCtx, channelId)
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setContentTitle(title)
                        .setContentText(body)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                        .setPriority(prio)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        .setSound(null)
                        .setVibrate(null)
                        .setAutoCancel(true)
                        .setContentIntent(pendingIntent)
                        .build()

                    manager.notify(notifId, textNotif)
                }

                "voice" -> {
                    vibrateAlert(appCtx)
                    val voiceNotif = NotificationCompat.Builder(appCtx, CHANNEL_VOICE_ID)
                        .setSmallIcon(android.R.drawable.ic_dialog_alert)
                        .setContentTitle(title)
                        .setContentText(body)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                        .setPriority(NotificationCompat.PRIORITY_MAX)
                        .setCategory(NotificationCompat.CATEGORY_ALARM)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        .setSound(null)
                        .setVibrate(longArrayOf(0, 350, 180, 350))
                        .setAutoCancel(true)
                        .setContentIntent(pendingIntent)
                        .build()

                    manager.notify(notifId, voiceNotif)
                    val keyToPlay = if (voiceKey.isNotBlank()) voiceKey else kind
                    playVoiceTrack(appCtx, keyToPlay)
                }

                else -> {
                    stopActiveAudio(appCtx)
                    if (!isTelegramEvent) {
                        vibrateAlert(appCtx)
                    }
                    val defaultSoundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    val soundNotif = NotificationCompat.Builder(appCtx, CHANNEL_SOUND_ID)
                        .setSmallIcon(android.R.drawable.ic_dialog_alert)
                        .setContentTitle(title)
                        .setContentText(body)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        .setSound(defaultSoundUri)
                        .setVibrate(if (isTelegramEvent) null else longArrayOf(0, 300, 150, 300))
                        .setAutoCancel(true)
                        .setContentIntent(pendingIntent)
                        .build()

                    manager.notify(notifId, soundNotif)
                }
            }
        }
    }
}

package com.mk.gpv

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import ua.mk.gpv.obl.GpvFirebaseMessagingService
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlin.math.ceil

class MinuteCheckReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_MINUTE_CHECK = "com.mk.gpv.ACTION_MINUTE_CHECK"
        const val ACTION_EXACT_WARNING = "com.mk.gpv.ACTION_EXACT_WARNING"

        const val KEY_TG_PRELIMINARY_TEXT = "tg_preliminary_text"
        const val KEY_TG_PRELIMINARY_TITLE = "tg_preliminary_title"
        const val KEY_TG_PRELIMINARY_SLOTS = "tg_preliminary_slots"
        const val KEY_TG_PRELIMINARY_SLOTS_MAP = "tg_preliminary_slots_map"
        const val KEY_TG_PRELIMINARY_TIME = "tg_preliminary_time"
        const val KEY_TG_PRELIMINARY_DATE = "tg_preliminary_date"
        const val KEY_TG_PRELIMINARY_IS_TOMORROW = "tg_preliminary_is_tomorrow"

        const val KEY_TG_LIVE_OVERRIDES = "tg_live_overrides_json"
        const val KEY_LAST_SCHEDULE_CHANGE_AT = "last_schedule_change_at"
        private const val KEY_CACHED_OFFICIAL_SCHEDULE = "cached_official_schedule_json"
        private const val KEY_NEXT_ALARM_INFO = "next_exact_alarm_info"
        private const val KEY_LAST_CLEANUP_AT = "last_sent_cleanup_at"
        private const val KEY_WARNING_ALARM_COUNT = "exact_warning_alarm_count"
        private const val KEY_LAST_UPDATE_CHECK_DAY = "last_nightly_update_check_day"
        private const val KEY_NOTIFIED_UPDATE_VERSION = "last_notified_update_version"

        private const val OFF_BASE = "https://off.energy.mk.ua"
        private const val OUTAGE_API = "https://www.energy.mk.ua/outage/api/v1/outage"
        private const val TG_CHANNEL_URL = "https://t.me/s/mk_energy_ua"
        private const val PERIODIC_INTERVAL_MS = 120_000L
        private const val SENT_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
        private const val ALARM_REQ_CHECK = 4410
        private const val ALARM_REQ_SHOW = 4411
        private const val ALARM_REQ_WARN_BASE = 5200

        private val executor = Executors.newSingleThreadExecutor()
        private val checkLock = Any()

        private val UK_MONTHS = mapOf(
            "січ" to 1, "лют" to 2, "бер" to 3, "квіт" to 4,
            "трав" to 5, "черв" to 6, "лип" to 7, "серп" to 8,
            "вер" to 9, "жовт" to 10, "лист" to 11, "груд" to 12
        )

        fun canScheduleExactAlarms(context: Context): Boolean {
            val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.canScheduleExactAlarms()
            } else {
                true
            }
        }

        fun getNextAlarmInfo(context: Context): String {
            val prefs = context.applicationContext.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
            return prefs.getString(KEY_NEXT_ALARM_INFO, "Оберіть адресу") ?: "Оберіть адресу"
        }

        fun scheduleNext(context: Context, delayMs: Long = PERIODIC_INTERVAL_MS) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

            val checkIntent = Intent(appCtx, MinuteCheckReceiver::class.java).apply {
                action = ACTION_MINUTE_CHECK
            }
            val pi = PendingIntent.getBroadcast(
                appCtx,
                ALARM_REQ_CHECK,
                checkIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            am.cancel(pi)
            val triggerAt = System.currentTimeMillis() + delayMs.coerceAtLeast(15_000L)
            val canExact = canScheduleExactAlarms(appCtx)

            try {
                if (canExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            } catch (_: SecurityException) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    } else {
                        am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
            }
        }

        fun cancelScheduled(context: Context) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

            val checkIntent = Intent(appCtx, MinuteCheckReceiver::class.java).apply {
                action = ACTION_MINUTE_CHECK
            }
            val pi = PendingIntent.getBroadcast(
                appCtx,
                ALARM_REQ_CHECK,
                checkIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.cancel(pi)
            cancelUnusedWarningAlarmsFrom(appCtx, 0)
        }

        private fun cancelUnusedWarningAlarmsFrom(context: Context, startIdx: Int) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val prefs = appCtx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
            val count = prefs.getInt(KEY_WARNING_ALARM_COUNT, 16).coerceIn(1, 32)
            for (i in startIdx until count) {
                val intent = Intent(appCtx, MinuteCheckReceiver::class.java).apply {
                    action = ACTION_EXACT_WARNING
                }
                val pi = PendingIntent.getBroadcast(
                    appCtx,
                    ALARM_REQ_WARN_BASE + i,
                    intent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                if (pi != null) {
                    am.cancel(pi)
                    pi.cancel()
                }
            }
        }

        private fun scheduleExactWarningAlarm(
            appCtx: Context,
            slotRequestOffset: Int,
            triggerAtMs: Long,
            uniqueKey: String,
            eventKey: String,
            title: String,
            body: String,
            kind: String,
            voiceKey: String,
            subqueue: String,
            useInterval: Boolean,
            intervalStart: String,
            intervalEnd: String
        ) {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(appCtx, MinuteCheckReceiver::class.java).apply {
                action = ACTION_EXACT_WARNING
                putExtra("uniqueKey", uniqueKey)
                putExtra("eventKey", eventKey)
                putExtra("title", title)
                putExtra("body", body)
                putExtra("kind", kind)
                putExtra("voiceKey", voiceKey)
                putExtra("subqueue", subqueue)
                putExtra("useInterval", useInterval)
                putExtra("intervalStart", intervalStart)
                putExtra("intervalEnd", intervalEnd)
            }
            val pi = PendingIntent.getBroadcast(
                appCtx,
                ALARM_REQ_WARN_BASE + slotRequestOffset,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val showIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val showPi = PendingIntent.getActivity(
                appCtx,
                ALARM_REQ_SHOW,
                showIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val canExact = canScheduleExactAlarms(appCtx)

            try {
                if (canExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    val info = AlarmManager.AlarmClockInfo(triggerAtMs, showPi)
                    am.setAlarmClock(info, pi)
                } else if (canExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
                }
            } catch (_: SecurityException) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
                    } else {
                        am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
                    }
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
            }
        }

        fun syncScheduleFromWeb(
            context: Context,
            todayJson: String,
            tomorrowJson: String,
            hasTomorrow: Boolean
        ) {
            val appCtx = context.applicationContext
            executor.execute {
                synchronized(checkLock) {
                    try {
                        val kyivZone = TimeZone.getTimeZone("Europe/Kyiv")
                        val calToday = Calendar.getInstance(kyivZone)
                        val todayKey = formatDayKey(calToday)
                        val calTomorrow = (calToday.clone() as Calendar).apply {
                            add(Calendar.DAY_OF_YEAR, 1)
                        }
                        val tomorrowKey = formatDayKey(calTomorrow)

                        val todayMap = jsonToQueueSlotsMap(todayJson)
                        val tomorrowMap = if (hasTomorrow && tomorrowJson.isNotBlank()) {
                            jsonToQueueSlotsMap(tomorrowJson)
                        } else {
                            emptyMap()
                        }
                        if (todayMap.isEmpty()) return@synchronized

                        val snapshot = ScheduleSnapshot(
                            todayKey = todayKey,
                            tomorrowKey = tomorrowKey,
                            todayByQueue = todayMap,
                            tomorrowByQueue = tomorrowMap,
                            hasTomorrow = hasTomorrow && tomorrowMap.isNotEmpty()
                        )

                        val prefs = appCtx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
                        saveCachedOfficialSchedule(prefs, snapshot)

                        val rawCfg = prefs.getString("monitor_config", null) ?: return@synchronized
                        val cfg = JSONObject(rawCfg)
                        if (!cfg.optBoolean("autoRefresh", true)) return@synchronized

                        val profiles = extractAddressProfiles(cfg)
                        if (profiles.isEmpty()) {
                            cancelUnusedWarningAlarmsFrom(appCtx, 0)
                            prefs.edit().putString(KEY_NEXT_ALARM_INFO, "Спочатку оберіть адресу").apply()
                            return@synchronized
                        }

                        val tgLiveMap = loadCachedTgLiveMap(prefs, todayKey)
                        rearmAllProfileAlarms(
                            appCtx = appCtx,
                            prefs = prefs,
                            profiles = profiles,
                            scheduleSnapshot = snapshot,
                            tgLiveMap = tgLiveMap,
                            now = calToday,
                            kyivZone = kyivZone,
                            allowNotifications = false
                        )
                    } catch (_: Exception) {
                    }
                }
            }
        }

        fun refreshFromPushAsync(context: Context) {
            val appCtx = context.applicationContext
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mk_gpv:push_sync_wake")?.apply {
                setReferenceCounted(false)
                acquire(20_000L)
            }
            executor.execute {
                try {
                    performFullCheck(appCtx)
                } catch (_: Exception) {
                } finally {
                    try {
                        if (wl?.isHeld == true) wl.release()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        private fun checkNightlyAppUpdateIfNeeded(
            appCtx: Context,
            prefs: SharedPreferences,
            now: Calendar,
            todayKey: String
        ) {
            try {
                val hour = now.get(Calendar.HOUR_OF_DAY)
                if (hour < 2) return
                val lastCheckDay = prefs.getString(KEY_LAST_UPDATE_CHECK_DAY, "") ?: ""
                if (lastCheckDay == todayKey) return

                val raw = httpGet("${MainActivity.UPDATE_JSON_URL}?_=${System.currentTimeMillis()}") ?: return
                val json = JSONObject(raw)
                prefs.edit().putString(KEY_LAST_UPDATE_CHECK_DAY, todayKey).apply()

                val remoteCode = json.optLong("versionCode", 0L)
                val remoteName = json.optString("versionName", "").trim().ifBlank { remoteCode.toString() }
                val apkUrl = json.optString("apkUrl", "").trim()
                val notes = json.optString("notes", "").trim()
                if (remoteCode <= 0L || apkUrl.isEmpty()) return

                val info = appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
                val curCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    info.versionCode.toLong()
                }
                if (remoteCode <= curCode) return

                val notifiedVer = prefs.getLong(KEY_NOTIFIED_UPDATE_VERSION, 0L)
                if (remoteCode <= notifiedVer) return

                prefs.edit().putLong(KEY_NOTIFIED_UPDATE_VERSION, remoteCode).apply()
                val body = if (notes.isNotEmpty()) {
                    "$notes • Натисніть, щоб оновити"
                } else {
                    "Натисніть, щоб відкрити застосунок та оновити"
                }
                GpvFirebaseMessagingService.showAppUpdateNotification(
                    appCtx,
                    "Доступне оновлення застосунку (v$remoteName)",
                    body
                )
            } catch (_: Exception) {
            }
        }

        private fun jsonToQueueSlotsMap(raw: String): Map<String, Array<String>> {
            val out = mutableMapOf<String, Array<String>>()
            if (raw.isBlank()) return out
            try {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = normalizeQueueKey(keys.next())
                    val arr = obj.optJSONArray(k) ?: continue
                    if (arr.length() == 48) {
                        out[k] = Array(48) { idx -> normalizeSlotState(arr.optString(idx, "green")) }
                    }
                }
            } catch (_: Exception) {
            }
            return out
        }

        private fun saveCachedOfficialSchedule(prefs: SharedPreferences, snapshot: ScheduleSnapshot) {
            try {
                val todayObj = JSONObject()
                for ((k, v) in snapshot.todayByQueue) {
                    todayObj.put(k, JSONArray(v.toList()))
                }
                val tomorrowObj = JSONObject()
                for ((k, v) in snapshot.tomorrowByQueue) {
                    tomorrowObj.put(k, JSONArray(v.toList()))
                }
                val root = JSONObject().apply {
                    put("todayKey", snapshot.todayKey)
                    put("tomorrowKey", snapshot.tomorrowKey)
                    put("hasTomorrow", snapshot.hasTomorrow)
                    put("today", todayObj)
                    put("tomorrow", tomorrowObj)
                }
                prefs.edit().putString(KEY_CACHED_OFFICIAL_SCHEDULE, root.toString()).apply()
            } catch (_: Exception) {
            }
        }

        private fun loadCachedOfficialSchedule(prefs: SharedPreferences, kyivZone: TimeZone): ScheduleSnapshot? {
            return try {
                val raw = prefs.getString(KEY_CACHED_OFFICIAL_SCHEDULE, null) ?: return null
                val root = JSONObject(raw)
                val calToday = Calendar.getInstance(kyivZone)
                val curTodayKey = formatDayKey(calToday)
                val calTomorrow = (calToday.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }
                val curTomorrowKey = formatDayKey(calTomorrow)

                val savedTodayKey = root.optString("todayKey", "")
                val savedTomorrowKey = root.optString("tomorrowKey", "")

                if (savedTodayKey == curTodayKey) {
                    val tMap = jsonToQueueSlotsMap(root.optJSONObject("today")?.toString() ?: "")
                    val tmMap = jsonToQueueSlotsMap(root.optJSONObject("tomorrow")?.toString() ?: "")
                    val hasTm = root.optBoolean("hasTomorrow", false) && tmMap.isNotEmpty()
                    if (tMap.isNotEmpty()) {
                        return ScheduleSnapshot(curTodayKey, curTomorrowKey, tMap, tmMap, hasTm)
                    }
                } else if (savedTomorrowKey == curTodayKey && root.optBoolean("hasTomorrow", false)) {
                    val promotedToday = jsonToQueueSlotsMap(root.optJSONObject("tomorrow")?.toString() ?: "")
                    if (promotedToday.isNotEmpty()) {
                        return ScheduleSnapshot(curTodayKey, curTomorrowKey, promotedToday, emptyMap(), false)
                    }
                }
                null
            } catch (_: Exception) {
                null
            }
        }

        private fun loadCachedTgLiveMap(prefs: SharedPreferences, todayKey: String): Map<String, TgLiveUpdate> {
            val out = mutableMapOf<String, TgLiveUpdate>()
            try {
                val raw = prefs.getString(KEY_TG_LIVE_OVERRIDES, null) ?: return out
                val root = JSONObject(raw)
                if (root.optString("dayKey", "") != todayKey) return out
                val byQ = root.optJSONObject("byQueue") ?: return out
                val keys = byQ.keys()
                while (keys.hasNext()) {
                    val q = keys.next()
                    val entry = byQ.optJSONObject(q) ?: continue
                    val arr = entry.optJSONArray("slots") ?: continue
                    if (arr.length() != 48) continue
                    val slots = Array<String?>(48) { idx ->
                        if (arr.isNull(idx)) null else arr.optString(idx, null)
                    }
                    out[q] = TgLiveUpdate(
                        postId = entry.optString("postId", ""),
                        snippet = entry.optString("snippet", ""),
                        slotOverrides = slots
                    )
                }
            } catch (_: Exception) {
            }
            return out
        }

        private fun cleanupOldSentKeysIfNeeded(prefs: SharedPreferences, nowMs: Long) {
            val lastCleanup = prefs.getLong(KEY_LAST_CLEANUP_AT, 0L)
            if (nowMs - lastCleanup < 24L * 60L * 60L * 1000L) return

            val editor = prefs.edit()
            val allEntries = prefs.all
            for ((k, v) in allEntries) {
                if (k.startsWith("sent_") && v is Long && (nowMs - v) > SENT_RETENTION_MS) {
                    editor.remove(k)
                }
            }
            editor.putLong(KEY_LAST_CLEANUP_AT, nowMs)
            editor.apply()
        }

        private fun normalizeQueueKey(raw: String): String {
            val match = Regex("""([1-6])[._-]([1-2])""").find(raw.trim())
            return if (match != null) "${match.groupValues[1]}.${match.groupValues[2]}" else raw.trim()
        }

        private fun clearTomorrowTelegramForecast(prefs: SharedPreferences) {
            prefs.edit()
                .putBoolean(KEY_TG_PRELIMINARY_IS_TOMORROW, false)
                .remove(KEY_TG_PRELIMINARY_SLOTS)
                .remove(KEY_TG_PRELIMINARY_SLOTS_MAP)
                .remove(KEY_TG_PRELIMINARY_TEXT)
                .remove(KEY_TG_PRELIMINARY_TITLE)
                .remove(KEY_TG_PRELIMINARY_DATE)
                .apply()
        }

        private fun clearTgLiveOverrides(prefs: SharedPreferences) {
            prefs.edit().remove(KEY_TG_LIVE_OVERRIDES).apply()
        }

        private fun ddMmToComparableInt(ddMm: String?): Int? {
            if (ddMm.isNullOrBlank()) return null
            val parts = ddMm.split(".")
            val d = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val m = parts.getOrNull(1)?.toIntOrNull() ?: return null
            return m * 100 + d
        }

        fun performFullCheck(context: Context) {
            synchronized(checkLock) {
                val appCtx = context.applicationContext
                val prefs = appCtx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
                val nowMs = System.currentTimeMillis()
                cleanupOldSentKeysIfNeeded(prefs, nowMs)

                val kyivZone = TimeZone.getTimeZone("Europe/Kyiv")
                val now = Calendar.getInstance(kyivZone)
                val todayKey = formatDayKey(now)

                checkNightlyAppUpdateIfNeeded(appCtx, prefs, now, todayKey)

                val rawCfg = prefs.getString("monitor_config", null) ?: return
                val cfg = try {
                    JSONObject(rawCfg)
                } catch (_: Exception) {
                    return
                }

                if (!cfg.optBoolean("autoRefresh", true)) return

                val profiles = extractAddressProfiles(cfg)
                if (profiles.isEmpty()) {
                    cancelUnusedWarningAlarmsFrom(appCtx, 0)
                    prefs.edit().putString(KEY_NEXT_ALARM_INFO, "Спочатку оберіть адресу").apply()
                    return
                }

                val todayDdMm = String.format(
                    Locale.US,
                    "%02d.%02d",
                    now.get(Calendar.DAY_OF_MONTH),
                    now.get(Calendar.MONTH) + 1
                )
                val tomorrowCal = (now.clone() as Calendar).apply {
                    add(Calendar.DAY_OF_YEAR, 1)
                }
                val expectedTomorrowDdMm = String.format(
                    Locale.US,
                    "%02d.%02d",
                    tomorrowCal.get(Calendar.DAY_OF_MONTH),
                    tomorrowCal.get(Calendar.MONTH) + 1
                )

                val tomorrowCmp = ddMmToComparableInt(expectedTomorrowDdMm)
                val savedTgDate = prefs.getString(KEY_TG_PRELIMINARY_DATE, "") ?: ""
                val savedTgCmp = ddMmToComparableInt(savedTgDate)
                if (savedTgDate.isNotBlank() && savedTgDate != expectedTomorrowDdMm) {
                    clearTomorrowTelegramForecast(prefs)
                } else if (savedTgCmp != null && tomorrowCmp != null && savedTgCmp != tomorrowCmp) {
                    clearTomorrowTelegramForecast(prefs)
                }

                val tgExperimentalOverlay = cfg.optBoolean("tgExperimentalOverlay", true)

                val liveScheduleSnapshot = fetchOfficialSchedule(kyivZone)
                if (liveScheduleSnapshot != null) {
                    saveCachedOfficialSchedule(prefs, liveScheduleSnapshot)
                }
                val effectiveSchedule = liveScheduleSnapshot ?: loadCachedOfficialSchedule(prefs, kyivZone)

                val siteHasTomorrow = effectiveSchedule != null &&
                    (effectiveSchedule.hasTomorrow || effectiveSchedule.tomorrowByQueue.isNotEmpty())

                if (!tgExperimentalOverlay) {
                    clearTomorrowTelegramForecast(prefs)
                    clearTgLiveOverrides(prefs)
                } else if (siteHasTomorrow) {
                    clearTomorrowTelegramForecast(prefs)
                }

                val tgScan = if (tgExperimentalOverlay) {
                    fetchTelegramChannelPosts(
                        prefs = prefs,
                        kyivZone = kyivZone,
                        todayKey = todayKey,
                        todayDdMm = todayDdMm,
                        expectedTomorrowDdMm = expectedTomorrowDdMm,
                        needTomorrowForecast = !siteHasTomorrow
                    )
                } else {
                    null
                }

                val effectiveTgLive = tgScan?.liveByQueue ?: if (tgExperimentalOverlay) loadCachedTgLiveMap(prefs, todayKey) else emptyMap()

                if (effectiveSchedule != null) {
                    rearmAllProfileAlarms(
                        appCtx = appCtx,
                        prefs = prefs,
                        profiles = profiles,
                        scheduleSnapshot = effectiveSchedule,
                        tgLiveMap = effectiveTgLive,
                        now = now,
                        kyivZone = kyivZone,
                        allowNotifications = true
                    )
                }

                for (profile in profiles) {
                    if (!profile.tabEnabled) continue
                    val q = normalizeQueueKey(profile.queue)
                    val activeNowByInterval = !profile.useInterval ||
                        isWithinTimeRange(profile.intervalStart, profile.intervalEnd, now)
                    if (!activeNowByInterval) continue

                    if (
                        tgExperimentalOverlay &&
                        q.isNotBlank() &&
                        !siteHasTomorrow &&
                        tgScan?.tomorrowForecast != null &&
                        tgScan.tomorrowForecast.isStrictlyForTomorrow
                    ) {
                        processTelegramForecastForProfile(
                            appCtx = appCtx,
                            prefs = prefs,
                            profile = profile.copy(queue = q),
                            tgForecast = tgScan.tomorrowForecast,
                            expectedTomorrowDdMm = expectedTomorrowDdMm
                        )
                    }

                    if (tgExperimentalOverlay && q.isNotBlank() && tgScan != null) {
                        val liveEvent = tgScan.liveByQueue[q]
                        if (liveEvent != null) {
                            val liveSig = "bg_tg_live_${profile.id}_${todayKey}_${liveEvent.postId}_$q"
                            deliverOnce(
                                appCtx = appCtx,
                                prefs = prefs,
                                uniqueKey = liveSig,
                                eventKey = "tg_live_${todayKey}_${q}_${liveEvent.postId}",
                                title = "${profile.tabName}: Повідомлення Telegram ($q)",
                                body = "Оперативна зміна графіка для підчерги $q з офіційного телеграм каналу",
                                kind = "tg_live",
                                voiceKey = "none",
                                subqueue = q
                            )
                        }
                    }

                    if (profile.domId.isNotBlank() && profile.notifyWorks) {
                        processWorksForProfile(
                            appCtx = appCtx,
                            prefs = prefs,
                            profile = profile.copy(queue = q)
                        )
                    }
                }
            }
        }

        private data class NextAlarmSummary(
            val triggerAtMs: Long,
            val label: String
        )

        private fun rearmAllProfileAlarms(
            appCtx: Context,
            prefs: SharedPreferences,
            profiles: List<AddressProfile>,
            scheduleSnapshot: ScheduleSnapshot,
            tgLiveMap: Map<String, TgLiveUpdate>,
            now: Calendar,
            kyivZone: TimeZone,
            allowNotifications: Boolean
        ) {
            var nextAlarmIdx = 0
            var earliestAlarm: NextAlarmSummary? = null

            for (profile in profiles) {
                if (!profile.tabEnabled) continue
                val q = normalizeQueueKey(profile.queue)
                if (q.isBlank()) continue
                val activeNowByInterval = !profile.useInterval ||
                    isWithinTimeRange(profile.intervalStart, profile.intervalEnd, now)

                val res = processQueueScheduleForProfile(
                    appCtx = appCtx,
                    prefs = prefs,
                    profile = profile.copy(queue = q),
                    scheduleSnapshot = scheduleSnapshot,
                    tgLiveMap = tgLiveMap,
                    now = now,
                    kyivZone = kyivZone,
                    activeNowByInterval = activeNowByInterval,
                    alarmOffsetStart = nextAlarmIdx,
                    allowNotifications = allowNotifications
                )
                nextAlarmIdx = res.first
                val candidate = res.second
                if (candidate != null && (earliestAlarm == null || candidate.triggerAtMs < earliestAlarm.triggerAtMs)) {
                    earliestAlarm = candidate
                }
            }

            cancelUnusedWarningAlarmsFrom(appCtx, nextAlarmIdx)
            prefs.edit().putInt(KEY_WARNING_ALARM_COUNT, nextAlarmIdx.coerceAtLeast(1)).apply()

            val infoText = if (earliestAlarm != null) {
                earliestAlarm.label
            } else {
                "Найближчих переходів сьогодні немає"
            }
            prefs.edit().putString(KEY_NEXT_ALARM_INFO, infoText).apply()
        }

        private data class AddressProfile(
            val id: String,
            val tabName: String,
            val queue: String,
            val branchId: String,
            val domId: String,
            val tabEnabled: Boolean,
            val useInterval: Boolean,
            val intervalStart: String,
            val intervalEnd: String,
            val warnOffEnabled: Boolean,
            val warnOffMins: Int,
            val warnOnEnabled: Boolean,
            val warnOnMins: Int,
            val warnPossibleOff: Boolean,
            val notifyWorks: Boolean
        )

        private fun extractAddressProfiles(cfg: JSONObject): List<AddressProfile> {
            val result = mutableListOf<AddressProfile>()
            val arr = cfg.optJSONArray("addresses") ?: return result
            if (arr.length() == 0) return result

            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val q = normalizeQueueKey(obj.optString("gpv", ""))
                val domId = obj.optString("domId", "").trim()
                if (q.isEmpty() && domId.isEmpty()) continue
                result.add(
                    AddressProfile(
                        id = obj.optString("id", "tab_$i"),
                        tabName = obj.optString("tabName", "Дім").ifBlank { "Дім" },
                        queue = q,
                        branchId = obj.optString("branchId", "").trim(),
                        domId = domId,
                        tabEnabled = obj.optBoolean("tabEnabled", true),
                        useInterval = obj.optBoolean("useInterval", false),
                        intervalStart = obj.optString("intervalStart", "08:30"),
                        intervalEnd = obj.optString("intervalEnd", "17:30"),
                        warnOffEnabled = obj.optBoolean("warnOffEnabled", true),
                        warnOffMins = obj.optInt("warnOffMins", 15).coerceAtLeast(1),
                        warnOnEnabled = obj.optBoolean("warnOnEnabled", true),
                        warnOnMins = obj.optInt("warnOnMins", 15).coerceAtLeast(1),
                        warnPossibleOff = obj.optBoolean("warnPossibleOff", false),
                        notifyWorks = obj.optBoolean("notifyWorks", true)
                    )
                )
            }
            return result
        }

        private data class ScheduleSnapshot(
            val todayKey: String,
            val tomorrowKey: String,
            val todayByQueue: Map<String, Array<String>>,
            val tomorrowByQueue: Map<String, Array<String>>,
            val hasTomorrow: Boolean
        )

        private fun resolveKyivDayKey(fromStr: String, kyivZone: TimeZone): String {
            val trimmed = fromStr.trim()
            if (trimmed.isEmpty()) return ""
            if (Regex("""^\d{4}-\d{2}-\d{2}$""").matches(trimmed)) {
                return trimmed
            }
            val ms = parseTimestampToMillis(trimmed)
            if (ms != null) {
                val cal = Calendar.getInstance(kyivZone).apply { timeInMillis = ms }
                return formatDayKey(cal)
            }
            return if (trimmed.length >= 10) trimmed.substring(0, 10) else ""
        }

        private fun fetchOfficialSchedule(kyivZone: TimeZone): ScheduleSnapshot? {
            return try {
                val ts = System.currentTimeMillis()
                val qRaw = httpGet("$OFF_BASE/api/outage-queue/by-type/3?_=$ts") ?: return null
                val sRaw = httpGet("$OFF_BASE/api/schedule/time-series?_=$ts") ?: return null
                val aRaw = httpGet("$OFF_BASE/api/v2/schedule/active?_=$ts") ?: return null

                val qArr = JSONArray(qRaw)
                val idToName = mutableMapOf<Int, String>()
                for (i in 0 until qArr.length()) {
                    val item = qArr.optJSONObject(i) ?: continue
                    val id = item.optInt("id", -1)
                    val name = normalizeQueueKey(item.optString("name", ""))
                    if (id >= 0 && name.isNotEmpty()) idToName[id] = name
                }

                val sArr = JSONArray(sRaw)
                val slotBySeriesId = mutableMapOf<Int, Int>()
                for (i in 0 until sArr.length()) {
                    val item = sArr.optJSONObject(i) ?: continue
                    val id = item.optInt("id", -1)
                    if (id < 0) continue
                    val start = item.optString("start", "")
                    val parts = start.split(":")
                    val hh = parts.getOrNull(0)?.toIntOrNull()
                    val mm = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    if (hh != null) {
                        slotBySeriesId[id] = (hh * 2 + if (mm >= 30) 1 else 0).coerceIn(0, 47)
                    } else {
                        slotBySeriesId[id] = (id - 1).coerceIn(0, 47)
                    }
                }

                val calToday = Calendar.getInstance(kyivZone)
                val todayKey = formatDayKey(calToday)
                val calTomorrow = (calToday.clone() as Calendar).apply {
                    add(Calendar.DAY_OF_YEAR, 1)
                }
                val tomorrowKey = formatDayKey(calTomorrow)

                val todayMap = mutableMapOf<String, Array<String>>()
                val tomorrowMap = mutableMapOf<String, Array<String>>()
                var hasTomorrow = false
                val rank = mapOf("green" to 0, "possible_off" to 1, "yellow" to 2, "planned" to 3, "red" to 4)

                val aArr = JSONArray(aRaw)
                for (i in 0 until aArr.length()) {
                    val block = aArr.optJSONObject(i) ?: continue
                    val series = block.optJSONArray("series") ?: continue
                    val fromStr = block.optString("from", "")
                    val dayKey = resolveKyivDayKey(fromStr, kyivZone).ifBlank { todayKey }

                    for (j in 0 until series.length()) {
                        val entry = series.optJSONObject(j) ?: continue
                        val qName = idToName[entry.optInt("outage_queue_id", -1)] ?: continue
                        val rawSeriesId = entry.optInt("time_series_id", -1)
                        val slotIdx = slotBySeriesId[rawSeriesId] ?: (rawSeriesId - 1)
                        if (slotIdx !in 0..47) continue

                        val mapped = normalizeSlotState(entry.optString("type", ""))
                        if (dayKey == todayKey) {
                            val arr = todayMap.getOrPut(qName) { Array(48) { "green" } }
                            if ((rank[mapped] ?: 0) > (rank[arr[slotIdx]] ?: 0)) {
                                arr[slotIdx] = mapped
                            }
                        } else if (dayKey == tomorrowKey) {
                            hasTomorrow = true
                            val arr = tomorrowMap.getOrPut(qName) { Array(48) { "green" } }
                            if ((rank[mapped] ?: 0) > (rank[arr[slotIdx]] ?: 0)) {
                                arr[slotIdx] = mapped
                            }
                        }
                    }
                }

                if (todayMap.isEmpty() && tomorrowMap.isEmpty()) return null
                ScheduleSnapshot(todayKey, tomorrowKey, todayMap, tomorrowMap, hasTomorrow)
            } catch (_: Exception) {
                null
            }
        }

        private fun isHardOff(st: String): Boolean = st == "red" || st == "planned"

        private fun processQueueScheduleForProfile(
            appCtx: Context,
            prefs: SharedPreferences,
            profile: AddressProfile,
            scheduleSnapshot: ScheduleSnapshot,
            tgLiveMap: Map<String, TgLiveUpdate>,
            now: Calendar,
            kyivZone: TimeZone,
            activeNowByInterval: Boolean,
            alarmOffsetStart: Int,
            allowNotifications: Boolean
        ): Pair<Int, NextAlarmSummary?> {
            var nextAlarmIdx = alarmOffsetStart
            var earliest: NextAlarmSummary? = null

            val q = profile.queue
            val baseTodaySlots = scheduleSnapshot.todayByQueue[q] ?: Array(48) { "green" }
            val todaySlots = baseTodaySlots.copyOf()

            val liveUpdate = tgLiveMap[q]
            if (liveUpdate != null) {
                for (i in 0..47) {
                    val ov = liveUpdate.slotOverrides[i]
                    if (!ov.isNullOrBlank()) {
                        todaySlots[i] = ov
                    }
                }
            }

            val tomorrowSlots = scheduleSnapshot.tomorrowByQueue[q]
            val stateKey = "bg_slots_${profile.id}_${scheduleSnapshot.todayKey}_$q"
            val prevJoined = prefs.getString(stateKey, null)
            val nextJoined = baseTodaySlots.joinToString(",")
            val nowIdx = (now.get(Calendar.HOUR_OF_DAY) * 2 + if (now.get(Calendar.MINUTE) >= 30) 1 else 0).coerceIn(0, 47)

            if (allowNotifications && prevJoined != null && prevJoined != nextJoined && activeNowByInterval) {
                val detectedAtStr = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).apply {
                    timeZone = kyivZone
                }.format(Date(now.timeInMillis))
                prefs.edit().putString(KEY_LAST_SCHEDULE_CHANGE_AT, detectedAtStr).apply()

                val sig = "bg_change_${profile.id}_${scheduleSnapshot.todayKey}_${q}_${baseTodaySlots.joinToString("")}"
                deliverOnce(
                    appCtx = appCtx,
                    prefs = prefs,
                    uniqueKey = sig,
                    eventKey = "changed_${scheduleSnapshot.todayKey}_$q",
                    title = "${profile.tabName}: Оновлено графік",
                    body = "Підчерга $q: оновлено графік відключень (зафіксовано $detectedAtStr)",
                    kind = "changed",
                    voiceKey = "changed",
                    subqueue = q
                )
            }
            prefs.edit().putString(stateKey, nextJoined).apply()

            if (allowNotifications && scheduleSnapshot.hasTomorrow && tomorrowSlots != null && activeNowByInterval) {
                val tmSig = "bg_tomorrow_${profile.id}_${scheduleSnapshot.tomorrowKey}_${q}_${tomorrowSlots.joinToString("")}"
                deliverOnce(
                    appCtx = appCtx,
                    prefs = prefs,
                    uniqueKey = tmSig,
                    eventKey = "tomorrow_${scheduleSnapshot.tomorrowKey}_$q",
                    title = "${profile.tabName}: Графік на завтра ($q)",
                    body = "Оприлюднено офіційний графік відключень на завтра для підчерги $q",
                    kind = "tomorrow",
                    voiceKey = "tomorrow",
                    subqueue = q
                )
            }

            val totalSlots = if (scheduleSnapshot.hasTomorrow && tomorrowSlots != null) 96 else 48
            val combinedSlots = Array(totalSlots) { idx ->
                if (idx < 48) todaySlots[idx] else tomorrowSlots!![idx - 48]
            }

            // --- 1. Повідомлення про початок / закінчення годин «Відключення можливе» ---
            if (profile.warnPossibleOff) {
                val curIsPossible = combinedSlots[nowIdx] == "possible_off"
                val prevIsPossible = if (nowIdx > 0) combinedSlots[nowIdx - 1] == "possible_off" else false

                if (curIsPossible && !prevIsPossible && allowNotifications && activeNowByInterval) {
                    var endPosIdx = nowIdx
                    while (endPosIdx + 1 < totalSlots && combinedSlots[endPosIdx + 1] == "possible_off") {
                        endPosIdx++
                    }
                    val endHour = (((endPosIdx + 1) * 30) / 60) % 24
                    val endMin = ((endPosIdx + 1) * 30) % 60
                    val startHour = ((nowIdx * 30) / 60) % 24
                    val startMin = (nowIdx * 30) % 60
                    val rangeText = String.format(Locale.US, "%02d:%02d–%02d:%02d", startHour, startMin, endHour, endMin)

                    val pKey = "possible_start_${scheduleSnapshot.todayKey}_${q}_$nowIdx"
                    deliverOnce(
                        appCtx = appCtx,
                        prefs = prefs,
                        uniqueKey = "bg_$pKey",
                        eventKey = pKey,
                        title = "${profile.tabName}: Можливе відключення",
                        body = "Підчерга $q: почалися години можливого відключення ($rangeText)",
                        kind = "possible_off_start",
                        voiceKey = "possible_off_start",
                        subqueue = q
                    )
                } else if (!curIsPossible && prevIsPossible && !isHardOff(combinedSlots[nowIdx]) && allowNotifications && activeNowByInterval) {
                    // Якщо після світло-оранжевої зони одразу настало планове вимкнення — не спамимо "закінчились"
                    val pKey = "possible_end_${scheduleSnapshot.todayKey}_${q}_$nowIdx"
                    deliverOnce(
                        appCtx = appCtx,
                        prefs = prefs,
                        uniqueKey = "bg_$pKey",
                        eventKey = pKey,
                        title = "${profile.tabName}: Можливе відключення",
                        body = "Підчерга $q: закінчилися години можливого відключення",
                        kind = "possible_off_end",
                        voiceKey = "possible_off_end",
                        subqueue = q
                    )
                }
            }

            // --- 2. Логіка точних будильників (вимкнення / увімкнення до жовтої зони) ---
            val curSt = combinedSlots[nowIdx]
            var inOutageCycle = false
            var seenHardOffInCycle = false

            if (isHardOff(curSt)) {
                inOutageCycle = true
                seenHardOffInCycle = true
            } else if (curSt == "yellow") {
                var nextNonYellow = "green"
                for (k in (nowIdx + 1) until totalSlots) {
                    if (combinedSlots[k] != "yellow") {
                        nextNonYellow = combinedSlots[k]
                        break
                    }
                }
                if (isHardOff(nextNonYellow)) {
                    inOutageCycle = true
                    seenHardOffInCycle = false
                }
            }

            var scheduledOff = false
            var scheduledOn = false
            val alarmFmt = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = kyivZone }

            for (i in (nowIdx + 1) until totalSlots) {
                val st = combinedSlots[i]
                var triggerKind = ""

                if (!inOutageCycle) {
                    // Перехід у жовту або одразу червону зону = початок циклу відключення
                    if (st == "yellow" || isHardOff(st)) {
                        triggerKind = "off"
                        inOutageCycle = true
                        seenHardOffInCycle = isHardOff(st)
                    }
                } else {
                    if (isHardOff(st)) {
                        seenHardOffInCycle = true
                    } else if (st == "yellow") {
                        if (seenHardOffInCycle) {
                            triggerKind = "on"
                            inOutageCycle = false
                            seenHardOffInCycle = false
                        }
                    } else if (st == "green" || st == "possible_off") {
                        triggerKind = "on"
                        inOutageCycle = false
                        seenHardOffInCycle = false
                    }
                }

                if (triggerKind.isEmpty()) continue

                val dayOffset = i / 48
                val slotInDay = i % 48
                val targetHour = ((slotInDay * 30) / 60) % 24
                val targetMin = (slotInDay * 30) % 60
                val targetCal = (now.clone() as Calendar).apply {
                    add(Calendar.DAY_OF_YEAR, dayOffset)
                    set(Calendar.HOUR_OF_DAY, targetHour)
                    set(Calendar.MINUTE, targetMin)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }

                val timeStr = String.format(Locale.US, "%02d:%02d", targetHour, targetMin)
                val targetDayKey = formatDayKey(targetCal)

                if (triggerKind == "off" && profile.warnOffEnabled && !scheduledOff) {
                    scheduledOff = true
                    val warnAtMs = targetCal.timeInMillis - (profile.warnOffMins * 60_000L)
                    val warnKey = "bg_warn_off_${profile.id}_${targetDayKey}_${q}_$i"
                    val evKey = "warn_off_${targetDayKey}_${q}_$i"
                    val title = "${profile.tabName}: Попередження про вимкнення"
                    val body = "Підчерга $q: орієнтовне вимкнення о $timeStr (через ${profile.warnOffMins} хв)"
                    val voiceKey = "off_${profile.warnOffMins}"

                    if (warnAtMs > now.timeInMillis + 4_000L && nextAlarmIdx < 32) {
                        scheduleExactWarningAlarm(
                            appCtx = appCtx,
                            slotRequestOffset = nextAlarmIdx++,
                            triggerAtMs = warnAtMs,
                            uniqueKey = warnKey,
                            eventKey = evKey,
                            title = title,
                            body = body,
                            kind = "off",
                            voiceKey = voiceKey,
                            subqueue = q,
                            useInterval = profile.useInterval,
                            intervalStart = profile.intervalStart,
                            intervalEnd = profile.intervalEnd
                        )
                        val alarmAtStr = alarmFmt.format(Date(warnAtMs))
                        val cand = NextAlarmSummary(warnAtMs, "$alarmAtStr • Вимкнення ($q)")
                        if (earliest == null || cand.triggerAtMs < earliest.triggerAtMs) {
                            earliest = cand
                        }
                    } else if (allowNotifications && activeNowByInterval) {
                        val minsLeft = ceil((targetCal.timeInMillis - now.timeInMillis) / 60_000.0).toInt()
                        if (minsLeft in 1..profile.warnOffMins) {
                            deliverOnce(
                                appCtx = appCtx,
                                prefs = prefs,
                                uniqueKey = warnKey,
                                eventKey = evKey,
                                title = title,
                                body = "Підчерга $q: орієнтовне вимкнення о $timeStr (через ~$minsLeft хв)",
                                kind = "off",
                                voiceKey = voiceKey,
                                subqueue = q
                            )
                        }
                    }
                } else if (triggerKind == "on" && profile.warnOnEnabled && !scheduledOn) {
                    scheduledOn = true
                    val warnAtMs = targetCal.timeInMillis - (profile.warnOnMins * 60_000L)
                    val warnKey = "bg_warn_on_${profile.id}_${targetDayKey}_${q}_$i"
                    val evKey = "warn_on_${targetDayKey}_${q}_$i"
                    val title = "${profile.tabName}: Попередження про увімкнення"
                    val body = "Підчерга $q: орієнтовне увімкнення о $timeStr (через ${profile.warnOnMins} хв)"
                    val voiceKey = "on_${profile.warnOnMins}"

                    if (warnAtMs > now.timeInMillis + 4_000L && nextAlarmIdx < 32) {
                        scheduleExactWarningAlarm(
                            appCtx = appCtx,
                            slotRequestOffset = nextAlarmIdx++,
                            triggerAtMs = warnAtMs,
                            uniqueKey = warnKey,
                            eventKey = evKey,
                            title = title,
                            body = body,
                            kind = "on",
                            voiceKey = voiceKey,
                            subqueue = q,
                            useInterval = profile.useInterval,
                            intervalStart = profile.intervalStart,
                            intervalEnd = profile.intervalEnd
                        )
                        val alarmAtStr = alarmFmt.format(Date(warnAtMs))
                        val cand = NextAlarmSummary(warnAtMs, "$alarmAtStr • Увімкнення ($q)")
                        if (earliest == null || cand.triggerAtMs < earliest.triggerAtMs) {
                            earliest = cand
                        }
                    } else if (allowNotifications && activeNowByInterval) {
                        val minsLeft = ceil((targetCal.timeInMillis - now.timeInMillis) / 60_000.0).toInt()
                        if (minsLeft in 1..profile.warnOnMins) {
                            deliverOnce(
                                appCtx = appCtx,
                                prefs = prefs,
                                uniqueKey = warnKey,
                                eventKey = evKey,
                                title = title,
                                body = "Підчерга $q: орієнтовне увімкнення о $timeStr (через ~$minsLeft хв)",
                                kind = "on",
                                voiceKey = voiceKey,
                                subqueue = q
                            )
                        }
                    }
                }

                if (scheduledOff && scheduledOn) break
            }

            return Pair(nextAlarmIdx, earliest)
        }

        private data class TgForecast(
            val postId: String,
            val title: String,
            val text: String,
            val stamp: String,
            val detectedDateDdMm: String?,
            val isStrictlyForTomorrow: Boolean
        )

        private data class TgLiveUpdate(
            val postId: String,
            val snippet: String,
            val slotOverrides: Array<String?>
        )

        private data class TgScanResult(
            val tomorrowForecast: TgForecast?,
            val liveByQueue: Map<String, TgLiveUpdate>
        )

        private fun extractPostDateDdMm(text: String): String? {
            val ukMonthMatch = Regex(
                """\b([0-3]?\d)\s+(січ[а-яіїє']*|лют[а-яіїє']*|бер[а-яіїє']*|квіт[а-яіїє']*|трав[а-яіїє']*|черв[а-яіїє']*|лип[а-яіїє']*|серп[а-яіїє']*|вер[а-яіїє']*|жовт[а-яіїє']*|лист[а-яіїє']*|груд[а-яіїє']*)""",
                RegexOption.IGNORE_CASE
            ).find(text)
            if (ukMonthMatch != null) {
                val d = ukMonthMatch.groupValues[1].toIntOrNull() ?: return null
                val monthWord = ukMonthMatch.groupValues[2].lowercase(Locale.getDefault())
                val monthNum = UK_MONTHS.entries.firstOrNull { monthWord.startsWith(it.key) }?.value
                if (monthNum != null && d in 1..31) {
                    return String.format(Locale.US, "%02d.%02d", d, monthNum)
                }
            }

            val fullDateMatch = Regex("""\b([0-3]?\d)[./-]([01]?\d)[./-](20\d{2})\b""").find(text)
            if (fullDateMatch != null) {
                val d = fullDateMatch.groupValues[1].toIntOrNull() ?: return null
                val m = fullDateMatch.groupValues[2].toIntOrNull() ?: return null
                if (d in 1..31 && m in 1..12) {
                    return String.format(Locale.US, "%02d.%02d", d, m)
                }
            }

            return null
        }

        private fun parsePostTimestampToKyivDdMm(isoDateTime: String?, kyivZone: TimeZone): String? {
            if (isoDateTime.isNullOrBlank()) return null
            val ms = parseTimestampToMillis(isoDateTime) ?: return null
            val cal = Calendar.getInstance(kyivZone).apply { timeInMillis = ms }
            return String.format(
                Locale.US,
                "%02d.%02d",
                cal.get(Calendar.DAY_OF_MONTH),
                cal.get(Calendar.MONTH) + 1
            )
        }

        private fun fetchTelegramChannelPosts(
            prefs: SharedPreferences,
            kyivZone: TimeZone,
            todayKey: String,
            todayDdMm: String,
            expectedTomorrowDdMm: String,
            needTomorrowForecast: Boolean
        ): TgScanResult? {
            return try {
                val html = httpGet("$TG_CHANNEL_URL?_=${System.currentTimeMillis()}") ?: return null
                val postRegex = Regex("""data-post="mk_energy_ua/(\d+)"([\s\S]*?)(?=data-post="mk_energy_ua/|$)""")
                val matches = postRegex.findAll(html).toList()
                if (matches.isEmpty()) {
                    if (needTomorrowForecast) clearTomorrowTelegramForecast(prefs)
                    clearTgLiveOverrides(prefs)
                    return null
                }

                val todayCmp = ddMmToComparableInt(todayDdMm)
                val tomorrowCmp = ddMmToComparableInt(expectedTomorrowDdMm)

                var foundForecast: TgForecast? = null
                val liveByQueue = mutableMapOf<String, TgLiveUpdate>()
                val liveOverridesJson = JSONObject()

                for (m in matches) {
                    val postId = m.groupValues[1]
                    val block = m.groupValues[2]
                    val textMatch = Regex("""tgme_widget_message_text[^>]*>([\s\S]*?)</div>""").find(block) ?: continue
                    val dtMatch = Regex("""<time[^>]*datetime="([^"]+)"""").find(block)
                    val postPubDdMm = parsePostTimestampToKyivDdMm(dtMatch?.groupValues?.get(1), kyivZone)

                    val cleanText = textMatch.groupValues[1]
                        .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
                        .replace(Regex("""<[^>]+>"""), " ")
                        .replace("&nbsp;", " ")
                        .replace("&ndash;", "–")
                        .replace("&mdash;", "—")
                        .replace("&quot;", "\"")
                        .replace("&amp;", "&")
                        .replace(Regex("""[ \t]+"""), " ")
                        .trim()

                    if (cleanText.isEmpty()) continue
                    val lower = cleanText.lowercase(Locale.getDefault())
                    val subqueuesMentioned = Regex("""\b([1-6]\.[1-2])\b""").findAll(cleanText)
                        .map { it.groupValues[1] }
                        .distinct()
                        .toList()

                    if (subqueuesMentioned.isEmpty()) continue

                    val detectedDate = extractPostDateDdMm(cleanText)
                    val detectedCmp = ddMmToComparableInt(detectedDate)

                    val looksLikeFullSchedule = subqueuesMentioned.size >= 3 &&
                        (lower.contains("гпв") || lower.contains("погодинних") || lower.contains("прогноз") || lower.contains("підчерг"))

                    if (looksLikeFullSchedule) {
                        val isTodayOrPastDate = detectedCmp != null && todayCmp != null && detectedCmp <= todayCmp
                        val explicitlyTodayOnly = isTodayOrPastDate ||
                            ((lower.contains("на сьогодні") || lower.contains("діє сьогодні")) &&
                                !lower.contains("на завтра") &&
                                detectedDate != expectedTomorrowDdMm)

                        val isStrictlyForTomorrow = !explicitlyTodayOnly &&
                            (detectedDate == expectedTomorrowDdMm ||
                                (detectedCmp != null && tomorrowCmp != null && detectedCmp == tomorrowCmp) ||
                                (detectedDate == null && lower.contains("на завтра") && postPubDdMm == todayDdMm))

                        if (isStrictlyForTomorrow && needTomorrowForecast) {
                            val stamp = SimpleDateFormat("dd.MM HH:mm", Locale.US).apply {
                                timeZone = kyivZone
                            }.format(Date())
                            val titleDate = detectedDate ?: expectedTomorrowDdMm
                            val title = "Прогноз ГПВ на $titleDate (Telegram)"
                            foundForecast = TgForecast(
                                postId = postId,
                                title = title,
                                text = cleanText,
                                stamp = stamp,
                                detectedDateDdMm = titleDate,
                                isStrictlyForTomorrow = true
                            )
                        }
                        continue
                    }

                    val isPublishedToday = (postPubDdMm == todayDdMm) || (detectedDate == todayDdMm)
                    val isTomorrowOnly = (detectedDate == expectedTomorrowDdMm) || lower.contains("на завтра")
                    if (!isPublishedToday || isTomorrowOnly) continue

                    val isDisconnect = lower.contains("відключ") || lower.contains("вимкн") ||
                        lower.contains("знеструм") || lower.contains("вимушен")
                    val isReconnect = lower.contains("зажив") || lower.contains("віднов") ||
                        lower.contains("увімк") || lower.contains("ввімк") || lower.contains("скасов")

                    if (!isDisconnect && !isReconnect) continue

                    val slotOverrides = parseLiveOperationalSlots(cleanText, isDisconnect, isReconnect)
                    val hasAnySlot = slotOverrides.any { it != null }
                    if (!hasAnySlot) continue

                    for (sq in subqueuesMentioned) {
                        val existing = liveByQueue[sq]
                        val mergedSlots = existing?.slotOverrides?.copyOf() ?: Array<String?>(48) { null }
                        for (i in 0..47) {
                            if (slotOverrides[i] != null) mergedSlots[i] = slotOverrides[i]
                        }
                        liveByQueue[sq] = TgLiveUpdate(
                            postId = postId,
                            snippet = cleanText.take(240),
                            slotOverrides = mergedSlots
                        )

                        val arr = JSONArray()
                        for (i in 0..47) {
                            arr.put(mergedSlots[i] ?: JSONObject.NULL)
                        }
                        liveOverridesJson.put(
                            sq,
                            JSONObject().apply {
                                put("postId", postId)
                                put("snippet", cleanText.take(240))
                                put("slots", arr)
                            }
                        )
                    }
                }

                if (foundForecast != null) {
                    val slotsByQueue = JSONObject()
                    for (qNum in listOf("1.1", "1.2", "2.1", "2.2", "3.1", "3.2", "4.1", "4.2", "5.1", "5.2", "6.1", "6.2")) {
                        val parsedSlots = extractSlotsForQueueFromText(foundForecast.text, qNum)
                        if (parsedSlots != null) {
                            slotsByQueue.put(qNum, JSONArray(parsedSlots.toList()))
                        }
                    }

                    prefs.edit()
                        .putString(KEY_TG_PRELIMINARY_TEXT, foundForecast.text)
                        .putString(KEY_TG_PRELIMINARY_TITLE, foundForecast.title)
                        .putString(KEY_TG_PRELIMINARY_TIME, foundForecast.stamp)
                        .putString(KEY_TG_PRELIMINARY_DATE, foundForecast.detectedDateDdMm ?: expectedTomorrowDdMm)
                        .putBoolean(KEY_TG_PRELIMINARY_IS_TOMORROW, true)
                        .putString(KEY_TG_PRELIMINARY_SLOTS_MAP, slotsByQueue.toString())
                        .apply()
                } else if (needTomorrowForecast) {
                    clearTomorrowTelegramForecast(prefs)
                }

                if (liveOverridesJson.length() > 0) {
                    val wrapper = JSONObject().apply {
                        put("dayKey", todayKey)
                        put("byQueue", liveOverridesJson)
                    }
                    prefs.edit().putString(KEY_TG_LIVE_OVERRIDES, wrapper.toString()).apply()
                } else {
                    clearTgLiveOverrides(prefs)
                }

                TgScanResult(foundForecast, liveByQueue)
            } catch (_: Exception) {
                null
            }
        }

        private fun parseLiveOperationalSlots(
            cleanText: String,
            isDisconnect: Boolean,
            isReconnect: Boolean
        ): Array<String?> {
            val result = Array<String?>(48) { null }
            val state = if (isDisconnect && !isReconnect) "red" else if (isReconnect && !isDisconnect) "green" else return result

            val rangeRe = Regex("""(\d{1,2}):(\d{2})\s*[–—-]\s*(\d{1,2}):(\d{2})""")
            val rangeMatches = rangeRe.findAll(cleanText).toList()
            if (rangeMatches.isNotEmpty()) {
                for (m in rangeMatches) {
                    val sh = m.groupValues[1].toIntOrNull() ?: continue
                    val sm = m.groupValues[2].toIntOrNull() ?: 0
                    val eh = m.groupValues[3].toIntOrNull() ?: continue
                    val em = m.groupValues[4].toIntOrNull() ?: 0
                    val startSlot = ((sh * 60 + sm) / 30).coerceIn(0, 47)
                    var endSlot = ((eh * 60 + em) / 30).coerceIn(0, 48)
                    if (eh == 0 && em == 0 && sh > 0) endSlot = 48
                    for (i in startSlot until endSlot) {
                        if (i in 0..47) result[i] = state
                    }
                }
                return result
            }

            val fromRe = Regex("""(?:з|від|о|об)\s*(\d{1,2}):(\d{2})""", RegexOption.IGNORE_CASE)
            val fromMatch = fromRe.find(cleanText)
            if (fromMatch != null) {
                val sh = fromMatch.groupValues[1].toIntOrNull() ?: return result
                val sm = fromMatch.groupValues[2].toIntOrNull() ?: 0
                val startSlot = ((sh * 60 + sm) / 30).coerceIn(0, 47)
                val endSlot = (startSlot + 4).coerceAtMost(48)
                for (i in startSlot until endSlot) {
                    result[i] = state
                }
            }
            return result
        }

        private fun extractSlotsForQueueFromText(text: String, queue: String): Array<String>? {
            val escapedQ = Regex.escape(queue)
            val lineRegex = Regex("""(?:^|[\n\r])\s*(?:підчерга|черга)?\s*$escapedQ\s*[–—:-]\s*([^\n\r]+)""", RegexOption.IGNORE_CASE)
            val lineMatch = lineRegex.find(text) ?: return null
            val intervalsText = lineMatch.groupValues[1].trim()
            if (intervalsText.isEmpty()) return null
            return parseIntervalsToSlots(intervalsText)
        }

        private fun processTelegramForecastForProfile(
            appCtx: Context,
            prefs: SharedPreferences,
            profile: AddressProfile,
            tgForecast: TgForecast,
            expectedTomorrowDdMm: String
        ) {
            if (!tgForecast.isStrictlyForTomorrow) return

            val q = profile.queue
            val slots = extractSlotsForQueueFromText(tgForecast.text, q) ?: return
            prefs.edit().putString(KEY_TG_PRELIMINARY_SLOTS, JSONArray(slots.toList()).toString()).apply()

            val dateTag = tgForecast.detectedDateDdMm ?: expectedTomorrowDdMm
            val sig = "bg_tg_${tgForecast.postId}_$dateTag"
            deliverOnce(
                appCtx = appCtx,
                prefs = prefs,
                uniqueKey = sig,
                eventKey = "forecast_$dateTag",
                title = "ГПВ Мик Обл • Прогноз (Telegram)",
                body = "З'явився прогноз по графіку на завтра з офіційного телеграм каналу",
                kind = "forecast",
                voiceKey = "none",
                subqueue = q
            )
        }

        private fun parseIntervalsToSlots(intervalsText: String): Array<String> {
            val slots = Array(48) { "green" }
            val reInt = Regex("""(\d{1,2}):(\d{2})\s*[–—-]\s*(\d{1,2}):(\d{2})""")
            for (m in reInt.findAll(intervalsText)) {
                val sh = m.groupValues[1].toIntOrNull() ?: continue
                val sm = m.groupValues[2].toIntOrNull() ?: 0
                val eh = m.groupValues[3].toIntOrNull() ?: continue
                val em = m.groupValues[4].toIntOrNull() ?: 0

                val startSlot = ((sh * 60 + sm) / 30).coerceIn(0, 48)
                var endSlot = ((eh * 60 + em) / 30).coerceIn(0, 48)
                if (eh == 0 && em == 0 && sh > 0) endSlot = 48
                if (endSlot <= startSlot) continue

                for (i in startSlot until endSlot) {
                    if (i in 0..47) slots[i] = "planned"
                }
                if (startSlot in 0..47) slots[startSlot] = "yellow"
                val lastIdx = endSlot - 1
                if (lastIdx in 0..47) slots[lastIdx] = "yellow"
            }
            return slots
        }

        private fun parseTimestampToMillis(raw: String): Long? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            trimmed.toLongOrNull()?.let { num ->
                return if (num < 10_000_000_000L) num * 1000L else num
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    return java.time.Instant.parse(trimmed).toEpochMilli()
                } catch (_: Exception) {
                }
                try {
                    return java.time.OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
                } catch (_: Exception) {
                }
                try {
                    return java.time.LocalDateTime.parse(trimmed)
                        .atZone(TimeZone.getTimeZone("Europe/Kyiv").toZoneId())
                        .toInstant()
                        .toEpochMilli()
                } catch (_: Exception) {
                }
            }

            val patterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSSSSSX",
                "yyyy-MM-dd'T'HH:mm:ss.SSSX",
                "yyyy-MM-dd'T'HH:mm:ssX",
                "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd HH:mm:ss",
                "yyyy-MM-dd",
                "dd.MM.yyyy HH:mm"
            )
            for (pattern in patterns) {
                try {
                    val sdf = SimpleDateFormat(pattern, Locale.US)
                    if (pattern.contains("'Z'") || pattern.endsWith("X")) {
                        sdf.timeZone = TimeZone.getTimeZone("UTC")
                    } else {
                        sdf.timeZone = TimeZone.getTimeZone("Europe/Kyiv")
                    }
                    val parsed = sdf.parse(trimmed)
                    if (parsed != null) return parsed.time
                } catch (_: Exception) {
                }
            }
            return null
        }

        private fun formatWorkWindow(startAt: String, finishAt: String): String {
            val kyivZone = TimeZone.getTimeZone("Europe/Kyiv")
            val dateFmt = SimpleDateFormat("dd-MM-yyyy", Locale.US).apply { timeZone = kyivZone }
            val timeFmt = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = kyivZone }

            val startMs = parseTimestampToMillis(startAt)
            val finishMs = parseTimestampToMillis(finishAt)

            if (startMs != null && finishMs != null) {
                val startDateStr = dateFmt.format(Date(startMs))
                val finishDateStr = dateFmt.format(Date(finishMs))
                val startTimeStr = timeFmt.format(Date(startMs))
                val finishTimeStr = timeFmt.format(Date(finishMs))

                return if (startDateStr == finishDateStr) {
                    "$startDateStr з $startTimeStr - $finishTimeStr"
                } else {
                    "$startDateStr $startTimeStr - $finishDateStr $finishTimeStr"
                }
            }

            if (startMs != null) {
                val dStr = dateFmt.format(Date(startMs))
                val tStr = timeFmt.format(Date(startMs))
                return "$dStr з $tStr"
            }

            val cleanStart = startAt.trim()
            val cleanFinish = finishAt.trim()
            return when {
                cleanStart.isNotEmpty() && cleanFinish.isNotEmpty() -> "$cleanStart - $cleanFinish"
                cleanStart.isNotEmpty() -> cleanStart
                else -> cleanFinish
            }
        }

        private data class WorkRow(
            val id: String,
            val startAt: String,
            val finishAt: String,
            val reason: String,
            val isEmerg: Boolean
        )

        private fun processWorksForProfile(
            appCtx: Context,
            prefs: SharedPreferences,
            profile: AddressProfile
        ) {
            try {
                val nowMs = System.currentTimeMillis()
                val nowSec = nowMs / 1000L
                val payload = JSONObject().apply {
                    put("page", 1)
                    put("perPage", 30)
                    put("from", nowSec - 86_400L)
                    put("to", nowSec + 14L * 86_400L)
                    put("branch", profile.branchId.toIntOrNull() ?: 0)
                    put("house_id", profile.domId.toIntOrNull() ?: 0)
                }
                val rawResp = httpPostJson(OUTAGE_API, payload.toString()) ?: return
                val root = JSONObject(rawResp)
                val dataArr = root.optJSONArray("data") ?: return

                val emergList = mutableListOf<WorkRow>()
                val plannedList = mutableListOf<WorkRow>()

                for (i in 0 until dataArr.length()) {
                    val row = dataArr.optJSONObject(i) ?: continue
                    val rawType = row.optString("type", "").uppercase(Locale.US).trim()
                    val reason = row.optString("reason", "").trim()
                    val lower = "$rawType $reason".lowercase(Locale.getDefault())
                    if (rawType == "GAO" || rawType == "GPV" || rawType == "SGAO" ||
                        lower.contains("графік погодинних") || lower.contains("гпв")
                    ) {
                        continue
                    }

                    val startAt = row.optString("start_at", "")
                    val finishAt = row.optString("finish_at", "")
                    val finishMs = parseTimestampToMillis(finishAt)
                    if (finishMs != null && finishMs < nowMs) {
                        continue
                    }

                    val workId = row.optString("id", "")
                    val isEmerg = lower.contains("emerg") || lower.contains("авар") || lower.contains("пошкодж")
                    val item = WorkRow(workId, startAt, finishAt, reason, isEmerg)
                    if (isEmerg) emergList.add(item) else plannedList.add(item)
                }

                if (emergList.isNotEmpty()) {
                    val rawSig = emergList.joinToString("|") { "${it.id}_${it.startAt}_${it.finishAt}_${it.reason}" }
                    val sigHash = rawSig.hashCode()
                    val first = emergList[0]
                    val reasonText = first.reason.ifBlank { "Аварійна перерва в електропостачанні" }
                    val windowText = formatWorkWindow(first.startAt, first.finishAt)
                    val extra = if (emergList.size > 1) " (+ ще ${emergList.size - 1})" else ""
                    val body = (if (windowText.isNotBlank()) "$reasonText ($windowText)" else reasonText) + extra

                    deliverOnce(
                        appCtx = appCtx,
                        prefs = prefs,
                        uniqueKey = "bg_work_emerg_${profile.id}_${profile.domId}_$sigHash",
                        eventKey = "work_emerg_${profile.domId}_$sigHash",
                        title = "${profile.tabName}: Аварійні роботи",
                        body = body,
                        kind = "emergency_work",
                        voiceKey = "emergency_work",
                        subqueue = profile.queue
                    )
                }

                if (plannedList.isNotEmpty()) {
                    val rawSig = plannedList.joinToString("|") { "${it.id}_${it.startAt}_${it.finishAt}_${it.reason}" }
                    val sigHash = rawSig.hashCode()
                    val first = plannedList[0]
                    val reasonText = first.reason.ifBlank { "Планова перерва в електропостачанні" }
                    val windowText = formatWorkWindow(first.startAt, first.finishAt)
                    val extra = if (plannedList.size > 1) " (+ ще ${plannedList.size - 1})" else ""
                    val body = (if (windowText.isNotBlank()) "$reasonText ($windowText)" else reasonText) + extra

                    deliverOnce(
                        appCtx = appCtx,
                        prefs = prefs,
                        uniqueKey = "bg_work_planned_${profile.id}_${profile.domId}_$sigHash",
                        eventKey = "work_planned_${profile.domId}_$sigHash",
                        title = "${profile.tabName}: Планові роботи",
                        body = body,
                        kind = "planned_work",
                        voiceKey = "planned_work",
                        subqueue = profile.queue
                    )
                }
            } catch (_: Exception) {
            }
        }

        private fun deliverOnce(
            appCtx: Context,
            prefs: SharedPreferences,
            uniqueKey: String,
            eventKey: String,
            title: String,
            body: String,
            kind: String,
            voiceKey: String,
            subqueue: String
        ) {
            val sentPrefKey = "sent_$uniqueKey"
            if (prefs.contains(sentPrefKey)) return
            prefs.edit().putLong(sentPrefKey, System.currentTimeMillis()).apply()

            GpvFirebaseMessagingService.handleIncomingAlert(
                context = appCtx,
                title = title,
                body = body,
                kind = kind,
                voiceKey = voiceKey,
                subqueue = subqueue,
                eventKey = eventKey
            )
        }

        // Розпізнаємо статус POSSIBLE_OUTAGE та POSSIBLE_OFF окремим кольором possible_off (світло-оранжевий)
        private fun normalizeSlotState(raw: String): String {
            val v = raw.uppercase(Locale.US).replace("-", "_").trim()
            return when {
                v == "POSSIBLE_OFF" || v == "POSSIBLE_OUTAGE" || v.contains("POSSIBLE_OUT") || v.contains("OUTAGE_POSSIBLE") -> "possible_off"
                v == "RED" || v.contains("SURE_OFF") || v == "CURRENT" || v.contains("ACTUAL") || v.contains("EMERG") -> "red"
                v == "PLANNED" || v == "OFF" || v == "ITEM_OFF" || v.contains("OUTAGE") || v.contains("PLAN") -> "planned"
                v == "YELLOW" || v.contains("PROBABLY") || v.contains("POSSIBLE") -> "yellow"
                else -> "green"
            }
        }

        private fun formatDayKey(cal: Calendar): String {
            return String.format(
                Locale.US,
                "%04d-%02d-%02d",
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH)
            )
        }

        private fun isWithinTimeRange(startStr: String, endStr: String, now: Calendar): Boolean {
            val sp = startStr.split(":")
            val ep = endStr.split(":")
            val sh = sp.getOrNull(0)?.toIntOrNull() ?: return true
            val sm = sp.getOrNull(1)?.toIntOrNull() ?: 0
            val eh = ep.getOrNull(0)?.toIntOrNull() ?: return true
            val em = ep.getOrNull(1)?.toIntOrNull() ?: 0

            val cur = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
            val s = sh * 60 + sm
            val e = eh * 60 + em
            if (s == e) return true
            return if (s < e) cur in s..e else (cur >= s || cur <= e)
        }

        private fun httpGet(urlStr: String): String? {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 9_000
                    readTimeout = 9_000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Android) GPV-Monitor/1.0")
                    setRequestProperty("Accept", "application/json, text/html, */*")
                }
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            } finally {
                conn?.disconnect()
            }
        }

        private fun httpPostJson(urlStr: String, jsonBody: String): String? {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 9_000
                    readTimeout = 9_000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Android) GPV-Monitor/1.0")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            } finally {
                conn?.disconnect()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        val action = intent?.action ?: ACTION_MINUTE_CHECK
        val pendingResult = goAsync()
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mk_gpv:alarm_wake")?.apply {
            setReferenceCounted(false)
            acquire(28_000L)
        }

        executor.execute {
            try {
                if (action == ACTION_EXACT_WARNING) {
                    val uniqueKey = intent?.getStringExtra("uniqueKey") ?: ""
                    val eventKey = intent?.getStringExtra("eventKey") ?: ""
                    val title = intent?.getStringExtra("title") ?: ""
                    val body = intent?.getStringExtra("body") ?: ""
                    val kind = intent?.getStringExtra("kind") ?: "info"
                    val voiceKey = intent?.getStringExtra("voiceKey") ?: kind
                    val subqueue = intent?.getStringExtra("subqueue") ?: ""
                    val useInterval = intent?.getBooleanExtra("useInterval", false) ?: false
                    val intervalStart = intent?.getStringExtra("intervalStart") ?: "08:30"
                    val intervalEnd = intent?.getStringExtra("intervalEnd") ?: "17:30"

                    val kyivZone = TimeZone.getTimeZone("Europe/Kyiv")
                    val now = Calendar.getInstance(kyivZone)
                    val allowedByInterval = !useInterval || isWithinTimeRange(intervalStart, intervalEnd, now)

                    if (allowedByInterval && uniqueKey.isNotEmpty() && title.isNotEmpty()) {
                        val prefs = appCtx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
                        deliverOnce(
                            appCtx = appCtx,
                            prefs = prefs,
                            uniqueKey = uniqueKey,
                            eventKey = eventKey,
                            title = title,
                            body = body,
                            kind = kind,
                            voiceKey = voiceKey,
                            subqueue = subqueue
                        )
                    }
                    performFullCheck(appCtx)
                } else {
                    performFullCheck(appCtx)
                }
            } catch (_: Exception) {
            } finally {
                try {
                    if (action != ACTION_EXACT_WARNING) {
                        scheduleNext(appCtx, PERIODIC_INTERVAL_MS)
                    }
                } catch (_: Exception) {
                }
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {
                }
                try {
                    pendingResult.finish()
                } catch (_: Exception) {
                }
            }
        }
    }
}

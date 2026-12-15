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
        const val KEY_TG_PRELIMINARY_TEXT = "tg_preliminary_text"
        const val KEY_TG_PRELIMINARY_TITLE = "tg_preliminary_title"
        const val KEY_TG_PRELIMINARY_SLOTS = "tg_preliminary_slots"
        const val KEY_TG_PRELIMINARY_TIME = "tg_preliminary_time"
        const val KEY_TG_PRELIMINARY_DATE = "tg_preliminary_date"
        const val KEY_TG_PRELIMINARY_IS_TOMORROW = "tg_preliminary_is_tomorrow"
        const val KEY_LAST_SCHEDULE_CHANGE_AT = "last_schedule_change_at"
        private const val KEY_LAST_CLEANUP_AT = "last_sent_cleanup_at"

        private const val OFF_BASE = "https://off.energy.mk.ua"
        private const val OUTAGE_API = "https://www.energy.mk.ua/outage/api/v1/outage"
        private const val TG_CHANNEL_URL = "https://t.me/s/mykolaivoblenergo"
        private const val INTERVAL_MS = 30_000L
        private const val SENT_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L

        private val executor = Executors.newSingleThreadExecutor()

        fun scheduleNext(context: Context, delayMs: Long = INTERVAL_MS) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

            val checkIntent = Intent(appCtx, MinuteCheckReceiver::class.java).apply {
                action = ACTION_MINUTE_CHECK
            }
            val pi = PendingIntent.getBroadcast(
                appCtx,
                4410,
                checkIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val showIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val showPi = PendingIntent.getActivity(
                appCtx,
                4411,
                showIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            am.cancel(pi)
            val triggerAt = System.currentTimeMillis() + delayMs.coerceAtLeast(5_000L)

            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.canScheduleExactAlarms()
            } else {
                true
            }

            try {
                if (canExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    val info = AlarmManager.AlarmClockInfo(triggerAt, showPi)
                    am.setAlarmClock(info, pi)
                } else if (canExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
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
                4410,
                checkIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.cancel(pi)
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

        private fun clearTomorrowTelegramForecast(prefs: SharedPreferences, keepTextForToday: Boolean = false) {
            val editor = prefs.edit()
                .putBoolean(KEY_TG_PRELIMINARY_IS_TOMORROW, false)
                .remove(KEY_TG_PRELIMINARY_SLOTS)
            if (!keepTextForToday) {
                editor.remove(KEY_TG_PRELIMINARY_TEXT)
                    .remove(KEY_TG_PRELIMINARY_TITLE)
                    .remove(KEY_TG_PRELIMINARY_DATE)
            }
            editor.apply()
        }

        private fun ddMmToComparableInt(ddMm: String?): Int? {
            if (ddMm.isNullOrBlank()) return null
            val parts = ddMm.split(".")
            val d = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val m = parts.getOrNull(1)?.toIntOrNull() ?: return null
            return m * 100 + d
        }

        fun performFullCheck(context: Context) {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
            val nowMs = System.currentTimeMillis()
            cleanupOldSentKeysIfNeeded(prefs, nowMs)

            val rawCfg = prefs.getString("monitor_config", null) ?: return
            val cfg = try {
                JSONObject(rawCfg)
            } catch (_: Exception) {
                return
            }

            if (!cfg.optBoolean("autoRefresh", true)) return

            val kyivZone = TimeZone.getTimeZone("Europe/Kyiv")
            val now = Calendar.getInstance(kyivZone)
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

            val todayCmp = ddMmToComparableInt(todayDdMm)
            val tomorrowCmp = ddMmToComparableInt(expectedTomorrowDdMm)

            // Якщо дата збереженого прогнозу з ТГ вже настала або минула — він більше не "на завтра"
            val savedTgDate = prefs.getString(KEY_TG_PRELIMINARY_DATE, "") ?: ""
            val savedTgCmp = ddMmToComparableInt(savedTgDate)
            if (savedTgDate.isNotBlank() && savedTgDate != expectedTomorrowDdMm) {
                val isPastOrToday = savedTgCmp != null && todayCmp != null && savedTgCmp <= todayCmp
                clearTomorrowTelegramForecast(prefs, keepTextForToday = isPastOrToday)
            } else if (savedTgCmp != null && tomorrowCmp != null && savedTgCmp < tomorrowCmp) {
                clearTomorrowTelegramForecast(prefs, keepTextForToday = true)
            }

            val quietEnabled = cfg.optBoolean("quietEnabled", false)
            val quietStart = cfg.optString("quietStart", "22:00")
            val quietEnd = cfg.optString("quietEnd", "08:00")
            val voiceEnabled = cfg.optBoolean("voiceEnabled", true)
            val isQuietNow = quietEnabled && isWithinTimeRange(quietStart, quietEnd, now)

            val profiles = extractAddressProfiles(cfg)
            if (profiles.isEmpty()) return

            val scheduleSnapshot = fetchOfficialSchedule(kyivZone)
            val siteHasAnyScheduleData = scheduleSnapshot != null && (
                scheduleSnapshot.hasTomorrow ||
                    scheduleSnapshot.tomorrowByQueue.isNotEmpty() ||
                    scheduleSnapshot.todayByQueue.isNotEmpty()
                )

            // Офіційний графік з сайту завжди має пріоритет і перекриває прогноз з ТГ
            val tgForecast = if (!siteHasAnyScheduleData) {
                fetchTelegramForecast(prefs, kyivZone, todayDdMm, expectedTomorrowDdMm)
            } else {
                clearTomorrowTelegramForecast(prefs, keepTextForToday = false)
                null
            }

            for (profile in profiles) {
                if (!profile.tabEnabled) continue
                if (profile.useInterval && !isWithinTimeRange(profile.intervalStart, profile.intervalEnd, now)) {
                    continue
                }

                val q = normalizeQueueKey(profile.queue)
                val todaySlots = scheduleSnapshot?.todayByQueue?.get(q)
                val tomorrowSlots = scheduleSnapshot?.tomorrowByQueue?.get(q)

                val siteHasQueueSchedule = scheduleSnapshot != null && (
                    scheduleSnapshot.hasTomorrow ||
                        tomorrowSlots != null ||
                        todaySlots != null
                    )

                if (q.isNotBlank() && scheduleSnapshot != null) {
                    processQueueScheduleForProfile(
                        appCtx = appCtx,
                        prefs = prefs,
                        profile = profile.copy(queue = q),
                        scheduleSnapshot = scheduleSnapshot,
                        now = now,
                        kyivZone = kyivZone,
                        isQuietNow = isQuietNow,
                        voiceEnabled = voiceEnabled
                    )
                }

                if (
                    q.isNotBlank() &&
                    tgForecast != null &&
                    tgForecast.isStrictlyForTomorrow &&
                    !siteHasQueueSchedule &&
                    !siteHasAnyScheduleData
                ) {
                    processTelegramForecastForProfile(
                        appCtx = appCtx,
                        prefs = prefs,
                        profile = profile.copy(queue = q),
                        tgForecast = tgForecast,
                        isQuietNow = isQuietNow,
                        voiceEnabled = voiceEnabled
                    )
                }

                if (profile.domId.isNotBlank() && profile.notifyWorks) {
                    processWorksForProfile(
                        appCtx = appCtx,
                        prefs = prefs,
                        profile = profile.copy(queue = q),
                        isQuietNow = isQuietNow,
                        voiceEnabled = voiceEnabled
                    )
                }
            }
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
            val notifyWorks: Boolean
        )

        private fun extractAddressProfiles(cfg: JSONObject): List<AddressProfile> {
            val result = mutableListOf<AddressProfile>()
            val arr = cfg.optJSONArray("addresses")
            if (arr != null && arr.length() > 0) {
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
                            notifyWorks = obj.optBoolean("notifyWorks", true)
                        )
                    )
                }
            }

            if (result.isEmpty()) {
                val fallbackQ = normalizeQueueKey(cfg.optString("queue", ""))
                val fallbackDom = cfg.optString("domId", "").trim()
                if (fallbackQ.isNotEmpty() || fallbackDom.isNotEmpty()) {
                    result.add(
                        AddressProfile(
                            id = "default",
                            tabName = cfg.optString("addrLabel", "Дім").ifBlank { "Дім" },
                            queue = fallbackQ,
                            branchId = cfg.optString("branchId", "").trim(),
                            domId = fallbackDom,
                            tabEnabled = true,
                            useInterval = false,
                            intervalStart = "08:30",
                            intervalEnd = "17:30",
                            warnOffEnabled = cfg.optBoolean("warnOffEnabled", true),
                            warnOffMins = cfg.optInt("warnOffMins", 15).coerceAtLeast(1),
                            warnOnEnabled = cfg.optBoolean("warnOnEnabled", true),
                            warnOnMins = cfg.optInt("warnOnMins", 15).coerceAtLeast(1),
                            notifyWorks = true
                        )
                    )
                }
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
                val rank = mapOf("green" to 0, "yellow" to 1, "planned" to 2, "red" to 3)

                val aArr = JSONArray(aRaw)
                for (i in 0 until aArr.length()) {
                    val block = aArr.optJSONObject(i) ?: continue
                    val series = block.optJSONArray("series") ?: continue
                    val fromStr = block.optString("from", "")
                    val dayKey = if (fromStr.length >= 10) fromStr.substring(0, 10) else todayKey

                    for (j in 0 until series.length()) {
                        val entry = series.optJSONObject(j) ?: continue
                        val qName = idToName[entry.optInt("outage_queue_id", -1)] ?: continue
                        val rawSeriesId = entry.optInt("time_series_id", -1)
                        val slotIdx = slotBySeriesId[rawSeriesId] ?: (rawSeriesId - 1)
                        if (slotIdx !in 0..47) continue

                        val mapped = normalizeSlotState(entry.optString("type", ""))
                        if (dayKey == todayKey || dayKey.isBlank()) {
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

                ScheduleSnapshot(todayKey, tomorrowKey, todayMap, tomorrowMap, hasTomorrow)
            } catch (_: Exception) {
                null
            }
        }

        private fun processQueueScheduleForProfile(
            appCtx: Context,
            prefs: SharedPreferences,
            profile: AddressProfile,
            scheduleSnapshot: ScheduleSnapshot,
            now: Calendar,
            kyivZone: TimeZone,
            isQuietNow: Boolean,
            voiceEnabled: Boolean
        ) {
            val q = profile.queue
            val todaySlots = scheduleSnapshot.todayByQueue[q] ?: Array(48) { "green" }
            val tomorrowSlots = scheduleSnapshot.tomorrowByQueue[q]
            val stateKey = "bg_slots_${profile.id}_${scheduleSnapshot.todayKey}_$q"
            val prevJoined = prefs.getString(stateKey, null)
            val nextJoined = todaySlots.joinToString(",")
            val nowIdx = (now.get(Calendar.HOUR_OF_DAY) * 2 + if (now.get(Calendar.MINUTE) >= 30) 1 else 0).coerceIn(0, 47)

            if (prevJoined != null && prevJoined != nextJoined) {
                val detectedAtStr = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).apply {
                    timeZone = kyivZone
                }.format(Date(now.timeInMillis))
                prefs.edit().putString(KEY_LAST_SCHEDULE_CHANGE_AT, detectedAtStr).apply()

                val sig = "bg_change_${profile.id}_${scheduleSnapshot.todayKey}_${q}_${todaySlots.joinToString("")}"
                deliverOnce(
                    appCtx = appCtx,
                    prefs = prefs,
                    uniqueKey = sig,
                    title = "${profile.tabName}: Оновлено графік",
                    body = "Підчерга $q: оновлено графік відключень (зафіксовано $detectedAtStr)",
                    kind = "changed",
                    voiceKey = if (voiceEnabled) "changed" else "",
                    subqueue = q,
                    isQuietNow = isQuietNow
                )
            }
            prefs.edit().putString(stateKey, nextJoined).apply()

            if (scheduleSnapshot.hasTomorrow && tomorrowSlots != null) {
                val tmSig = "bg_tomorrow_${profile.id}_${scheduleSnapshot.tomorrowKey}_${q}_${tomorrowSlots.joinToString("")}"
                deliverOnce(
                    appCtx = appCtx,
                    prefs = prefs,
                    uniqueKey = tmSig,
                    title = "${profile.tabName}: Графік на завтра ($q)",
                    body = "Оприлюднено офіційний графік відключень на завтра для підчерги $q",
                    kind = "tomorrow",
                    voiceKey = if (voiceEnabled) "tomorrow" else "",
                    subqueue = q,
                    isQuietNow = isQuietNow
                )
            }

            val combinedSlots = Array(96) { idx ->
                if (idx < 48) todaySlots[idx] else (tomorrowSlots?.get(idx - 48) ?: "green")
            }

            val curState = combinedSlots[nowIdx]
            val curIsOff = curState == "red" || curState == "planned"
            var nextIdx = -1
            for (i in (nowIdx + 1) until 96) {
                if (combinedSlots[i] != curState) {
                    nextIdx = i
                    break
                }
            }
            if (nextIdx == -1) return

            val nextState = combinedSlots[nextIdx]
            val nextIsOff = nextState == "red" || nextState == "planned"
            val nextIsOn = !nextIsOff && curIsOff

            val dayOffset = nextIdx / 48
            val slotInDay = nextIdx % 48
            val nextHour = ((slotInDay * 30) / 60) % 24
            val nextMin = (slotInDay * 30) % 60
            val targetCal = (now.clone() as Calendar).apply {
                add(Calendar.DAY_OF_YEAR, dayOffset)
                set(Calendar.HOUR_OF_DAY, nextHour)
                set(Calendar.MINUTE, nextMin)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }

            val diffMs = targetCal.timeInMillis - now.timeInMillis
            val minsLeft = ceil(diffMs / 60_000.0).toInt()
            val timeStr = String.format(Locale.US, "%02d:%02d", nextHour, nextMin)
            val targetDayKey = formatDayKey(targetCal)

            if (nextIsOff && profile.warnOffEnabled && minsLeft in 0..profile.warnOffMins) {
                val safeMins = minsLeft.coerceAtLeast(1)
                val warnKey = "bg_warn_off_${profile.id}_${targetDayKey}_${q}_$nextIdx"
                deliverOnce(
                    appCtx = appCtx,
                    prefs = prefs,
                    uniqueKey = warnKey,
                    title = "${profile.tabName}: Попередження про вимкнення",
                    body = "Підчерга $q: орієнтовне вимкнення о $timeStr (через ~$safeMins хв)",
                    kind = "off",
                    voiceKey = if (voiceEnabled) "off_${profile.warnOffMins}" else "",
                    subqueue = q,
                    isQuietNow = isQuietNow
                )
            }

            if (nextIsOn && profile.warnOnEnabled && minsLeft in 0..profile.warnOnMins) {
                val safeMins = minsLeft.coerceAtLeast(1)
                val warnKey = "bg_warn_on_${profile.id}_${targetDayKey}_${q}_$nextIdx"
                deliverOnce(
                    appCtx = appCtx,
                    prefs = prefs,
                    uniqueKey = warnKey,
                    title = "${profile.tabName}: Попередження про увімкнення",
                    body = "Підчерга $q: орієнтовне увімкнення о $timeStr (через ~$safeMins хв)",
                    kind = "on",
                    voiceKey = if (voiceEnabled) "on_${profile.warnOnMins}" else "",
                    subqueue = q,
                    isQuietNow = isQuietNow
                )
            }
        }

        private data class TgForecast(
            val postId: String,
            val title: String,
            val text: String,
            val stamp: String,
            val detectedDateDdMm: String?,
            val isStrictlyForTomorrow: Boolean
        )

        private fun extractPostDateDdMm(text: String): String? {
            val fullDateMatch = Regex("""\b([0-3]?\d)[./-]([01]?\d)[./-](20\d{2})\b""").find(text)
            if (fullDateMatch != null) {
                val d = fullDateMatch.groupValues[1].toIntOrNull() ?: return null
                val m = fullDateMatch.groupValues[2].toIntOrNull() ?: return null
                if (d in 1..31 && m in 1..12) {
                    return String.format(Locale.US, "%02d.%02d", d, m)
                }
            }

            val shortDateMatch = Regex("""\b([0-3]?\d)[./]([01]?\d)\b""").find(text)
            if (shortDateMatch != null) {
                val d = shortDateMatch.groupValues[1].toIntOrNull() ?: return null
                val m = shortDateMatch.groupValues[2].toIntOrNull() ?: return null
                if (d in 1..31 && m in 1..12) {
                    return String.format(Locale.US, "%02d.%02d", d, m)
                }
            }
            return null
        }

        private fun fetchTelegramForecast(
            prefs: SharedPreferences,
            kyivZone: TimeZone,
            todayDdMm: String,
            expectedTomorrowDdMm: String
        ): TgForecast? {
            return try {
                val html = httpGet("$TG_CHANNEL_URL?_=${System.currentTimeMillis()}") ?: return null
                val postRegex = Regex("""data-post="mykolaivoblenergo/(\d+)"[\s\S]*?tgme_widget_message_text[^>]*>([\s\S]*?)</div>""")
                val matches = postRegex.findAll(html).toList()
                if (matches.isEmpty()) {
                    clearTomorrowTelegramForecast(prefs, keepTextForToday = false)
                    return null
                }

                val todayCmp = ddMmToComparableInt(todayDdMm)
                val tomorrowCmp = ddMmToComparableInt(expectedTomorrowDdMm)

                for (m in matches.asReversed()) {
                    val postId = m.groupValues[1]
                    val cleanText = m.groupValues[2]
                        .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
                        .replace(Regex("""<[^>]+>"""), " ")
                        .replace("&nbsp;", " ")
                        .replace("&ndash;", "–")
                        .replace("&mdash;", "—")
                        .replace(Regex("""[ \t]+"""), " ")
                        .trim()

                    val lower = cleanText.lowercase(Locale.getDefault())
                    val looksLikeSchedule = (lower.contains("гпв") || lower.contains("погодинних") || lower.contains("підчерг")) &&
                        Regex("""\b[1-6]\.[1-2]\b""").containsMatchIn(cleanText)

                    if (looksLikeSchedule) {
                        val stamp = SimpleDateFormat("dd.MM HH:mm", Locale.US).apply {
                            timeZone = kyivZone
                        }.format(Date())
                        val detectedDate = extractPostDateDdMm(cleanText)
                        val detectedCmp = ddMmToComparableInt(detectedDate)

                        val isTodayOrPastDate = detectedCmp != null && todayCmp != null && detectedCmp <= todayCmp
                        val explicitlyTodayOnly = isTodayOrPastDate ||
                            ((lower.contains("на сьогодні") || lower.contains("діє сьогодні")) &&
                                !lower.contains("на завтра") &&
                                (detectedDate == null || detectedDate != expectedTomorrowDdMm))

                        val isStrictlyForTomorrow = !explicitlyTodayOnly &&
                            (detectedDate == expectedTomorrowDdMm ||
                                (detectedCmp != null && tomorrowCmp != null && detectedCmp >= tomorrowCmp) ||
                                (detectedDate == null && lower.contains("на завтра")))

                        val title = if (isStrictlyForTomorrow && detectedDate != null) {
                            "Прогноз ГПВ на $detectedDate (Telegram)"
                        } else if (detectedDate != null) {
                            "Графік ГПВ на $detectedDate (Telegram)"
                        } else {
                            "Попередній графік ГПВ (Telegram)"
                        }

                        val editor = prefs.edit()
                            .putString(KEY_TG_PRELIMINARY_TEXT, cleanText)
                            .putString(KEY_TG_PRELIMINARY_TITLE, title)
                            .putString(KEY_TG_PRELIMINARY_TIME, stamp)
                            .putString(KEY_TG_PRELIMINARY_DATE, detectedDate ?: "")
                            .putBoolean(KEY_TG_PRELIMINARY_IS_TOMORROW, isStrictlyForTomorrow)

                        if (!isStrictlyForTomorrow) {
                            editor.remove(KEY_TG_PRELIMINARY_SLOTS)
                        }
                        editor.apply()

                        return TgForecast(
                            postId = postId,
                            title = title,
                            text = cleanText,
                            stamp = stamp,
                            detectedDateDdMm = detectedDate,
                            isStrictlyForTomorrow = isStrictlyForTomorrow
                        )
                    }
                }
                clearTomorrowTelegramForecast(prefs, keepTextForToday = false)
                null
            } catch (_: Exception) {
                null
            }
        }

        private fun processTelegramForecastForProfile(
            appCtx: Context,
            prefs: SharedPreferences,
            profile: AddressProfile,
            tgForecast: TgForecast,
            isQuietNow: Boolean,
            voiceEnabled: Boolean
        ) {
            if (!tgForecast.isStrictlyForTomorrow) {
                prefs.edit().remove(KEY_TG_PRELIMINARY_SLOTS).putBoolean(KEY_TG_PRELIMINARY_IS_TOMORROW, false).apply()
                return
            }

            val q = profile.queue
            val escapedQ = Regex.escape(q)
            val lineRegex = Regex("""(?:^|[\n\r,;•|])\s*(?:підчерга|черга)?\s*$escapedQ\s*[–—:-]\s*([^\n\r]+)""", RegexOption.IGNORE_CASE)
            val lineMatch = lineRegex.find(tgForecast.text) ?: return
            val intervalsText = lineMatch.groupValues[1].trim()
            if (intervalsText.isEmpty()) return

            val slots = parseIntervalsToSlots(intervalsText)
            prefs.edit().putString(KEY_TG_PRELIMINARY_SLOTS, JSONArray(slots.toList()).toString()).apply()

            val dateTag = tgForecast.detectedDateDdMm ?: "tomorrow"
            val sig = "bg_tg_${profile.id}_${tgForecast.postId}_${dateTag}_${q}_$intervalsText"
            val dateSuffix = tgForecast.detectedDateDdMm?.let { " на $it" } ?: ""
            deliverOnce(
                appCtx = appCtx,
                prefs = prefs,
                uniqueKey = sig,
                title = "${profile.tabName}: Прогноз ГПВ$dateSuffix з Telegram ($q)",
                body = "Підчерга $q: $intervalsText",
                kind = "tomorrow",
                voiceKey = if (voiceEnabled) "tomorrow" else "",
                subqueue = q,
                isQuietNow = isQuietNow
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

        private fun processWorksForProfile(
            appCtx: Context,
            prefs: SharedPreferences,
            profile: AddressProfile,
            isQuietNow: Boolean,
            voiceEnabled: Boolean
        ) {
            try {
                val nowSec = System.currentTimeMillis() / 1000L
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

                    val workId = row.optString("id", "")
                    val startAt = row.optString("start_at", "")
                    val finishAt = row.optString("finish_at", "")
                    val isEmerg = lower.contains("emerg") || lower.contains("авар") || lower.contains("пошкодж")
                    val workSig = "bg_work_${profile.id}_${profile.domId}_${workId}_${startAt}_${finishAt}_$reason"

                    val title = if (isEmerg) {
                        "${profile.tabName}: Аварійні роботи"
                    } else {
                        "${profile.tabName}: Планові роботи"
                    }
                    val reasonText = reason.ifBlank { "Перерва в електропостачанні" }
                    val windowText = formatWorkWindow(startAt, finishAt)
                    val body = if (windowText.isNotBlank()) {
                        "$reasonText ($windowText)"
                    } else {
                        reasonText
                    }
                    val voiceKey = if (voiceEnabled) {
                        if (isEmerg) "emergency_work" else "planned_work"
                    } else {
                        ""
                    }

                    deliverOnce(
                        appCtx = appCtx,
                        prefs = prefs,
                        uniqueKey = workSig,
                        title = title,
                        body = body,
                        kind = if (isEmerg) "emergency_work" else "planned_work",
                        voiceKey = voiceKey,
                        subqueue = profile.queue,
                        isQuietNow = isQuietNow
                    )
                }
            } catch (_: Exception) {
            }
        }

        private fun deliverOnce(
            appCtx: Context,
            prefs: SharedPreferences,
            uniqueKey: String,
            title: String,
            body: String,
            kind: String,
            voiceKey: String,
            subqueue: String,
            isQuietNow: Boolean
        ) {
            if (isQuietNow) return
            val sentPrefKey = "sent_$uniqueKey"
            if (prefs.contains(sentPrefKey)) return
            prefs.edit().putLong(sentPrefKey, System.currentTimeMillis()).apply()

            GpvFirebaseMessagingService.handleIncomingAlert(
                context = appCtx,
                title = title,
                body = body,
                kind = kind,
                voiceKey = voiceKey,
                subqueue = subqueue
            )
        }

        private fun normalizeSlotState(raw: String): String {
            val v = raw.uppercase(Locale.US).replace("-", "_").trim()
            return when {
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
                    connectTimeout = 7_000
                    readTimeout = 7_000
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
                    connectTimeout = 7_000
                    readTimeout = 7_000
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
        val pendingResult = goAsync()
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mk_gpv:alarm_wake")?.apply {
            setReferenceCounted(false)
            acquire(25_000L)
        }

        executor.execute {
            try {
                performFullCheck(appCtx)
            } catch (_: Exception) {
            } finally {
                try {
                    scheduleNext(appCtx, INTERVAL_MS)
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

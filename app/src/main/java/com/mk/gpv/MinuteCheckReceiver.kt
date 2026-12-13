package com.mk.gpv

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

data class ParsedTelegramForecast(
    val title: String,
    val rawText: String,
    val slotsByQueue: Map<String, List<String>>
)

class MinuteCheckReceiver : BroadcastReceiver() {

    companion object {
        private const val PREFS_NAME = "gpv_prefs"
        private const val KEY_CONFIG = "monitor_config"
        private const val KEY_LAST_TODAY_SLOTS = "bg_last_today_slots"
        private const val KEY_LAST_SCHED_DAY = "bg_last_sched_day"
        private const val KEY_LAST_TOMORROW_SIG = "bg_last_tomorrow_sig"
        private const val KEY_LAST_WORKS_SIG = "bg_last_works_sig"
        private const val KEY_LAST_TG_SIG = "bg_last_tg_sig"
        const val KEY_TG_PRELIMINARY_TEXT = "bg_tg_preliminary_text"
        const val KEY_TG_PRELIMINARY_TITLE = "bg_tg_preliminary_title"
        const val KEY_TG_PRELIMINARY_SLOTS = "bg_tg_preliminary_slots"
        const val KEY_TG_PRELIMINARY_TIME = "bg_tg_preliminary_time"

        private const val TG_CHANNEL_WEB_URL = "https://t.me/s/mykolaivoblenergo"
        private const val REQ_MINUTE_CHECK = 9001

        private val bgExecutor = Executors.newSingleThreadExecutor()

        fun scheduleNext(context: Context, delayMs: Long = 60_000L) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

            val intent = Intent(appCtx, MinuteCheckReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                appCtx,
                REQ_MINUTE_CHECK,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            am.cancel(pending)
            val triggerAt = System.currentTimeMillis() + delayMs.coerceAtLeast(5_000L)

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                }
            } catch (_: Exception) {
                am.set(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
        }

        fun performFullCheck(context: Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val rawConfig = prefs.getString(KEY_CONFIG, null) ?: return
            val cfg = try {
                JSONObject(rawConfig)
            } catch (_: Exception) {
                return
            }

            if (!cfg.optBoolean("autoRefresh", true)) return
            if (isQuietNow(cfg)) return

            val activeAddress = resolveActiveAddressConfig(cfg)
            val queue = activeAddress.optString("gpv", cfg.optString("queue", "4.1")).trim().ifEmpty { "4.1" }
            val voiceEnabled = cfg.optBoolean("voiceEnabled", true)

            val hasOfficialTomorrow = checkScheduleChangesOnSite(context, prefs, queue, voiceEnabled)

            if (!hasOfficialTomorrow) {
                checkTelegramPreliminarySchedule(context, prefs, queue, voiceEnabled)
            } else {
                prefs.edit()
                    .remove(KEY_TG_PRELIMINARY_TEXT)
                    .remove(KEY_TG_PRELIMINARY_TITLE)
                    .remove(KEY_TG_PRELIMINARY_SLOTS)
                    .remove(KEY_TG_PRELIMINARY_TIME)
                    .apply()
            }

            val domId = activeAddress.optString("domId", "").trim()
            val branchId = activeAddress.optString("branchId", "0").toIntOrNull() ?: 0
            val notifyWorks = activeAddress.optBoolean("notifyWorks", true)
            if (domId.isNotEmpty() && notifyWorks) {
                checkWorksChangesOnSite(context, prefs, domId, branchId, voiceEnabled)
            }
        }

        private fun resolveActiveAddressConfig(cfg: JSONObject): JSONObject {
            val addresses = cfg.optJSONArray("addresses")
            if (addresses != null && addresses.length() > 0) {
                for (i in 0 until addresses.length()) {
                    val item = addresses.optJSONObject(i) ?: continue
                    if (item.optBoolean("tabEnabled", true)) {
                        return item
                    }
                }
            }
            return cfg
        }

        private fun isQuietNow(cfg: JSONObject): Boolean {
            if (!cfg.optBoolean("quietEnabled", false)) return false
            val startStr = cfg.optString("quietStart", "22:00")
            val endStr = cfg.optString("quietEnd", "08:00")
            return isWithinMinutesRange(startStr, endStr, Calendar.getInstance())
        }

        private fun isWithinMinutesRange(startStr: String, endStr: String, cal: Calendar): Boolean {
            val sParts = startStr.split(":")
            val eParts = endStr.split(":")
            val sh = sParts.getOrNull(0)?.toIntOrNull() ?: return false
            val sm = sParts.getOrNull(1)?.toIntOrNull() ?: 0
            val eh = eParts.getOrNull(0)?.toIntOrNull() ?: return false
            val em = eParts.getOrNull(1)?.toIntOrNull() ?: 0

            val cur = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            val start = sh * 60 + sm
            val end = eh * 60 + em
            if (start == end) return true
            return if (start < end) cur in start..end else (cur >= start || cur <= end)
        }

        private fun checkScheduleChangesOnSite(
            context: Context,
            prefs: android.content.SharedPreferences,
            queue: String,
            voiceEnabled: Boolean
        ): Boolean {
            val queuesRaw = httpGet("https://off.energy.mk.ua/api/outage-queue/by-type/3") ?: return false
            val seriesRaw = httpGet("https://off.energy.mk.ua/api/schedule/time-series") ?: return false
            val activeRaw = httpGet("https://off.energy.mk.ua/api/v2/schedule/active") ?: return false

            val idToName = mutableMapOf<Int, String>()
            val qArr = JSONArray(queuesRaw)
            for (i in 0 until qArr.length()) {
                val obj = qArr.optJSONObject(i) ?: continue
                val id = obj.optInt("id", -1)
                val name = obj.optString("name", "").trim()
                if (id >= 0 && name.isNotEmpty()) idToName[id] = name
            }

            val slotBySeriesId = mutableMapOf<Int, Int>()
            val sArr = JSONArray(seriesRaw)
            for (i in 0 until sArr.length()) {
                val obj = sArr.optJSONObject(i) ?: continue
                val id = obj.optInt("id", -1)
                if (id < 0) continue
                val start = obj.optString("start", "")
                val parts = start.split(":")
                val hh = parts.getOrNull(0)?.toIntOrNull()
                val mm = parts.getOrNull(1)?.toIntOrNull() ?: 0
                if (hh != null) {
                    slotBySeriesId[id] = (hh * 2 + if (mm >= 30) 1 else 0).coerceIn(0, 47)
                } else {
                    slotBySeriesId[id] = (id - 1).coerceIn(0, 47)
                }
            }

            val cal = Calendar.getInstance()
            val todayKey = formatDayKey(cal)
            val tomorrowCal = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }
            val tomorrowKey = formatDayKey(tomorrowCal)

            val todaySlots = MutableList(48) { "green" }
            val tomorrowSlots = MutableList(48) { "green" }
            var hasTomorrow = false
            val rank = mapOf("green" to 0, "yellow" to 1, "planned" to 2, "red" to 3)

            val aArr = JSONArray(activeRaw)
            for (i in 0 until aArr.length()) {
                val item = aArr.optJSONObject(i) ?: continue
                val series = item.optJSONArray("series") ?: continue
                val dayKey = parseDayKeyFromIso(item.optString("from", ""))

                for (j in 0 until series.length()) {
                    val entry = series.optJSONObject(j) ?: continue
                    val qName = idToName[entry.optInt("outage_queue_id", -1)] ?: continue
                    if (qName != queue) continue

                    val sId = entry.optInt("time_series_id", -1)
                    val slotIdx = slotBySeriesId[sId] ?: if (sId in 1..48) sId - 1 else -1
                    if (slotIdx !in 0..47) continue

                    val mapped = normalizeSlotState(entry.optString("type", ""))
                    if (dayKey == todayKey || dayKey.isEmpty()) {
                        if ((rank[mapped] ?: 0) > (rank[todaySlots[slotIdx]] ?: 0)) {
                            todaySlots[slotIdx] = mapped
                        }
                    } else if (dayKey == tomorrowKey) {
                        hasTomorrow = true
                        if ((rank[mapped] ?: 0) > (rank[tomorrowSlots[slotIdx]] ?: 0)) {
                            tomorrowSlots[slotIdx] = mapped
                        }
                    }
                }
            }

            // Порівнюємо лише актуальні та майбутні слоти починаючи з поточного (nowSlotIdx..47)
            val nowSlotIdx = (cal.get(Calendar.HOUR_OF_DAY) * 2 + if (cal.get(Calendar.MINUTE) >= 30) 1 else 0)
                .coerceIn(0, 47)

            val prevDayKey = prefs.getString(KEY_LAST_SCHED_DAY, "") ?: ""
            val prevSlotsJson = prefs.getString(KEY_LAST_TODAY_SLOTS, null)

            if (prevSlotsJson != null && prevDayKey == todayKey) {
                val prevArr = JSONArray(prevSlotsJson)
                if (prevArr.length() == 48) {
                    val changedLabels = mutableListOf<String>()
                    for (idx in nowSlotIdx until 48) {
                        val oldSt = normalizeSlotState(prevArr.optString(idx, "green"))
                        val newSt = todaySlots[idx]
                        if (oldSt != newSt) {
                            changedLabels.add("${formatSlotInterval(idx)} (${humanSlotState(newSt)})")
                        }
                    }
                    if (changedLabels.isNotEmpty()) {
                        val summary = changedLabels.take(5).joinToString(", ")
                        MainActivity.emitNotificationNow(
                            context = context,
                            title = "Зміна графіка • Підчерга $queue",
                            body = "На сайті оновлено майбутні інтервали: $summary",
                            kind = "info",
                            speechText = if (voiceEnabled) "changed" else "",
                            isForegroundVoice = false
                        )
                    }
                }
            }

            prefs.edit()
                .putString(KEY_LAST_SCHED_DAY, todayKey)
                .putString(KEY_LAST_TODAY_SLOTS, JSONArray(todaySlots).toString())
                .apply()

            if (hasTomorrow) {
                val tmSig = "$tomorrowKey|$queue|${tomorrowSlots.joinToString("")}"
                val lastTmSig = prefs.getString(KEY_LAST_TOMORROW_SIG, "") ?: ""
                if (tmSig != lastTmSig) {
                    prefs.edit().putString(KEY_LAST_TOMORROW_SIG, tmSig).apply()
                    if (lastTmSig.isNotEmpty()) {
                        MainActivity.emitNotificationNow(
                            context = context,
                            title = "Графік на завтра • Підчерга $queue",
                            body = "На офіційному сайті з'явився або оновився графік на завтра",
                            kind = "info",
                            speechText = if (voiceEnabled) "tomorrow" else "",
                            isForegroundVoice = false
                        )
                    }
                }
            }

            return hasTomorrow
        }

        private fun checkTelegramPreliminarySchedule(
            context: Context,
            prefs: android.content.SharedPreferences,
            queue: String,
            voiceEnabled: Boolean
        ) {
            val html = httpGet(TG_CHANNEL_WEB_URL) ?: return
            val parsed = parseTelegramForecastFromHtml(html) ?: return
            val qSlots = parsed.slotsByQueue[queue] ?: List(48) { "green" }
            val sig = "$queue|${parsed.title}|${qSlots.joinToString("")}"
            val lastSig = prefs.getString(KEY_LAST_TG_SIG, "") ?: ""

            val stamp = SimpleDateFormat("HH:mm, dd.MM", Locale.getDefault()).format(Date())
            prefs.edit()
                .putString(KEY_TG_PRELIMINARY_TEXT, parsed.rawText)
                .putString(KEY_TG_PRELIMINARY_TITLE, parsed.title)
                .putString(KEY_TG_PRELIMINARY_SLOTS, JSONArray(qSlots).toString())
                .putString(KEY_TG_PRELIMINARY_TIME, stamp)
                .apply()

            if (sig != lastSig) {
                prefs.edit().putString(KEY_LAST_TG_SIG, sig).apply()
                val queueLine = parsed.rawText.lines().firstOrNull { line ->
                    Regex("""(?:^|\s)${Regex.escape(queue)}\s*[–—:-]""").containsMatchIn(line)
                }?.trim() ?: parsed.title
                MainActivity.emitNotificationNow(
                    context = context,
                    title = "Попередній прогноз (Telegram) • $queue",
                    body = queueLine,
                    kind = "info",
                    speechText = if (voiceEnabled) "tomorrow" else "",
                    isForegroundVoice = false
                )
            }
        }

        fun parseTelegramForecastFromHtml(html: String): ParsedTelegramForecast? {
            val blockRegex = Regex("""<div class="tgme_widget_message_text[^"]*"[^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
            val blocks = blockRegex.findAll(html).map { m ->
                m.groupValues[1]
                    .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
                    .replace(Regex("""<[^>]+>"""), "")
                    .replace("&nbsp;", " ")
                    .replace("&ndash;", "–")
                    .replace("&mdash;", "—")
                    .replace("&amp;", "&")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .trim()
            }.toList()

            for (post in blocks.asReversed()) {
                val parsed = parseTelegramForecastText(post)
                if (parsed != null) return parsed
            }
            return null
        }

        fun parseTelegramForecastText(postText: String): ParsedTelegramForecast? {
            val cleanText = postText.trim()
            if (cleanText.isEmpty()) return null

            val lower = cleanText.lowercase(Locale.ROOT)
            val hasForecastWord = lower.contains("прогноз") || lower.contains("графік") || lower.contains("гпв")
            val hasQueueIntervals = Regex("""[1-6]\.[1-2]\s*[–—:-]\s*\d{1,2}:\d{2}""").containsMatchIn(cleanText)
            if (!hasForecastWord || !hasQueueIntervals) return null

            val titleLine = cleanText.lines()
                .map { it.trim() }
                .firstOrNull { line ->
                    val l = line.lowercase(Locale.ROOT)
                    l.contains("прогноз") || l.contains("графік") || l.contains("на завтра") ||
                        l.contains("понеділок") || l.contains("вівторок") || l.contains("середа") ||
                        l.contains("четвер") || l.contains("п'ятниц") || l.contains("п’ятниц") ||
                        l.contains("субот") || l.contains("неділ")
                } ?: "Попередній прогноз ГПВ (Telegram)"

            val queues = listOf(
                "1.1", "1.2",
                "2.1", "2.2",
                "3.1", "3.2",
                "4.1", "4.2",
                "5.1", "5.2",
                "6.1", "6.2"
            )
            val resultMap = mutableMapOf<String, List<String>>()
            var matchedAny = false
            val intervalRegex = Regex("""(\d{1,2}):(\d{2})\s*[–—-]\s*(\d{1,2}):(\d{2})""")

            for (q in queues) {
                val slots = MutableList(48) { "green" }
                val qPattern = Regex(
                    """(?:^|[\n\r,;•|])\s*(?:підчерга|черга)?\s*${Regex.escape(q)}\s*[–—:-]\s*([^\n\r]+)""",
                    RegexOption.IGNORE_CASE
                )
                val match = qPattern.find(cleanText)
                if (match != null) {
                    matchedAny = true
                    val intervalsPart = match.groupValues[1]
                    for (m in intervalRegex.findAll(intervalsPart)) {
                        val sh = m.groupValues[1].toIntOrNull() ?: continue
                        val sm = m.groupValues[2].toIntOrNull() ?: continue
                        val eh = m.groupValues[3].toIntOrNull() ?: continue
                        val em = m.groupValues[4].toIntOrNull() ?: continue

                        val startSlot = ((sh * 60 + sm) / 30).coerceIn(0, 48)
                        var endSlot = ((eh * 60 + em) / 30).coerceIn(0, 48)
                        if (eh == 0 && em == 0 && sh > 0) {
                            endSlot = 48
                        }
                        if (endSlot <= startSlot) continue

                        for (idx in startSlot until endSlot) {
                            if (idx in 0 until 48) {
                                slots[idx] = "planned"
                            }
                        }
                        // «Жовті» 30-хвилинні слоти враховані всередині інтервалу на початку та в кінці
                        if (startSlot in 0 until 48) {
                            slots[startSlot] = "yellow"
                        }
                        val lastIdx = endSlot - 1
                        if (lastIdx in 0 until 48) {
                            slots[lastIdx] = "yellow"
                        }
                    }
                }
                resultMap[q] = slots
            }

            if (!matchedAny) return null
            return ParsedTelegramForecast(
                title = titleLine,
                rawText = cleanText,
                slotsByQueue = resultMap
            )
        }

        private fun checkWorksChangesOnSite(
            context: Context,
            prefs: android.content.SharedPreferences,
            domId: String,
            branchId: Int,
            voiceEnabled: Boolean
        ) {
            val nowSec = System.currentTimeMillis() / 1000L
            val body = JSONObject().apply {
                put("page", 1)
                put("perPage", 50)
                put("from", nowSec - 86_400L)
                put("to", nowSec + 14L * 86_400L)
                put("branch", branchId)
                put("house_id", domId.toIntOrNull() ?: domId)
            }.toString()

            val respRaw = httpPostJson("https://www.energy.mk.ua/outage/api/v1/outage", body) ?: return
            val root = JSONObject(respRaw)
            val arr = root.optJSONArray("data") ?: return

            val parts = mutableListOf<String>()
            var hasEmergency = false
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                val rawType = row.optString("type", "").uppercase(Locale.ROOT).trim()
                if (rawType == "GAO" || rawType == "GPV" || rawType == "SGAO") continue
                val reason = row.optString("reason", "").trim()
                val startAt = row.optString("start_at", "").trim()
                val finishAt = row.optString("finish_at", "").trim()
                if ("$rawType $reason".lowercase(Locale.ROOT).contains("авар") || rawType.contains("EMERG")) {
                    hasEmergency = true
                }
                parts.add("$rawType|$startAt|$finishAt|$reason")
            }

            val sig = "$domId|${parts.joinToString("||")}"
            val lastSig = prefs.getString(KEY_LAST_WORKS_SIG, "") ?: ""
            if (sig != lastSig) {
                prefs.edit().putString(KEY_LAST_WORKS_SIG, sig).apply()
                if (lastSig.isNotEmpty() && parts.isNotEmpty()) {
                    val first = parts.first().split("|")
                    val reasonText = first.getOrNull(3)?.ifEmpty { "Перерва в електропостачанні" } ?: "Перерва в електропостачанні"
                    MainActivity.emitNotificationNow(
                        context = context,
                        title = if (hasEmergency) "Аварійні роботи за адресою" else "Планові роботи за адресою",
                        body = reasonText,
                        kind = "off",
                        speechText = if (voiceEnabled) {
                            if (hasEmergency) "emergency_work" else "planned_work"
                        } else "",
                        isForegroundVoice = false
                    )
                }
            }
        }

        private fun normalizeSlotState(raw: String): String {
            val v = raw.uppercase(Locale.ROOT).replace("-", "_").trim()
            return when {
                v == "RED" || v.contains("SURE_OFF") || v == "CURRENT" || v.contains("ACTUAL") || v.contains("EMERG") -> "red"
                v == "PLANNED" || v == "OFF" || v == "ITEM_OFF" || v.contains("OUTAGE") || v.contains("PLAN") -> "planned"
                v == "YELLOW" || v.contains("PROBABLY") || v.contains("POSSIBLE") -> "yellow"
                else -> "green"
            }
        }

        private fun humanSlotState(st: String): String = when (st) {
            "red" -> "Актуальне відключення"
            "planned" -> "Заплановане відключення"
            "yellow" -> "Можливе відключення"
            else -> "Є світло"
        }

        private fun formatSlotInterval(idx: Int): String {
            val startMin = idx * 30
            val endMin = startMin + 30
            val sH = (startMin / 60) % 24
            val sM = startMin % 60
            val eH = (endMin / 60) % 24
            val eM = endMin % 60
            return String.format(Locale.US, "%02d:%02d–%02d:%02d", sH, sM, eH, eM)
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

        private fun parseDayKeyFromIso(iso: String): String {
            if (iso.isBlank()) return ""
            return try {
                val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
                sdf.timeZone = TimeZone.getTimeZone("UTC")
                val parsed: Date? = sdf.parse(iso.take(19))
                if (parsed != null) {
                    val outFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
                    outFmt.format(parsed)
                } else {
                    iso.take(10)
                }
            } catch (_: Exception) {
                iso.take(10)
            }
        }

        private fun httpGet(urlStr: String): String? {
            var conn: HttpURLConnection? = null
            return try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Android)")
                }
                if (conn.responseCode !in 200..299) return null
                BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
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
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(jsonBody)
                    writer.flush()
                }
                if (conn.responseCode !in 200..299) return null
                BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            } catch (_: Exception) {
                null
            } finally {
                conn?.disconnect()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == MainActivity.ACTION_DELAYED_TEST) {
            val title = intent.getStringExtra(MainActivity.EXTRA_TEST_TITLE) ?: "Тест сповіщення"
            val body = intent.getStringExtra(MainActivity.EXTRA_TEST_BODY) ?: ""
            val kind = intent.getStringExtra(MainActivity.EXTRA_TEST_KIND) ?: "info"
            val voiceKey = intent.getStringExtra(MainActivity.EXTRA_TEST_VOICE) ?: ""
            MainActivity.emitNotificationNow(context, title, body, kind, voiceKey, isForegroundVoice = false)
            return
        }

        val appCtx = context.applicationContext
        MonitorForegroundService.start(appCtx)

        val pendingResult = goAsync()
        bgExecutor.execute {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mk_gpv:bg_check")
            try {
                wakeLock?.acquire(25_000L)
                performFullCheck(appCtx)
            } catch (_: Exception) {
            } finally {
                scheduleNext(appCtx, 60_000L)
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {
                }
                pendingResult.finish()
            }
        }
    }
}

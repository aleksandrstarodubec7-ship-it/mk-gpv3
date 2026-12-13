package com.mk.gpv

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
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
        const val OFF_BASE = "https://off.energy.mk.ua"
        const val OUTAGE_API_URL = "https://www.energy.mk.ua/outage/api/v1/outage"
        const val CHECK_INTERVAL_MS = 60_000L
        private val executor = Executors.newSingleThreadExecutor()

        fun scheduleNext(context: Context, delayMs: Long = CHECK_INTERVAL_MS) {
            try {
                val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val intent = Intent(context, MinuteCheckReceiver::class.java)
                val pi = PendingIntent.getBroadcast(
                    context,
                    9001,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val triggerAt = SystemClock.elapsedRealtime() + delayMs
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        scheduleNext(appCtx, CHECK_INTERVAL_MS)

        val pendingResult = goAsync()
        executor.execute {
            try {
                runChecks(appCtx)
            } catch (_: Exception) {
            } finally {
                pendingResult.finish()
            }
        }
    }

    private data class AddressRule(
        val id: String,
        val tabName: String,
        val branchId: Int,
        val domId: Int,
        val gpv: String,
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

    private fun parseAddresses(cfg: JSONObject): List<AddressRule> {
        val result = ArrayList<AddressRule>()
        val arr = cfg.optJSONArray("addresses")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val domId = obj.optString("domId", "").toIntOrNull() ?: 0
                val branchId = obj.optString("branchId", "").toIntOrNull() ?: 0
                val gpv = obj.optString("gpv", "").trim()
                val tabName = obj.optString("tabName", "").trim()
                    .ifEmpty { obj.optString("label", "").trim() }
                    .ifEmpty { "Адреса ${i + 1}" }
                val id = obj.optString("id", "").ifEmpty { "${domId}_${gpv}_$i" }
                result.add(
                    AddressRule(
                        id = id,
                        tabName = tabName,
                        branchId = branchId,
                        domId = domId,
                        gpv = gpv,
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
        return result
    }

    private fun isAddressActiveNow(rule: AddressRule, kind: String): Boolean {
        if (!rule.tabEnabled) return false
        if (rule.useInterval && !isWithinTimeRange(rule.intervalStart, rule.intervalEnd)) {
            return false
        }
        return when (kind) {
            "off" -> rule.warnOffEnabled
            "on" -> rule.warnOnEnabled
            "works" -> rule.notifyWorks
            else -> true
        }
    }

    private fun runChecks(ctx: Context) {
        val prefs = ctx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
        val cfgRaw = prefs.getString("monitor_config", null) ?: return
        val cfg = JSONObject(cfgRaw)
        if (!cfg.optBoolean("autoRefresh", true)) return

        val fallbackQueue = cfg.optString("queue", "4.1").ifBlank { "4.1" }
        val quietNow = isQuietTime(cfg)
        val voiceEnabled = cfg.optBoolean("voiceEnabled", true)
        val addresses = parseAddresses(cfg)

        val activeQueues = LinkedHashMap<String, String>()
        if (addresses.isNotEmpty()) {
            for (addr in addresses) {
                if (addr.gpv.isNotEmpty() && isAddressActiveNow(addr, "all")) {
                    activeQueues.putIfAbsent(addr.gpv, addr.tabName)
                }
            }
        } else {
            activeQueues[fallbackQueue] = ""
        }

        if (activeQueues.isEmpty()) return

        val queuesText = fetchText("$OFF_BASE/api/outage-queue/by-type/3?_=${System.currentTimeMillis()}")
        val seriesText = fetchText("$OFF_BASE/api/schedule/time-series?_=${System.currentTimeMillis()}")
        val activeText = fetchText("$OFF_BASE/api/v2/schedule/active?_=${System.currentTimeMillis()}")

        if (queuesText != null && seriesText != null && activeText != null) {
            val queuesArr = JSONArray(queuesText)
            val seriesArr = JSONArray(seriesText)
            val activeArr = JSONArray(activeText)

            val queueIdByName = HashMap<String, Int>()
            for (i in 0 until queuesArr.length()) {
                val qObj = queuesArr.optJSONObject(i) ?: continue
                val name = qObj.optString("name", "").trim()
                val qid = qObj.optInt("id", -1)
                if (name.isNotEmpty() && qid > 0) {
                    queueIdByName[name] = qid
                }
            }

            val slotIndexBySeriesId = HashMap<Int, Int>()
            for (i in 0 until seriesArr.length()) {
                val sObj = seriesArr.optJSONObject(i) ?: continue
                val sid = sObj.optInt("id", -1)
                val parts = sObj.optString("start", "").split(":")
                if (sid > 0 && parts.size >= 2) {
                    val h = parts[0].toIntOrNull() ?: 0
                    val m = parts[1].toIntOrNull() ?: 0
                    slotIndexBySeriesId[sid] = (h * 2 + (if (m >= 30) 1 else 0)).coerceIn(0, 47)
                }
            }

            val dfDay = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val todayKey = dfDay.format(Date())
            val calTomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
            val tomorrowKey = dfDay.format(calTomorrow.time)
            val rank = mapOf("green" to 0, "yellow" to 1, "planned" to 2, "red" to 3)

            for ((queue, label) in activeQueues) {
                val targetQueueId = queueIdByName[queue] ?: continue
                val todaySlots = MutableList(48) { "green" }
                val tomorrowSlots = MutableList(48) { "green" }
                var hasTomorrowData = false

                for (i in 0 until activeArr.length()) {
                    val item = activeArr.optJSONObject(i) ?: continue
                    val dayKey = resolveLocalDayKey(item.optString("from", ""))
                    val seriesList = item.optJSONArray("series") ?: continue

                    for (j in 0 until seriesList.length()) {
                        val entry = seriesList.optJSONObject(j) ?: continue
                        if (entry.optInt("outage_queue_id", -1) != targetQueueId) continue
                        val idx = slotIndexBySeriesId[entry.optInt("time_series_id", -1)] ?: continue
                        val mapped = mapApiTypeToSlot(entry.optString("type", ""))

                        if (dayKey == todayKey || dayKey.isEmpty()) {
                            if ((rank[mapped] ?: 0) > (rank[todaySlots[idx]] ?: 0)) {
                                todaySlots[idx] = mapped
                            }
                        } else if (dayKey == tomorrowKey) {
                            hasTomorrowData = true
                            if ((rank[mapped] ?: 0) > (rank[tomorrowSlots[idx]] ?: 0)) {
                                tomorrowSlots[idx] = mapped
                            }
                        }
                    }
                }

                val labelSuffix = if (label.isNotEmpty()) " ($label)" else ""
                val sigToday = JSONArray(todaySlots).toString()
                val prevSigKey = "last_today_sig_$queue"
                val prevSig = prefs.getString(prevSigKey, null)
                if (prevSig != null && prevSig != sigToday && !quietNow) {
                    val speech = if (voiceEnabled) "Увага! Змінився графік відключень для підчерги $queue" else ""
                    sendPush(
                        ctx,
                        "Зміна по вашій підгрупі",
                        "Оновлено графік відключень для підчерги $queue$labelSuffix",
                        2000 + (queue.hashCode() and 0xFF),
                        "all",
                        speech
                    )
                }
                prefs.edit().putString(prevSigKey, sigToday).apply()

                if (hasTomorrowData) {
                    val tmSig = "${tomorrowKey}_${JSONArray(tomorrowSlots)}"
                    val prevTmKey = "last_tomorrow_sig_$queue"
                    val prevTm = prefs.getString(prevTmKey, null)
                    if (prevTm != tmSig) {
                        prefs.edit().putString(prevTmKey, tmSig).apply()
                        if (!quietNow) {
                            val speech = if (voiceEnabled) "Оприлюднено графік на завтра для підчерги $queue" else ""
                            sendPush(
                                ctx,
                                "Додано графік на завтра",
                                "Оприлюднено графік відключень на завтра для підчерги $queue$labelSuffix",
                                2300 + (queue.hashCode() and 0xFF),
                                "all",
                                speech
                            )
                        }
                    }
                }

                if (!quietNow) {
                    checkUpcomingWarningsForQueue(ctx, cfg, prefs, queue, labelSuffix, todaySlots, todayKey, addresses, voiceEnabled)
                }
            }
        }

        if (addresses.isNotEmpty()) {
            val checkedDoms = HashSet<Int>()
            for (addr in addresses) {
                if (addr.domId <= 0 || checkedDoms.contains(addr.domId)) continue
                if (!isAddressActiveNow(addr, "works")) continue
                checkedDoms.add(addr.domId)
                checkWorksForHouse(ctx, prefs, addr.domId, addr.branchId, addr.tabName, quietNow, voiceEnabled)
            }
        } else {
            val domId = cfg.optString("domId", "").toIntOrNull() ?: 0
            if (domId > 0) {
                val branchId = cfg.optString("branchId", "").toIntOrNull() ?: 0
                val label = cfg.optString("addrLabel", "")
                checkWorksForHouse(ctx, prefs, domId, branchId, label, quietNow, voiceEnabled)
            }
        }
    }

    private fun checkUpcomingWarningsForQueue(
        ctx: Context,
        cfg: JSONObject,
        prefs: SharedPreferences,
        queue: String,
        labelSuffix: String,
        todaySlots: List<String>,
        todayKey: String,
        addresses: List<AddressRule>,
        voiceEnabled: Boolean
    ) {
        val matchingAddrs = addresses.filter { it.gpv == queue }

        val warnOffEnabled: Boolean
        val warnOffMins: Int
        val warnOnEnabled: Boolean
        val warnOnMins: Int

        if (matchingAddrs.isNotEmpty()) {
            val offRules = matchingAddrs.filter { isAddressActiveNow(it, "off") }
            val onRules = matchingAddrs.filter { isAddressActiveNow(it, "on") }
            warnOffEnabled = offRules.isNotEmpty()
            warnOffMins = offRules.maxOfOrNull { it.warnOffMins } ?: 15
            warnOnEnabled = onRules.isNotEmpty()
            warnOnMins = onRules.maxOfOrNull { it.warnOnMins } ?: 15
        } else {
            warnOffEnabled = cfg.optBoolean("warnOffEnabled", true)
            warnOffMins = cfg.optInt("warnOffMins", 15).coerceAtLeast(1)
            warnOnEnabled = cfg.optBoolean("warnOnEnabled", true)
            warnOnMins = cfg.optInt("warnOnMins", 15).coerceAtLeast(1)
        }

        val nowCal = Calendar.getInstance()
        val nowIdx = (nowCal.get(Calendar.HOUR_OF_DAY) * 2 + (if (nowCal.get(Calendar.MINUTE) >= 30) 1 else 0)).coerceIn(0, 47)
        val curState = todaySlots[nowIdx]
        val curIsOff = curState == "red" || curState == "planned"

        var nextIdx = -1
        for (i in (nowIdx + 1) until 48) {
            if (todaySlots[i] != curState) {
                nextIdx = i
                break
            }
        }
        if (nextIdx == -1) return

        val nextState = todaySlots[nextIdx]
        val nextIsOff = nextState == "red" || nextState == "planned"
        val nextIsOn = !nextIsOff && curIsOff

        val nextHour = (nextIdx * 30) / 60
        val nextMin = (nextIdx * 30) % 60
        val targetCal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, nextHour)
            set(Calendar.MINUTE, nextMin)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val diffMs = targetCal.timeInMillis - nowCal.timeInMillis
        if (diffMs <= 0L) return
        val minsLeft = ceil(diffMs / 60_000.0).toInt()
        val timeStr = String.format(Locale.US, "%02d:%02d", nextHour % 24, nextMin)

        if (nextIsOff && warnOffEnabled && minsLeft <= warnOffMins) {
            val sentKey = "sent_warn_off_${todayKey}_${queue}_$nextIdx"
            if (!prefs.getBoolean(sentKey, false)) {
                prefs.edit().putBoolean(sentKey, true).apply()
                val speech = if (voiceEnabled) "Увага! За $minsLeft хвилин вимкнуть світло" else ""
                sendPush(
                    ctx,
                    "Попередження про вимкнення",
                    "Підчерга $queue$labelSuffix: орієнтовне вимкнення о $timeStr (через ~$minsLeft хв)",
                    3000 + ((queue.hashCode() + nextIdx) and 0xFF),
                    "off",
                    speech
                )
            }
        }

        if (nextIsOn && warnOnEnabled && minsLeft <= warnOnMins) {
            val sentKey = "sent_warn_on_${todayKey}_${queue}_$nextIdx"
            if (!prefs.getBoolean(sentKey, false)) {
                prefs.edit().putBoolean(sentKey, true).apply()
                val speech = if (voiceEnabled) "За $minsLeft хвилин увімкнуть світло" else ""
                sendPush(
                    ctx,
                    "Попередження про увімкнення",
                    "Підчерга $queue$labelSuffix: орієнтовне увімкнення о $timeStr (через ~$minsLeft хв)",
                    3300 + ((queue.hashCode() + nextIdx) and 0xFF),
                    "on",
                    speech
                )
            }
        }
    }

    private fun checkWorksForHouse(
        ctx: Context,
        prefs: SharedPreferences,
        domId: Int,
        branchId: Int,
        addrLabel: String,
        quietNow: Boolean,
        voiceEnabled: Boolean
    ) {
        val calStart = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
        }
        val calEnd = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, 14)
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
        }

        val reqJson = JSONObject().apply {
            put("page", 1)
            put("perPage", 50)
            put("from", calStart.timeInMillis / 1000L)
            put("to", calEnd.timeInMillis / 1000L)
            put("branch", branchId)
            put("house_id", domId)
        }

        val respText = postJson(OUTAGE_API_URL, reqJson.toString()) ?: return
        val dataArr = JSONObject(respText).optJSONArray("data") ?: return

        val emergSigs = ArrayList<String>()
        val plannedSigs = ArrayList<String>()
        var firstEmergMsg = ""
        var firstPlannedMsg = ""
        val prefix = if (addrLabel.isNotBlank()) "[$addrLabel] " else ""

        for (i in 0 until dataArr.length()) {
            val row = dataArr.optJSONObject(i) ?: continue
            val rawType = row.optString("type", "").uppercase().trim()
            if (rawType == "GAO" || rawType == "GPV" || rawType == "SGAO") continue

            val id = row.optString("id", "")
            val reason = row.optString("reason", "").trim()
            val startAt = formatLocalUaTime(row.optString("start_at", ""))
            val finishAt = formatLocalUaTime(row.optString("finish_at", ""))
            val sig = "$id|$startAt|$finishAt|$reason"

            val isEmergency = rawType.contains("EMERG") || rawType.contains("AVAR") ||
                reason.lowercase().contains("авар") || reason.lowercase().contains("пошкодж")

            if (isEmergency) {
                emergSigs.add(sig)
                if (firstEmergMsg.isEmpty()) {
                    firstEmergMsg = "$prefix${reason.ifEmpty { "Аварійне відключення" }} ($startAt – $finishAt)"
                }
            } else {
                plannedSigs.add(sig)
                if (firstPlannedMsg.isEmpty()) {
                    firstPlannedMsg = "$prefix${reason.ifEmpty { "Планове відключення" }} ($startAt – $finishAt)"
                }
            }
        }

        val curEmergSig = emergSigs.joinToString("||")
        val prevEmergKey = "last_work_emerg_$domId"
        val prevEmergSig = prefs.getString(prevEmergKey, "") ?: ""
        if (curEmergSig.isNotEmpty() && curEmergSig != prevEmergSig && !quietNow) {
            val speech = if (voiceEnabled) "Увага! Зафіксовано аварійні роботи за вашою адресою" else ""
            sendPush(ctx, "Зміна по АВАРІЙНИМ роботам", firstEmergMsg, 2600 + (domId and 0xFF), "off", speech)
        }
        prefs.edit().putString(prevEmergKey, curEmergSig).apply()

        val curPlannedSig = plannedSigs.joinToString("||")
        val prevPlannedKey = "last_work_planned_$domId"
        val prevPlannedSig = prefs.getString(prevPlannedKey, "") ?: ""
        if (curPlannedSig.isNotEmpty() && curPlannedSig != prevPlannedSig && !quietNow) {
            val speech = if (voiceEnabled) "Оновлено інформацію про заплановані роботи за адресою" else ""
            sendPush(ctx, "Зміна по ЗАПЛАНОВАНИМ роботам", firstPlannedMsg, 2900 + (domId and 0xFF), "off", speech)
        }
        prefs.edit().putString(prevPlannedKey, curPlannedSig).apply()
    }

    private fun isWithinTimeRange(startStr: String, endStr: String): Boolean {
        val sParts = startStr.split(":")
        val eParts = endStr.split(":")
        if (sParts.size < 2 || eParts.size < 2) return true
        val startMins = (sParts[0].toIntOrNull() ?: 0) * 60 + (sParts[1].toIntOrNull() ?: 0)
        val endMins = (eParts[0].toIntOrNull() ?: 23) * 60 + (eParts[1].toIntOrNull() ?: 59)

        val cal = Calendar.getInstance()
        val curMins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return when {
            startMins == endMins -> true
            startMins < endMins -> curMins in startMins..endMins
            else -> curMins >= startMins || curMins <= endMins
        }
    }

    private fun isQuietTime(cfg: JSONObject): Boolean {
        if (!cfg.optBoolean("quietEnabled", false)) return false
        val startStr = cfg.optString("quietStart", "22:00")
        val endStr = cfg.optString("quietEnd", "08:00")
        val sParts = startStr.split(":")
        val eParts = endStr.split(":")
        if (sParts.size < 2 || eParts.size < 2) return false
        val startMins = (sParts[0].toIntOrNull() ?: 22) * 60 + (sParts[1].toIntOrNull() ?: 0)
        val endMins = (eParts[0].toIntOrNull() ?: 8) * 60 + (eParts[1].toIntOrNull() ?: 0)

        val cal = Calendar.getInstance()
        val curMins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return when {
            startMins == endMins -> true
            startMins < endMins -> curMins in startMins until endMins
            else -> curMins >= startMins || curMins < endMins
        }
    }

    private fun fetchText(urlStr: String): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 12000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13)")
            setRequestProperty("Cache-Control", "no-cache")
        }
        return try {
            if (conn.responseCode == 200) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } finally {
            conn.disconnect()
        }
    }

    private fun postJson(urlStr: String, jsonBody: String): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 12000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13)")
        }
        return try {
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode == 200) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } finally {
            conn.disconnect()
        }
    }

    private fun mapApiTypeToSlot(rawType: String?): String {
        val t = (rawType ?: "").uppercase().replace("-", "_").trim()
        return when {
            t.contains("SURE_OFF") || t == "RED" || t.contains("ACTUAL") || t.contains("EMERG") -> "red"
            t.contains("PROBABLY") || t.contains("POSSIBLE") || t == "YELLOW" -> "yellow"
            t.contains("ENABLE") || t == "GREEN" -> "green"
            t == "OFF" || t == "ITEM_OFF" || t.contains("OUTAGE") || t.contains("DISABLE") || t.contains("PLAN") -> "planned"
            else -> "green"
        }
    }

    private fun resolveLocalDayKey(isoUtcStr: String): String {
        if (isoUtcStr.isBlank()) return ""
        val clean = isoUtcStr.replace(Regex("\\.\\d+Z$"), "Z")
        return try {
            val utcFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val parsedDate = utcFmt.parse(clean) ?: return isoUtcStr.take(10)
            val localFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            localFmt.format(parsedDate)
        } catch (_: Exception) {
            isoUtcStr.take(10)
        }
    }

    private fun formatLocalUaTime(isoUtcStr: String): String {
        if (isoUtcStr.isBlank()) return "—"
        val clean = isoUtcStr.replace(Regex("\\.\\d+Z$"), "Z")
        return try {
            val utcFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val parsedDate = utcFmt.parse(clean) ?: return isoUtcStr
            val localFmt = SimpleDateFormat("dd.MM.yyyy, HH:mm", Locale.US)
            localFmt.format(parsedDate)
        } catch (_: Exception) {
            isoUtcStr
        }
    }

    private fun sendPush(
        ctx: Context,
        title: String,
        body: String,
        notifId: Int,
        kind: String = "all",
        speechText: String = ""
    ) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                MainActivity.CHANNEL_ALERTS,
                "Сповіщення ГПВ Миколаїв Обл-Енерго",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Зміни графіка, голосові попередження, аварійні та заплановані відключення"
                enableVibration(true)
            }
            nm.createNotificationChannel(channel)
        }

        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            ctx,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(ctx, MainActivity.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        nm.notify(notifId, notification)
        MainActivity.playEventSoundAndVoice(ctx, kind, speechText)
    }
}

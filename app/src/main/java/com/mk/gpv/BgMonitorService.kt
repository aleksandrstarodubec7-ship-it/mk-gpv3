package com.mk.gpv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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

class BgMonitorService : Service() {

    companion object {
        const val CHANNEL_SERVICE = "gpv_bg_service_channel"
        const val SERVICE_NOTIF_ID = 1001
        const val OFF_BASE = "https://off.energy.mk.ua"
        const val OUTAGE_API_URL = "https://www.energy.mk.ua/outage/api/v1/outage"
        private const val INTERVAL_MS = 60_000L
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var isRunning = false

    private val loopRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            executor.execute {
                try {
                    runChecks(applicationContext)
                } catch (_: Exception) {
                }
            }
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createServiceChannel()
        startForeground(SERVICE_NOTIF_ID, buildServiceNotification())
        isRunning = true
        handler.removeCallbacks(loopRunnable)
        handler.postDelayed(loopRunnable, 5_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isRunning) {
            isRunning = true
            handler.removeCallbacks(loopRunnable)
            handler.postDelayed(loopRunnable, 3_000L)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacks(loopRunnable)
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildServiceNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            1002,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("ГПВ Миколаїв 2")
            .setContentText("Фонова перевірка графіка активна")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
    }

    private fun createServiceChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_SERVICE,
                "Фоновий моніторинг ГПВ",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Тиха фонова перевірка змін графіка"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun runChecks(ctx: Context) {
        val prefs = ctx.getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
        val cfgRaw = prefs.getString("monitor_config", null) ?: return
        val cfg = JSONObject(cfgRaw)
        if (!cfg.optBoolean("autoRefresh", true)) return

        val queue = cfg.optString("queue", "4.1").ifBlank { "4.1" }
        val quietNow = isQuietTime(cfg)

        val queuesText = fetchText("$OFF_BASE/api/outage-queue/by-type/3?_=${System.currentTimeMillis()}")
        val seriesText = fetchText("$OFF_BASE/api/schedule/time-series?_=${System.currentTimeMillis()}")
        val activeText = fetchText("$OFF_BASE/api/v2/schedule/active?_=${System.currentTimeMillis()}")

        if (queuesText != null && seriesText != null && activeText != null) {
            val queuesArr = JSONArray(queuesText)
            val seriesArr = JSONArray(seriesText)
            val activeArr = JSONArray(activeText)

            var targetQueueId: Int? = null
            for (i in 0 until queuesArr.length()) {
                val qObj = queuesArr.optJSONObject(i) ?: continue
                if (qObj.optString("name", "").trim() == queue) {
                    targetQueueId = qObj.optInt("id", -1).takeIf { it > 0 }
                    break
                }
            }

            if (targetQueueId != null) {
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

                val todaySlots = MutableList(48) { "green" }
                val tomorrowSlots = MutableList(48) { "green" }
                var hasTomorrowData = false
                val rank = mapOf("green" to 0, "yellow" to 1, "planned" to 2, "red" to 3)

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

                val sigToday = JSONArray(todaySlots).toString()
                val prevSigKey = "last_today_sig_$queue"
                val prevSig = prefs.getString(prevSigKey, null)
                if (prevSig != null && prevSig != sigToday && !quietNow) {
                    sendPush(ctx, "Зміна по вашій підгрупі", "Оновлено графік відключень для підчерги $queue", 2001)
                }
                prefs.edit().putString(prevSigKey, sigToday).apply()

                if (hasTomorrowData) {
                    val tmSig = "${tomorrowKey}_${JSONArray(tomorrowSlots)}"
                    val prevTmKey = "last_tomorrow_sig_$queue"
                    val prevTm = prefs.getString(prevTmKey, null)
                    if (prevTm != tmSig) {
                        prefs.edit().putString(prevTmKey, tmSig).apply()
                        if (!quietNow) {
                            sendPush(ctx, "Додано графік на завтра", "Оприлюднено графік відключень на завтра для підчерги $queue", 2002)
                        }
                    }
                }
            }
        }

        checkWorks(ctx, cfg, prefs, quietNow)
    }

    private fun checkWorks(ctx: Context, cfg: JSONObject, prefs: android.content.SharedPreferences, quietNow: Boolean) {
        val domId = cfg.optString("domId", "").toIntOrNull() ?: return
        if (domId <= 0) return
        val branchId = cfg.optString("branchId", "").toIntOrNull() ?: 0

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
                    firstEmergMsg = "${reason.ifEmpty { "Аварійне відключення" }} ($startAt – $finishAt)"
                }
            } else {
                plannedSigs.add(sig)
                if (firstPlannedMsg.isEmpty()) {
                    firstPlannedMsg = "${reason.ifEmpty { "Планове відключення" }} ($startAt – $finishAt)"
                }
            }
        }

        val curEmergSig = emergSigs.joinToString("||")
        val prevEmergKey = "last_work_emerg_$domId"
        val prevEmergSig = prefs.getString(prevEmergKey, "") ?: ""
        if (curEmergSig.isNotEmpty() && curEmergSig != prevEmergSig && !quietNow) {
            sendPush(ctx, "Зміна по АВАРІЙНИМ роботам", firstEmergMsg, 2003)
        }
        prefs.edit().putString(prevEmergKey, curEmergSig).apply()

        val curPlannedSig = plannedSigs.joinToString("||")
        val prevPlannedKey = "last_work_planned_$domId"
        val prevPlannedSig = prefs.getString(prevPlannedKey, "") ?: ""
        if (curPlannedSig.isNotEmpty() && curPlannedSig != prevPlannedSig && !quietNow) {
            sendPush(ctx, "Зміна по ЗАПЛАНОВАНИМ роботам", firstPlannedMsg, 2004)
        }
        prefs.edit().putString(prevPlannedKey, curPlannedSig).apply()
    }

    private fun isQuietTime(cfg: JSONObject): Boolean {
        if (!cfg.optBoolean("quietEnabled", true)) return false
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

    private fun sendPush(ctx: Context, title: String, body: String, notifId: Int) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                MainActivity.CHANNEL_ALERTS,
                "Сповіщення ГПВ Миколаїв",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Зміни графіка, аварійні та заплановані відключення"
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
    }
}

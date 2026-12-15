package ua.mk.gpv.obl

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object GpvChangelogStore {
    private const val PREFS_NAME = "gpv_changelog_prefs"
    private const val KEY_DAY = "changelog_day"
    private const val KEY_ITEMS = "changelog_items"
    private const val MAX_ITEMS = 60

    private val lock = Any()
    private val kyivZone: TimeZone = TimeZone.getTimeZone("Europe/Kyiv")

    private fun currentKyivDayKey(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = kyivZone
        }
        return sdf.format(Date())
    }

    private fun currentStamp(): String {
        val sdf = SimpleDateFormat("HH:mm • dd.MM", Locale.US).apply {
            timeZone = kyivZone
        }
        return sdf.format(Date())
    }

    private fun ensureTodayUnlocked(context: Context): JSONArray {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val today = currentKyivDayKey()
        val savedDay = prefs.getString(KEY_DAY, "") ?: ""
        if (savedDay != today) {
            prefs.edit()
                .putString(KEY_DAY, today)
                .putString(KEY_ITEMS, "[]")
                .apply()
            return JSONArray()
        }
        val raw = prefs.getString(KEY_ITEMS, "[]") ?: "[]"
        return try {
            JSONArray(raw)
        } catch (_: Exception) {
            JSONArray()
        }
    }

    fun addEntry(context: Context, title: String, body: String, kind: String = "info") {
        val cleanTitle = title.trim()
        val cleanBody = body.trim()
        if (cleanTitle.isEmpty() && cleanBody.isEmpty()) return

        synchronized(lock) {
            val appCtx = context.applicationContext
            val arr = ensureTodayUnlocked(appCtx)
            val nowMs = System.currentTimeMillis()

            // Не дублюємо однаковий запис, якщо він вже був останнім чи за останні 10 хв
            for (i in 0 until minOf(arr.length(), 10)) {
                val existing = arr.optJSONObject(i) ?: continue
                if (existing.optString("title") == cleanTitle && existing.optString("body") == cleanBody) {
                    val prevTs = existing.optLong("ts", 0L)
                    if (nowMs - prevTs < 10 * 60 * 1000L || i == 0) {
                        return
                    }
                }
            }

            val newItem = JSONObject().apply {
                put("time", currentStamp())
                put("title", cleanTitle)
                put("body", cleanBody)
                put("kind", kind)
                put("ts", nowMs)
            }

            val updated = JSONArray()
            updated.put(newItem)
            for (i in 0 until minOf(arr.length(), MAX_ITEMS - 1)) {
                updated.put(arr.optJSONObject(i))
            }

            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DAY, currentKyivDayKey())
                .putString(KEY_ITEMS, updated.toString())
                .apply()
        }
    }

    fun getEntriesJson(context: Context): String {
        synchronized(lock) {
            val arr = ensureTodayUnlocked(context)
            return arr.toString()
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DAY, currentKyivDayKey())
                .putString(KEY_ITEMS, "[]")
                .apply()
        }
    }
}

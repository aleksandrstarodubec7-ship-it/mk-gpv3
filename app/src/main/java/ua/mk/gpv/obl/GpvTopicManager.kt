package ua.mk.gpv.obl

import android.content.Context
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject

object GpvTopicManager {
    private const val PREFS_NAME = "gpv_obl_prefs"
    private const val MONITOR_PREFS_NAME = "gpv_prefs"
    private const val KEY_MONITOR_CONFIG = "monitor_config"
    private const val KEY_SUBQUEUE = "selected_subqueue"
    private const val KEY_ACTIVE_TOPICS = "active_topics"
    private const val TOPIC_ALL = "all_gpv"

    private val ALL_TOPICS = listOf(
        "subqueue_1_1", "subqueue_1_2",
        "subqueue_2_1", "subqueue_2_2",
        "subqueue_3_1", "subqueue_3_2",
        "subqueue_4_1", "subqueue_4_2",
        "subqueue_5_1", "subqueue_5_2",
        "subqueue_6_1", "subqueue_6_2"
    )

    private fun normalizeSubqueue(raw: String): String {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return ""
        val match = Regex("""([1-6])[\._-]([1-2])""").find(cleaned)
        return if (match != null) {
            "${match.groupValues[1]}.${match.groupValues[2]}"
        } else {
            ""
        }
    }

    private fun toTopicName(subqueue: String): String? {
        val norm = normalizeSubqueue(subqueue)
        if (norm.isEmpty()) return null
        val topic = "subqueue_" + norm.replace(".", "_")
        return if (topic in ALL_TOPICS) topic else null
    }

    fun saveSubqueueAndSubscribe(context: Context, subqueue: String) {
        val appCtx = context.applicationContext
        val normalizedSq = normalizeSubqueue(subqueue)
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (normalizedSq.isNotEmpty()) {
            prefs.edit().putString(KEY_SUBQUEUE, normalizedSq).apply()
        } else {
            prefs.edit().remove(KEY_SUBQUEUE).apply()
        }
        syncSubscriptions(appCtx)
    }

    fun getSavedSubqueue(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return normalizeSubqueue(prefs.getString(KEY_SUBQUEUE, "") ?: "")
    }

    fun collectTargetTopics(context: Context): Set<String> {
        val topics = mutableSetOf<String>()

        try {
            val monitorPrefs = context.applicationContext.getSharedPreferences(MONITOR_PREFS_NAME, Context.MODE_PRIVATE)
            val rawCfg = monitorPrefs.getString(KEY_MONITOR_CONFIG, null)
            if (rawCfg.isNullOrBlank()) {
                return emptySet()
            }

            val cfg = JSONObject(rawCfg)
            val arr = cfg.optJSONArray("addresses")
            if (arr == null || arr.length() == 0) {
                // Поки користувач не додав хоча б одну адресу — не підписуємо ні на яку підчергу
                return emptySet()
            }

            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (!item.optBoolean("tabEnabled", true)) continue
                toTopicName(item.optString("gpv", ""))?.let { topics.add(it) }
            }
        } catch (_: Exception) {
        }

        return topics
    }

    fun syncSubscriptions(context: Context) {
        val appCtx = context.applicationContext
        val targetTopics = collectTargetTopics(appCtx)
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prevTopics = prefs.getStringSet(KEY_ACTIVE_TOPICS, emptySet()) ?: emptySet()

        try {
            val fcm = FirebaseMessaging.getInstance()
            if (targetTopics.isEmpty()) {
                fcm.unsubscribeFromTopic(TOPIC_ALL)
                for (t in ALL_TOPICS) {
                    fcm.unsubscribeFromTopic(t)
                }
            } else {
                fcm.subscribeToTopic(TOPIC_ALL)
                for (topic in targetTopics) {
                    fcm.subscribeToTopic(topic)
                }
                val toUnsubscribe = (prevTopics + ALL_TOPICS).filter { it !in targetTopics && it != TOPIC_ALL }
                for (oldTopic in toUnsubscribe) {
                    fcm.unsubscribeFromTopic(oldTopic)
                }
            }
        } catch (_: Exception) {
        }

        prefs.edit().putStringSet(KEY_ACTIVE_TOPICS, targetTopics).apply()
    }
}

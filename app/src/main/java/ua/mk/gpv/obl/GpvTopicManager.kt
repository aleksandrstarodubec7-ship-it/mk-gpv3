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
        if (cleaned.isEmpty()) return "1.1"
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
        val normalizedSq = normalizeSubqueue(subqueue).ifEmpty { "1.1" }
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SUBQUEUE, normalizedSq).apply()
        syncSubscriptions(appCtx)
    }

    fun getSavedSubqueue(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return normalizeSubqueue(prefs.getString(KEY_SUBQUEUE, "1.1") ?: "1.1").ifEmpty { "1.1" }
    }

    private fun collectTargetTopics(context: Context): Set<String> {
        val topics = mutableSetOf<String>()

        toTopicName(getSavedSubqueue(context))?.let { topics.add(it) }

        try {
            val monitorPrefs = context.getSharedPreferences(MONITOR_PREFS_NAME, Context.MODE_PRIVATE)
            val rawCfg = monitorPrefs.getString(KEY_MONITOR_CONFIG, null)
            if (!rawCfg.isNullOrBlank()) {
                val cfg = JSONObject(rawCfg)
                toTopicName(cfg.optString("queue", ""))?.let { topics.add(it) }

                val arr = cfg.optJSONArray("addresses")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        if (!item.optBoolean("tabEnabled", true)) continue
                        toTopicName(item.optString("gpv", ""))?.let { topics.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (topics.isEmpty()) {
            topics.add("subqueue_1_1")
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
            fcm.subscribeToTopic(TOPIC_ALL)

            for (topic in targetTopics) {
                fcm.subscribeToTopic(topic)
            }

            for (oldTopic in prevTopics) {
                if (oldTopic !in targetTopics && oldTopic != TOPIC_ALL) {
                    fcm.unsubscribeFromTopic(oldTopic)
                }
            }

            for (topic in ALL_TOPICS) {
                if (topic !in targetTopics) {
                    fcm.unsubscribeFromTopic(topic)
                }
            }
        } catch (_: Exception) {
        }

        prefs.edit().putStringSet(KEY_ACTIVE_TOPICS, targetTopics).apply()
    }
}

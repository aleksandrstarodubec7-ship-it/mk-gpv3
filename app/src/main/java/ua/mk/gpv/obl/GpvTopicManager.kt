package ua.mk.gpv.obl

import android.content.Context
import com.google.firebase.messaging.FirebaseMessaging

object GpvTopicManager {
    private const val PREFS_NAME = "gpv_obl_prefs"
    private const val KEY_SUBQUEUE = "selected_subqueue"
    private const val KEY_ACTIVE_TOPIC = "active_topic"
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
            cleaned
        }
    }

    fun saveSubqueueAndSubscribe(context: Context, subqueue: String) {
        val appCtx = context.applicationContext
        val normalizedSq = normalizeSubqueue(subqueue)
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SUBQUEUE, normalizedSq).apply()
        syncSubscriptions(appCtx)
    }

    fun getSavedSubqueue(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return normalizeSubqueue(prefs.getString(KEY_SUBQUEUE, "1.1") ?: "1.1")
    }

    fun syncSubscriptions(context: Context) {
        val appCtx = context.applicationContext
        val sq = getSavedSubqueue(appCtx)
        val targetTopic = "subqueue_" + sq.replace(Regex("[^0-9]+"), "_").trim('_')
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prevTopic = prefs.getString(KEY_ACTIVE_TOPIC, null)

        try {
            val fcm = FirebaseMessaging.getInstance()
            fcm.subscribeToTopic(TOPIC_ALL)
            fcm.subscribeToTopic(targetTopic)

            if (!prevTopic.isNullOrBlank() && prevTopic != targetTopic && prevTopic != TOPIC_ALL) {
                fcm.unsubscribeFromTopic(prevTopic)
            }

            for (topic in ALL_TOPICS) {
                if (topic != targetTopic) {
                    fcm.unsubscribeFromTopic(topic)
                }
            }
        } catch (_: Exception) {
        }

        prefs.edit().putString(KEY_ACTIVE_TOPIC, targetTopic).apply()
    }
}

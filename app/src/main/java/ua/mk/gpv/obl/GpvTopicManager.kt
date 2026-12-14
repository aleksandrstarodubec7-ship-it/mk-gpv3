package ua.mk.gpv.obl

import android.content.Context
import com.google.firebase.messaging.FirebaseMessaging

object GpvTopicManager {
    private const val PREFS_NAME = "gpv_obl_prefs"
    private const val KEY_SUBQUEUE = "selected_subqueue"
    private const val KEY_ACTIVE_TOPIC = "active_topic"

    private val ALL_TOPICS = listOf(
        "subqueue_1_1", "subqueue_1_2",
        "subqueue_2_1", "subqueue_2_2",
        "subqueue_3_1", "subqueue_3_2",
        "subqueue_4_1", "subqueue_4_2",
        "subqueue_5_1", "subqueue_5_2",
        "subqueue_6_1", "subqueue_6_2"
    )

    fun saveSubqueueAndSubscribe(context: Context, subqueue: String) {
        val normalizedSq = subqueue.trim().ifEmpty { "1.1" }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SUBQUEUE, normalizedSq).apply()
        syncSubscriptions(context)
    }

    fun getSavedSubqueue(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SUBQUEUE, "1.1") ?: "1.1"
    }

    fun syncSubscriptions(context: Context) {
        val sq = getSavedSubqueue(context)
        val targetTopic = "subqueue_" + sq.replace(".", "_")
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prevTopic = prefs.getString(KEY_ACTIVE_TOPIC, null)

        val fcm = FirebaseMessaging.getInstance()
        fcm.subscribeToTopic("all_gpv")
        fcm.subscribeToTopic(targetTopic)

        if (prevTopic != null && prevTopic != targetTopic) {
            fcm.unsubscribeFromTopic(prevTopic)
        }
        for (t in ALL_TOPICS) {
            if (t != targetTopic) {
                fcm.unsubscribeFromTopic(t)
            }
        }

        prefs.edit().putString(KEY_ACTIVE_TOPIC, targetTopic).apply()
    }
}

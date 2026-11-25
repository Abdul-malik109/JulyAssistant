package com.july.assistant

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class NotifEntry(
    val appName: String,
    val packageName: String,
    val title: String,
    val text: String,
    val at: Long
)

/** Process-local ring of safe-to-speak notifications. */
object NotificationStore {
    private const val MAX = 30

    private val _recent = MutableStateFlow<List<NotifEntry>>(emptyList())
    val recent: StateFlow<List<NotifEntry>> = _recent

    @Volatile
    private var lastReadAt = 0L

    fun add(entry: NotifEntry) {
        _recent.value = (_recent.value + entry).takeLast(MAX)
    }

    /** New entries since the last time the user asked July to read them. */
    fun unread(): List<NotifEntry> {
        val cutoff = lastReadAt
        val list = _recent.value.filter { it.at > cutoff }
        lastReadAt = System.currentTimeMillis()
        return list
    }

    fun clear() {
        _recent.value = emptyList()
        lastReadAt = System.currentTimeMillis()
    }
}

/**
 * Passive listener that keeps a small, filtered list of recent notifications so
 * July can read them on request. It never posts, dismisses or taps anything.
 */
class JulyNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        if (n.packageName == packageName) return
        val notification = n.notification ?: return
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        // Multi-line notifications put the real body (and sometimes a code) in
        // BIG_TEXT, so both parts must be checked before the notification is
        // allowed into the in-memory list.
        val body = NotificationPolicy.combine("", big, text)
        if (title.isBlank() && body.isBlank()) return

        if (NotificationPolicy.isSensitive(n.packageName, title, body)) {
            Log.d(TAG, "Skipped a notification that looks sensitive")
            return
        }

        val appName = runCatching {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(n.packageName, 0)).toString()
        }.getOrDefault(n.packageName)

        NotificationStore.add(
            NotifEntry(
                appName = appName,
                packageName = n.packageName,
                title = NotificationPolicy.clean(title),
                text = NotificationPolicy.clean(body),
                at = n.postTime.takeIf { it > 0 } ?: System.currentTimeMillis()
            )
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {}

    companion object {
        private const val TAG = "JulyNotifications"

        /** True when the user granted notification access to July. */
        fun isEnabled(context: android.content.Context): Boolean {
            val flat = android.provider.Settings.Secure.getString(
                context.contentResolver, "enabled_notification_listeners"
            ) ?: return false
            return flat.split(":").any {
                it.startsWith(context.packageName) ||
                    it.contains("/${JulyNotificationListener::class.java.name}")
            }
        }
    }
}

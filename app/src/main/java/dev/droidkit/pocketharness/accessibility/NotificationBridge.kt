package dev.droidkit.pocketharness.accessibility

import dev.droidkit.pocketharness.core.NotificationItem
import dev.droidkit.pocketharness.core.NotificationProvider

interface NotificationHook {
    fun isConnected(): Boolean = true
    fun readNotifications(): List<NotificationItem>
    fun getNotification(key: String): NotificationItem?
    suspend fun actOnNotification(
        key: String,
        action: String,
        actionIndex: Int? = null,
        replyText: String? = null
    ): Result<String>
}

class NotificationBridge(
    private val hook: NotificationHook? = null
) : NotificationProvider {

    override fun isListenerConnected(): Boolean =
        activeHook()?.isConnected() == true

    override fun readNotifications(): List<NotificationItem> =
        activeHook()?.readNotifications().orEmpty()

    override fun getNotification(key: String): NotificationItem? =
        activeHook()?.getNotification(key)

    override suspend fun actOnNotification(
        key: String,
        action: String,
        actionIndex: Int?,
        replyText: String?
    ): Result<String> {
        val active = activeHook()
            ?: return Result.failure(IllegalStateException("Notification listener is not connected"))
        return active.actOnNotification(key, action, actionIndex, replyText)
    }

    private fun activeHook(): NotificationHook? =
        hook ?: DroidKitNotificationListenerService.instance
}

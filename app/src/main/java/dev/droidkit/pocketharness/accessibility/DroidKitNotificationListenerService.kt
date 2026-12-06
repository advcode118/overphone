package dev.droidkit.pocketharness.accessibility

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.droidkit.pocketharness.core.NotificationActionItem
import dev.droidkit.pocketharness.core.NotificationItem
import dev.droidkit.pocketharness.trust.PolicyRules

class DroidKitNotificationListenerService : NotificationListenerService(), NotificationHook {
    @Volatile
    private var connected: Boolean = false

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        instance = this
    }

    override fun onListenerDisconnected() {
        connected = false
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        connected = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun isConnected(): Boolean = connected

    override fun readNotifications(): List<NotificationItem> {
        val activeNotifications = try {
            activeNotifications?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }

        return activeNotifications
            .filterNot(::hasProtectedPublisher)
            .mapNotNull(::toNotificationItem)
            .sortedByDescending { it.postTimeMs }
    }

    override fun getNotification(key: String): NotificationItem? =
        findNotification(key)?.let(::toNotificationItem)

    override suspend fun actOnNotification(
        key: String,
        action: String,
        actionIndex: Int?,
        replyText: String?
    ): Result<String> {
        return try {
            val statusBarNotification = findNotification(key)
                ?: return Result.failure(IllegalArgumentException("Notification not found for key: $key"))
            if (hasProtectedPublisher(statusBarNotification)) {
                return Result.failure(
                    SecurityException(
                        "Notifications published by protected system component ${statusBarNotification.packageName} are forbidden"
                    )
                )
            }

            when (action.trim().lowercase()) {
                "dismiss" -> dismissNotification(statusBarNotification)
                "click" -> clickNotification(statusBarNotification)
                "action" -> performNotificationAction(statusBarNotification, actionIndex)
                "reply" -> replyToNotificationAction(statusBarNotification, actionIndex, replyText)
                else -> Result.failure(IllegalArgumentException("Unsupported notification action: $action"))
            }
        } catch (exception: Exception) {
            Result.failure(exception)
        }
    }

    private fun dismissNotification(statusBarNotification: StatusBarNotification): Result<String> {
        if (!statusBarNotification.isClearable) {
            return Result.failure(IllegalStateException("Notification is not clearable"))
        }
        cancelNotification(statusBarNotification.key)
        return Result.success("dismissed:${statusBarNotification.key}")
    }

    private fun clickNotification(statusBarNotification: StatusBarNotification): Result<String> {
        val contentIntent = statusBarNotification.notification?.contentIntent
            ?: return Result.failure(IllegalStateException("Notification has no content intent"))
        contentIntent.send()
        return Result.success("clicked:${statusBarNotification.key}")
    }

    private fun performNotificationAction(
        statusBarNotification: StatusBarNotification,
        actionIndex: Int?
    ): Result<String> {
        val notificationAction = notificationActionAt(statusBarNotification, actionIndex)
            ?: return Result.failure(IllegalArgumentException("Notification action index is invalid: $actionIndex"))
        val pendingIntent = notificationAction.actionIntent
            ?: return Result.failure(IllegalStateException("Notification action has no pending intent"))
        pendingIntent.send()
        return Result.success("action:${statusBarNotification.key}:$actionIndex")
    }

    private fun replyToNotificationAction(
        statusBarNotification: StatusBarNotification,
        actionIndex: Int?,
        replyText: String?
    ): Result<String> {
        val reply = replyText ?: return Result.failure(
            IllegalArgumentException("replyText is required for notification replies")
        )
        val notificationAction = notificationActionAt(statusBarNotification, actionIndex)
            ?: return Result.failure(IllegalArgumentException("Notification action index is invalid: $actionIndex"))
        val remoteInputs = notificationAction.remoteInputs?.filterNotNull().orEmpty()
        if (remoteInputs.isEmpty()) {
            return Result.failure(IllegalStateException("Notification action does not accept a remote reply"))
        }
        val pendingIntent = notificationAction.actionIntent
            ?: return Result.failure(IllegalStateException("Notification action has no pending intent"))

        val results = Bundle()
        for (remoteInput in remoteInputs) {
            results.putCharSequence(remoteInput.resultKey, reply)
        }
        val fillInIntent = Intent()
        RemoteInput.addResultsToIntent(remoteInputs.toTypedArray(), fillInIntent, results)
        pendingIntent.send(this, 0, fillInIntent)
        return Result.success("replied:${statusBarNotification.key}:$actionIndex")
    }

    private fun hasProtectedPublisher(statusBarNotification: StatusBarNotification): Boolean {
        val publishers = listOf(
            statusBarNotification.packageName,
            statusBarNotification.opPkg
        )
        return publishers.any { publisher ->
            publisher.isNullOrBlank() ||
                PolicyRules.isProtectedNotificationPublisher(publisher) ||
                PolicyRules.isDefaultDenylistedPackage(publisher)
        }
    }

    private fun findNotification(key: String): StatusBarNotification? {
        val activeNotifications = try {
            activeNotifications?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        return activeNotifications.firstOrNull { it.key == key }
    }

    private fun notificationActionAt(
        statusBarNotification: StatusBarNotification,
        actionIndex: Int?
    ): Notification.Action? {
        val index = actionIndex ?: return null
        return statusBarNotification.notification?.actions?.getOrNull(index)
    }

    private fun toNotificationItem(statusBarNotification: StatusBarNotification): NotificationItem? {
        val key = statusBarNotification.key ?: return null
        val notification = statusBarNotification.notification ?: return null
        val extras = notification.extras
        val actions = notification.actions?.mapIndexed { index, action ->
            NotificationActionItem(
                index = index,
                title = action.title?.toString().orEmpty(),
                hasRemoteInput = !action.remoteInputs.isNullOrEmpty()
            )
        }.orEmpty()

        return NotificationItem(
            key = key,
            packageName = statusBarNotification.packageName.orEmpty(),
            opPackageName = statusBarNotification.opPkg.takeIf { it.isNotBlank() },
            title = cleanText(extras?.getCharSequence(Notification.EXTRA_TITLE)),
            text = cleanText(extras?.getCharSequence(Notification.EXTRA_TEXT)),
            subText = cleanText(extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)),
            postTimeMs = statusBarNotification.postTime,
            isOngoing = statusBarNotification.isOngoing,
            isClearable = statusBarNotification.isClearable,
            actions = actions
        )
    }

    private fun cleanText(value: CharSequence?): String? =
        value?.toString()?.replace(WHITESPACE, " ")?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        @Volatile
        var instance: DroidKitNotificationListenerService? = null
            private set

        private val WHITESPACE = Regex("\\s+")
    }
}

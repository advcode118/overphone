package dev.droidkit.pocketharness.mcp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat

class KillSwitchBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = DroidKitForegroundService.containerProvider?.invoke() ?: return
        when (intent.action) {
            DroidKitForegroundService.ACTION_KILL_ALL -> {
                container.trustEngine.triggerKillSwitch("Kill switch broadcast action")
            }
            DroidKitForegroundService.ACTION_APPROVE -> {
                intent.getStringExtra(DroidKitForegroundService.EXTRA_APPROVAL_ID)?.let { approvalId ->
                    container.trustEngine.resolveApproval(approvalId, true)
                    NotificationManagerCompat.from(context).cancel(approvalId.hashCode() + APPROVAL_NOTIFICATION_BASE)
                }
            }
            DroidKitForegroundService.ACTION_DENY -> {
                intent.getStringExtra(DroidKitForegroundService.EXTRA_APPROVAL_ID)?.let { approvalId ->
                    container.trustEngine.resolveApproval(approvalId, false)
                    NotificationManagerCompat.from(context).cancel(approvalId.hashCode() + APPROVAL_NOTIFICATION_BASE)
                }
            }
        }
    }

    private companion object {
        const val APPROVAL_NOTIFICATION_BASE = 10_000
    }
}

package dev.droidkit.pocketharness.mcp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class KillSwitchBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = DroidKitForegroundService.containerProvider?.invoke() ?: return
        when (intent.action) {
            DroidKitForegroundService.ACTION_KILL_ALL -> {
                container.trustEngine.triggerKillSwitch("Kill switch broadcast action")
            }
        }
    }
}

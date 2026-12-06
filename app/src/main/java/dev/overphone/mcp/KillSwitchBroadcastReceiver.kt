package dev.overphone.mcp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class KillSwitchBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = OverPhoneForegroundService.containerProvider?.invoke() ?: return
        when (intent.action) {
            OverPhoneForegroundService.ACTION_KILL_ALL -> {
                container.trustEngine.triggerKillSwitch("Kill switch broadcast action")
            }
        }
    }
}

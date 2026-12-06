package dev.droidkit.pocketharness.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import dev.droidkit.pocketharness.R
import dev.droidkit.pocketharness.core.AppContainer
import dev.droidkit.pocketharness.core.ApprovalRequest
import dev.droidkit.pocketharness.core.SessionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DroidKitForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val shownApprovalIds = mutableSetOf<String>()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        startForegroundWithStatus(activeAgentCount = 0)
        observeTrustState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_KILL_ALL -> container()?.trustEngine?.triggerKillSwitch("Kill switch notification action")
            ACTION_APPROVE -> intent.getStringExtra(EXTRA_APPROVAL_ID)?.let { approvalId ->
                container()?.trustEngine?.resolveApproval(approvalId, true)
                NotificationManagerCompat.from(this).cancel(approvalNotificationId(approvalId))
            }
            ACTION_DENY -> intent.getStringExtra(EXTRA_APPROVAL_ID)?.let { approvalId ->
                container()?.trustEngine?.resolveApproval(approvalId, false)
                NotificationManagerCompat.from(this).cancel(approvalNotificationId(approvalId))
            }
            else -> runCatching { container()?.serverControl?.startServer() }
        }
        startForegroundWithStatus(activeAgentCount())
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { container()?.serverControl?.stopServer() }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun observeTrustState() {
        val trustEngine = container()?.trustEngine ?: return
        serviceScope.launch {
            trustEngine.activeSessions.collect { sessions ->
                val activeCount = sessions.count {
                    it.status == SessionStatus.ACTIVE || it.status == SessionStatus.WAITING_APPROVAL
                }
                updateStatusNotification(activeCount)
            }
        }
        serviceScope.launch {
            trustEngine.pendingApprovals.collect { pending ->
                val pendingIds = pending.map { it.id }.toSet()
                shownApprovalIds.minus(pendingIds).forEach { completedId ->
                    NotificationManagerCompat.from(this@DroidKitForegroundService).cancel(approvalNotificationId(completedId))
                }
                shownApprovalIds.retainAll(pendingIds)
                pending.forEach { approval ->
                    postApprovalNotification(approval)
                    shownApprovalIds.add(approval.id)
                }
            }
        }
    }

    private fun startForegroundWithStatus(activeAgentCount: Int) {
        val notification = buildStatusNotification(activeAgentCount)
        ServiceCompat.startForeground(
            this,
            STATUS_NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    private fun updateStatusNotification(activeAgentCount: Int) {
        NotificationManagerCompat.from(this).notify(STATUS_NOTIFICATION_ID, buildStatusNotification(activeAgentCount))
    }

    private fun buildStatusNotification(activeAgentCount: Int): Notification {
        val server = container()?.serverControl
        val address = server?.let { "${it.bindHost.value}:${it.port.value}" } ?: "127.0.0.1:8765"
        val killPendingIntent = PendingIntent.getBroadcast(
            this,
            KILL_REQUEST_CODE,
            Intent(ACTION_KILL_ALL).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, STATUS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("DroidKit MCP server")
            .setContentText("$address • $activeAgentCount active agents")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                R.drawable.ic_launcher_foreground,
                "KILL ALL AGENTS",
                killPendingIntent
            )
            .build()
    }

    private fun postApprovalNotification(approval: ApprovalRequest) {
        val approveIntent = pendingApprovalIntent(approval.id, ACTION_APPROVE, APPROVE_REQUEST_CODE)
        val denyIntent = pendingApprovalIntent(approval.id, ACTION_DENY, DENY_REQUEST_CODE)
        val notification = NotificationCompat.Builder(this, APPROVAL_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Approve ${approval.toolName}?")
            .setContentText(approval.summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText("${approval.summary}\n\n${approval.reason}"))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setAutoCancel(true)
            .addAction(R.drawable.ic_launcher_foreground, "Approve", approveIntent)
            .addAction(R.drawable.ic_launcher_foreground, "Deny", denyIntent)
            .build()
        NotificationManagerCompat.from(this).notify(approvalNotificationId(approval.id), notification)
    }

    private fun pendingApprovalIntent(approvalId: String, action: String, requestCodeOffset: Int): PendingIntent {
        val intent = Intent(action)
            .setPackage(packageName)
            .putExtra(EXTRA_APPROVAL_ID, approvalId)
        return PendingIntent.getBroadcast(
            this,
            requestCodeOffset + approvalId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                STATUS_CHANNEL_ID,
                "DroidKit server",
                NotificationManager.IMPORTANCE_LOW
            )
        )
        manager.createNotificationChannel(
            NotificationChannel(
                APPROVAL_CHANNEL_ID,
                "Agent approval requests",
                NotificationManager.IMPORTANCE_HIGH
            )
        )
    }

    private fun activeAgentCount(): Int = container()?.trustEngine?.activeSessions?.value?.count {
        it.status == SessionStatus.ACTIVE || it.status == SessionStatus.WAITING_APPROVAL
    } ?: 0

    private fun approvalNotificationId(approvalId: String): Int = APPROVAL_NOTIFICATION_BASE + approvalId.hashCode()

    private fun container(): AppContainer? = containerProvider?.invoke()

    companion object {
        const val ACTION_KILL_ALL = "dev.droidkit.pocketharness.ACTION_KILL_ALL"
        const val ACTION_APPROVE = "dev.droidkit.pocketharness.ACTION_APPROVE"
        const val ACTION_DENY = "dev.droidkit.pocketharness.ACTION_DENY"
        const val EXTRA_APPROVAL_ID = "dev.droidkit.pocketharness.EXTRA_APPROVAL_ID"

        var containerProvider: (() -> AppContainer?)? = null

        private const val STATUS_CHANNEL_ID = "droidkit_server_status"
        private const val APPROVAL_CHANNEL_ID = "droidkit_agent_approvals"
        private const val STATUS_NOTIFICATION_ID = 4201
        private const val APPROVAL_NOTIFICATION_BASE = 10_000
        private const val KILL_REQUEST_CODE = 7_001
        private const val APPROVE_REQUEST_CODE = 20_000
        private const val DENY_REQUEST_CODE = 40_000
    }
}

package dev.droidkit.pocketharness.ui.dashboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.droidkit.pocketharness.core.AgentSession
import dev.droidkit.pocketharness.core.AppContainer
import dev.droidkit.pocketharness.core.SessionStatus
import dev.droidkit.pocketharness.ui.theme.DroidKitColors
import dev.droidkit.pocketharness.ui.theme.DroidKitMonoStyle
import dev.droidkit.pocketharness.ui.theme.DroidKitPanel
import dev.droidkit.pocketharness.ui.theme.DroidKitStatusPill
import dev.droidkit.pocketharness.ui.theme.sessionStatusColor
import kotlinx.coroutines.delay

@Composable
fun DashboardScreen(
    container: AppContainer,
    onLaunchGhostPip: (displayId: Int, sessionId: String) -> Unit,
    onOpenAgentChat: () -> Unit = {}
) {
    val sessions by container.trustEngine.activeSessions.collectAsState()
    val serverRunning by container.serverControl.isRunning.collectAsState()
    val bindHost by container.serverControl.bindHost.collectAsState()
    val port by container.serverControl.port.collectAsState()
    val ghostDisplays by container.ghostDisplays.displays.collectAsState()
    val serviceStates by produceState(
        initialValue = container.deviceController.isShizukuReady() to container.screenReader.isServiceConnected(),
        container.deviceController,
        container.screenReader
    ) {
        while (true) {
            value = container.deviceController.isShizukuReady() to container.screenReader.isServiceConnected()
            delay(1_500)
        }
    }
    val (shizukuReady, accessibilityReady) = serviceStates

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "telemetry") {
            HeroTelemetryCard(
                serverRunning = serverRunning,
                endpoint = "$bindHost:$port",
                activeAgentCount = sessions.size,
                virtualDisplayCount = ghostDisplays.count { it.isVirtual },
                shizukuReady = shizukuReady,
                accessibilityReady = accessibilityReady,
                backendMode = container.deviceController.backendMode(),
                pairingTokenProvider = { container.trustEngine.getPairingToken() },
                onToggleServer = {
                    if (serverRunning) {
                        container.serverControl.stopServer()
                    } else {
                        container.serverControl.startServer()
                    }
                }
            )
        }

        item(key = "sessions-header") {
            SessionSectionHeader(sessionCount = sessions.size)
        }

        if (sessions.isEmpty()) {
            item(key = "empty-state") {
                EmptyDashboardState(
                    serverRunning = serverRunning,
                    onStartServer = container.serverControl::startServer,
                    onOpenAgentChat = onOpenAgentChat
                )
            }
        } else {
            items(
                items = sessions,
                key = { it.sessionId }
            ) { session ->
                AgentSessionCard(
                    session = session,
                    onWatchPip = { onLaunchGhostPip(session.displayId, session.sessionId) },
                    onClose = { container.trustEngine.closeSession(session.sessionId) }
                )
            }
        }
    }
}

@Composable
private fun HeroTelemetryCard(
    serverRunning: Boolean,
    endpoint: String,
    activeAgentCount: Int,
    virtualDisplayCount: Int,
    shizukuReady: Boolean,
    accessibilityReady: Boolean,
    backendMode: String,
    pairingTokenProvider: () -> String,
    onToggleServer: () -> Unit
) {
    DroidKitPanel(modifier = Modifier.fillMaxWidth(), raised = true) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Pocket Harness",
                        style = MaterialTheme.typography.titleMedium,
                        color = DroidKitColors.TextSecondary
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = if (serverRunning) "MCP server live" else "MCP server offline",
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = if (serverRunning) endpoint else "Start the local bridge to connect agents",
                        style = DroidKitMonoStyle,
                        color = if (serverRunning) DroidKitColors.ElectricCyan else DroidKitColors.TextMuted
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Button(
                    onClick = onToggleServer,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (serverRunning) {
                            DroidKitColors.SlateInset
                        } else {
                            DroidKitColors.ElectricCyan
                        },
                        contentColor = if (serverRunning) {
                            DroidKitColors.TextPrimary
                        } else {
                            DroidKitColors.Obsidian
                        }
                    ),
                    border = if (serverRunning) {
                        BorderStroke(1.dp, DroidKitColors.HairlineStrong)
                    } else {
                        null
                    }
                ) {
                    Icon(
                        imageVector = if (serverRunning) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(text = if (serverRunning) "Stop" else "Start")
                }
            }

            Spacer(modifier = Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TelemetryMetric(
                    value = activeAgentCount.toString(),
                    label = "Active agents",
                    accent = DroidKitColors.ElectricCyan,
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetric(
                    value = virtualDisplayCount.toString(),
                    label = "Ghost displays",
                    accent = DroidKitColors.GhostViolet,
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetric(
                    value = backendMode.replaceFirstChar { it.uppercase() },
                    label = "Control backend",
                    accent = DroidKitColors.Emerald,
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DroidKitStatusPill(
                    text = if (shizukuReady) "Shizuku ready" else "Shizuku missing",
                    color = if (shizukuReady) DroidKitColors.Emerald else DroidKitColors.Amber
                )
                DroidKitStatusPill(
                    text = if (accessibilityReady) "Accessibility on" else "Accessibility off",
                    color = if (accessibilityReady) DroidKitColors.Emerald else DroidKitColors.Amber
                )
                CopyPairingTokenChip(pairingTokenProvider = pairingTokenProvider)
            }
        }
    }
}

@Composable
private fun TelemetryMetric(
    value: String,
    label: String,
    accent: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(13.dp),
        color = DroidKitColors.SlateInset,
        border = BorderStroke(1.dp, DroidKitColors.Hairline)
    ) {
        Column(modifier = Modifier.padding(horizontal = 11.dp, vertical = 10.dp)) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                color = accent,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = DroidKitColors.TextMuted,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun CopyPairingTokenChip(pairingTokenProvider: () -> String) {
    val clipboardManager = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_600)
            copied = false
        }
    }

    CompactActionChip(
        text = if (copied) "Copied" else "Copy pairing token",
        icon = Icons.Filled.ContentCopy,
        color = DroidKitColors.ElectricCyan,
        onClick = {
            clipboardManager.setText(AnnotatedString(pairingTokenProvider()))
            copied = true
        }
    )
}

@Composable
private fun CompactActionChip(
    text: String,
    icon: ImageVector,
    color: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = color.copy(alpha = 0.1f),
        contentColor = color,
        border = BorderStroke(1.dp, color.copy(alpha = 0.3f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(11.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(text = text.uppercase(), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun SessionSectionHeader(sessionCount: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "Active agent sessions",
            style = MaterialTheme.typography.titleLarge
        )
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = "$sessionCount live",
            style = DroidKitMonoStyle,
            color = DroidKitColors.TextMuted
        )
    }
}

@Composable
private fun AgentSessionCard(
    session: AgentSession,
    onWatchPip: () -> Unit,
    onClose: () -> Unit
) {
    val statusColor = sessionStatusColor(session.status)
    val stepRatio = session.stepsUsed.toFloat() / session.maxSteps.coerceAtLeast(1).toFloat()
    val progressColor = when {
        session.status == SessionStatus.BUDGET_EXCEEDED -> DroidKitColors.Crimson
        stepRatio >= 0.85f -> DroidKitColors.Amber
        else -> DroidKitColors.ElectricCyan
    }

    DroidKitPanel(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = session.agentName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1
                    )
                    session.clientInfo?.takeIf { it.isNotBlank() }?.let { clientInfo ->
                        Text(
                            text = clientInfo,
                            style = MaterialTheme.typography.bodySmall,
                            color = DroidKitColors.TextMuted,
                            maxLines = 1
                        )
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                DroidKitStatusPill(
                    text = session.status.name.replace('_', ' '),
                    color = statusColor
                )
            }

            if (session.taintedByInjection) {
                Spacer(modifier = Modifier.height(12.dp))
                InjectionTaintBanner(reason = session.taintReason)
            }

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val isGhostDisplay = session.displayId != 0
                DroidKitStatusPill(
                    text = if (isGhostDisplay) "Ghost #${session.displayId}" else "Main #0",
                    color = if (isGhostDisplay) DroidKitColors.GhostViolet else DroidKitColors.TextSecondary
                )
                DroidKitStatusPill(
                    text = if (session.appAllowlist.isEmpty()) {
                        "Open allowlist"
                    } else {
                        "Allowlist ${session.appAllowlist.size}"
                    },
                    color = if (session.appAllowlist.isEmpty()) DroidKitColors.Amber else DroidKitColors.Emerald,
                    showDot = false
                )
                DroidKitStatusPill(
                    text = "${session.totalToolCalls} tools",
                    color = DroidKitColors.ElectricCyan,
                    showDot = false
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = DroidKitColors.SlateInset,
                border = BorderStroke(1.dp, DroidKitColors.Hairline)
            ) {
                Text(
                    text = session.currentAction?.takeIf { it.isNotBlank() } ?: "Waiting for next action",
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 11.dp, vertical = 9.dp),
                    style = DroidKitMonoStyle,
                    color = if (session.currentAction.isNullOrBlank()) {
                        DroidKitColors.TextMuted
                    } else {
                        DroidKitColors.TextSecondary
                    },
                    maxLines = 2
                )
            }

            Spacer(modifier = Modifier.height(13.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Step budget",
                    style = MaterialTheme.typography.bodySmall,
                    color = DroidKitColors.TextMuted
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = "${session.stepsUsed} / ${session.maxSteps}",
                    style = DroidKitMonoStyle,
                    color = progressColor
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { stepRatio.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(999.dp)),
                color = progressColor,
                trackColor = DroidKitColors.SlateInset
            )

            Spacer(modifier = Modifier.height(13.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = onWatchPip,
                    shape = RoundedCornerShape(11.dp),
                    border = BorderStroke(1.dp, DroidKitColors.ElectricCyan.copy(alpha = 0.42f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = DroidKitColors.ElectricCyan
                    )
                ) {
                    Text(text = "Watch PiP")
                }
                Spacer(modifier = Modifier.width(9.dp))
                TextButton(
                    onClick = onClose,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = DroidKitColors.Crimson
                    )
                ) {
                    Text(text = "Close", fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = session.sessionId.take(8),
                    style = DroidKitMonoStyle,
                    color = DroidKitColors.TextMuted
                )
            }
        }
    }
}

@Composable
private fun InjectionTaintBanner(reason: String?) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = DroidKitColors.Crimson.copy(alpha = 0.1f),
        border = BorderStroke(1.dp, DroidKitColors.Crimson.copy(alpha = 0.42f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = DroidKitColors.Crimson,
                modifier = Modifier.size(17.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Text(
                    text = "Prompt-injection taint detected",
                    style = MaterialTheme.typography.labelLarge,
                    color = DroidKitColors.Crimson
                )
                if (!reason.isNullOrBlank()) {
                    Text(
                        text = reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = DroidKitColors.TextSecondary,
                        maxLines = 2
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyDashboardState(
    serverRunning: Boolean,
    onStartServer: () -> Unit,
    onOpenAgentChat: () -> Unit
) {
    val clipboardManager = LocalClipboardManager.current
    var copiedCommand by remember { mutableStateOf(false) }
    val connectCommand = "npx pocket-harness connect"

    LaunchedEffect(copiedCommand) {
        if (copiedCommand) {
            delay(1_600)
            copiedCommand = false
        }
    }

    DroidKitPanel(modifier = Modifier.fillMaxWidth(), raised = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                shape = CircleShape,
                color = DroidKitColors.ElectricCyan.copy(alpha = 0.12f),
                contentColor = DroidKitColors.ElectricCyan,
                border = BorderStroke(1.dp, DroidKitColors.ElectricCyan.copy(alpha = 0.34f))
            ) {
                Icon(
                    imageVector = Icons.Filled.SmartToy,
                    contentDescription = null,
                    modifier = Modifier.padding(13.dp).size(28.dp)
                )
            }
            Spacer(modifier = Modifier.height(15.dp))
            Text(
                text = "No agents connected",
                style = MaterialTheme.typography.headlineSmall
            )
            Spacer(modifier = Modifier.height(5.dp))
            Text(
                text = "Start the local MCP bridge or launch the built-in agent to control this phone.",
                style = MaterialTheme.typography.bodyMedium,
                color = DroidKitColors.TextSecondary
            )
            Spacer(modifier = Modifier.height(18.dp))
            Button(
                onClick = onStartServer,
                enabled = !serverRunning,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = DroidKitColors.ElectricCyan,
                    contentColor = DroidKitColors.Obsidian,
                    disabledContainerColor = DroidKitColors.Emerald.copy(alpha = 0.16f),
                    disabledContentColor = DroidKitColors.Emerald
                )
            ) {
                Text(text = if (serverRunning) "Server running" else "Start server")
            }
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onOpenAgentChat,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, DroidKitColors.GhostViolet.copy(alpha = 0.48f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = DroidKitColors.GhostViolet
                )
            ) {
                Text(text = "Launch built-in voice agent")
            }
            Spacer(modifier = Modifier.height(18.dp))
            Surface(
                onClick = {
                    clipboardManager.setText(AnnotatedString(connectCommand))
                    copiedCommand = true
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(13.dp),
                color = DroidKitColors.SlateInset,
                border = BorderStroke(1.dp, DroidKitColors.Hairline)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Connect from your desktop",
                            style = MaterialTheme.typography.bodySmall,
                            color = DroidKitColors.TextMuted
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = connectCommand,
                            style = DroidKitMonoStyle,
                            color = DroidKitColors.ElectricCyan
                        )
                    }
                    Icon(
                        imageVector = Icons.Filled.ContentCopy,
                        contentDescription = "Copy connect command",
                        tint = if (copiedCommand) DroidKitColors.Emerald else DroidKitColors.TextMuted,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

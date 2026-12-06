package dev.droidkit.pocketharness.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Approval
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.droidkit.pocketharness.core.AppContainer
import dev.droidkit.pocketharness.ui.dashboard.DashboardScreen
import dev.droidkit.pocketharness.ui.theme.DroidKitColors
import dev.droidkit.pocketharness.ui.theme.DroidKitStatusPill
import dev.droidkit.pocketharness.ui.theme.DroidKitTheme
import dev.droidkit.pocketharness.ui.voice.AgentChatSheet

private enum class RootTab(val label: String, val icon: ImageVector) {
    Live("Live", Icons.Filled.Sensors),
    Approvals("Approvals", Icons.Filled.Approval),
    Skills("Skills", Icons.Filled.Psychology),
    Replay("Replay", Icons.Filled.History),
    Settings("Settings", Icons.Filled.Settings)
}

@Composable
fun DroidKitRoot(
    container: AppContainer,
    approvalsNavigationRequest: Int = 0,
    onLaunchGhostPip: (displayId: Int, sessionId: String) -> Unit,
    approvalsContent: @Composable () -> Unit,
    skillsContent: @Composable () -> Unit,
    auditContent: @Composable () -> Unit,
    settingsContent: @Composable () -> Unit
) {
    DroidKitTheme {
        val serverRunning by container.serverControl.isRunning.collectAsState()
        val bindHost by container.serverControl.bindHost.collectAsState()
        val port by container.serverControl.port.collectAsState()
        val ghostDisplays by container.ghostDisplays.displays.collectAsState()
        val pendingApprovals by container.trustEngine.pendingApprovals.collectAsState()
        val killSwitchActive by container.trustEngine.killSwitchActive.collectAsState()

        var selectedTabIndex by rememberSaveable { mutableIntStateOf(RootTab.Live.ordinal) }
        var showAgentChat by remember { mutableStateOf(false) }
        LaunchedEffect(approvalsNavigationRequest) {
            if (approvalsNavigationRequest > 0) {
                selectedTabIndex = RootTab.Approvals.ordinal
            }
        }
        val selectedTab = RootTab.entries.getOrElse(selectedTabIndex) { RootTab.Live }

        Scaffold(
            containerColor = DroidKitColors.Obsidian,
            topBar = {
                StatusStrip(
                    serverRunning = serverRunning,
                    endpoint = "$bindHost:$port",
                    ghostCount = ghostDisplays.count { it.isVirtual },
                    killSwitchActive = killSwitchActive,
                    onKillSwitchClick = {
                        if (killSwitchActive) {
                            container.trustEngine.resetKillSwitch()
                        } else {
                            container.trustEngine.triggerKillSwitch()
                        }
                    }
                )
            },
            bottomBar = {
                DroidKitNavigationBar(
                    selectedTab = selectedTab,
                    approvalCount = pendingApprovals.size,
                    onTabSelected = { selectedTabIndex = it.ordinal }
                )
            }
        ) { paddingValues ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
            ) {
                when (selectedTab) {
                    RootTab.Live -> DashboardScreen(
                        container = container,
                        onLaunchGhostPip = onLaunchGhostPip,
                        onOpenAgentChat = { showAgentChat = true }
                    )
                    RootTab.Approvals -> approvalsContent()
                    RootTab.Skills -> skillsContent()
                    RootTab.Replay -> auditContent()
                    RootTab.Settings -> settingsContent()
                }
            }
        }

        if (showAgentChat) {
            AgentChatSheet(
                controller = container.builtInAgent,
                onDismiss = { showAgentChat = false }
            )
        }
    }
}

@Composable
private fun StatusStrip(
    serverRunning: Boolean,
    endpoint: String,
    ghostCount: Int,
    killSwitchActive: Boolean,
    onKillSwitchClick: () -> Unit
) {
    Surface(
        color = DroidKitColors.SlateInset,
        contentColor = DroidKitColors.TextPrimary
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = DroidKitColors.ElectricCyan.copy(alpha = 0.14f),
                    contentColor = DroidKitColors.ElectricCyan,
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        DroidKitColors.ElectricCyan.copy(alpha = 0.35f)
                    )
                ) {
                    Text(
                        text = "DK",
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DroidKitStatusPill(
                        text = if (serverRunning) endpoint else "Offline",
                        color = if (serverRunning) DroidKitColors.Emerald else DroidKitColors.TextMuted
                    )
                    DroidKitStatusPill(
                        text = "Ghost ×$ghostCount",
                        color = DroidKitColors.GhostViolet
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                KillSwitchControl(
                    active = killSwitchActive,
                    onClick = onKillSwitchClick
                )
            }
            HorizontalDivider(color = DroidKitColors.Hairline, thickness = 1.dp)
        }
    }
}

@Composable
private fun KillSwitchControl(
    active: Boolean,
    onClick: () -> Unit
) {
    val transition = rememberInfiniteTransition(label = "killSwitchPulse")
    val pulse by transition.animateFloat(
        initialValue = 0.58f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 850, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "killSwitchAlpha"
    )
    val containerColor = if (active) {
        DroidKitColors.Crimson.copy(alpha = pulse)
    } else {
        DroidKitColors.Crimson.copy(alpha = 0.12f)
    }
    val contentColor = if (active) Color.White else DroidKitColors.Crimson

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            DroidKitColors.Crimson.copy(alpha = if (active) 1f else 0.42f)
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (active) Icons.Filled.Refresh else Icons.Filled.PowerSettingsNew,
                contentDescription = null,
                modifier = Modifier.size(13.dp)
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = if (active) "RESET" else "KILL ALL",
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DroidKitNavigationBar(
    selectedTab: RootTab,
    approvalCount: Int,
    onTabSelected: (RootTab) -> Unit
) {
    NavigationBar(
        containerColor = DroidKitColors.SlateInset,
        contentColor = DroidKitColors.TextSecondary,
        tonalElevation = 0.dp
    ) {
        RootTab.entries.forEach { tab ->
            val selected = tab == selectedTab
            NavigationBarItem(
                selected = selected,
                onClick = { onTabSelected(tab) },
                icon = {
                    if (tab == RootTab.Approvals && approvalCount > 0) {
                        BadgedBox(
                            badge = {
                                Badge(
                                    containerColor = DroidKitColors.Amber,
                                    contentColor = Color(0xFF1B1000)
                                ) {
                                    Text(text = approvalCount.coerceAtMost(99).toString())
                                }
                            }
                        ) {
                            Icon(imageVector = tab.icon, contentDescription = tab.label)
                        }
                    } else {
                        Icon(imageVector = tab.icon, contentDescription = tab.label)
                    }
                },
                label = {
                    Text(
                        text = tab.label,
                        style = MaterialTheme.typography.labelSmall
                    )
                },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = DroidKitColors.ElectricCyan,
                    selectedTextColor = DroidKitColors.ElectricCyan,
                    unselectedIconColor = DroidKitColors.TextMuted,
                    unselectedTextColor = DroidKitColors.TextMuted,
                    indicatorColor = DroidKitColors.ElectricCyan.copy(alpha = 0.13f)
                )
            )
        }
    }
}

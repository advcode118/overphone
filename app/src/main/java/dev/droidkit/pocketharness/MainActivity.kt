package dev.droidkit.pocketharness

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.content.ContextCompat
import dev.droidkit.pocketharness.ghost.GhostPipActivity
import dev.droidkit.pocketharness.mcp.DroidKitForegroundService
import dev.droidkit.pocketharness.ui.DroidKitRoot
import dev.droidkit.pocketharness.ui.approvals.ApprovalsScreen
import dev.droidkit.pocketharness.ui.audit.AuditReplayScreen
import dev.droidkit.pocketharness.ui.settings.SettingsScreen
import dev.droidkit.pocketharness.ui.skills.SkillsScreen
import dev.droidkit.pocketharness.ui.theme.DroidKitTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = application as DroidKitApp
        val container = app.container

        // Start foreground service so the persistent Kill Switch notification stays active
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, DroidKitForegroundService::class.java)
            )
        }

        setContent {
            DroidKitTheme {
                DroidKitRoot(
                    container = container,
                    onLaunchGhostPip = { displayId, sessionId ->
                        startActivity(
                            GhostPipActivity.createIntent(
                                context = this,
                                displayId = displayId,
                                sessionId = sessionId
                            )
                        )
                    },
                    approvalsContent = { ApprovalsScreen(container = container) },
                    skillsContent = { SkillsScreen(container = container) },
                    auditContent = { AuditReplayScreen(container = container) },
                    settingsContent = { SettingsScreen(container = container) }
                )
            }
        }
    }
}

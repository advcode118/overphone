package dev.overphone

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.ContextCompat
import dev.overphone.ghost.GhostPipActivity
import dev.overphone.mcp.OverPhoneForegroundService
import dev.overphone.ui.OverPhoneRoot
import dev.overphone.ui.approvals.ApprovalsScreen
import dev.overphone.ui.audit.AuditReplayScreen
import dev.overphone.ui.settings.SettingsScreen
import dev.overphone.ui.skills.SkillsScreen
import dev.overphone.ui.theme.OverPhoneTheme

class MainActivity : ComponentActivity() {
    private val approvalsNavigationRequests = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(OverPhoneForegroundService.EXTRA_OPEN_APPROVALS, false) == true) {
            approvalsNavigationRequests.intValue += 1
        }

        val app = application as OverPhoneApp
        val container = app.container

        // Start foreground service so the persistent Kill Switch notification stays active
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, OverPhoneForegroundService::class.java)
            )
        }

        setContent {
            OverPhoneTheme {
                OverPhoneRoot(
                    container = container,
                    approvalsNavigationRequest = approvalsNavigationRequests.intValue,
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(OverPhoneForegroundService.EXTRA_OPEN_APPROVALS, false)) {
            approvalsNavigationRequests.intValue += 1
        }
    }
}

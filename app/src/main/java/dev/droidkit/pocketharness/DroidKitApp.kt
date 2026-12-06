package dev.droidkit.pocketharness

import android.app.Application
import dev.droidkit.pocketharness.accessibility.AccessibilityScreenReader
import dev.droidkit.pocketharness.accessibility.NotificationBridge
import dev.droidkit.pocketharness.agent.BuiltInAgentLoop
import dev.droidkit.pocketharness.agent.VoiceCommandController
import dev.droidkit.pocketharness.audit.DroidKitDatabase
import dev.droidkit.pocketharness.audit.RoomAuditRepository
import dev.droidkit.pocketharness.audit.RoomSkillStorage
import dev.droidkit.pocketharness.core.AppContainer
import dev.droidkit.pocketharness.core.AuditRepository
import dev.droidkit.pocketharness.core.BuiltInAgentController
import dev.droidkit.pocketharness.core.DeviceController
import dev.droidkit.pocketharness.core.GhostDisplayController
import dev.droidkit.pocketharness.core.NotificationProvider
import dev.droidkit.pocketharness.core.ScreenReaderProvider
import dev.droidkit.pocketharness.core.ServerControl
import dev.droidkit.pocketharness.core.SkillEngine
import dev.droidkit.pocketharness.core.ToolExecutor
import dev.droidkit.pocketharness.core.TrustEngine
import dev.droidkit.pocketharness.ghost.GhostDisplayManager
import dev.droidkit.pocketharness.ghost.GhostPipActivity
import dev.droidkit.pocketharness.ghost.AndroidVirtualDisplayFactory
import dev.droidkit.pocketharness.ghost.ShizukuGhostDisplayFactory
import dev.droidkit.pocketharness.mcp.DroidKitForegroundService
import dev.droidkit.pocketharness.mcp.DroidKitMcpServer
import dev.droidkit.pocketharness.mcp.DroidKitToolExecutor
import dev.droidkit.pocketharness.shizuku.ShizukuDeviceController
import dev.droidkit.pocketharness.skills.DroidKitSkillEngine
import dev.droidkit.pocketharness.trust.DroidKitTrustEngine
import dev.droidkit.pocketharness.trust.NetworkBindGuard
import dev.droidkit.pocketharness.trust.TokenAuthManager
import dev.droidkit.pocketharness.trust.TrustStateStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class DroidKitApp : Application() {

    lateinit var container: DefaultAppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = DefaultAppContainer(this, appScope)

        DroidKitForegroundService.containerProvider = { container }
        GhostPipActivity.displayInfoProvider = { displayId ->
            container.ghostDisplays.getDisplay(displayId)
        }
        GhostPipActivity.onTakeOverTap = { displayId, x, y ->
            appScope.launch {
                container.deviceController.tap(x, y, displayId)
            }
        }
        GhostPipActivity.onTogglePauseAgent = { sessionId ->
            container.trustEngine.updateSessionAction(
                sessionId = sessionId,
                action = "User takeover toggled",
                incrementStep = false
            )
        }

        // Best-effort Shizuku binding + persisted skills load + local loopback MCP server start
        runCatching { container.shizukuDeviceController.bindWhenShizukuAvailable() }
        appScope.launch {
            runCatching { container.droidKitSkillEngine.loadPersistedSkills() }
        }
        runCatching { container.serverControl.startServer() }
    }

    override fun onTerminate() {
        runCatching { container.serverControl.stopServer() }
        runCatching { container.shizukuDeviceController.unbind() }
        super.onTerminate()
    }
}

class DefaultAppContainer(
    application: Application,
    appScope: CoroutineScope
) : AppContainer {

    val shizukuDeviceController = ShizukuDeviceController(context = application.applicationContext)
    override val deviceController: DeviceController = shizukuDeviceController

    override val screenReader: ScreenReaderProvider = AccessibilityScreenReader()
    override val notificationProvider: NotificationProvider = NotificationBridge()
    override val ghostDisplays: GhostDisplayController = GhostDisplayManager(
        ShizukuGhostDisplayFactory(
            shellServiceProvider = {
                shizukuDeviceController.shellServiceOrNull()
                    ?: shizukuDeviceController.awaitShellService()
            },
            fallbackFactory = AndroidVirtualDisplayFactory(application.applicationContext)
        )
    )

    private val tokenAuthManager = TokenAuthManager(
        ownerTokenFile = File(application.filesDir, "owner_token.txt"),
        pairingTokenFile = File(application.filesDir, "pairing_token.txt")
    )
    override val trustEngine: TrustEngine = DroidKitTrustEngine(
        tokenAuthManager = tokenAuthManager,
        sessionBudgetFile = File(application.filesDir, "session_budget_defaults.json"),
        trustStateStore = TrustStateStore.forRootDir(application.filesDir)
    )

    private val database = DroidKitDatabase.create(application.applicationContext)
    override val auditRepository: AuditRepository = RoomAuditRepository(
        database = database,
        rootDir = application.filesDir,
        repositoryScope = appScope
    )

    val droidKitSkillEngine = DroidKitSkillEngine(
        screenReader = screenReader,
        storage = RoomSkillStorage(database)
    )
    override val skillEngine: SkillEngine = droidKitSkillEngine

    override val toolExecutor: ToolExecutor = DroidKitToolExecutor(
        deviceController = deviceController,
        screenReader = screenReader,
        notificationProvider = notificationProvider,
        ghostDisplays = ghostDisplays,
        trustEngine = trustEngine,
        auditRepository = auditRepository,
        skillEngine = skillEngine,
        approvalScope = appScope
    )

    private val voiceCommandController = VoiceCommandController(application.applicationContext)
    override val builtInAgent: BuiltInAgentController = BuiltInAgentLoop(
        toolExecutor = toolExecutor,
        skillEngine = skillEngine,
        trustEngine = trustEngine,
        voiceCommandController = voiceCommandController
    )

    override val serverControl: ServerControl = DroidKitMcpServer(
        trustEngine = trustEngine,
        auditRepository = auditRepository,
        ghostDisplays = ghostDisplays,
        skillEngine = skillEngine,
        toolExecutor = toolExecutor,
        backendModeProvider = { deviceController.backendMode() },
        tailscaleHostProvider = { NetworkBindGuard.findTailscaleIp() },
        tailscaleOwnershipVerifier = {
            val shellService = shizukuDeviceController.shellServiceOrNull()
            if (shellService == null) {
                NetworkBindGuard.TailscaleOwnershipVerification.failure(
                    "Shizuku shell is unavailable, so VPN ownership cannot be proven"
                )
            } else {
                val connectivityDump = runCatching {
                    shellService.execCommand("dumpsys connectivity")
                }.getOrNull()
                val tailscaleUid = runCatching {
                    application.packageManager.getPackageUid("com.tailscale.ipn", 0)
                }.getOrNull()
                NetworkBindGuard.verifyTailscaleVpnOwnership(connectivityDump, tailscaleUid)
            }
        }
    )
}

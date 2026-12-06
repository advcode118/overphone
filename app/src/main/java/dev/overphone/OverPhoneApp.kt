package dev.overphone

import android.app.Application
import dev.overphone.accessibility.AccessibilityScreenReader
import dev.overphone.accessibility.NotificationBridge
import dev.overphone.agent.BuiltInAgentLoop
import dev.overphone.agent.VoiceCommandController
import dev.overphone.audit.OverPhoneDatabase
import dev.overphone.audit.RoomAuditRepository
import dev.overphone.audit.RoomSkillStorage
import dev.overphone.core.AppContainer
import dev.overphone.core.AuditRepository
import dev.overphone.core.BuiltInAgentController
import dev.overphone.core.DeviceController
import dev.overphone.core.GhostDisplayController
import dev.overphone.core.NotificationProvider
import dev.overphone.core.ScreenReaderProvider
import dev.overphone.core.ServerControl
import dev.overphone.core.SkillEngine
import dev.overphone.core.ToolExecutor
import dev.overphone.core.TrustEngine
import dev.overphone.ghost.GhostDisplayManager
import dev.overphone.ghost.GhostPipActivity
import dev.overphone.ghost.AndroidVirtualDisplayFactory
import dev.overphone.ghost.ShizukuGhostDisplayFactory
import dev.overphone.mcp.OverPhoneForegroundService
import dev.overphone.mcp.OverPhoneMcpServer
import dev.overphone.mcp.OverPhoneToolExecutor
import dev.overphone.shizuku.ShizukuDeviceController
import dev.overphone.skills.OverPhoneSkillEngine
import dev.overphone.trust.OverPhoneTrustEngine
import dev.overphone.trust.NetworkBindGuard
import dev.overphone.trust.TokenAuthManager
import dev.overphone.trust.TrustStateStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class OverPhoneApp : Application() {

    lateinit var container: DefaultAppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = DefaultAppContainer(this, appScope)

        OverPhoneForegroundService.containerProvider = { container }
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
            runCatching { container.overPhoneSkillEngine.loadPersistedSkills() }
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
    override val trustEngine: TrustEngine = OverPhoneTrustEngine(
        tokenAuthManager = tokenAuthManager,
        sessionBudgetFile = File(application.filesDir, "session_budget_defaults.json"),
        trustStateStore = TrustStateStore.forRootDir(application.filesDir)
    )

    private val database = OverPhoneDatabase.create(application.applicationContext)
    override val auditRepository: AuditRepository = RoomAuditRepository(
        database = database,
        rootDir = application.filesDir,
        repositoryScope = appScope
    )

    val overPhoneSkillEngine = OverPhoneSkillEngine(
        screenReader = screenReader,
        storage = RoomSkillStorage(database)
    )
    override val skillEngine: SkillEngine = overPhoneSkillEngine

    override val toolExecutor: ToolExecutor = OverPhoneToolExecutor(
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

    override val serverControl: ServerControl = OverPhoneMcpServer(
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

package dev.droidkit.pocketharness.core

import kotlinx.coroutines.flow.StateFlow

interface DeviceController {
    fun isShizukuReady(): Boolean
    fun backendMode(): String
    suspend fun tap(x: Int, y: Int, displayId: Int = 0): Result<Unit>
    suspend fun longPress(x: Int, y: Int, durationMs: Long = 800L, displayId: Int = 0): Result<Unit>
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 300L, displayId: Int = 0): Result<Unit>
    suspend fun typeText(text: String, displayId: Int = 0): Result<Unit>
    suspend fun pressKey(keyCodeOrName: String, displayId: Int = 0): Result<Unit>
    suspend fun openApp(packageName: String, displayId: Int = 0, activityName: String? = null): Result<Unit>
    suspend fun listApps(includeSystem: Boolean = false): Result<List<AppInfo>>
    suspend fun getSetting(namespace: SettingNamespace, key: String): Result<String?>
    suspend fun setSetting(namespace: SettingNamespace, key: String, value: String): Result<Unit>
    suspend fun screencap(displayId: Int = 0): Result<ByteArray>
    suspend fun getTopPackage(displayId: Int = 0): Result<String?>
    suspend fun executeShell(command: String): Result<String>
}

interface ScreenReaderProvider {
    fun isServiceConnected(): Boolean
    fun readScreen(displayId: Int = 0): ScreenTree
    fun readScreenDiff(sessionId: String, displayId: Int = 0): ScreenDiff
    fun findNodeAt(displayId: Int, x: Int, y: Int): UiNode?
    fun findNodeBySelector(displayId: Int, selector: UiSelector): UiNode?
    suspend fun waitFor(
        displayId: Int = 0,
        text: String? = null,
        resourceId: String? = null,
        packageName: String? = null,
        timeoutMs: Long = 5_000L
    ): ScreenTree?
    fun clearSessionBaseline(sessionId: String)
}

interface NotificationProvider {
    fun isListenerConnected(): Boolean
    fun readNotifications(): List<NotificationItem>
    fun getNotification(key: String): NotificationItem?
    suspend fun actOnNotification(
        key: String,
        action: String,
        actionIndex: Int? = null,
        replyText: String? = null
    ): Result<String>
}

class CapturedDisplayFrame(
    val pngBytes: ByteArray,
    val capturedAtMs: Long
) {
    override fun equals(other: Any?): Boolean =
        other is CapturedDisplayFrame &&
            capturedAtMs == other.capturedAtMs &&
            pngBytes.contentEquals(other.pngBytes)

    override fun hashCode(): Int = 31 * pngBytes.contentHashCode() + capturedAtMs.hashCode()
}

interface GhostDisplayController {
    val displays: StateFlow<List<GhostDisplayInfo>>
    fun isGhostModeSupported(): Boolean
    fun createDisplayForSession(
        sessionId: String,
        width: Int = 1080,
        height: Int = 2400,
        dpi: Int = 420,
        name: String? = null
    ): GhostDisplayInfo
    fun getDisplay(displayId: Int): GhostDisplayInfo?
    fun getDisplayForSession(sessionId: String): GhostDisplayInfo?
    fun destroyDisplay(displayId: Int)
    fun destroyDisplayForSession(sessionId: String)
    fun captureFrame(displayId: Int): CapturedDisplayFrame?
    fun captureFrameTimestampMs(displayId: Int): Long? = null
    fun updateActivePackage(displayId: Int, packageName: String?)
    fun attachPreviewSurface(displayId: Int, surface: Any?)
}

interface TrustEngine {
    val killSwitchActive: StateFlow<Boolean>
    val killPersistFailed: StateFlow<Boolean>
    val activeSessions: StateFlow<List<AgentSession>>
    val pendingApprovals: StateFlow<List<ApprovalRequest>>
    val approvalHistory: StateFlow<List<ApprovalRequest>>
    val denylistedPackages: StateFlow<Set<String>>

    fun createOrGetSession(
        sessionId: String?,
        agentName: String,
        clientInfo: String? = null,
        appAllowlist: Set<String> = emptySet(),
        maxSteps: Int = 200,
        maxDurationMs: Long = 1_800_000L,
        preferredDisplayId: Int? = null,
        credentialKey: String? = null,
        ghostOnly: Boolean = false
    ): AgentSession

    fun getSession(sessionId: String): AgentSession?
    fun getSessionCredentialKey(sessionId: String): String? = null
    fun getDefaultSessionBudget(): SessionBudgetDefaults = SessionBudgetDefaults()
    fun updateDefaultSessionBudget(defaults: SessionBudgetDefaults) = Unit
    fun clearCredentialRestrictions(credentialKey: String) = Unit
    fun updateSessionAction(sessionId: String, action: String?, incrementStep: Boolean = false)

    fun tryReserveStep(sessionId: String, action: String?): Boolean

    /** Monotonic generation for kill-switch activation events; used to detect kill/reset races. */
    fun killSwitchGeneration(): Long = 0L

    fun refundReservedStep(sessionId: String)

    fun markApprovalInvalidated(approvalId: String, reason: String): Boolean

    fun invalidatePendingApproval(approvalId: String, reason: String): Boolean = false

    fun getApproval(approvalId: String): ApprovalRequest? = null

    fun consumeApprovedApproval(approvalId: String, sessionId: String): Boolean = false

    fun closeSession(sessionId: String)

    fun evaluateToolCall(request: ToolExecutionRequest): PolicyEvaluation

    fun submitApproval(
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        screenshotBase64: String? = null
    ): ApprovalRequest?

    suspend fun awaitApproval(approvalId: String, timeoutMs: Long = 60_000L): ApprovalStatus

    suspend fun requestApproval(
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        screenshotBase64: String? = null,
        timeoutMs: Long = 60_000L
    ): ApprovalStatus {
        val approval = submitApproval(request, evaluation, screenshotBase64)
            ?: return ApprovalStatus.DENIED
        if (approval.status != ApprovalStatus.PENDING) return approval.status
        return awaitApproval(approval.id, timeoutMs)
    }

    fun resolveApproval(approvalId: String, approved: Boolean): Boolean

    fun triggerKillSwitch(reason: String = "User activated kill switch")
    fun resetKillSwitch()

    fun wrapUntrustedText(source: String, rawText: String): Pair<String, InjectionScanResult>
    fun scanForInjection(source: String, text: String): InjectionScanResult
    fun markSessionTainted(sessionId: String, scanResult: InjectionScanResult)

    fun addDenylistedPackage(packageName: String)
    fun removeDenylistedPackage(packageName: String)
    fun isDenylistedPackageLocked(packageName: String): Boolean = false

    fun validateBindHost(host: String)
    fun getPairingToken(): String
    fun validateBearerToken(headerOrToken: String?): Boolean

    fun validateOwnerToken(headerOrToken: String?): Boolean = false
    fun rotatePairingToken(): String
    fun issueSessionToken(sessionId: String): String =
        throw UnsupportedOperationException("Session credentials are not supported")
    fun validateSessionToken(headerOrToken: String?): String? = null
    fun revokeSessionToken(sessionId: String) = Unit
}

interface AuditRepository {
    /** Most recent entries, newest first. */
    val recentEntries: StateFlow<List<AuditEntryModel>>
    suspend fun append(entry: AuditEntryModel): AuditEntryModel
    suspend fun getEntriesForSession(sessionId: String): List<AuditEntryModel>
    suspend fun getAllSessionIds(): List<String>
    suspend fun verifyHashChain(): AuditChainVerification
    suspend fun acknowledgeChainBreak(): Boolean
    fun saveScreenshot(sessionId: String, label: String, pngBytes: ByteArray): String
    fun loadScreenshotBytes(path: String): ByteArray?
}

interface ToolExecutor {
    suspend fun executeTool(request: ToolExecutionRequest): ToolExecutionResult
}

interface ApprovalExecutionTracker {
    suspend fun awaitApprovalExecution(sessionId: String, approvalId: String, timeoutMs: Long = 10_000L): ToolExecutionResult?
}

interface SkillStorage {
    suspend fun saveSkill(skill: SkillScript)
    suspend fun loadAllSkills(): List<SkillScript>
    suspend fun deleteSkillById(skillId: String)
}

interface SkillEngine {
    val skills: StateFlow<List<SkillScript>>
    fun startRecording(sessionId: String, name: String, description: String, targetPackage: String)
    fun recordStep(
        sessionId: String,
        toolName: String,
        args: Map<String, String>,
        preScreen: ScreenTree?,
        postScreen: ScreenTree?,
        targetNode: UiNode?,
        durationMs: Long
    )
    suspend fun finishAndCompile(
        sessionId: String,
        parameterHints: Map<String, String> = emptyMap(),
        llmCallCount: Int = 1,
        baselineLlmDurationMs: Long? = null
    ): SkillScript?
    suspend fun replaySkill(
        skillId: String,
        params: Map<String, String>,
        sessionId: String,
        displayId: Int,
        executor: ToolExecutor
    ): SkillReplayResult
    suspend fun healSkill(
        skillId: String,
        failedStepIndex: Int,
        replacementSteps: List<SkillStep>
    ): SkillScript?
    suspend fun importSkillJson(json: String): SkillScript
    suspend fun exportSkillJson(skillId: String): String?
    suspend fun deleteSkill(skillId: String)
}

interface BuiltInAgentController {
    val messages: StateFlow<List<ChatMessage>>
    val isRunning: StateFlow<Boolean>
    val isListeningVoice: StateFlow<Boolean>
    val llmConfig: StateFlow<LlmConfig>
    fun updateConfig(config: LlmConfig)
    suspend fun sendUserPrompt(prompt: String, isVoice: Boolean = false)
    fun stopCurrentRun()
    fun startVoiceInput()
    fun stopVoiceInput()
}

interface ServerControl {
    val isRunning: StateFlow<Boolean>
    val bindHost: StateFlow<String>
    val port: StateFlow<Int>
    val tailscaleEnabled: StateFlow<Boolean>
    fun startServer()
    fun stopServer()
    fun setTailscaleEnabled(enabled: Boolean): Result<String>
}

interface AppContainer {
    val deviceController: DeviceController
    val screenReader: ScreenReaderProvider
    val notificationProvider: NotificationProvider
    val ghostDisplays: GhostDisplayController
    val trustEngine: TrustEngine
    val auditRepository: AuditRepository
    val skillEngine: SkillEngine
    val toolExecutor: ToolExecutor
    val builtInAgent: BuiltInAgentController
    val serverControl: ServerControl
}

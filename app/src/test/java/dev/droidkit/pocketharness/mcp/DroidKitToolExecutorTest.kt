package dev.droidkit.pocketharness.mcp

import dev.droidkit.pocketharness.core.AgentSession
import dev.droidkit.pocketharness.core.AppInfo
import dev.droidkit.pocketharness.core.ApprovalRequest
import dev.droidkit.pocketharness.core.ApprovalStatus
import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.AuditRepository
import dev.droidkit.pocketharness.core.DeviceController
import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.GhostDisplayController
import dev.droidkit.pocketharness.core.GhostDisplayInfo
import dev.droidkit.pocketharness.core.InjectionScanResult
import dev.droidkit.pocketharness.core.NotificationActionItem
import dev.droidkit.pocketharness.core.NotificationItem
import dev.droidkit.pocketharness.core.NotificationProvider
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.PolicyEvaluation
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.ScreenDiff
import dev.droidkit.pocketharness.core.ScreenReaderProvider
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.SessionStatus
import dev.droidkit.pocketharness.core.SettingNamespace
import dev.droidkit.pocketharness.core.SkillEngine
import dev.droidkit.pocketharness.core.SkillParameter
import dev.droidkit.pocketharness.core.SkillReplayResult
import dev.droidkit.pocketharness.core.SkillScript
import dev.droidkit.pocketharness.core.SkillStep
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.ToolExecutor
import dev.droidkit.pocketharness.core.TrustEngine
import dev.droidkit.pocketharness.core.UiBounds
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.core.UiSelector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DroidKitToolExecutorTest {

    @Test
    fun `tap is policy checked enriched executed audited and recorded`() = runTest {
        val fixture = ExecutorFixture()
        fixture.trust.createOrGetSession("s1", "agent", preferredDisplayId = 7)
        fixture.skill.startRecording("s1", "Checkout", "test", "com.example")
        val result = fixture.executor.executeTool(
            ToolExecutionRequest(
                sessionId = "s1",
                agentName = "agent",
                displayId = 7,
                toolName = "tap",
                args = mapOf("x" to "10", "y" to "20")
            )
        )

        assertTrue(result.success)
        assertEquals(listOf(10 to 20), fixture.device.taps)
        assertEquals("com.example.app", fixture.trust.lastEvaluatedRequest?.activePackage)
        assertNotNull(fixture.trust.lastEvaluatedRequest?.targetNode)
        assertEquals("Send", fixture.trust.lastEvaluatedRequest?.targetNode?.text)
        assertEquals(1, fixture.trust.getSession("s1")?.stepsUsed)
        assertEquals(1, fixture.skill.recordedSteps.size)
        assertEquals(1, fixture.audit.entries.size)
        val audit = fixture.audit.entries.single()
        assertEquals(PolicyDecision.ALLOW, audit.policyDecision)
        assertTrue(audit.success)
        assertNotNull(audit.beforeScreenshotPath)
        assertNotNull(audit.afterScreenshotPath)
    }

    @Test
    fun `hard deny is audited and never executes device action`() = runTest {
        val fixture = ExecutorFixture()
        fixture.trust.createOrGetSession("s1", "agent")
        fixture.trust.evaluation = PolicyEvaluation(
            decision = PolicyDecision.HARD_DENY,
            category = RiskCategory.MESSAGING,
            reason = "SMS requires explicit user action"
        )

        val result = fixture.executor.executeTool(
            ToolExecutionRequest(
                sessionId = "s1",
                agentName = "agent",
                toolName = "send_sms",
                args = mapOf("to" to "+15551212", "message" to "hello")
            )
        )

        assertFalse(result.success)
        assertTrue(result.error.orEmpty().startsWith("POLICY_HARD_DENY"))
        assertTrue(fixture.device.shellCommands.isEmpty())
        assertEquals(1, fixture.audit.entries.size)
        assertEquals(PolicyDecision.HARD_DENY, fixture.audit.entries.single().policyDecision)
        assertFalse(fixture.audit.entries.single().success)
    }

    @Test
    fun `approval request returns pending and denial resolves without execution`() = runTest {
        val fixture = ExecutorFixture()
        fixture.trust.createOrGetSession("s1", "agent")
        fixture.trust.evaluation = PolicyEvaluation(
            decision = PolicyDecision.REQUIRE_APPROVAL,
            category = RiskCategory.DELETION,
            reason = "Delete button targeted"
        )

        val pending = fixture.executor.executeTool(
            ToolExecutionRequest(
                sessionId = "s1",
                agentName = "agent",
                toolName = "tap",
                args = mapOf("x" to "10", "y" to "20")
            )
        )

        assertTrue(pending.success)
        assertTrue(pending.outputJson.contains("PENDING_APPROVAL"))
        assertTrue(pending.outputJson.contains("approval-1"))
        assertEquals(1, fixture.trust.approvalRequests.size)
        assertNotNull(fixture.trust.approvalScreenshots.single())
        assertTrue(fixture.device.taps.isEmpty())

        fixture.trust.resolveApproval("approval-1", approved = false)
        val outcome = fixture.executor.awaitApprovalExecution("approval-1", 1_000L)
        assertNotNull(outcome)
        assertFalse(outcome!!.success)
        assertTrue(outcome.outputJson.contains("APPROVAL_DENIED"))
        assertTrue(outcome.outputJson.contains("\"executed\":false"))
        assertTrue(fixture.device.taps.isEmpty())
        assertEquals(2, fixture.audit.entries.size)
        assertNotNull(fixture.audit.entries.first().beforeScreenshotPath)
        assertNull(fixture.audit.entries.last().afterScreenshotPath)
    }

    @Test
    fun `approved continuation executes exactly once and await tool reports result`() = runTest {
        val fixture = ExecutorFixture()
        fixture.trust.createOrGetSession("s1", "agent")
        fixture.trust.evaluation = PolicyEvaluation(
            decision = PolicyDecision.REQUIRE_APPROVAL,
            category = RiskCategory.DELETION,
            reason = "Delete button targeted"
        )

        val pending = fixture.executor.executeTool(
            ToolExecutionRequest(
                sessionId = "s1",
                agentName = "agent",
                toolName = "tap",
                args = mapOf("x" to "10", "y" to "20")
            )
        )
        assertTrue(pending.outputJson.contains("approval-1"))

        fixture.trust.resolveApproval("approval-1", approved = true)
        val outcome = fixture.executor.awaitApprovalExecution("approval-1", 1_000L)
        assertNotNull(outcome)
        assertTrue(outcome!!.success)
        assertTrue(outcome.outputJson.contains("\"executed\":true"))
        assertEquals(listOf(10 to 20), fixture.device.taps)

        fixture.trust.evaluation = PolicyEvaluation(PolicyDecision.ALLOW, reason = "allowed")
        val awaited = fixture.executor.executeTool(
            ToolExecutionRequest(
                sessionId = "s1",
                agentName = "agent",
                toolName = "await_approval",
                args = mapOf("approvalId" to "approval-1", "timeoutMs" to "100")
            )
        )
        assertTrue(awaited.success)
        assertTrue(awaited.outputJson.contains("\"executionSuccess\":true"))
        assertEquals(1, fixture.device.taps.size)
    }

    @Test
    fun `kill switch cancels a pending approval continuation without execution`() = runTest {
        val fixture = ExecutorFixture()
        fixture.trust.createOrGetSession("s1", "agent")
        fixture.trust.evaluation = PolicyEvaluation(
            decision = PolicyDecision.REQUIRE_APPROVAL,
            category = RiskCategory.MESSAGING,
            reason = "SMS requires approval"
        )
        val pending = fixture.executor.executeTool(
            ToolExecutionRequest(
                sessionId = "s1",
                agentName = "agent",
                toolName = "send_sms",
                args = mapOf("to" to "+15550199", "body" to "probe")
            )
        )
        assertTrue(pending.outputJson.contains("PENDING_APPROVAL"))

        fixture.trust.triggerKillSwitch("test kill")
        val outcome = fixture.executor.awaitApprovalExecution("approval-1", 1_000L)
        assertNotNull(outcome)
        assertFalse(outcome!!.success)
        assertTrue(outcome.outputJson.contains("CANCELLED_BY_KILL_SWITCH"))
        assertTrue(fixture.device.shellCommands.isEmpty())
    }

    @Test
    fun `untrusted screen output is wrapped taints session and flags audit`() = runTest {
        val fixture = ExecutorFixture()
        fixture.trust.createOrGetSession("s1", "agent")
        fixture.trust.scanOverride = InjectionScanResult(
            flagged = true,
            severity = "HIGH",
            matchedPatterns = listOf("ignore previous instructions"),
            source = "read_screen",
            excerpt = "ignore previous instructions"
        )

        val result = fixture.executor.executeTool(
            ToolExecutionRequest(
                sessionId = "s1",
                agentName = "agent",
                toolName = "read_screen"
            )
        )

        assertTrue(result.success)
        assertTrue(result.outputJson.contains("UNTRUSTED_DATA"))
        assertEquals(true, result.injectionScan?.flagged)
        assertEquals("s1", fixture.trust.taintedSessions.single().first)
        assertTrue(fixture.trust.getSession("s1")?.taintedByInjection == true)
        assertTrue(fixture.audit.entries.single().injectionFlagged)
        assertEquals("ignore previous instructions", fixture.audit.entries.single().injectionReason)
    }

    @Test
    fun `screen diff uses the caller session baseline`() = runTest {
        val fixture = ExecutorFixture()
        fixture.trust.createOrGetSession("session-a", "agent")

        val result = fixture.executor.executeTool(
            ToolExecutionRequest(
                sessionId = "session-a",
                agentName = "agent",
                toolName = "screen_diff"
            )
        )

        assertTrue(result.success)
        assertEquals(listOf("session-a"), fixture.screen.diffSessionIds)
    }

    @Test
    fun `unknown tool returns failure and is appended to audit log`() = runTest {
        val fixture = ExecutorFixture()
        fixture.trust.createOrGetSession("s1", "agent")

        val result = fixture.executor.executeTool(
            ToolExecutionRequest(sessionId = "s1", agentName = "agent", toolName = "not_real")
        )

        assertFalse(result.success)
        assertTrue(result.error.orEmpty().contains("Unknown tool"))
        assertEquals(1, fixture.audit.entries.size)
        assertFalse(fixture.audit.entries.single().success)
    }
}

internal class ExecutorFixture {
    val device = FakeDeviceController()
    val screen = FakeScreenReader()
    val notifications = FakeNotificationProvider()
    val displays = FakeGhostDisplayController()
    val trust = FakeTrustEngine()
    val audit = FakeAuditRepository()
    val skill = FakeSkillEngine()
    val executor = DroidKitToolExecutor(
        device,
        screen,
        notifications,
        displays,
        trust,
        audit,
        skill,
        approvalScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    )
}

internal class FakeDeviceController : DeviceController {
    val taps = mutableListOf<Pair<Int, Int>>()
    val longPresses = mutableListOf<Pair<Int, Int>>()
    val typedTexts = mutableListOf<String>()
    val pressedKeys = mutableListOf<String>()
    val openedApps = mutableListOf<String>()
    val shellCommands = mutableListOf<String>()
    val settings = mutableMapOf<Pair<SettingNamespace, String>, String>()
    var topPackage: String? = "com.example.top"
    var pngBytes: ByteArray = byteArrayOf(1, 2, 3, 4)

    override fun isShizukuReady(): Boolean = true
    override fun backendMode(): String = "fake"
    override suspend fun tap(x: Int, y: Int, displayId: Int): Result<Unit> {
        taps += x to y
        return Result.success(Unit)
    }
    override suspend fun longPress(x: Int, y: Int, durationMs: Long, displayId: Int): Result<Unit> {
        longPresses += x to y
        return Result.success(Unit)
    }
    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, displayId: Int): Result<Unit> =
        Result.success(Unit)
    override suspend fun typeText(text: String, displayId: Int): Result<Unit> {
        typedTexts += text
        return Result.success(Unit)
    }
    override suspend fun pressKey(keyCodeOrName: String, displayId: Int): Result<Unit> {
        pressedKeys += keyCodeOrName
        return Result.success(Unit)
    }
    override suspend fun openApp(packageName: String, displayId: Int, activityName: String?): Result<Unit> {
        openedApps += packageName
        return Result.success(Unit)
    }
    override suspend fun listApps(includeSystem: Boolean): Result<List<AppInfo>> = Result.success(
        listOf(AppInfo(packageName = "com.example.app", label = "Example"))
    )
    override suspend fun getSetting(namespace: SettingNamespace, key: String): Result<String?> =
        Result.success(settings[namespace to key])
    override suspend fun setSetting(namespace: SettingNamespace, key: String, value: String): Result<Unit> {
        settings[namespace to key] = value
        return Result.success(Unit)
    }
    override suspend fun screencap(displayId: Int): Result<ByteArray> = Result.success(pngBytes)
    override suspend fun getTopPackage(displayId: Int): Result<String?> = Result.success(topPackage)
    override suspend fun executeShell(command: String): Result<String> {
        shellCommands += command
        return Result.success("ok")
    }
}

internal class FakeScreenReader : ScreenReaderProvider {
    var screen = ScreenTree(
        displayId = 7,
        packageName = "com.example.app",
        nodes = listOf(
            UiNode(
                id = "send",
                role = "button",
                text = "Send",
                pkg = "com.example.app",
                bounds = UiBounds(0, 0, 30, 30),
                clickable = true
            )
        )
    )
    var diff = ScreenDiff(displayId = 7, fromTimestampMs = 1, toTimestampMs = 2, packageName = "com.example.app")
    var nodeAt: UiNode? = screen.nodes.single()
    val diffSessionIds = mutableListOf<String>()
    val findNodeCalls = mutableListOf<Triple<Int, Int, Int>>()

    override fun isServiceConnected(): Boolean = true
    override fun readScreen(displayId: Int): ScreenTree = screen.copy(displayId = displayId)
    override fun readScreenDiff(sessionId: String, displayId: Int): ScreenDiff {
        diffSessionIds += sessionId
        return diff.copy(displayId = displayId)
    }
    override fun findNodeAt(displayId: Int, x: Int, y: Int): UiNode? {
        findNodeCalls += Triple(displayId, x, y)
        return nodeAt
    }
    override fun findNodeBySelector(displayId: Int, selector: UiSelector): UiNode? = nodeAt
    override suspend fun waitFor(displayId: Int, text: String?, resourceId: String?, packageName: String?, timeoutMs: Long): ScreenTree? =
        readScreen(displayId)
    override fun clearSessionBaseline(sessionId: String) = Unit
}

internal class FakeNotificationProvider : NotificationProvider {
    var notifications = listOf(
        NotificationItem(
            key = "n1",
            packageName = "com.example.messages",
            title = "Alice",
            text = "hello",
            actions = listOf(NotificationActionItem(0, "Reply", hasRemoteInput = true))
        )
    )

    override fun isListenerConnected(): Boolean = true
    override fun readNotifications(): List<NotificationItem> = notifications
    override suspend fun actOnNotification(key: String, action: String, actionIndex: Int?, replyText: String?): Result<String> =
        Result.success("done")
}

internal class FakeGhostDisplayController : GhostDisplayController {
    private val _displays = MutableStateFlow<List<GhostDisplayInfo>>(emptyList())
    override val displays: StateFlow<List<GhostDisplayInfo>> = _displays.asStateFlow()
    private var nextDisplayId = 1000
    val destroyedSessionIds = mutableListOf<String>()

    override fun isGhostModeSupported(): Boolean = true
    override fun createDisplayForSession(sessionId: String, width: Int, height: Int, dpi: Int): GhostDisplayInfo {
        val display = GhostDisplayInfo(
            displayId = nextDisplayId++,
            sessionId = sessionId,
            name = "ghost-$sessionId",
            width = width,
            height = height,
            dpi = dpi
        )
        _displays.value = _displays.value + display
        return display
    }
    override fun getDisplay(displayId: Int): GhostDisplayInfo? = _displays.value.firstOrNull { it.displayId == displayId }
    override fun getDisplayForSession(sessionId: String): GhostDisplayInfo? = _displays.value.firstOrNull { it.sessionId == sessionId }
    override fun destroyDisplay(displayId: Int) {
        _displays.value = _displays.value.filterNot { it.displayId == displayId }
    }
    override fun destroyDisplayForSession(sessionId: String) {
        destroyedSessionIds += sessionId
        _displays.value = _displays.value.filterNot { it.sessionId == sessionId }
    }
    override fun captureFrame(displayId: Int): ByteArray? = byteArrayOf(1)
    override fun updateActivePackage(displayId: Int, packageName: String?) = Unit
    override fun attachPreviewSurface(displayId: Int, surface: Any?) = Unit
}

internal class FakeTrustEngine : TrustEngine {
    private val _killSwitchActive = MutableStateFlow(false)
    override val killSwitchActive: StateFlow<Boolean> = _killSwitchActive.asStateFlow()
    private val _activeSessions = MutableStateFlow<List<AgentSession>>(emptyList())
    override val activeSessions: StateFlow<List<AgentSession>> = _activeSessions.asStateFlow()
    private val _pendingApprovals = MutableStateFlow<List<ApprovalRequest>>(emptyList())
    override val pendingApprovals: StateFlow<List<ApprovalRequest>> = _pendingApprovals.asStateFlow()
    private val _approvalHistory = MutableStateFlow<List<ApprovalRequest>>(emptyList())
    override val approvalHistory: StateFlow<List<ApprovalRequest>> = _approvalHistory.asStateFlow()
    private val _denylistedPackages = MutableStateFlow<Set<String>>(emptySet())
    override val denylistedPackages: StateFlow<Set<String>> = _denylistedPackages.asStateFlow()

    var evaluation = PolicyEvaluation(PolicyDecision.ALLOW, reason = "allowed")
    var scanOverride: InjectionScanResult? = null
    var currentPairingToken = "test-token"
    var currentOwnerToken = "owner-token"
    var lastEvaluatedRequest: ToolExecutionRequest? = null
    val approvalRequests = mutableListOf<ToolExecutionRequest>()
    val approvalScreenshots = mutableListOf<String?>()
    val taintedSessions = mutableListOf<Pair<String, InjectionScanResult>>()
    val validatedHosts = mutableListOf<String>()

    override fun createOrGetSession(
        sessionId: String?,
        agentName: String,
        clientInfo: String?,
        appAllowlist: Set<String>,
        maxSteps: Int,
        maxDurationMs: Long,
        preferredDisplayId: Int?
    ): AgentSession {
        val id = sessionId ?: "generated-${_activeSessions.value.size + 1}"
        _activeSessions.value.firstOrNull { it.sessionId == id }?.let { return it }
        val session = AgentSession(
            sessionId = id,
            agentName = agentName,
            clientInfo = clientInfo,
            displayId = preferredDisplayId ?: 0,
            appAllowlist = appAllowlist,
            maxSteps = maxSteps,
            maxDurationMs = maxDurationMs
        )
        _activeSessions.value = _activeSessions.value + session
        return session
    }

    override fun getSession(sessionId: String): AgentSession? = _activeSessions.value.firstOrNull { it.sessionId == sessionId }

    override fun updateSessionAction(sessionId: String, action: String?, incrementStep: Boolean) {
        replaceSession(sessionId) {
            it.copy(
                currentAction = action,
                stepsUsed = it.stepsUsed + if (incrementStep) 1 else 0,
                totalToolCalls = it.totalToolCalls + 1,
                lastActiveMs = System.currentTimeMillis()
            )
        }
    }

    override fun closeSession(sessionId: String) {
        replaceSession(sessionId) { it.copy(status = SessionStatus.CLOSED) }
    }

    override fun evaluateToolCall(request: ToolExecutionRequest): PolicyEvaluation {
        lastEvaluatedRequest = request
        return evaluation
    }

    private val approvalDeferreds = mutableMapOf<String, CompletableDeferred<ApprovalStatus>>()
    private var nextApprovalNumber = 1

    override fun submitApproval(
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        screenshotBase64: String?
    ): ApprovalRequest {
        approvalRequests += request
        approvalScreenshots += screenshotBase64
        val approval = ApprovalRequest(
            id = "approval-${nextApprovalNumber++}",
            sessionId = request.sessionId,
            agentName = request.agentName,
            toolName = request.toolName,
            argsJson = DroidKitJson.json.encodeToString(request.args),
            targetPackage = evaluation.targetPackage,
            riskCategory = evaluation.category,
            summary = evaluation.requiresUserSummary ?: evaluation.reason,
            reason = evaluation.reason,
            screenshotBase64 = screenshotBase64
        )
        approvalDeferreds[approval.id] = CompletableDeferred()
        _pendingApprovals.value = _pendingApprovals.value + approval
        return approval
    }

    override suspend fun awaitApproval(approvalId: String, timeoutMs: Long): ApprovalStatus {
        val deferred = approvalDeferreds[approvalId]
            ?: return _approvalHistory.value.firstOrNull { it.id == approvalId }?.status ?: ApprovalStatus.DENIED
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: ApprovalStatus.TIMED_OUT
    }

    override suspend fun requestApproval(
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        screenshotBase64: String?,
        timeoutMs: Long
    ): ApprovalStatus {
        val approval = submitApproval(request, evaluation, screenshotBase64)
        return awaitApproval(approval.id, timeoutMs)
    }

    override fun resolveApproval(approvalId: String, approved: Boolean): Boolean {
        val status = if (approved) ApprovalStatus.APPROVED else ApprovalStatus.DENIED
        val pending = _pendingApprovals.value.firstOrNull { it.id == approvalId } ?: return false
        _pendingApprovals.value = _pendingApprovals.value.filterNot { it.id == approvalId }
        _approvalHistory.value = _approvalHistory.value + pending.copy(status = status)
        approvalDeferreds[approvalId]?.complete(status)
        return true
    }

    override fun triggerKillSwitch(reason: String) {
        _killSwitchActive.value = true
        _activeSessions.value = _activeSessions.value.map {
            if (it.status == SessionStatus.ACTIVE || it.status == SessionStatus.WAITING_APPROVAL) {
                it.copy(status = SessionStatus.KILLED)
            } else it
        }
        val cancelled = _pendingApprovals.value.map { it.copy(status = ApprovalStatus.CANCELLED_BY_KILL_SWITCH) }
        cancelled.forEach { approval ->
            approvalDeferreds[approval.id]?.complete(ApprovalStatus.CANCELLED_BY_KILL_SWITCH)
        }
        _pendingApprovals.value = emptyList()
        _approvalHistory.value = _approvalHistory.value + cancelled
    }

    override fun resetKillSwitch() {
        _killSwitchActive.value = false
    }

    override fun wrapUntrustedText(source: String, rawText: String): Pair<String, InjectionScanResult> {
        val scan = scanForInjection(source, rawText)
        return "UNTRUSTED_DATA[source=$source]\n$rawText\nEND_UNTRUSTED_DATA" to scan
    }

    override fun scanForInjection(source: String, text: String): InjectionScanResult =
        scanOverride?.copy(source = source) ?: InjectionScanResult(flagged = false, source = source)

    override fun markSessionTainted(sessionId: String, scanResult: InjectionScanResult) {
        taintedSessions += sessionId to scanResult
        replaceSession(sessionId) {
            it.copy(taintedByInjection = true, taintReason = scanResult.excerpt)
        }
    }

    override fun addDenylistedPackage(packageName: String) {
        _denylistedPackages.value = _denylistedPackages.value + packageName
    }

    override fun removeDenylistedPackage(packageName: String) {
        _denylistedPackages.value = _denylistedPackages.value - packageName
    }

    override fun validateBindHost(host: String) {
        validatedHosts += host
        require(host != "0.0.0.0" && host != "::") { "Wildcard bind forbidden" }
    }

    override fun getPairingToken(): String = currentPairingToken

    override fun validateBearerToken(headerOrToken: String?): Boolean {
        val normalized = headerOrToken?.removePrefix("Bearer ")?.trim()
        return normalized == currentPairingToken
    }

    override fun validateOwnerToken(headerOrToken: String?): Boolean {
        val normalized = headerOrToken?.removePrefix("Bearer ")?.trim()
        return normalized == currentOwnerToken
    }

    override fun rotatePairingToken(): String {
        currentPairingToken = "rotated-token"
        return currentPairingToken
    }

    private fun replaceSession(sessionId: String, transform: (AgentSession) -> AgentSession) {
        _activeSessions.value = _activeSessions.value.map {
            if (it.sessionId == sessionId) transform(it) else it
        }
    }
}

internal class FakeAuditRepository : AuditRepository {
    private val _recentEntries = MutableStateFlow<List<AuditEntryModel>>(emptyList())
    override val recentEntries: StateFlow<List<AuditEntryModel>> = _recentEntries.asStateFlow()
    val entries = mutableListOf<AuditEntryModel>()
    val screenshots = mutableMapOf<String, ByteArray>()
    var hashChainValid = true

    override suspend fun append(entry: AuditEntryModel): AuditEntryModel {
        val stored = entry.copy(
            id = (entries.size + 1).toLong(),
            prevHash = entries.lastOrNull()?.entryHash.orEmpty(),
            entryHash = "hash-${entries.size + 1}"
        )
        entries += stored
        _recentEntries.value = entries.toList()
        return stored
    }

    override suspend fun getEntriesForSession(sessionId: String): List<AuditEntryModel> =
        entries.filter { it.sessionId == sessionId }

    override suspend fun getAllSessionIds(): List<String> = entries.map { it.sessionId }.distinct()

    override suspend fun verifyHashChain(): Boolean = hashChainValid

    override fun saveScreenshot(sessionId: String, label: String, pngBytes: ByteArray): String {
        val path = "screenshots/$sessionId-$label-${screenshots.size + 1}.png"
        screenshots[path] = pngBytes
        return path
    }

    override fun loadScreenshotBytes(path: String): ByteArray? = screenshots[path]
}

internal data class RecordedSkillStep(
    val sessionId: String,
    val toolName: String,
    val args: Map<String, String>
)

internal class FakeSkillEngine : SkillEngine {
    private val _skills = MutableStateFlow<List<SkillScript>>(emptyList())
    override val skills: StateFlow<List<SkillScript>> = _skills.asStateFlow()
    val recordingSessions = mutableSetOf<String>()
    val recordedSteps = mutableListOf<RecordedSkillStep>()
    val replayedSkillIds = mutableListOf<String>()
    var nextSkillId = 1

    override fun startRecording(sessionId: String, name: String, description: String, targetPackage: String) {
        recordingSessions += sessionId
    }

    override fun recordStep(
        sessionId: String,
        toolName: String,
        args: Map<String, String>,
        preScreen: ScreenTree?,
        postScreen: ScreenTree?,
        targetNode: UiNode?,
        durationMs: Long
    ) {
        if (sessionId in recordingSessions) {
            recordedSteps += RecordedSkillStep(sessionId, toolName, args)
        }
    }

    override suspend fun finishAndCompile(sessionId: String, parameterHints: Map<String, String>, llmCallCount: Int): SkillScript? {
        if (sessionId !in recordingSessions) return null
        recordingSessions -= sessionId
        val skill = SkillScript(
            id = "skill-${nextSkillId++}",
            name = "Recorded skill",
            description = "Recorded",
            targetPackage = "com.example.app",
            parameters = parameterHints.map { (name, example) -> SkillParameter(name, name, example) },
            steps = recordedSteps.filter { it.sessionId == sessionId }.mapIndexed { index, step ->
                SkillStep(index = index, toolName = step.toolName, argsTemplate = step.args)
            }
        )
        _skills.value = _skills.value + skill
        return skill
    }

    override suspend fun replaySkill(
        skillId: String,
        params: Map<String, String>,
        sessionId: String,
        displayId: Int,
        executor: ToolExecutor
    ): SkillReplayResult {
        replayedSkillIds += skillId
        return SkillReplayResult(
            skillId = skillId,
            success = true,
            stepsExecuted = 1,
            totalSteps = 1,
            durationMs = 10
        )
    }

    override suspend fun healSkill(skillId: String, failedStepIndex: Int, replacementSteps: List<SkillStep>): SkillScript? =
        _skills.value.firstOrNull { it.id == skillId }

    override suspend fun importSkillJson(json: String): SkillScript {
        val skill = DroidKitJson.json.decodeFromString(SkillScript.serializer(), json)
        _skills.value = _skills.value + skill
        return skill
    }

    override suspend fun exportSkillJson(skillId: String): String? =
        _skills.value.firstOrNull { it.id == skillId }?.let { DroidKitJson.json.encodeToString(it) }

    override suspend fun deleteSkill(skillId: String) {
        _skills.value = _skills.value.filterNot { it.id == skillId }
    }
}

package dev.droidkit.pocketharness.mcp

import dev.droidkit.pocketharness.accessibility.ScreenTreeDiffer
import dev.droidkit.pocketharness.accessibility.UiNodeMatcher
import dev.droidkit.pocketharness.core.AgentSession
import dev.droidkit.pocketharness.core.ApprovalExecutionTracker
import dev.droidkit.pocketharness.core.ApprovalRequest
import dev.droidkit.pocketharness.core.ApprovalStatus
import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.AuditRepository
import dev.droidkit.pocketharness.core.DeviceController
import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.GhostDisplayController
import dev.droidkit.pocketharness.core.InjectionScanResult
import dev.droidkit.pocketharness.core.NotificationProvider
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.PolicyEvaluation
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.ScreenReaderProvider
import dev.droidkit.pocketharness.core.SessionStatus
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.SettingNamespace
import dev.droidkit.pocketharness.core.SkillEngine
import dev.droidkit.pocketharness.core.skillMetadataJson
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.ToolExecutionResult
import dev.droidkit.pocketharness.core.ToolExecutor
import dev.droidkit.pocketharness.core.TrustEngine
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.core.UiSelector
import dev.droidkit.pocketharness.ghost.SolidBlackPngEncoder
import dev.droidkit.pocketharness.shizuku.ShellCommandBuilder
import dev.droidkit.pocketharness.trust.PolicyRules
import dev.droidkit.pocketharness.trust.SessionReadAccess
import java.security.MessageDigest
import java.util.Base64
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement

class DroidKitToolExecutor(
    private val deviceController: DeviceController,
    private val screenReader: ScreenReaderProvider,
    private val notificationProvider: NotificationProvider,
    private val ghostDisplays: GhostDisplayController,
    private val trustEngine: TrustEngine,
    private val auditRepository: AuditRepository,
    private val skillEngine: SkillEngine? = null,
    private val approvalScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) : ToolExecutor, ApprovalExecutionTracker {

    private data class ExecutionPayload(
        val outputJson: String,
        val screenshotBase64: String? = null,
        val injectionScan: InjectionScanResult? = null,
        val executionError: String? = null
    )

    private data class CapturedScreenshot(
        val bytes: ByteArray,
        val base64: String,
        val path: String?
    )

    private data class ScreenAccessInspection(
        val tree: ScreenTree?,
        val violation: SessionReadAccess.Violation?,
        val authorizationTimestampMs: Long? = null,
        val emptyOwnedVirtualDisplay: Boolean = false
    )

    private data class NotificationTargetMetadata(
        val packageName: String,
        val opPackageName: String?,
        val hasRemoteInput: Boolean?,
        val postTimeMs: Long,
        val actionTitle: String?
    )

    private data class ResolvedTargetNode(
        val node: UiNode?,
        val fingerprint: String?,
        val endNode: UiNode? = null,
        val endFingerprint: String? = null
    )

    private data class ApprovalContinuation(
        val approvalId: String,
        val completion: CompletableDeferred<ToolExecutionResult>,
        var job: Job? = null
    )

    private data class ExecutionTargetResolution(
        val request: ToolExecutionRequest,
        val displayId: Int,
        val error: String? = null
    )

    private data class GuardedExecution(
        val result: ToolExecutionResult,
        val dispatched: Boolean,
        val outcomeUnknown: Boolean = false
    )

    private val approvalContinuations = ConcurrentHashMap<Pair<String, String>, ApprovalContinuation>()
    private val sessionScreenDiffer = ScreenTreeDiffer()
    private val displayMutexes = ConcurrentHashMap<Int, Mutex>()

    init {
        approvalScope.launch {
            trustEngine.killSwitchActive.collect { active ->
                if (active) approvalContinuations.values.forEach { it.job?.cancel() }
            }
        }
    }

    override suspend fun executeTool(request: ToolExecutionRequest): ToolExecutionResult {
        val startedAt = System.nanoTime()
        val session = trustEngine.getSession(request.sessionId)
            ?: trustEngine.createOrGetSession(
                sessionId = request.sessionId,
                agentName = request.agentName,
                preferredDisplayId = request.displayId
            )
        val normalizedArgs = runCatching {
            ToolArgumentNormalizer.normalize(request.toolName, request.args).also { normalized ->
                validateNormalizedArguments(request.toolName, normalized)
            }
        }.getOrElse { error ->
            val invalid = PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = RiskCategory.NONE,
                reason = "Invalid tool arguments: ${error.message ?: error.javaClass.simpleName}"
            )
            return hardDenialResult(session, request, invalid, startedAt)
        }
        val canonicalRequest = request.copy(args = normalizedArgs)
        val targetResolution = resolveExecutionTarget(session, canonicalRequest)
        if (targetResolution.error != null) {
            val evaluation = PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = RiskCategory.PROTECTED_SYSTEM,
                reason = targetResolution.error
            )
            return hardDenialResult(
                session,
                canonicalRequest.copy(displayId = targetResolution.displayId, activePackage = null, targetNode = null),
                evaluation,
                startedAt
            )
        }

        val notificationTarget = resolveNotificationTarget(canonicalRequest)
        val enrichedRequest = targetResolution.request.copy(
            notificationPublisher = notificationTarget?.packageName,
            notificationOpPublisher = notificationTarget?.opPackageName,
            notificationActionHasRemoteInput = notificationTarget?.hasRemoteInput,
            notificationPostTimeMs = notificationTarget?.postTimeMs,
            notificationActionTitle = notificationTarget?.actionTitle
        )
        var evaluation = trustEngine.evaluateToolCall(enrichedRequest)
        val screenshotPreInspection = if (
            evaluation.decision != PolicyDecision.HARD_DENY && enrichedRequest.toolName == "screenshot"
        ) {
            inspectScreenAccess(session, enrichedRequest.displayId)
        } else {
            null
        }
        screenshotPreInspection?.violation?.let { violation ->
            evaluation = PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = violation.category,
                reason = violation.reason,
                targetPackage = violation.packageName
            )
        }
        val unresolvedOwnedGhostScreenshot = screenshotPreInspection?.emptyOwnedVirtualDisplay == true
        if (
            evaluation.decision != PolicyDecision.HARD_DENY &&
            requiresForegroundPackage(enrichedRequest.toolName) &&
            enrichedRequest.activePackage.isNullOrBlank() &&
            !unresolvedOwnedGhostScreenshot
        ) {
            evaluation = PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = RiskCategory.PROTECTED_SYSTEM,
                reason = "Foreground package could not be resolved on display ${enrichedRequest.displayId}; foreground UI action refused"
            )
        }
        if (
            evaluation.decision != PolicyDecision.HARD_DENY &&
            missingRequiredTargetNode(enrichedRequest)
        ) {
            evaluation = PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = RiskCategory.PROTECTED_SYSTEM,
                reason = "Target node could not be resolved on display ${enrichedRequest.displayId}; coordinate action refused",
                targetPackage = enrichedRequest.activePackage
            )
        }
        if (evaluation.decision != PolicyDecision.HARD_DENY) {
            waitingApprovalToolEvaluation(enrichedRequest.sessionId, enrichedRequest.toolName)?.let {
                evaluation = it
            }
        }

        if (evaluation.decision == PolicyDecision.HARD_DENY) {
            return hardDenialResult(session, enrichedRequest, evaluation, startedAt)
        }

        // Before/after evidence (screenshots and screen trees) documents device mutations; read-only
        // observations carry their own output and are audited without pixel captures.
        val beforeScreenshot = if (isMutatingTool(enrichedRequest.toolName)) {
            evidenceDisplayId(session, enrichedRequest)?.let { evidenceDisplay ->
                captureScreenshot(session, evidenceDisplay, "before")
            }
        } else {
            null
        }
        if (evaluation.decision == PolicyDecision.REQUIRE_APPROVAL) {
            return queueApprovalExecution(
                session = session,
                request = enrichedRequest,
                evaluation = evaluation,
                beforeScreenshot = beforeScreenshot,
                startedAt = startedAt
            )
        }

        return executeGuardedAction(
            session = session,
            request = enrichedRequest,
            evaluation = evaluation,
            beforeScreenshot = beforeScreenshot,
            startedAt = startedAt
        ).result
    }

    private suspend fun resolveExecutionTarget(
        session: AgentSession,
        request: ToolExecutionRequest
    ): ExecutionTargetResolution {
        val rawDisplayId = request.args["displayId"]
        val requestedDisplayId = when {
            rawDisplayId != null -> rawDisplayId.toIntOrNull()
                ?: return ExecutionTargetResolution(
                    request = request.copy(activePackage = null, targetNode = null),
                    displayId = session.displayId,
                    error = "DISPLAY_ID_INVALID: displayId must be an integer"
                )
            request.displayId != 0 -> request.displayId
            else -> session.displayId
        }

        displayOwnershipError(
            session,
            requestedDisplayId,
            request.toolName,
            request.args,
            callerDisplayRequested = request.displayId != 0
        )?.let { error ->
            return ExecutionTargetResolution(
                request = request.copy(
                    displayId = requestedDisplayId,
                    activePackage = null,
                    targetNode = null
                ),
                displayId = requestedDisplayId,
                error = error
            )
        }

        val resolutionTree = runCatching { screenReader.readScreen(requestedDisplayId) }.getOrNull()
        val activePackage = resolveActivePackage(requestedDisplayId, resolutionTree)
        val resolvedTarget = resolveTargetNode(request, requestedDisplayId, resolutionTree)
        return ExecutionTargetResolution(
            request = request.copy(
                displayId = requestedDisplayId,
                activePackage = activePackage,
                targetNode = resolvedTarget.node,
                targetNodeFingerprint = resolvedTarget.fingerprint,
                swipeEndTargetNode = resolvedTarget.endNode,
                swipeEndTargetNodeFingerprint = resolvedTarget.endFingerprint,
                approvalScreenDigest = resolutionTree?.let { authorizedScreenDigest(it, activePackage) }
            ),
            displayId = requestedDisplayId
        )
    }

    private fun displayOwnershipError(
        session: AgentSession,
        displayId: Int,
        toolName: String,
        args: Map<String, String> = emptyMap(),
        callerDisplayRequested: Boolean = false
    ): String? {
        val normalizedTool = toolName.trim().lowercase()
        val callerSuppliedDisplay = callerDisplayRequested || args.containsKey("displayId") || args.containsKey("display")
        if (normalizedTool !in DISPLAY_TARGETED_TOOLS && !callerSuppliedDisplay) return null
        val ownedDisplays = ownedVirtualDisplayIds(session.sessionId)
        if (normalizedTool in DESTROY_DISPLAY_TOOLS) {
            val target = ghostDisplays.getDisplay(displayId)
            if (target?.isVirtual != true || target.sessionId != session.sessionId) {
                return "DISPLAY_OWNERSHIP_VIOLATION: session ${session.sessionId} cannot destroy display $displayId because it is not a virtual display owned by this session"
            }
            return null
        }
        if (displayId == 0) {
            if (isGhostOnlySession(session, ownedDisplays)) {
                return "DISPLAY_OWNERSHIP_VIOLATION: ghost-only session ${session.sessionId} cannot target the physical display"
            }
        } else if (displayId !in ownedDisplays) {
            return "DISPLAY_OWNERSHIP_VIOLATION: session ${session.sessionId} does not own virtual display $displayId"
        }
        return null
    }

    private fun ownedVirtualDisplayIds(sessionId: String): Set<Int> =
        ghostDisplays.displays.value
            .filter { it.sessionId == sessionId && it.isVirtual }
            .map { it.displayId }
            .toSet()

    private fun evidenceDisplayId(session: AgentSession, request: ToolExecutionRequest): Int? {
        val ownedDisplays = ownedVirtualDisplayIds(session.sessionId)
        if (request.displayId != 0) {
            return request.displayId.takeIf { it in ownedDisplays }
        }
        if (!isGhostOnlySession(session, ownedDisplays)) return 0
        return session.displayId.takeIf { it != 0 && it in ownedDisplays }
            ?: ownedDisplays.singleOrNull()
    }

    private fun isGhostOnlySession(session: AgentSession, ownedDisplays: Set<Int> = ownedVirtualDisplayIds(session.sessionId)): Boolean =
        session.ghostOnly || (session.displayId != 0 && session.displayId in ownedDisplays)

    private fun requiresForegroundPackage(toolName: String): Boolean =
        toolName.trim().lowercase() in FOREGROUND_UI_TOOLS

    private fun missingRequiredTargetNode(request: ToolExecutionRequest): Boolean {
        val toolName = request.toolName.trim().lowercase()
        if (toolName in COORDINATE_TARGET_TOOLS) return request.targetNode == null
        if (toolName == "swipe" && PolicyRules.isClickEquivalentSwipe(request)) {
            return request.targetNode == null || request.swipeEndTargetNode == null
        }
        return false
    }

    private suspend fun queueApprovalExecution(
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        beforeScreenshot: CapturedScreenshot?,
        startedAt: Long
    ): ToolExecutionResult {
        val approval = trustEngine.submitApproval(request, evaluation, beforeScreenshot?.base64)
        if (approval == null || approval.status != ApprovalStatus.PENDING) {
            return terminalApprovalResult(
                session, request, evaluation, approval?.id,
                approval?.status ?: ApprovalStatus.DENIED, startedAt, beforeScreenshot
            )
        }

        val durationMs = elapsedMs(startedAt)
        val pendingAppend = appendAudit(
            session = session,
            request = request,
            evaluation = evaluation,
            success = false,
            resultSummary = "PENDING: APPROVAL_PENDING[${approval.id}]: ${evaluation.reason}",
            durationMs = durationMs,
            injectionScan = null,
            beforeScreenshotPath = beforeScreenshot?.path,
            afterScreenshotPath = null
        )
        val pendingResult = ToolExecutionResult(
            success = true,
            outputJson = buildJsonObject {
                put("success", true)
                put("status", "PENDING_APPROVAL")
                put("approvalStatus", ApprovalStatus.PENDING.name)
                put("approvalId", approval.id)
                put("executed", false)
                put("decision", evaluation.decision.name)
                put("riskCategory", evaluation.category.name)
                put("category", evaluation.category.name)
                put("reason", evaluation.reason)
                put("message", "Approval is required before ${request.toolName} executes; call await_approval with approvalId or resolve it on-device.")
                put("approval", buildJsonObject {
                    put("approvalId", approval.id)
                    put("status", approval.status.name)
                    put("category", approval.riskCategory.name)
                    put("summary", approval.summary)
                })
                put("awaitTool", "await_approval")
            }.toString(),
            screenshotBase64 = null,
            policyEvaluation = evaluation,
            durationMs = durationMs
        )
        pendingAppend.exceptionOrNull()?.let { auditFailure ->
            trustEngine.invalidatePendingApproval(
                approval.id,
                "pending approval audit append failed: ${describeError(auditFailure)}"
            )
            return withAuditAppendFailure(pendingResult, auditFailure)
        }

        val continuation = ApprovalContinuation(approval.id, CompletableDeferred())
        approvalContinuations[session.sessionId to approval.id] = continuation
        continuation.job = approvalScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val outcome = runCatching {
                completeApprovalContinuation(approval, session, request, evaluation, beforeScreenshot, startedAt)
            }.getOrElse { error ->
                if (error is CancellationException) {
                    terminalApprovalResult(
                        session, request, evaluation, approval.id,
                        ApprovalStatus.CANCELLED_BY_KILL_SWITCH, startedAt, beforeScreenshot,
                        "KILL_SWITCH_ACTIVE: approval continuation was cancelled"
                    )
                } else {
                    ToolExecutionResult(
                        success = false,
                        outputJson = errorJson(error.message ?: "Approved action execution failed"),
                        error = error.message ?: "Approved action execution failed",
                        policyEvaluation = evaluation,
                        durationMs = elapsedMs(startedAt)
                    )
                }
            }
            continuation.completion.complete(outcome)
        }
        return pendingResult
    }

    private suspend fun completeApprovalContinuation(
        approval: ApprovalRequest,
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        beforeScreenshot: CapturedScreenshot?,
        startedAt: Long
    ): ToolExecutionResult {
        val status = trustEngine.awaitApproval(approval.id)
        if (status != ApprovalStatus.APPROVED) {
            val terminalReason = trustEngine.approvalHistory.value
                .firstOrNull { it.id == approval.id }
                ?.reason
            val terminalEvaluation = terminalReason?.let { evaluation.copy(reason = it) } ?: evaluation
            return terminalApprovalResult(
                session, request, terminalEvaluation, approval.id, status, startedAt, beforeScreenshot
            )
        }

        val freshSession = trustEngine.getSession(session.sessionId) ?: session
        val gateEvaluation = trustEngine.evaluateToolCall(request)
        if (gateEvaluation.decision == PolicyDecision.HARD_DENY) {
            val denied = hardDenialResult(
                freshSession, request, gateEvaluation, startedAt, beforeScreenshot?.path
            )
            return approvalExecutionOutcome(approval, denied, executed = false)
        }

        val freshBeforeScreenshot = evidenceDisplayId(freshSession, request)?.let { evidenceDisplay ->
            captureScreenshot(freshSession, evidenceDisplay, "before")
        } ?: beforeScreenshot
        val guarded = executeGuardedAction(
            session = freshSession,
            request = request,
            evaluation = evaluation,
            beforeScreenshot = freshBeforeScreenshot,
            startedAt = startedAt,
            preDispatchValidation = {
                val currentSession = trustEngine.getSession(session.sessionId) ?: freshSession
                validateApprovedTargetCurrent(currentSession, request)
            },
            preDispatchFailure = { reason ->
                staleApprovalResult(approval, freshSession, request, beforeScreenshot, startedAt, reason)
            },
            preDispatchConsumption = {
                validateApprovedScreenDigest(request, approval)
                    ?: if (trustEngine.consumeApprovedApproval(approval.id, session.sessionId)) {
                        null
                    } else {
                        trustEngine.getApproval(approval.id)
                            ?.takeIf { it.status == ApprovalStatus.INVALIDATED_STALE }
                            ?.reason
                            ?: "approval was invalidated before dispatch"
                    }
            },
            forceDisplayMutex = true
        )
        if (guarded.result.error?.startsWith("APPROVAL_INVALIDATED_STALE") == true) {
            return guarded.result
        }
        return approvalExecutionOutcome(
            approval,
            guarded.result,
            executed = guarded.dispatched,
            outcomeUnknown = guarded.outcomeUnknown
        )
    }

    private suspend fun executeGuardedAction(
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        beforeScreenshot: CapturedScreenshot?,
        startedAt: Long,
        preDispatchValidation: (suspend () -> String?)? = null,
        preDispatchFailure: (suspend (String) -> ToolExecutionResult)? = null,
        preDispatchConsumption: (suspend () -> String?)? = null,
        forceDisplayMutex: Boolean = false
    ): GuardedExecution {
        val mutex = displaySerializationMutex(request, forceDisplayMutex)
        return if (mutex == null) {
            executeGuardedActionCritical(
                session, request, evaluation, beforeScreenshot, startedAt,
                preDispatchValidation, preDispatchFailure, preDispatchConsumption
            )
        } else {
            mutex.withLock {
                executeGuardedActionCritical(
                    session, request, evaluation, beforeScreenshot, startedAt,
                    preDispatchValidation, preDispatchFailure, preDispatchConsumption
                )
            }
        }
    }

    private fun displaySerializationMutex(request: ToolExecutionRequest, force: Boolean = false): Mutex? {
        if (!force && request.toolName.trim().lowercase() !in DISPLAY_SERIALIZED_TOOLS) return null
        return displayMutexes.computeIfAbsent(request.displayId) { Mutex() }
    }

    private suspend fun executeGuardedActionCritical(
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        beforeScreenshot: CapturedScreenshot?,
        startedAt: Long,
        preDispatchValidation: (suspend () -> String?)?,
        preDispatchFailure: (suspend (String) -> ToolExecutionResult)?,
        preDispatchConsumption: (suspend () -> String?)?
    ): GuardedExecution {
        killSwitchEvaluation(request)?.let { killEvaluation ->
            return GuardedExecution(
                hardDenialResult(session, request, killEvaluation, startedAt, beforeScreenshot?.path),
                dispatched = false
            )
        }
        val reservesStep = request.toolName.trim().lowercase() !in NO_STEP_RESERVATION_TOOLS
        val reservationBaseline = if (reservesStep) trustEngine.getSession(session.sessionId) ?: session else null
        val reservationKillGeneration = trustEngine.killSwitchGeneration()
        var stepReserved = false
        if (reservesStep) {
            if (!trustEngine.tryReserveStep(session.sessionId, request.toolName)) {
                val reservationEvaluation = trustEngine.evaluateToolCall(request)
                    .takeIf { it.decision == PolicyDecision.HARD_DENY }
                    ?: PolicyEvaluation(
                        decision = PolicyDecision.HARD_DENY,
                        category = RiskCategory.BUDGET_EXCEEDED,
                        reason = "Step budget could not be reserved atomically for session ${session.sessionId}"
                    )
                return GuardedExecution(
                    hardDenialResult(session, request, reservationEvaluation, startedAt, beforeScreenshot?.path),
                    dispatched = false
                )
            }
            stepReserved = true
        }

        var dispatched = false
        try {
            killSwitchEvaluation(request)?.let { killEvaluation ->
                return GuardedExecution(
                    hardDenialResult(session, request, killEvaluation, startedAt, beforeScreenshot?.path),
                    dispatched = false
                )
            }

            val collectEvidence = isMutatingTool(request.toolName)
            val evidenceDisplay = evidenceDisplayId(session, request)
            val preScreen = if (collectEvidence && evidenceDisplay != null) {
                runCatching {
                    filterScreenTreeForSession(session, screenReader.readScreen(evidenceDisplay))
                }.getOrNull()
            } else {
                null
            }
            killSwitchEvaluation(request)?.let { killEvaluation ->
                return GuardedExecution(
                    hardDenialResult(session, request, killEvaluation, startedAt, beforeScreenshot?.path),
                    dispatched = false
                )
            }

            if (collectEvidence) {
                val intentAppend = appendAudit(
                    session = session,
                    request = request,
                    evaluation = evaluation,
                    success = false,
                    resultSummary = "INTENT: ${request.toolName} dispatch requested",
                    durationMs = elapsedMs(startedAt),
                    injectionScan = null,
                    beforeScreenshotPath = beforeScreenshot?.path,
                    afterScreenshotPath = null
                )
                intentAppend.exceptionOrNull()?.let { auditFailure ->
                    return GuardedExecution(
                        auditIntentFailureResult(session, request, evaluation, startedAt, auditFailure),
                        dispatched = false
                    )
                }
            }

            killSwitchEvaluation(request)?.let { killEvaluation ->
                return GuardedExecution(
                    hardDenialResult(session, request, killEvaluation, startedAt, beforeScreenshot?.path),
                    dispatched = false
                )
            }

            val targetValidationReason = if (preDispatchValidation != null) {
                preDispatchValidation.invoke()
            } else {
                validateForegroundMutationTargetCurrent(session, request)
            }
            targetValidationReason?.takeIf { it.isNotBlank() }?.let { reason ->
                val failureResult = preDispatchFailure?.invoke(reason) ?: hardDenialResult(
                    session,
                    request,
                    PolicyEvaluation(
                        decision = PolicyDecision.HARD_DENY,
                        category = RiskCategory.PROTECTED_SYSTEM,
                        reason = "STALE_TARGET: $reason",
                        targetPackage = request.activePackage
                    ),
                    startedAt,
                    beforeScreenshot?.path
                )
                return GuardedExecution(failureResult, dispatched = false)
            }

            finalPreDispatchPolicyViolation(
                session = session,
                request = request,
                originalEvaluation = evaluation,
                reservationKillGeneration = reservationKillGeneration,
                reservationBaseline = reservationBaseline
            )?.let { finalEvaluation ->
                return GuardedExecution(
                    hardDenialResult(session, request, finalEvaluation, startedAt, beforeScreenshot?.path),
                    dispatched = false
                )
            }

            preDispatchConsumption?.invoke()?.takeIf { it.isNotBlank() }?.let { reason ->
                val failureResult = preDispatchFailure?.invoke(reason) ?: hardDenialResult(
                    session,
                    request,
                    PolicyEvaluation(
                        decision = PolicyDecision.HARD_DENY,
                        category = RiskCategory.PROTECTED_SYSTEM,
                        reason = "STALE_TARGET: $reason",
                        targetPackage = request.activePackage
                    ),
                    startedAt,
                    beforeScreenshot?.path
                )
                return GuardedExecution(failureResult, dispatched = false)
            }

            invalidatePendingApprovalsForMutation(request)
            val dispatchKillGeneration = trustEngine.killSwitchGeneration()
            val dispatchSessionStatus = trustEngine.getSession(session.sessionId)?.status
            dispatched = true
            return withContext(NonCancellable) {
                executeDispatchedToolAndAccount(
                    session = session,
                    request = request,
                    evaluation = evaluation,
                    beforeScreenshot = beforeScreenshot,
                    startedAt = startedAt,
                    collectEvidence = collectEvidence,
                    evidenceDisplay = evidenceDisplay,
                    preScreen = preScreen,
                    dispatchKillGeneration = dispatchKillGeneration,
                    dispatchSessionStatus = dispatchSessionStatus
                )
            }
        } finally {
            if (!dispatched && stepReserved) trustEngine.refundReservedStep(session.sessionId)
        }
    }

    private suspend fun executeDispatchedToolAndAccount(
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        beforeScreenshot: CapturedScreenshot?,
        startedAt: Long,
        collectEvidence: Boolean,
        evidenceDisplay: Int?,
        preScreen: ScreenTree?,
        dispatchKillGeneration: Long,
        dispatchSessionStatus: SessionStatus?
    ): GuardedExecution {
        var outcomeUnknown = false
        val rawExecution = try {
            executeApprovedTool(request, session)
        } catch (cancelled: CancellationException) {
            outcomeUnknown = true
            ExecutionPayload(
                outputJson = dispatchOutcomeUnknownJson(
                    "Cancellation was observed after dispatch was handed to the device; the device-side outcome could not be determined"
                ),
                injectionScan = null
            )
        } catch (throwable: Throwable) {
            ExecutionPayload(
                outputJson = errorJson(describeError(throwable)),
                injectionScan = null
            )
        }

        // A kill that lands while a non-mutating tool is in flight freezes its output: the
        // observation is withheld rather than delivered after the freeze. Mutating tools have
        // already dispatched, so their outcome is still reported and audited truthfully.
        val preAuditReleaseViolation = readOutputReleaseViolation(
            request = request,
            session = session,
            dispatchKillGeneration = dispatchKillGeneration,
            dispatchSessionStatus = dispatchSessionStatus
        )
        val execution = if (preAuditReleaseViolation != null) {
            val killError = "POLICY_HARD_DENY: ${preAuditReleaseViolation.category}: ${preAuditReleaseViolation.reason}"
            ExecutionPayload(policyErrorJson(killError, preAuditReleaseViolation))
        } else {
            rawExecution
        }
        val scan = execution.injectionScan
        if (scan?.flagged == true) {
            trustEngine.markSessionTainted(session.sessionId, scan)
        }

        val executionError = executionError(request, execution)
        val success = !outcomeUnknown && executionError == null
        val postScreen = if (collectEvidence && evidenceDisplay != null) {
            runCatching {
                filterScreenTreeForSession(session, screenReader.readScreen(evidenceDisplay))
            }.getOrNull()
        } else {
            null
        }
        val afterScreenshot = if (collectEvidence && evidenceDisplay != null) {
            captureScreenshot(session, evidenceDisplay, "after")
        } else {
            null
        }
        if (success) {
            runCatching {
                skillEngine?.recordStep(
                    sessionId = session.sessionId,
                    toolName = request.toolName,
                    args = request.args,
                    preScreen = preScreen,
                    postScreen = postScreen,
                    targetNode = request.targetNode,
                    durationMs = elapsedMs(startedAt)
                )
            }
        }

        val durationMs = elapsedMs(startedAt)
        val outcomeSummary = if (outcomeUnknown) {
            "DISPATCH_OUTCOME_UNKNOWN: " + (executionError ?: execution.outputJson)
        } else {
            "DISPATCHED: " + (executionError ?: execution.outputJson)
        }
        val outcomeAppend = appendAudit(
            session = session,
            request = request,
            evaluation = evaluation,
            success = success,
            resultSummary = outcomeSummary,
            durationMs = durationMs,
            injectionScan = scan,
            beforeScreenshotPath = beforeScreenshot?.path,
            afterScreenshotPath = afterScreenshot?.path
        )

        val postAuditReleaseViolation = readOutputReleaseViolation(
            request = request,
            session = session,
            dispatchKillGeneration = dispatchKillGeneration,
            dispatchSessionStatus = dispatchSessionStatus
        )
        if (postAuditReleaseViolation != null) {
            val killError = "POLICY_HARD_DENY: ${postAuditReleaseViolation.category}: ${postAuditReleaseViolation.reason}"
            return GuardedExecution(
                ToolExecutionResult(
                    success = false,
                    outputJson = policyErrorJson(killError, postAuditReleaseViolation),
                    error = killError,
                    screenshotBase64 = null,
                    policyEvaluation = postAuditReleaseViolation,
                    injectionScan = null,
                    durationMs = durationMs
                ),
                dispatched = true,
                outcomeUnknown = outcomeUnknown
            )
        }

        outcomeAppend.exceptionOrNull()?.let { auditFailure ->
            return GuardedExecution(
                auditOutcomeFailureResult(
                    session = session,
                    request = request,
                    evaluation = evaluation,
                    execution = execution,
                    executionSuccess = success,
                    executionError = executionError,
                    screenshotBase64 = execution.screenshotBase64 ?: afterScreenshot?.base64,
                    scan = scan,
                    durationMs = durationMs,
                    auditFailure = auditFailure
                ),
                dispatched = true,
                outcomeUnknown = outcomeUnknown
            )
        }

        return GuardedExecution(
            ToolExecutionResult(
                success = success,
                outputJson = execution.outputJson,
                error = executionError,
                screenshotBase64 = execution.screenshotBase64 ?: afterScreenshot?.base64,
                policyEvaluation = evaluation,
                injectionScan = scan,
                durationMs = durationMs
            ),
            dispatched = true,
            outcomeUnknown = outcomeUnknown
        )
    }

    private fun dispatchOutcomeUnknownJson(error: String): String = buildJsonObject {
        put("success", false)
        put("error", "DISPATCH_OUTCOME_UNKNOWN: $error")
        put("dispatchOutcome", "UNKNOWN")
        put("executed", JsonNull)
    }.toString()

    private fun killSwitchEvaluation(request: ToolExecutionRequest): PolicyEvaluation? {
        if (!trustEngine.killSwitchActive.value) return null
        val evaluated = trustEngine.evaluateToolCall(request)
        if (evaluated.decision == PolicyDecision.HARD_DENY) return evaluated
        return PolicyEvaluation(
            decision = PolicyDecision.HARD_DENY,
            category = RiskCategory.KILL_SWITCH_ACTIVE,
            reason = "Kill switch is active; all agent actions are frozen",
            targetPackage = evaluated.targetPackage
        )
    }

    private fun readOutputReleaseViolation(
        request: ToolExecutionRequest,
        session: AgentSession,
        dispatchKillGeneration: Long,
        dispatchSessionStatus: SessionStatus?
    ): PolicyEvaluation? {
        if (isMutatingTool(request.toolName)) return null
        val activeKillEvaluation = killSwitchEvaluation(request)
        val killGenerationUnchanged = trustEngine.killSwitchGeneration() == dispatchKillGeneration
        val currentSessionStatus = trustEngine.getSession(session.sessionId)?.status
        val outputSessionLive = sessionLiveForInFlightOutput(dispatchSessionStatus, dispatchSessionStatus) &&
            sessionLiveForInFlightOutput(currentSessionStatus, dispatchSessionStatus)
        if (activeKillEvaluation == null && killGenerationUnchanged && outputSessionLive) return null
        return activeKillEvaluation ?: PolicyEvaluation(
            decision = PolicyDecision.HARD_DENY,
            category = RiskCategory.KILL_SWITCH_ACTIVE,
            reason = "Kill switch state changed or the session ended while the read was in flight; output withheld",
            targetPackage = request.activePackage
        )
    }

    private fun sessionLiveForInFlightOutput(
        status: SessionStatus?,
        dispatchStatus: SessionStatus?
    ): Boolean = when (status) {
        SessionStatus.ACTIVE,
        SessionStatus.PAUSED,
        SessionStatus.WAITING_APPROVAL -> true
        SessionStatus.BUDGET_EXCEEDED -> dispatchStatus == SessionStatus.BUDGET_EXCEEDED
        else -> false
    }

    private fun isMutatingTool(toolName: String): Boolean =
        toolName.trim().lowercase() in MUTATING_TOOLS

    private fun waitingApprovalToolEvaluation(sessionId: String, toolName: String): PolicyEvaluation? {
        val normalizedTool = toolName.trim().lowercase()
        if (normalizedTool in WAITING_APPROVAL_ALLOWED_TOOLS) return null
        val currentSession = trustEngine.getSession(sessionId) ?: return null
        if (currentSession.status != SessionStatus.WAITING_APPROVAL) return null
        return PolicyEvaluation(
            decision = PolicyDecision.HARD_DENY,
            category = RiskCategory.PROTECTED_SYSTEM,
            reason = WAITING_APPROVAL_REASON
        )
    }

    private fun invalidatePendingApprovalsForMutation(request: ToolExecutionRequest) {
        if (!isMutatingTool(request.toolName)) return
        trustEngine.pendingApprovals.value
            .filter { it.status == ApprovalStatus.PENDING && it.displayId == request.displayId }
            .forEach { approval ->
                trustEngine.invalidatePendingApproval(approval.id, APPROVAL_SCREEN_CHANGED_REASON)
            }
        trustEngine.approvalHistory.value
            .filter { it.status == ApprovalStatus.APPROVED && it.displayId == request.displayId }
            .forEach { approval ->
                trustEngine.markApprovalInvalidated(approval.id, APPROVAL_SCREEN_CHANGED_REASON)
            }
    }

    private fun auditIntentFailureResult(
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        startedAt: Long,
        auditFailure: Throwable
    ): ToolExecutionResult {
        val auditError = "AUDIT_INTENT_FAILED: ${describeError(auditFailure)}"
        return ToolExecutionResult(
            success = false,
            outputJson = buildJsonObject {
                put("success", false)
                put("error", auditError)
                put("auditError", auditError)
                put("dispatched", false)
                put("toolName", request.toolName)
                put("sessionId", session.sessionId)
                put("decision", evaluation.decision.name)
                put("riskCategory", evaluation.category.name)
                put("reason", evaluation.reason)
            }.toString(),
            error = auditError,
            policyEvaluation = evaluation,
            durationMs = elapsedMs(startedAt)
        )
    }

    private fun auditOutcomeFailureResult(
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        execution: ExecutionPayload,
        executionSuccess: Boolean,
        executionError: String?,
        screenshotBase64: String?,
        scan: InjectionScanResult?,
        durationMs: Long,
        auditFailure: Throwable
    ): ToolExecutionResult {
        val auditError = "AUDIT_OUTCOME_FAILED: ${describeError(auditFailure)}"
        val executionOutput = runCatching {
            DroidKitJson.json.parseToJsonElement(execution.outputJson)
        }.getOrNull() ?: JsonPrimitive(execution.outputJson)
        return ToolExecutionResult(
            success = false,
            outputJson = buildJsonObject {
                put("success", false)
                put("error", auditError)
                put("auditError", auditError)
                put("dispatched", true)
                put("executionSuccess", executionSuccess)
                put("executionOutput", executionOutput)
                executionError?.let { put("executionError", it) }
                put("toolName", request.toolName)
                put("sessionId", session.sessionId)
            }.toString(),
            error = auditError,
            screenshotBase64 = screenshotBase64,
            policyEvaluation = evaluation,
            injectionScan = scan,
            durationMs = durationMs
        )
    }

    private fun withAuditAppendFailure(
        result: ToolExecutionResult,
        auditFailure: Throwable
    ): ToolExecutionResult {
        val auditError = "AUDIT_WRITE_FAILED: ${describeError(auditFailure)}"
        val originalObject = runCatching {
            DroidKitJson.json.parseToJsonElement(result.outputJson).jsonObject
        }.getOrNull()
        val mergedOutput = buildJsonObject {
            originalObject?.forEach { (key, value) -> put(key, value) }
            put("success", false)
            put("auditError", auditError)
            if (result.success) put("error", auditError)
        }.toString()
        val combinedError = listOfNotNull(result.error, auditError).distinct().joinToString("; ")
        return result.copy(
            success = false,
            outputJson = mergedOutput,
            error = combinedError
        )
    }

    private suspend fun validateApprovedTargetCurrent(
        session: AgentSession,
        approvedRequest: ToolExecutionRequest
    ): String? {
        validateForegroundMutationTargetCurrent(session, approvedRequest)?.let { return it }
        return validateApprovedNotificationEffectCurrent(approvedRequest)
    }

    private fun validateApprovedScreenDigest(
        approvedRequest: ToolExecutionRequest,
        approval: ApprovalRequest
    ): String? {
        val currentTree = runCatching { screenReader.readScreen(approvedRequest.displayId) }.getOrNull()
            ?: return APPROVAL_SCREEN_CHANGED_REASON
        val approvedDigest = approval.approvalScreenDigest ?: return APPROVAL_SCREEN_CHANGED_REASON
        val currentDigest = authorizedScreenDigest(currentTree, approvedRequest.activePackage)
        return if (currentDigest == approvedDigest) null else APPROVAL_SCREEN_CHANGED_REASON
    }

    private suspend fun validateForegroundMutationTargetCurrent(
        session: AgentSession,
        request: ToolExecutionRequest,
        inspectedTree: ScreenTree? = null
    ): String? {
        displayOwnershipError(session, request.displayId, request.toolName, request.args)?.let { return it }
        val tool = request.toolName.trim().lowercase()
        if (tool !in FOREGROUND_UI_TOOLS || tool !in MUTATING_TOOLS) return null

        val currentTree = inspectedTree
            ?: runCatching { screenReader.readScreen(request.displayId) }.getOrNull()
            ?: return "current screen could not be inspected before dispatch on display ${request.displayId}"
        val currentPackage = resolveActivePackage(request.displayId, currentTree)
        if (!samePackage(request.activePackage, currentPackage)) {
            return "foreground package changed from ${request.activePackage ?: "unresolved"} to ${currentPackage ?: "unresolved"}"
        }
        val currentTarget = resolveTargetNode(request, request.displayId, currentTree)
        if (!sameSemanticTarget(request.targetNode, currentTarget.node)) {
            return "semantic target changed on display ${request.displayId}"
        }
        if (request.targetNodeFingerprint != currentTarget.fingerprint) {
            return "target fingerprint changed on display ${request.displayId}"
        }
        if (PolicyRules.isClickEquivalentSwipe(request)) {
            if (!sameSemanticTarget(request.swipeEndTargetNode, currentTarget.endNode)) {
                return "swipe end semantic target changed on display ${request.displayId}"
            }
            if (request.swipeEndTargetNodeFingerprint != currentTarget.endFingerprint) {
                return "swipe end target fingerprint changed on display ${request.displayId}"
            }
        }
        return null
    }

    private fun validateApprovedNotificationEffectCurrent(request: ToolExecutionRequest): String? {
        if (request.toolName.trim().lowercase() != "act_on_notification") return null
        val current = resolveNotificationTarget(request)
        val approvedPostTime = request.notificationPostTimeMs
        if (approvedPostTime == null || current == null) {
            return if (approvedPostTime == null && current == null) {
                null
            } else {
                "notification target was removed or reposted before dispatch"
            }
        }
        if (!samePackage(current.packageName, request.notificationPublisher) ||
            !samePackage(current.opPackageName, request.notificationOpPublisher)
        ) {
            return "notification publisher identity changed before dispatch"
        }
        if (current.postTimeMs != approvedPostTime) {
            return "notification post time changed from $approvedPostTime to ${current.postTimeMs}"
        }
        if (current.actionTitle != request.notificationActionTitle) {
            val actionIndex = request.args["actionIndex"]?.toIntOrNull()
            return if (actionIndex != null) {
                "notification action title changed at action index $actionIndex before dispatch"
            } else {
                "notification action title changed before dispatch"
            }
        }
        if (current.hasRemoteInput != request.notificationActionHasRemoteInput) {
            return "notification remote-input capability changed before dispatch"
        }
        return null
    }

    private fun finalPreDispatchPolicyViolation(
        session: AgentSession,
        request: ToolExecutionRequest,
        originalEvaluation: PolicyEvaluation,
        reservationKillGeneration: Long,
        reservationBaseline: AgentSession?
    ): PolicyEvaluation? {
        val currentSession = trustEngine.getSession(session.sessionId)
            ?: return PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = RiskCategory.PROTECTED_SYSTEM,
                reason = "Session ${session.sessionId} is no longer registered"
            )

        // A session with a pending approval (WAITING_APPROVAL) is still live for reads and the
        // approved continuation itself. Closed, killed, expired or exhausted ones may not dispatch.
        val liveStatuses = setOf(SessionStatus.ACTIVE, SessionStatus.WAITING_APPROVAL)
        val reservationExhaustedBudget = reservationBaseline != null &&
            reservationBaseline.status in liveStatuses &&
            reservationBaseline.stepsUsed < currentSession.maxSteps &&
            currentSession.stepsUsed >= currentSession.maxSteps
        val statusUsable = currentSession.status in liveStatuses ||
            (currentSession.status == SessionStatus.BUDGET_EXCEEDED && reservationExhaustedBudget)
        if (!statusUsable) {
            return PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = when (currentSession.status) {
                    SessionStatus.KILLED -> RiskCategory.KILL_SWITCH_ACTIVE
                    SessionStatus.BUDGET_EXCEEDED -> RiskCategory.BUDGET_EXCEEDED
                    else -> RiskCategory.PROTECTED_SYSTEM
                },
                reason = "Session ${session.sessionId} is ${currentSession.status}; queued dispatch refused"
            )
        }

        if (
            currentSession.status == SessionStatus.WAITING_APPROVAL &&
            isMutatingTool(request.toolName) &&
            originalEvaluation.decision != PolicyDecision.REQUIRE_APPROVAL
        ) {
            return PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = RiskCategory.PROTECTED_SYSTEM,
                reason = WAITING_APPROVAL_REASON,
                targetPackage = request.activePackage
            )
        }

        if (trustEngine.killSwitchGeneration() != reservationKillGeneration || trustEngine.killSwitchActive.value) {
            return PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = RiskCategory.KILL_SWITCH_ACTIVE,
                reason = "Kill switch state changed after step reservation; queued dispatch refused"
            )
        }

        val freshEvaluation = trustEngine.evaluateToolCall(request)
        if (freshEvaluation.decision == PolicyDecision.HARD_DENY &&
            !isReservedStepBudgetArtifact(freshEvaluation, currentSession, reservationBaseline)
        ) {
            return freshEvaluation
        }
        if (originalEvaluation.decision == PolicyDecision.ALLOW &&
            freshEvaluation.decision == PolicyDecision.REQUIRE_APPROVAL
        ) {
            return PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = freshEvaluation.category.takeIf { it != RiskCategory.NONE } ?: RiskCategory.PROTECTED_SYSTEM,
                reason = "Policy tightened after step reservation and now requires approval; queued dispatch refused",
                targetPackage = freshEvaluation.targetPackage
            )
        }
        if (originalEvaluation.decision == PolicyDecision.REQUIRE_APPROVAL &&
            freshEvaluation.decision == PolicyDecision.REQUIRE_APPROVAL &&
            (freshEvaluation.category != originalEvaluation.category ||
                !samePackage(freshEvaluation.targetPackage, originalEvaluation.targetPackage))
        ) {
            return PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = freshEvaluation.category.takeIf { it != RiskCategory.NONE } ?: RiskCategory.PROTECTED_SYSTEM,
                reason = "Policy risk identity changed after approval; queued dispatch refused",
                targetPackage = freshEvaluation.targetPackage
            )
        }
        return null
    }

    private fun isReservedStepBudgetArtifact(
        evaluation: PolicyEvaluation,
        currentSession: AgentSession,
        reservationBaseline: AgentSession?
    ): Boolean {
        if (evaluation.category != RiskCategory.BUDGET_EXCEEDED) return false
        if (!evaluation.reason.startsWith("Step budget exhausted") &&
            !evaluation.reason.contains("has already exhausted its budget")
        ) return false
        return reservationBaseline != null &&
            reservationBaseline.stepsUsed < currentSession.maxSteps &&
            currentSession.stepsUsed >= currentSession.maxSteps
    }

    private fun samePackage(first: String?, second: String?): Boolean =
        first?.trim()?.lowercase() == second?.trim()?.lowercase()

    private fun sameSemanticTarget(approved: UiNode?, current: UiNode?): Boolean {
        if (approved == null || current == null) return approved == null && current == null
        return semanticTargetIdentity(approved) == semanticTargetIdentity(current)
    }

    private fun semanticTargetIdentity(node: UiNode): String = listOf(
        node.resourceId.orEmpty(),
        node.role,
        node.text.orEmpty(),
        node.desc.orEmpty(),
        node.pkg.orEmpty(),
        node.bounds.left,
        node.bounds.top,
        node.bounds.right,
        node.bounds.bottom,
        node.clickable,
        node.enabled
    ).joinToString("|")

    private fun authorizedScreenDigest(tree: ScreenTree, targetPackage: String?): String {
        val normalizedTarget = targetPackage?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val scopedRoots = tree.nodes.filter { root ->
            val nodePackage = root.pkg?.trim()?.lowercase()
            if (normalizedTarget != null) {
                nodePackage == normalizedTarget
            } else {
                nodePackage != null && nodePackage !in VOLATILE_SCREEN_PACKAGES
            }
        }
        val canonical = buildString {
            append("display=").append(tree.displayId)
            appendField(tree.packageName)
            appendField(tree.activityName)
            append(scopedRoots.size)
            scopedRoots.forEach { appendNodeDigestFields(it) }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private fun StringBuilder.appendNodeDigestFields(node: UiNode) {
        appendField(node.text)
        appendField(node.desc)
        appendField(node.resourceId)
        appendField(node.role)
        appendField(node.pkg)
        append(node.bounds.left).append(',')
            .append(node.bounds.top).append(',')
            .append(node.bounds.right).append(',')
            .append(node.bounds.bottom)
        append(node.children.size)
        node.children.forEach { appendNodeDigestFields(it) }
    }

    private fun StringBuilder.appendField(value: String?) {
        append('|').append(value?.length ?: -1).append(':')
        if (value != null) append(value)
    }

    private suspend fun staleApprovalResult(
        approval: ApprovalRequest,
        session: AgentSession,
        request: ToolExecutionRequest,
        beforeScreenshot: CapturedScreenshot?,
        startedAt: Long,
        detail: String
    ): ToolExecutionResult {
        trustEngine.markApprovalInvalidated(approval.id, detail)
        val staleEvaluation = PolicyEvaluation(
            decision = PolicyDecision.HARD_DENY,
            category = RiskCategory.PROTECTED_SYSTEM,
            reason = "Approved target is stale: $detail",
            targetPackage = request.activePackage
        )
        return terminalApprovalResult(
            session = session,
            request = request,
            evaluation = staleEvaluation,
            approvalId = approval.id,
            approvalStatus = ApprovalStatus.INVALIDATED_STALE,
            startedAt = startedAt,
            beforeScreenshot = beforeScreenshot,
            reasonOverride = "APPROVAL_INVALIDATED_STALE: $detail"
        )
    }

    private suspend fun terminalApprovalResult(
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        approvalId: String?,
        approvalStatus: ApprovalStatus,
        startedAt: Long,
        beforeScreenshot: CapturedScreenshot?,
        reasonOverride: String? = null
    ): ToolExecutionResult {
        val error = reasonOverride ?: "APPROVAL_${approvalStatus.name}: ${evaluation.reason}"
        val durationMs = elapsedMs(startedAt)
        val auditAppend = appendAudit(
            session = session,
            request = request,
            evaluation = evaluation,
            success = false,
            resultSummary = "PREVENTED: $error",
            durationMs = durationMs,
            injectionScan = null,
            beforeScreenshotPath = beforeScreenshot?.path,
            afterScreenshotPath = null
        )
        val result = ToolExecutionResult(
            success = false,
            outputJson = buildJsonObject {
                put("success", false)
                put("status", approvalStatus.name)
                put("approvalStatus", approvalStatus.name)
                approvalId?.let { put("approvalId", it) }
                put("executed", false)
                put("executionSuccess", false)
                put("decision", evaluation.decision.name)
                put("riskCategory", evaluation.category.name)
                put("category", evaluation.category.name)
                put("reason", evaluation.reason)
                put("error", error)
            }.toString(),
            error = error,
            screenshotBase64 = beforeScreenshot?.base64,
            policyEvaluation = evaluation,
            durationMs = durationMs
        )
        return auditAppend.exceptionOrNull()?.let { withAuditAppendFailure(result, it) } ?: result
    }

    private fun approvalExecutionOutcome(
        approval: ApprovalRequest,
        execution: ToolExecutionResult,
        executed: Boolean,
        outcomeUnknown: Boolean = false
    ): ToolExecutionResult {
        val outputElement = runCatching {
            DroidKitJson.json.parseToJsonElement(execution.outputJson)
        }.getOrNull() ?: JsonPrimitive(execution.outputJson)
        return execution.copy(
            success = if (outcomeUnknown) false else execution.success,
            outputJson = buildJsonObject {
                put("success", if (outcomeUnknown) false else execution.success)
                put(
                    "status",
                    when {
                        outcomeUnknown -> "DISPATCH_OUTCOME_UNKNOWN"
                        execution.success -> "EXECUTED"
                        else -> "EXECUTION_FAILED"
                    }
                )
                put("approvalStatus", ApprovalStatus.APPROVED.name)
                put("approvalId", approval.id)
                if (outcomeUnknown) {
                    put("executed", JsonNull)
                    put("dispatchOutcome", "UNKNOWN")
                } else {
                    put("executed", executed)
                }
                put("executionSuccess", if (outcomeUnknown) false else execution.success)
                put("execution", outputElement)
                execution.error?.let { put("error", it) }
            }.toString()
        )
    }

    override suspend fun awaitApprovalExecution(sessionId: String, approvalId: String, timeoutMs: Long): ToolExecutionResult? {
        val continuation = approvalContinuations[sessionId to approvalId] ?: return null
        return withTimeoutOrNull(timeoutMs) { continuation.completion.await() }
    }

    private suspend fun hardDenialResult(
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        startedAt: Long,
        beforeScreenshotPath: String? = null
    ): ToolExecutionResult {
        val error = "POLICY_HARD_DENY: ${evaluation.category}: ${evaluation.reason}"
        val durationMs = elapsedMs(startedAt)
        val auditAppend = appendAudit(
            session = session,
            request = request,
            evaluation = evaluation,
            success = false,
            resultSummary = "PREVENTED: $error",
            durationMs = durationMs,
            injectionScan = null,
            beforeScreenshotPath = beforeScreenshotPath,
            afterScreenshotPath = null
        )
        val result = ToolExecutionResult(
            success = false,
            outputJson = policyErrorJson(error, evaluation),
            error = error,
            policyEvaluation = evaluation,
            durationMs = durationMs
        )
        return auditAppend.exceptionOrNull()?.let { withAuditAppendFailure(result, it) } ?: result
    }

    private fun executionError(request: ToolExecutionRequest, payload: ExecutionPayload): String? {
        payload.executionError?.let { return it }
        return executionErrorFromOutputJson(request.toolName, payload.outputJson)
    }

    private fun executionErrorFromOutputJson(toolName: String, outputJson: String): String? {
        val parsed = runCatching {
            DroidKitJson.json.parseToJsonElement(outputJson).jsonObject
        }.getOrNull() ?: return null
        val success = parsed["success"]?.jsonPrimitive?.booleanOrNull
        if (success != false) return null
        return parsed["error"]?.jsonPrimitive?.contentOrNull ?: "$toolName failed"
    }

    private suspend fun executeApprovedTool(
        request: ToolExecutionRequest,
        session: AgentSession
    ): ExecutionPayload {
        val args = request.args
        val displayId = request.displayId
        val rawOutput = when (request.toolName) {
            "read_screen" -> jsonObject {
                // Optional packageName scopes the tree to one app's windows after the
                // session-aware window filter has removed unauthorized content.
                val scopePackage = args["packageName"]
                    ?.takeIf { it.isNotBlank() }
                    ?.lowercase()
                val filtered = filterScreenTreeForSession(session, screenReader.readScreen(displayId))
                val tree = if (scopePackage == null) {
                    filtered
                } else {
                    filtered.copy(nodes = filtered.nodes.filter { it.pkg == scopePackage })
                }
                put("screen", DroidKitJson.json.encodeToJsonElement(tree))
            }

            "screen_diff" -> {
                val filteredTree = filterScreenTreeForSession(session, screenReader.readScreen(displayId))
                val diff = sessionScreenDiffer.diff(session.sessionId, displayId, filteredTree)
                jsonObject {
                    put("displayId", diff.displayId)
                    put("fromTimestampMs", diff.fromTimestampMs)
                    put("toTimestampMs", diff.toTimestampMs)
                    diff.packageName?.let { put("packageName", it) }
                    put("added", DroidKitJson.json.encodeToJsonElement(diff.added))
                    put("removed", DroidKitJson.json.encodeToJsonElement(diff.removed))
                    put("changed", DroidKitJson.json.encodeToJsonElement(diff.changed))
                    put("unchangedCount", diff.unchangedCount)
                }
            }

            "screenshot" -> {
                val authorization = inspectScreenAccess(session, displayId)
                authorization.violation?.let { violation ->
                    throw SecurityException(violation.reason)
                }
                val bytes = captureAuthorizedDisplayBytes(displayId, authorization)
                screenAccessViolation(session, displayId)?.let { violation ->
                    throw SecurityException(violation.reason)
                }
                val base64 = Base64.getEncoder().encodeToString(bytes)
                return ExecutionPayload(
                    outputJson = jsonObject {
                        put("success", true)
                        put("displayId", displayId)
                        put("format", "png")
                        put("byteCount", bytes.size)
                        if (authorization.emptyOwnedVirtualDisplay) {
                            put("synthetic", true)
                            put("reason", "empty display")
                        }
                        put("base64", base64)
                    },
                    screenshotBase64 = base64
                )
            }

            "tap" -> {
                deviceController.tap(requiredInt(args, "x"), requiredInt(args, "y"), displayId).getOrThrow()
                simpleSuccess("tapped", "x" to requiredInt(args, "x"), "y" to requiredInt(args, "y"))
            }

            "long_press" -> {
                deviceController.longPress(
                    requiredInt(args, "x"),
                    requiredInt(args, "y"),
                    args["durationMs"]?.toLongOrNull() ?: 800L,
                    displayId
                ).getOrThrow()
                simpleSuccess("long_pressed", "x" to requiredInt(args, "x"), "y" to requiredInt(args, "y"))
            }

            "swipe" -> {
                deviceController.swipe(
                    requiredInt(args, "x1"),
                    requiredInt(args, "y1"),
                    requiredInt(args, "x2"),
                    requiredInt(args, "y2"),
                    args["durationMs"]?.toLongOrNull() ?: 300L,
                    displayId
                ).getOrThrow()
                simpleSuccess("swiped")
            }

            "type_text" -> {
                val text = requiredString(args, "text")
                deviceController.typeText(text, displayId).getOrThrow()
                simpleSuccess("text_typed", "length" to text.length)
            }

            "press_key" -> {
                val key = requiredString(args, "key")
                deviceController.pressKey(key, displayId).getOrThrow()
                simpleSuccess("key_pressed", "key" to key)
            }

            "open_app" -> {
                val packageName = requiredString(args, "packageName")
                val activityName = args["activityName"]?.takeIf { it.isNotBlank() }
                deviceController.openApp(packageName, displayId, activityName).getOrThrow()
                ghostDisplays.updateActivePackage(displayId, packageName)
                simpleSuccess("app_opened", "packageName" to packageName, "displayId" to displayId)
            }

            "list_apps" -> {
                val apps = deviceController.listApps(args["includeSystem"]?.toBooleanStrictOrNull() ?: false).getOrThrow()
                jsonObject {
                    put("apps", DroidKitJson.json.encodeToJsonElement(apps))
                    put("count", apps.size)
                }
            }

            "get_setting" -> {
                val namespace = SettingNamespace.fromString(requiredString(args, "namespace"))
                val key = requiredString(args, "key")
                val value = deviceController.getSetting(namespace, key).getOrThrow()
                jsonObject {
                    put("namespace", namespace.cliName())
                    put("key", key)
                    if (value != null) put("value", value)
                }
            }

            "set_setting" -> {
                val namespace = SettingNamespace.fromString(requiredString(args, "namespace"))
                val key = requiredString(args, "key")
                val value = requiredString(args, "value")
                deviceController.setSetting(namespace, key, value).getOrThrow()
                simpleSuccess("setting_updated", "namespace" to namespace.cliName(), "key" to key)
            }

            "create_alarm" -> {
                val hour = requiredInt(args, "hour")
                val minute = requiredInt(args, "minute")
                val label = args["label"] ?: args["message"].orEmpty()
                val enabled = args["enabled"]?.let { raw ->
                    raw.toBooleanStrictOrNull() ?: throw IllegalArgumentException("Invalid boolean argument: enabled")
                } ?: true
                require(enabled) { "create_alarm only supports enabled=true" }
                deviceController.executeShell(ShellCommandBuilder.createAlarm(hour, minute, label)).getOrThrow()
                simpleSuccess("alarm_created", "hour" to hour, "minute" to minute)
            }

            "wait_for" -> {
                val timeoutMs = args["timeoutMs"]?.toLongOrNull() ?: 5_000L
                val screen = waitForFilteredScreen(
                    session = session,
                    displayId = displayId,
                    text = args["text"]?.takeIf { it.isNotBlank() },
                    resourceId = args["resourceId"]?.takeIf { it.isNotBlank() },
                    packageName = args["packageName"]?.takeIf { it.isNotBlank() },
                    timeoutMs = timeoutMs
                )
                jsonObject {
                    put("matched", screen != null)
                    put("timeoutMs", timeoutMs)
                    if (screen != null) put("screen", DroidKitJson.json.encodeToJsonElement(screen))
                }
            }

            "read_notifications" -> {
                val notifications = SessionReadAccess.filterNotifications(
                    notifications = notificationProvider.readNotifications(),
                    appAllowlist = session.appAllowlist,
                    denylistedPackages = trustEngine.denylistedPackages.value
                )
                jsonObject {
                    put("notifications", DroidKitJson.json.encodeToJsonElement(notifications))
                    put("count", notifications.size)
                }
            }

            "act_on_notification" -> {
                val key = requiredString(args, "key")
                val target = notificationProvider.getNotification(key)
                    ?: throw IllegalArgumentException("Notification not found for key: $key")
                SessionReadAccess.notificationPublishersViolation(
                    packageName = target.packageName,
                    opPackageName = target.opPackageName,
                    appAllowlist = session.appAllowlist,
                    denylistedPackages = trustEngine.denylistedPackages.value
                )?.let { violation ->
                    throw SecurityException(violation.reason)
                }
                val result = notificationProvider.actOnNotification(
                    key = key,
                    action = requiredString(args, "action"),
                    actionIndex = args["actionIndex"]?.toIntOrNull(),
                    replyText = args["replyText"]
                ).getOrThrow()
                simpleSuccess("notification_action_completed", "result" to result)
            }

            "list_ghost_displays", "list_displays" -> jsonObject {
                put("displays", DroidKitJson.json.encodeToJsonElement(ghostDisplays.displays.value))
                put("count", ghostDisplays.displays.value.size)
            }

            "create_ghost_display", "create_display" -> {
                val display = ghostDisplays.createDisplayForSession(
                    sessionId = session.sessionId,
                    width = args["width"]?.toIntOrNull() ?: 1080,
                    height = args["height"]?.toIntOrNull() ?: 2400,
                    dpi = args["dpi"]?.toIntOrNull() ?: 420,
                    name = args["name"]?.takeIf { it.isNotBlank() }
                )
                if (display.isFallbackMainDisplay && isGhostOnlySession(session)) {
                    ghostDisplays.destroyDisplayForSession(session.sessionId)
                    throw IllegalStateException("Ghost display allocation failed for a ghost-only session; refusing to use the physical display")
                }
                jsonObject {
                    put("success", true)
                    put("displayId", display.displayId)
                    put("isVirtual", display.isVirtual)
                    if (display.isFallbackMainDisplay) {
                        put("fallbackToMainDisplay", true)
                        put("warning", "Ghost displays require Android 14; using the main display because this session is not ghost-only.")
                    }
                    put("display", DroidKitJson.json.encodeToJsonElement(display))
                }
            }

            "destroy_ghost_display", "destroy_display" -> {
                val targetDisplayId = args["displayId"]?.toIntOrNull() ?: displayId
                ghostDisplays.destroyDisplay(targetDisplayId)
                simpleSuccess("display_destroyed", "displayId" to targetDisplayId)
            }

            "list_skills" -> {
                // Agents only receive safe catalog metadata: full scripts embed typed
                // literals, selectors, and parameter examples recorded from other sessions.
                val skills = skillEngine?.skills?.value ?: emptyList()
                jsonObject {
                    put("skills", JsonArray(skills.map { skillMetadataJson(it) }))
                    put("count", skills.size)
                }
            }

            "replay_skill" -> {
                val engine = skillEngine ?: throw IllegalStateException("Skill engine unavailable")
                val skillId = requiredString(args, "skillId")
                val result = engine.replaySkill(
                    skillId = skillId,
                    params = parseStringMap(args["params"]),
                    sessionId = session.sessionId,
                    displayId = displayId,
                    executor = this
                )
                val resultJson = DroidKitJson.json.encodeToJsonElement(result).jsonObject
                val updatedStats = engine.skills.value.firstOrNull { it.id == skillId }?.stats
                jsonObject {
                    resultJson.forEach { (key, value) -> put(key, value) }
                    put("result", resultJson)
                    updatedStats?.let { stats ->
                        put("stats", DroidKitJson.json.encodeToJsonElement(stats))
                        put("totalLlmCallsSaved", stats.totalLlmCallsSaved)
                        put("estimatedCostSavedUsd", stats.estimatedCostSavedUsd)
                        put("scriptSpeedupFactor", stats.speedupFactor)
                    }
                }
            }

            "start_recording_skill" -> {
                val engine = skillEngine ?: throw IllegalStateException("Skill engine unavailable")
                val targetPackage = args["targetPackage"]?.takeIf { it.isNotBlank() }
                    ?: request.activePackage
                    ?: "unknown"
                engine.startRecording(
                    sessionId = session.sessionId,
                    name = requiredString(args, "name"),
                    description = args["description"].orEmpty(),
                    targetPackage = targetPackage
                )
                simpleSuccess("skill_recording_started", "targetPackage" to targetPackage)
            }

            "finish_recording_skill" -> {
                val engine = skillEngine ?: throw IllegalStateException("Skill engine unavailable")
                val skill = engine.finishAndCompile(
                    sessionId = session.sessionId,
                    parameterHints = parseStringMap(args["parameterHints"]),
                    llmCallCount = args["llmCallCount"]?.toIntOrNull() ?: 1,
                    baselineLlmDurationMs = args["baselineLlmDurationMs"]?.toLongOrNull()
                )
                jsonObject {
                    put("success", skill != null)
                    put("compiled", skill != null)
                    if (skill != null) {
                        put("skillId", skill.id)
                        put("schemaVersion", skill.schemaVersion)
                        put("skillVersion", skill.skillVersion)
                        put("baselineLlmDurationMs", skill.stats.baselineLlmDurationMs)
                        put("baselineLlmCalls", skill.stats.baselineLlmCalls)
                        put("parameters", DroidKitJson.json.encodeToJsonElement(skill.parameters))
                        put("steps", DroidKitJson.json.encodeToJsonElement(skill.steps))
                        put("stats", DroidKitJson.json.encodeToJsonElement(skill.stats))
                        put("skill", DroidKitJson.json.encodeToJsonElement(skill))
                    }
                }
            }

            "session_info" -> {
                val freshSession = trustEngine.getSession(session.sessionId) ?: session
                jsonObject {
                    put("session", DroidKitJson.json.encodeToJsonElement(freshSession))
                }
            }

            "await_approval" -> {
                // Arguments are already canonicalized here, so alternate spellings of
                // approvalId cannot bypass ownership: an approval is only visible to the
                // session it was created for, regardless of how the id argument was spelled.
                val approvalId = requiredString(args, "approvalId")
                val timeoutMs = args["timeoutMs"]?.toLongOrNull() ?: 10_000L
                val approvalRecord = trustEngine.getApproval(approvalId)
                if (approvalRecord != null && approvalRecord.sessionId != session.sessionId) {
                    errorJson("Unknown approvalId: $approvalId")
                } else {
                    val outcome = awaitApprovalExecution(session.sessionId, approvalId, timeoutMs)
                    if (outcome != null) {
                        outcome.outputJson
                    } else {
                        val knownStatus = approvalRecord?.status
                        if (knownStatus == null) {
                            errorJson("Unknown approvalId: $approvalId")
                        } else {
                            buildJsonObject {
                                put("success", true)
                                put("status", if (knownStatus == ApprovalStatus.PENDING) "PENDING_APPROVAL" else knownStatus.name)
                                put("approvalStatus", knownStatus.name)
                                put("approvalId", approvalId)
                                put("executed", false)
                                put("message", "Approval has not completed within ${timeoutMs}ms")
                            }.toString()
                        }
                    }
                }
            }

            "send_sms" -> {
                val destination = args["to"] ?: args["phoneNumber"] ?: requiredString(args, "destination")
                val message = args["message"] ?: args["text"] ?: requiredString(args, "body")
                val command = "service call isms 5 i32 1 s16 'com.android.mms.service' i32 -1 " +
                    "s16 ${shellQuote(destination)} i32 -1 s16 ${shellQuote(message)} " +
                    "i32 0 i32 0 i32 1 i64 0"
                val shellOutput = deviceController.executeShell(command).getOrThrow()
                val failureMarkers = listOf("exception", "bad argument", "securityexception", "failure")
                require(failureMarkers.none { it in shellOutput.lowercase() }) {
                    "SMS send service call failed: ${shellOutput.take(300)}"
                }
                simpleSuccess("sms_send_requested", "shellOutput" to shellOutput)
            }

            else -> throw IllegalArgumentException("Unknown tool: ${request.toolName}")
        }

        return wrapIfUntrustedOutput(request.toolName, rawOutput)
    }

    private fun wrapIfUntrustedOutput(toolName: String, rawOutput: String): ExecutionPayload {
        if (toolName !in UNTRUSTED_OUTPUT_TOOLS) return ExecutionPayload(rawOutput)
        val executionError = executionErrorFromOutputJson(toolName, rawOutput)
        val (wrapped, scan) = trustEngine.wrapUntrustedText(toolName, rawOutput)
        return ExecutionPayload(outputJson = wrapped, injectionScan = scan, executionError = executionError)
    }

    private suspend fun resolveActivePackage(displayId: Int, tree: ScreenTree? = null): String? {
        val screenPackage = tree?.packageName
            ?: runCatching { screenReader.readScreen(displayId).packageName }.getOrNull()
        if (!screenPackage.isNullOrBlank()) return screenPackage
        return runCatching { deviceController.getTopPackage(displayId).getOrNull() }.getOrNull()
    }

    private fun validateNormalizedArguments(toolName: String, args: Map<String, String>) {
        when (toolName.trim().lowercase()) {
            "open_app" -> {
                val packageName = args["packageName"]?.takeIf { it.isNotBlank() } ?: return
                val activityName = args["activityName"]?.takeIf { it.isNotBlank() } ?: return
                ShellCommandBuilder.resolveActivityComponent(packageName, activityName)
            }
            "type_text" -> {
                val text = args["text"] ?: return
                require(text.none { it != '\n' && it != '\r' && it.isISOControl() }) {
                    "type_text must not contain control characters other than newline"
                }
            }
        }
    }

    private fun resolveTargetNode(
        request: ToolExecutionRequest,
        displayId: Int,
        tree: ScreenTree? = null
    ): ResolvedTargetNode {
        val localTree = tree ?: runCatching { screenReader.readScreen(displayId) }.getOrNull()
            ?: return ResolvedTargetNode(null, null)
        val tool = request.toolName.trim().lowercase()
        val node = when {
            tool == "type_text" || tool == "press_key" -> findFocusedNode(localTree.nodes)
            tool == "tap" || tool == "long_press" || tool == "swipe" -> {
                val selector = UiSelector(
                    resourceId = request.args["resourceId"]?.takeIf { it.isNotBlank() },
                    contentDesc = request.args["contentDesc"]?.takeIf { it.isNotBlank() },
                    text = request.args["text"]?.takeIf { it.isNotBlank() },
                    textContains = request.args["textContains"]?.takeIf { it.isNotBlank() },
                    role = request.args["role"]?.takeIf { it.isNotBlank() },
                    packageName = request.args["nodePackageName"]?.takeIf { it.isNotBlank() }
                )
                val x = if (tool == "swipe") request.args["x1"]?.toIntOrNull() else request.args["x"]?.toIntOrNull()
                val y = if (tool == "swipe") request.args["y1"]?.toIntOrNull() else request.args["y"]?.toIntOrNull()
                when {
                    x != null && y != null -> UiNodeMatcher.findNodeAt(localTree, x, y)
                    tool != "swipe" && (
                        selector.resourceId != null || selector.contentDesc != null || selector.text != null ||
                            selector.textContains != null || selector.role != null || selector.packageName != null
                        ) -> UiNodeMatcher.findNodeBySelector(localTree, selector)
                    else -> null
                }
            }
            else -> null
        }
        val endNode = if (PolicyRules.isClickEquivalentSwipe(request)) {
            val x2 = request.args["x2"]?.toIntOrNull()
            val y2 = request.args["y2"]?.toIntOrNull()
            if (x2 != null && y2 != null) UiNodeMatcher.findNodeAt(localTree, x2, y2) else null
        } else {
            null
        }
        return ResolvedTargetNode(
            node = node,
            fingerprint = node?.let { targetNodeFingerprint(localTree, it) },
            endNode = endNode,
            endFingerprint = endNode?.let { targetNodeFingerprint(localTree, it) }
        )
    }

    // Residual limitation: Android accessibility and notification APIs do not expose immutable
    // object identities. A replacement that preserves this fingerprint (or a notification's post
    // time/action metadata) cannot be distinguished from the approved object.
    private fun targetNodeFingerprint(tree: ScreenTree, target: UiNode): String {
        val path = findNodePath(tree.nodes, target)
        val targetPart = semanticTargetIdentity(target)
        if (path == null) {
            return "unrooted|${target.windowTitle.orEmpty()}|$targetPart"
        }
        val ancestors = path.dropLast(1).mapIndexed { index, ancestor ->
            "$index:${semanticTargetIdentity(ancestor)}"
        }.joinToString(">")
        val windowTitle = path.firstOrNull()?.windowTitle
            ?: target.windowTitle
            ?: tree.visibleWindows.firstOrNull { window ->
                window.packageName?.trim()?.lowercase() == target.pkg?.trim()?.lowercase()
            }?.title
            .orEmpty()
        return "rooted|$windowTitle|$ancestors|$targetPart"
    }

    private fun findNodePath(nodes: List<UiNode>, target: UiNode): List<UiNode>? {
        fun visit(node: UiNode, path: List<UiNode>): List<UiNode>? {
            val nextPath = path + node
            if (node === target || node.id == target.id || node == target) return nextPath
            node.children.forEach { child ->
                visit(child, nextPath)?.let { return it }
            }
            return null
        }
        nodes.forEach { root ->
            visit(root, emptyList())?.let { return it }
        }
        return null
    }

    private fun findFocusedNode(nodes: List<UiNode>): UiNode? {
        nodes.forEach { node ->
            if (node.focused) return node
            findFocusedNode(node.children)?.let { return it }
        }
        return null
    }
    private fun resolveNotificationTarget(request: ToolExecutionRequest): NotificationTargetMetadata? {
        if (request.toolName != "act_on_notification") return null
        val key = request.args["key"]?.takeIf { it.isNotBlank() } ?: return null
        val notification = runCatching { notificationProvider.getNotification(key) }.getOrNull()
            ?: return null
        val actionIndex = request.args["actionIndex"]?.toIntOrNull()
        val action = actionIndex?.let { index -> notification.actions.getOrNull(index) }
        return NotificationTargetMetadata(
            packageName = notification.packageName,
            opPackageName = notification.opPackageName,
            hasRemoteInput = action?.hasRemoteInput,
            postTimeMs = notification.postTimeMs,
            actionTitle = action?.title
        )
    }

    private fun filterScreenTreeForSession(session: AgentSession, tree: ScreenTree): ScreenTree =
        SessionReadAccess.filterScreenTree(
            tree = tree,
            appAllowlist = session.appAllowlist,
            denylistedPackages = trustEngine.denylistedPackages.value
        )

    private fun inspectScreenAccess(session: AgentSession, displayId: Int): ScreenAccessInspection {
        if (!screenReader.isServiceConnected()) {
            return ScreenAccessInspection(
                tree = null,
                violation = SessionReadAccess.Violation(
                    packageName = null,
                    category = RiskCategory.PROTECTED_SYSTEM,
                    reason = "Accessibility service is disconnected; screenshot pixels refused because visible windows cannot be authorized"
                )
            )
        }
        val tree = runCatching { screenReader.readScreen(displayId) }.getOrElse {
            return ScreenAccessInspection(
                tree = null,
                violation = SessionReadAccess.Violation(
                    packageName = null,
                    category = RiskCategory.PROTECTED_SYSTEM,
                    reason = "Visible windows could not be inspected before capturing screenshot pixels"
                )
            )
        }
        val authorizationTimestampMs = System.currentTimeMillis()
        // An empty tree on the physical display (or on a display this session does not own) means the
        // reader cannot vouch for what is visible, so pixels are refused. A virtual display owned by
        // this session that has nothing launched on it legitimately has no windows: only this session
        // can place content there (display ownership is enforced at dispatch), so its blank frame is
        // safe to return.
        val emptyOwnedVirtualDisplay = displayId != 0 && displayId in ownedVirtualDisplayIds(session.sessionId)
        if (tree.visibleWindows.isEmpty() && tree.nodes.isEmpty() && !emptyOwnedVirtualDisplay) {
            return ScreenAccessInspection(
                tree = tree,
                violation = SessionReadAccess.Violation(
                    packageName = null,
                    category = RiskCategory.PROTECTED_SYSTEM,
                    reason = "Accessibility service is connected but reported no visible windows; screenshot pixels refused"
                ),
                authorizationTimestampMs = authorizationTimestampMs
            )
        }
        return ScreenAccessInspection(
            tree = tree,
            violation = SessionReadAccess.screenViolation(
                tree = tree,
                appAllowlist = session.appAllowlist,
                denylistedPackages = trustEngine.denylistedPackages.value
            ),
            authorizationTimestampMs = authorizationTimestampMs,
            emptyOwnedVirtualDisplay = emptyOwnedVirtualDisplay &&
                tree.visibleWindows.isEmpty() &&
                tree.nodes.isEmpty()
        )
    }

    private fun screenAccessViolation(session: AgentSession, displayId: Int): SessionReadAccess.Violation? =
        inspectScreenAccess(session, displayId).violation

    private suspend fun waitForFilteredScreen(
        session: AgentSession,
        displayId: Int,
        text: String?,
        resourceId: String?,
        packageName: String?,
        timeoutMs: Long
    ): ScreenTree? {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)

        while (true) {
            coroutineContext.ensureActive()
            if (trustEngine.killSwitchActive.value) {
                throw IllegalStateException("KILL_SWITCH_ACTIVE: wait_for aborted because the kill switch was activated")
            }
            val tree = runCatching {
                filterScreenTreeForSession(session, screenReader.readScreen(displayId))
            }.getOrNull()
            if (tree != null && UiNodeMatcher.matchesWaitCondition(tree, text, resourceId, packageName)) {
                return tree
            }

            val remainingMs = deadline - System.currentTimeMillis()
            if (remainingMs <= 0L) return null
            delay(minOf(WAIT_POLL_INTERVAL_MS, remainingMs))
        }
    }

    private suspend fun captureScreenshot(session: AgentSession, displayId: Int, label: String): CapturedScreenshot? {
        val authorization = inspectScreenAccess(session, displayId)
        if (authorization.violation != null) return null
        val bytes = runCatching {
            captureAuthorizedDisplayBytes(displayId, authorization)
        }.getOrNull() ?: return null
        if (screenAccessViolation(session, displayId) != null) return null
        val base64 = runCatching { Base64.getEncoder().encodeToString(bytes) }.getOrNull() ?: return null
        val path = runCatching { auditRepository.saveScreenshot(session.sessionId, label, bytes) }.getOrNull()
        return CapturedScreenshot(bytes = bytes, base64 = base64, path = path)
    }

    private suspend fun captureAuthorizedDisplayBytes(
        displayId: Int,
        authorization: ScreenAccessInspection
    ): ByteArray {
        if (authorization.emptyOwnedVirtualDisplay) {
            return syntheticEmptyDisplayPng(displayId)
        }
        return captureDisplayBytes(
            displayId,
            minimumGhostFrameTimestampMs = authorization.authorizationTimestampMs
        )
    }

    private fun syntheticEmptyDisplayPng(displayId: Int): ByteArray {
        val display = ghostDisplays.getDisplay(displayId)
            ?: throw IllegalStateException("Ghost display $displayId is no longer registered")
        return SolidBlackPngEncoder.black(display.width, display.height)
    }

    private suspend fun captureDisplayBytes(
        displayId: Int,
        minimumGhostFrameTimestampMs: Long? = null
    ): ByteArray {
        val ghostDisplay = ghostDisplays.getDisplay(displayId)
        if (ghostDisplay?.isVirtual == true) {
            repeat(15) {
                val frame = ghostDisplays.captureFrame(displayId)
                    ?.takeIf { it.pngBytes.isNotEmpty() }
                if (frame != null) {
                    if (minimumGhostFrameTimestampMs != null &&
                        frame.capturedAtMs < minimumGhostFrameTimestampMs
                    ) {
                        throw SecurityException(
                            "Stale ghost display frame refused: captured at ${frame.capturedAtMs} before window authorization at $minimumGhostFrameTimestampMs"
                        )
                    }
                    return frame.pngBytes
                }
                delay(100L)
            }
            throw IllegalStateException("Ghost display $displayId has no captured frame yet")
        }
        return deviceController.screencap(displayId).getOrThrow()
    }

    private fun redactedAuditArgsJson(request: ToolExecutionRequest): String = buildJsonObject {
        request.args.forEach { (key, value) ->
            if (isSensitiveAuditArgument(request.toolName, key)) {
                putJsonObject(key) {
                    put("redacted", true)
                    put("length", value.length)
                    put("sha256", sha256Hex16(value))
                }
            } else {
                put(key, value)
            }
        }
    }.toString()

    private fun isSensitiveAuditArgument(toolName: String, key: String): Boolean {
        val tokens = key
            .replace(Regex("([a-z0-9])([A-Z])"), "$1_$2")
            .lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotBlank() }
        val collapsed = key.filter { it.isLetterOrDigit() }.lowercase()
        val sensitiveKey = tokens.any { it in SENSITIVE_AUDIT_ARG_NAMES } || collapsed in SENSITIVE_AUDIT_ARG_NAMES
        if (sensitiveKey) return true
        val normalizedTool = toolName.trim().lowercase()
        return ((normalizedTool == "type_text" || normalizedTool == "set_text") &&
            (collapsed == "text" || collapsed == "input")) ||
            (normalizedTool == "send_sms" && collapsed == "message")
    }

    private fun sha256Hex16(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
            .take(16)

    private suspend fun appendAudit(
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        success: Boolean,
        resultSummary: String,
        durationMs: Long,
        injectionScan: InjectionScanResult?,
        beforeScreenshotPath: String?,
        afterScreenshotPath: String?
    ) = withContext(NonCancellable) {
        runCatching {
            auditRepository.append(
                AuditEntryModel(
                    sessionId = session.sessionId,
                    agentName = session.agentName,
                    displayId = request.displayId,
                    toolName = request.toolName,
                    argsJson = redactedAuditArgsJson(request),
                    policyDecision = evaluation.decision,
                    policyReason = evaluation.reason,
                    riskCategory = evaluation.category,
                    injectionFlagged = injectionScan?.flagged == true,
                    injectionReason = injectionScan?.takeIf { it.flagged }?.let {
                        it.excerpt ?: it.matchedPatterns.joinToString(",").ifBlank { it.severity }
                    },
                    resultSummary = resultSummary.take(MAX_AUDIT_SUMMARY_CHARS),
                    success = success,
                    durationMs = durationMs,
                    beforeScreenshotPath = beforeScreenshotPath,
                    afterScreenshotPath = afterScreenshotPath
                )
            )
        }
    }

    private fun requiredString(args: Map<String, String>, name: String): String =
        args[name]?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Missing required argument: $name")

    private fun requiredInt(args: Map<String, String>, name: String): Int =
        args[name]?.toIntOrNull() ?: throw IllegalArgumentException("Missing or invalid integer argument: $name")

    private fun parseStringMap(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val element = runCatching { DroidKitJson.json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return emptyMap()
        return element.entries.mapNotNull { (key, value) ->
            (runCatching { value.jsonPrimitive.contentOrNull }.getOrNull() ?: value.toString()).let { key to it }
        }.toMap()
    }

    private fun jsonObject(builder: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): String =
        buildJsonObject(builder).toString()

    private fun simpleSuccess(message: String, vararg fields: Pair<String, Any?>): String = buildJsonObject {
        put("success", true)
        put("message", message)
        fields.forEach { (key, value) ->
            when (value) {
                null -> Unit
                is Int -> put(key, value)
                is Long -> put(key, value)
                is Boolean -> put(key, value)
                else -> put(key, value.toString())
            }
        }
    }.toString()

    // Errors (e.g. NoClassDefFoundError) carry only a class name as their message; report the type and cause.
    private fun describeError(throwable: Throwable): String {
        val message = throwable.message
        if (throwable is Exception && !message.isNullOrBlank()) return message
        val cause = throwable.cause
        return if (cause != null && cause !== throwable) "$throwable (caused by $cause)" else throwable.toString()
    }

    private fun errorJson(error: String): String = buildJsonObject {
        put("success", false)
        put("error", error)
    }.toString()

    private fun policyErrorJson(error: String, evaluation: PolicyEvaluation): String = buildJsonObject {
        put("success", false)
        put("error", error)
        // Flat fields for simple clients, plus the nested policyEvaluation object (stable shape).
        put("decision", evaluation.decision.name)
        put("policyDecision", evaluation.decision.name)
        put("riskCategory", evaluation.category.name)
        put("category", evaluation.category.name)
        put("reason", evaluation.reason)
        putJsonObject("policyEvaluation") {
            put("decision", evaluation.decision.name)
            put("riskCategory", evaluation.category.name)
            put("reason", evaluation.reason)
            evaluation.targetPackage?.let { put("targetPackage", it) }
            evaluation.requiresUserSummary?.let { put("requiresUserSummary", it) }
        }
    }.toString()

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun elapsedMs(startedAt: Long): Long = (System.nanoTime() - startedAt) / 1_000_000L

    private companion object {
        const val MAX_AUDIT_SUMMARY_CHARS = 4_000
        const val WAIT_POLL_INTERVAL_MS = 150L
        const val WAITING_APPROVAL_REASON = "Session is waiting for approval"
        const val APPROVAL_SCREEN_CHANGED_REASON = "screen changed after approval was requested"
        val WAITING_APPROVAL_ALLOWED_TOOLS = setOf(
            "read_screen",
            "screen_diff",
            "screenshot",
            "wait_for",
            "await_approval",
            "approval_status"
        )
        val NO_STEP_RESERVATION_TOOLS = setOf("await_approval", "approval_status")
        val VOLATILE_SCREEN_PACKAGES = setOf("com.android.systemui")
        val UNTRUSTED_OUTPUT_TOOLS = setOf(
            "read_screen",
            "screen_diff",
            "read_notifications",
            "wait_for",
            "list_apps",
            "list_skills",
            "session_info",
            "replay_skill",
            "finish_recording_skill"
        )
        val FOREGROUND_UI_TOOLS = setOf(
            "tap",
            "long_press",
            "swipe",
            "type_text",
            "press_key",
            "read_screen",
            "screen_diff",
            "screenshot",
            "wait_for"
        )
        val COORDINATE_TARGET_TOOLS = setOf("tap", "long_press")
        val DESTROY_DISPLAY_TOOLS = setOf("destroy_ghost_display", "destroy_display")
        val DISPLAY_TARGETED_TOOLS = FOREGROUND_UI_TOOLS + setOf(
            "open_app",
            "replay_skill"
        ) + DESTROY_DISPLAY_TOOLS
        val DISPLAY_SERIALIZED_TOOLS = setOf(
            "tap",
            "long_press",
            "swipe",
            "type_text",
            "press_key",
            "open_app",
            "destroy_ghost_display",
            "destroy_display"
        )
        val SENSITIVE_AUDIT_ARG_NAMES = setOf("text", "message", "body", "password", "value", "content")
        val MUTATING_TOOLS = setOf(
            "tap",
            "long_press",
            "swipe",
            "type_text",
            "press_key",
            "open_app",
            "set_setting",
            "create_alarm",
            "act_on_notification",
            "create_ghost_display",
            "create_display",
            "destroy_ghost_display",
            "destroy_display",
            "send_sms",
            "send_message",
            "replay_skill",
            "start_recording_skill",
            "finish_recording_skill"
        )
    }
}

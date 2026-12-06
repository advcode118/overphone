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
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.SettingNamespace
import dev.droidkit.pocketharness.core.SkillEngine
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.ToolExecutionResult
import dev.droidkit.pocketharness.core.ToolExecutor
import dev.droidkit.pocketharness.core.TrustEngine
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.shizuku.ShellCommandBuilder
import dev.droidkit.pocketharness.trust.SessionReadAccess
import java.util.Base64
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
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
        val injectionScan: InjectionScanResult? = null
    )

    private data class CapturedScreenshot(
        val bytes: ByteArray,
        val base64: String,
        val path: String?
    )

    private data class NotificationTargetMetadata(
        val packageName: String,
        val opPackageName: String?,
        val hasRemoteInput: Boolean?
    )

    private data class ApprovalContinuation(
        val approvalId: String,
        val completion: CompletableDeferred<ToolExecutionResult>
    )

    private val approvalContinuations = ConcurrentHashMap<String, ApprovalContinuation>()
    private val sessionScreenDiffer = ScreenTreeDiffer()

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
            val evaluation = PolicyEvaluation(
                decision = PolicyDecision.HARD_DENY,
                category = RiskCategory.NONE,
                reason = "Invalid tool arguments: ${error.message ?: error.javaClass.simpleName}"
            )
            return hardDenialResult(session, request, evaluation, startedAt)
        }
        val canonicalRequest = request.copy(args = normalizedArgs)
        val displayId = canonicalRequest.args["displayId"]?.toIntOrNull()
            ?: if (canonicalRequest.displayId != 0) canonicalRequest.displayId else session.displayId
        val activePackage = resolveActivePackage(canonicalRequest, displayId)
        val targetNode = resolveTargetNode(canonicalRequest, displayId)
        val notificationTarget = resolveNotificationTarget(canonicalRequest)
        val enrichedRequest = canonicalRequest.copy(
            displayId = displayId,
            activePackage = activePackage,
            targetNode = targetNode,
            notificationPublisher = notificationTarget?.packageName,
            notificationOpPublisher = notificationTarget?.opPackageName,
            notificationActionHasRemoteInput = notificationTarget?.hasRemoteInput
        )
        var evaluation = trustEngine.evaluateToolCall(enrichedRequest)
        if (evaluation.decision != PolicyDecision.HARD_DENY && enrichedRequest.toolName == "screenshot") {
            screenAccessViolation(session, displayId)?.let { violation ->
                evaluation = PolicyEvaluation(
                    decision = PolicyDecision.HARD_DENY,
                    category = violation.category,
                    reason = violation.reason,
                    targetPackage = violation.packageName
                )
            }
        }

        if (evaluation.decision == PolicyDecision.HARD_DENY) {
            val error = "POLICY_HARD_DENY: ${evaluation.category}: ${evaluation.reason}"
            val durationMs = elapsedMs(startedAt)
            appendAudit(
                session = session,
                request = enrichedRequest,
                evaluation = evaluation,
                success = false,
                resultSummary = error,
                durationMs = durationMs,
                injectionScan = null,
                beforeScreenshotPath = null,
                afterScreenshotPath = null
            )
            return ToolExecutionResult(
                success = false,
                outputJson = policyErrorJson(error, evaluation),
                error = error,
                policyEvaluation = evaluation,
                durationMs = durationMs
            )
        }

        val beforeScreenshot = captureScreenshot(session, displayId, "before")
        if (evaluation.decision == PolicyDecision.REQUIRE_APPROVAL) {
            return queueApprovalExecution(
                session = session,
                request = enrichedRequest,
                evaluation = evaluation,
                beforeScreenshot = beforeScreenshot,
                startedAt = startedAt
            )
        }

        if (trustEngine.killSwitchActive.value) {
            val killEvaluation = trustEngine.evaluateToolCall(enrichedRequest)
            return hardDenialResult(session, enrichedRequest, killEvaluation, startedAt, beforeScreenshot?.path)
        }

        val preScreen = runCatching {
            filterScreenTreeForSession(session, screenReader.readScreen(displayId))
        }.getOrNull()
        val execution = try {
            executeApprovedTool(enrichedRequest, session)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            ExecutionPayload(
                outputJson = errorJson(describeError(throwable)),
                injectionScan = null
            )
        }
        val postExecutionEvaluation = if (trustEngine.killSwitchActive.value) {
            trustEngine.evaluateToolCall(enrichedRequest)
        } else {
            evaluation
        }
        val effectiveExecution = if (postExecutionEvaluation.category == RiskCategory.KILL_SWITCH_ACTIVE) {
            val killError = "POLICY_HARD_DENY: ${postExecutionEvaluation.category}: ${postExecutionEvaluation.reason}"
            ExecutionPayload(policyErrorJson(killError, postExecutionEvaluation))
        } else {
            execution
        }
        val executionError = executionError(enrichedRequest, effectiveExecution)
        val success = executionError == null
        val postScreen = runCatching {
            filterScreenTreeForSession(session, screenReader.readScreen(displayId))
        }.getOrNull()
        val afterScreenshot = captureScreenshot(session, displayId, "after")
        val scan = effectiveExecution.injectionScan

        if (scan?.flagged == true) {
            trustEngine.markSessionTainted(session.sessionId, scan)
        }

        trustEngine.updateSessionAction(session.sessionId, enrichedRequest.toolName, incrementStep = true)
        if (success) {
            runCatching {
                skillEngine?.recordStep(
                    sessionId = session.sessionId,
                    toolName = enrichedRequest.toolName,
                    args = enrichedRequest.args,
                    preScreen = preScreen,
                    postScreen = postScreen,
                    targetNode = targetNode,
                    durationMs = elapsedMs(startedAt)
                )
            }
        }

        val durationMs = elapsedMs(startedAt)
        val resultSummary = executionError ?: effectiveExecution.outputJson
        appendAudit(
            session = session,
            request = enrichedRequest,
            evaluation = postExecutionEvaluation,
            success = success,
            resultSummary = resultSummary,
            durationMs = durationMs,
            injectionScan = scan,
            beforeScreenshotPath = beforeScreenshot?.path,
            afterScreenshotPath = afterScreenshot?.path
        )

        return ToolExecutionResult(
            success = success,
            outputJson = effectiveExecution.outputJson,
            error = executionError,
            screenshotBase64 = effectiveExecution.screenshotBase64 ?: afterScreenshot?.base64,
            policyEvaluation = postExecutionEvaluation,
            injectionScan = scan,
            durationMs = durationMs
        )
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

        val continuation = ApprovalContinuation(approval.id, CompletableDeferred())
        approvalContinuations[approval.id] = continuation
        approvalScope.launch {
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

        val durationMs = elapsedMs(startedAt)
        appendAudit(
            session = session,
            request = request,
            evaluation = evaluation,
            success = false,
            resultSummary = "APPROVAL_PENDING[${approval.id}]: ${evaluation.reason}",
            durationMs = durationMs,
            injectionScan = null,
            beforeScreenshotPath = beforeScreenshot?.path,
            afterScreenshotPath = null
        )
        return ToolExecutionResult(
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
            return terminalApprovalResult(
                session, request, evaluation, approval.id, status, startedAt, beforeScreenshot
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

        val execution = executeContinuationAction(
            freshSession, request, evaluation, beforeScreenshot, startedAt
        )
        return approvalExecutionOutcome(approval, execution, executed = true)
    }

    private suspend fun executeContinuationAction(
        session: AgentSession,
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        originalBeforeScreenshot: CapturedScreenshot?,
        startedAt: Long
    ): ToolExecutionResult {
        val beforeScreenshot = captureScreenshot(session, request.displayId, "before")
            ?: originalBeforeScreenshot
        val preScreen = runCatching {
            filterScreenTreeForSession(session, screenReader.readScreen(request.displayId))
        }.getOrNull()
        val execution = try {
            executeApprovedTool(request, session)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (throwable: Throwable) {
            ExecutionPayload(errorJson(throwable.message ?: "Tool execution failed"))
        }
        val postExecutionEvaluation = if (trustEngine.killSwitchActive.value) {
            trustEngine.evaluateToolCall(request)
        } else {
            evaluation
        }
        val effectiveExecution = if (postExecutionEvaluation.category == RiskCategory.KILL_SWITCH_ACTIVE) {
            val killError = "POLICY_HARD_DENY: ${postExecutionEvaluation.category}: ${postExecutionEvaluation.reason}"
            ExecutionPayload(policyErrorJson(killError, postExecutionEvaluation))
        } else {
            execution
        }
        val executionError = executionError(request, effectiveExecution)
        val success = executionError == null
        val postScreen = runCatching {
            filterScreenTreeForSession(session, screenReader.readScreen(request.displayId))
        }.getOrNull()
        val afterScreenshot = captureScreenshot(session, request.displayId, "after")
        val scan = effectiveExecution.injectionScan
        if (scan?.flagged == true) trustEngine.markSessionTainted(session.sessionId, scan)
        trustEngine.updateSessionAction(session.sessionId, request.toolName, incrementStep = true)
        if (success) {
            runCatching {
                skillEngine?.recordStep(
                    session.sessionId, request.toolName, request.args,
                    preScreen, postScreen, request.targetNode, elapsedMs(startedAt)
                )
            }
        }
        val durationMs = elapsedMs(startedAt)
        appendAudit(
            session = session,
            request = request,
            evaluation = postExecutionEvaluation,
            success = success,
            resultSummary = executionError ?: effectiveExecution.outputJson,
            durationMs = durationMs,
            injectionScan = scan,
            beforeScreenshotPath = beforeScreenshot?.path,
            afterScreenshotPath = afterScreenshot?.path
        )
        return ToolExecutionResult(
            success = success,
            outputJson = effectiveExecution.outputJson,
            error = executionError,
            screenshotBase64 = effectiveExecution.screenshotBase64 ?: afterScreenshot?.base64,
            policyEvaluation = postExecutionEvaluation,
            injectionScan = scan,
            durationMs = durationMs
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
        appendAudit(
            session = session,
            request = request,
            evaluation = evaluation,
            success = false,
            resultSummary = error,
            durationMs = durationMs,
            injectionScan = null,
            beforeScreenshotPath = beforeScreenshot?.path,
            afterScreenshotPath = null
        )
        return ToolExecutionResult(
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
    }

    private fun approvalExecutionOutcome(
        approval: ApprovalRequest,
        execution: ToolExecutionResult,
        executed: Boolean
    ): ToolExecutionResult {
        val outputElement = runCatching {
            DroidKitJson.json.parseToJsonElement(execution.outputJson)
        }.getOrNull() ?: JsonPrimitive(execution.outputJson)
        return execution.copy(
            outputJson = buildJsonObject {
                put("success", execution.success)
                put("status", if (execution.success) "EXECUTED" else "EXECUTION_FAILED")
                put("approvalStatus", ApprovalStatus.APPROVED.name)
                put("approvalId", approval.id)
                put("executed", executed)
                put("executionSuccess", execution.success)
                put("execution", outputElement)
                execution.error?.let { put("error", it) }
            }.toString()
        )
    }

    override suspend fun awaitApprovalExecution(approvalId: String, timeoutMs: Long): ToolExecutionResult? {
        val continuation = approvalContinuations[approvalId] ?: return null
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
        appendAudit(
            session = session,
            request = request,
            evaluation = evaluation,
            success = false,
            resultSummary = error,
            durationMs = durationMs,
            injectionScan = null,
            beforeScreenshotPath = beforeScreenshotPath,
            afterScreenshotPath = null
        )
        return ToolExecutionResult(
            success = false,
            outputJson = policyErrorJson(error, evaluation),
            error = error,
            policyEvaluation = evaluation,
            durationMs = durationMs
        )
    }

    private fun executionError(request: ToolExecutionRequest, payload: ExecutionPayload): String? {
        val parsed = runCatching {
            DroidKitJson.json.parseToJsonElement(payload.outputJson).jsonObject
        }.getOrNull() ?: return null
        val success = parsed["success"]?.jsonPrimitive?.booleanOrNull
        if (success != false) return null
        return parsed["error"]?.jsonPrimitive?.contentOrNull ?: "${request.toolName} failed"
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
                val bytes = captureDisplayBytes(displayId)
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
                jsonObject {
                    put("success", true)
                    put("displayId", display.displayId)
                    put("isVirtual", display.isVirtual)
                    put("display", DroidKitJson.json.encodeToJsonElement(display))
                }
            }

            "destroy_ghost_display", "destroy_display" -> {
                val targetDisplayId = args["displayId"]?.toIntOrNull() ?: displayId
                ghostDisplays.destroyDisplay(targetDisplayId)
                simpleSuccess("display_destroyed", "displayId" to targetDisplayId)
            }

            "list_skills" -> {
                val skills = skillEngine?.skills?.value ?: emptyList()
                jsonObject {
                    put("skills", DroidKitJson.json.encodeToJsonElement(skills))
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
                val approvalId = requiredString(args, "approvalId")
                val timeoutMs = args["timeoutMs"]?.toLongOrNull() ?: 10_000L
                val outcome = awaitApprovalExecution(approvalId, timeoutMs)
                if (outcome != null) {
                    outcome.outputJson
                } else {
                    val knownStatus = trustEngine.pendingApprovals.value.firstOrNull { it.id == approvalId }?.status
                        ?: trustEngine.approvalHistory.value.firstOrNull { it.id == approvalId }?.status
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
        val (wrapped, scan) = trustEngine.wrapUntrustedText(toolName, rawOutput)
        return ExecutionPayload(outputJson = wrapped, injectionScan = scan)
    }

    private suspend fun resolveActivePackage(request: ToolExecutionRequest, displayId: Int): String? {
        if (!request.activePackage.isNullOrBlank()) return request.activePackage
        val screenPackage = runCatching { screenReader.readScreen(displayId).packageName }.getOrNull()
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

    private fun resolveTargetNode(request: ToolExecutionRequest, displayId: Int): UiNode? {
        if (request.targetNode != null) return request.targetNode
        if (request.toolName == "type_text" || request.toolName == "press_key") {
            return runCatching { findFocusedNode(screenReader.readScreen(displayId).nodes) }.getOrNull()
        }
        if (request.toolName != "tap" && request.toolName != "long_press") return null
        val x = request.args["x"]?.toIntOrNull() ?: return null
        val y = request.args["y"]?.toIntOrNull() ?: return null
        return runCatching { screenReader.findNodeAt(displayId, x, y) }.getOrNull()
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
        val hasRemoteInput = actionIndex?.let { index ->
            notification.actions.getOrNull(index)?.hasRemoteInput
        }
        return NotificationTargetMetadata(
            packageName = notification.packageName,
            opPackageName = notification.opPackageName,
            hasRemoteInput = hasRemoteInput
        )
    }

    private fun filterScreenTreeForSession(session: AgentSession, tree: ScreenTree): ScreenTree =
        SessionReadAccess.filterScreenTree(
            tree = tree,
            appAllowlist = session.appAllowlist,
            denylistedPackages = trustEngine.denylistedPackages.value
        )

    private fun screenAccessViolation(session: AgentSession, displayId: Int): SessionReadAccess.Violation? {
        val tree = runCatching { screenReader.readScreen(displayId) }.getOrElse {
            return SessionReadAccess.Violation(
                packageName = null,
                category = RiskCategory.PROTECTED_SYSTEM,
                reason = "Visible windows could not be inspected before capturing screenshot pixels"
            )
        }
        return SessionReadAccess.screenViolation(
            tree = tree,
            appAllowlist = session.appAllowlist,
            denylistedPackages = trustEngine.denylistedPackages.value
        )
    }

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
        if (screenAccessViolation(session, displayId) != null) return null
        val bytes = runCatching { captureDisplayBytes(displayId) }.getOrNull() ?: return null
        if (screenAccessViolation(session, displayId) != null) return null
        val base64 = runCatching { Base64.getEncoder().encodeToString(bytes) }.getOrNull() ?: return null
        val path = runCatching { auditRepository.saveScreenshot(session.sessionId, label, bytes) }.getOrNull()
        return CapturedScreenshot(bytes = bytes, base64 = base64, path = path)
    }

    private suspend fun captureDisplayBytes(displayId: Int): ByteArray {
        val ghostDisplay = ghostDisplays.getDisplay(displayId)
        if (ghostDisplay?.isVirtual == true) {
            repeat(15) {
                ghostDisplays.captureFrame(displayId)
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { return it }
                delay(100L)
            }
            throw IllegalStateException("Ghost display $displayId has no captured frame yet")
        }
        return deviceController.screencap(displayId).getOrThrow()
    }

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
                    argsJson = DroidKitJson.json.encodeToString(request.args),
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
        val UNTRUSTED_OUTPUT_TOOLS = setOf(
            "read_screen",
            "screen_diff",
            "read_notifications",
            "wait_for",
            "list_apps",
            "list_skills",
            "session_info"
        )
    }
}

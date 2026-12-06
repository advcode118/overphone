package dev.droidkit.pocketharness.mcp

import dev.droidkit.pocketharness.core.AgentSession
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
import java.util.Base64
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
import kotlinx.serialization.json.encodeToJsonElement

class DroidKitToolExecutor(
    private val deviceController: DeviceController,
    private val screenReader: ScreenReaderProvider,
    private val notificationProvider: NotificationProvider,
    private val ghostDisplays: GhostDisplayController,
    private val trustEngine: TrustEngine,
    private val auditRepository: AuditRepository,
    private val skillEngine: SkillEngine? = null
) : ToolExecutor {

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

    override suspend fun executeTool(request: ToolExecutionRequest): ToolExecutionResult {
        val startedAt = System.nanoTime()
        val session = trustEngine.getSession(request.sessionId)
            ?: trustEngine.createOrGetSession(
                sessionId = request.sessionId,
                agentName = request.agentName,
                preferredDisplayId = request.displayId
            )
        val displayId = if (request.displayId != 0) request.displayId else session.displayId
        val activePackage = resolveActivePackage(request, displayId)
        val targetNode = resolveTargetNode(request, displayId)
        val enrichedRequest = request.copy(
            displayId = displayId,
            activePackage = activePackage,
            targetNode = targetNode
        )
        val evaluation = trustEngine.evaluateToolCall(enrichedRequest)

        if (evaluation.decision == PolicyDecision.HARD_DENY) {
            val error = "POLICY_HARD_DENY: ${evaluation.reason}"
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
                outputJson = errorJson(error),
                error = error,
                policyEvaluation = evaluation,
                durationMs = durationMs
            )
        }

        var beforeScreenshot = captureScreenshot(session.sessionId, displayId, "before")
        if (evaluation.decision == PolicyDecision.REQUIRE_APPROVAL) {
            val approvalStatus = trustEngine.requestApproval(
                enrichedRequest,
                evaluation,
                beforeScreenshot?.base64
            )
            if (approvalStatus != ApprovalStatus.APPROVED) {
                val error = "APPROVAL_${approvalStatus.name}: ${evaluation.reason}"
                val durationMs = elapsedMs(startedAt)
                appendAudit(
                    session = session,
                    request = enrichedRequest,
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
                    outputJson = errorJson(error),
                    error = error,
                    screenshotBase64 = beforeScreenshot?.base64,
                    policyEvaluation = evaluation,
                    durationMs = durationMs
                )
            }
            beforeScreenshot = captureScreenshot(session.sessionId, displayId, "before") ?: beforeScreenshot
        }

        val preScreen = runCatching { screenReader.readScreen(displayId) }.getOrNull()
        val execution = runCatching { executeApprovedTool(enrichedRequest, session) }
            .getOrElse { throwable ->
                ExecutionPayload(
                    outputJson = errorJson(throwable.message ?: throwable::class.java.simpleName),
                    injectionScan = null
                ).copyErrorMessage(throwable.message ?: "Tool execution failed")
            }
        val executionError = executionError(enrichedRequest, execution)
        val success = executionError == null
        val postScreen = runCatching { screenReader.readScreen(displayId) }.getOrNull()
        val afterScreenshot = captureScreenshot(session.sessionId, displayId, "after")
        val scan = execution.injectionScan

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
        val resultSummary = executionError ?: execution.outputJson
        appendAudit(
            session = session,
            request = enrichedRequest,
            evaluation = evaluation,
            success = success,
            resultSummary = resultSummary,
            durationMs = durationMs,
            injectionScan = scan,
            beforeScreenshotPath = beforeScreenshot?.path,
            afterScreenshotPath = afterScreenshot?.path
        )

        return ToolExecutionResult(
            success = success,
            outputJson = execution.outputJson,
            error = executionError,
            screenshotBase64 = execution.screenshotBase64 ?: afterScreenshot?.base64,
            policyEvaluation = evaluation,
            injectionScan = scan,
            durationMs = durationMs
        )
    }

    private fun ExecutionPayload.copyErrorMessage(message: String): ExecutionPayload = copy(
        outputJson = errorJson(message)
    )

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
                put("screen", DroidKitJson.json.encodeToJsonElement(screenReader.readScreen(displayId)))
            }

            "screen_diff" -> jsonObject {
                put("diff", DroidKitJson.json.encodeToJsonElement(screenReader.readScreenDiff(session.sessionId, displayId)))
            }

            "screenshot" -> {
                val bytes = deviceController.screencap(displayId).getOrThrow()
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
                simpleSuccess("app_opened", "packageName" to packageName)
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

            "wait_for" -> {
                val timeoutMs = args["timeoutMs"]?.toLongOrNull() ?: 5_000L
                val screen = screenReader.waitFor(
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
                val notifications = notificationProvider.readNotifications()
                jsonObject {
                    put("notifications", DroidKitJson.json.encodeToJsonElement(notifications))
                    put("count", notifications.size)
                }
            }

            "act_on_notification" -> {
                val result = notificationProvider.actOnNotification(
                    key = requiredString(args, "key"),
                    action = requiredString(args, "action"),
                    actionIndex = args["actionIndex"]?.toIntOrNull(),
                    replyText = args["replyText"]
                ).getOrThrow()
                simpleSuccess("notification_action_completed", "result" to result)
            }

            "list_displays" -> jsonObject {
                put("displays", DroidKitJson.json.encodeToJsonElement(ghostDisplays.displays.value))
            }

            "create_display" -> {
                val display = ghostDisplays.createDisplayForSession(
                    sessionId = session.sessionId,
                    width = args["width"]?.toIntOrNull() ?: 1080,
                    height = args["height"]?.toIntOrNull() ?: 2400,
                    dpi = args["dpi"]?.toIntOrNull() ?: 420
                )
                jsonObject {
                    put("display", DroidKitJson.json.encodeToJsonElement(display))
                }
            }

            "destroy_display" -> {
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

            "send_sms" -> {
                val destination = args["to"] ?: args["phoneNumber"] ?: requiredString(args, "destination")
                val message = args["message"] ?: args["text"] ?: requiredString(args, "body")
                val command = "service call isms 7 i32 0 s16 'com.android.mms.service' " +
                    "s16 ${shellQuote(destination)} s16 'null' s16 ${shellQuote(message)} s16 'null' s16 'null'"
                val shellOutput = deviceController.executeShell(command).getOrThrow()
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

    private fun resolveTargetNode(request: ToolExecutionRequest, displayId: Int): UiNode? {
        if (request.targetNode != null) return request.targetNode
        if (request.toolName != "tap" && request.toolName != "long_press") return null
        val x = request.args["x"]?.toIntOrNull() ?: return null
        val y = request.args["y"]?.toIntOrNull() ?: return null
        return runCatching { screenReader.findNodeAt(displayId, x, y) }.getOrNull()
    }

    private suspend fun captureScreenshot(sessionId: String, displayId: Int, label: String): CapturedScreenshot? {
        val bytes = runCatching { deviceController.screencap(displayId).getOrNull() }.getOrNull() ?: return null
        val base64 = runCatching { Base64.getEncoder().encodeToString(bytes) }.getOrNull() ?: return null
        val path = runCatching { auditRepository.saveScreenshot(sessionId, label, bytes) }.getOrNull()
        return CapturedScreenshot(bytes = bytes, base64 = base64, path = path)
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
    ) {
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

    private fun errorJson(error: String): String = buildJsonObject {
        put("success", false)
        put("error", error)
    }.toString()

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun elapsedMs(startedAt: Long): Long = (System.nanoTime() - startedAt) / 1_000_000L

    private companion object {
        const val MAX_AUDIT_SUMMARY_CHARS = 4_000
        val UNTRUSTED_OUTPUT_TOOLS = setOf("read_screen", "screen_diff", "read_notifications", "wait_for")
    }
}

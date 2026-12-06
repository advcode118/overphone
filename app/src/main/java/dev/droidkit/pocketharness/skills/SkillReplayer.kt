package dev.droidkit.pocketharness.skills

import dev.droidkit.pocketharness.accessibility.UiNodeMatcher
import dev.droidkit.pocketharness.core.ApprovalExecutionTracker
import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.SkillReplayResult
import dev.droidkit.pocketharness.core.SkillReplayStepResult
import dev.droidkit.pocketharness.core.SkillScript
import dev.droidkit.pocketharness.core.SkillStep
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.ToolExecutionResult
import dev.droidkit.pocketharness.core.ToolExecutor
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.core.UiSelector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Deterministically replays a compiled skill without invoking an LLM.
 *
 * Every action still goes through the supplied [ToolExecutor], so policy checks,
 * approvals, auditing, and injection protections remain in force during replay.
 */
class SkillReplayer {
    private data class PreparedStep(
        val step: SkillStep,
        val args: Map<String, String>,
        val selector: UiSelector?,
        val expectedPackage: String?,
        val postConditionText: String?
    )

    private data class AuthorizedScreen(
        val tree: ScreenTree,
        val wrappedOutput: String
    )

    private data class ScreenReadOutcome(
        val screen: AuthorizedScreen? = null,
        val error: String? = null
    )

    /**
     * The recorded inter-step delay is an upper bound, not a fixed sleep: replay proceeds as soon as
     * the expected app is foreground and the authorized screen is unchanged across
     * [SETTLE_STABLE_READS] consecutive reads, and otherwise waits out the recorded delay.
     */
    private suspend fun awaitSettledScreen(
        sessionId: String,
        displayId: Int,
        executor: ToolExecutor,
        maxWaitMs: Long,
        expectedPackage: String?
    ): ScreenReadOutcome {
        if (maxWaitMs <= SETTLE_POLL_INTERVAL_MS * SETTLE_STABLE_READS) {
            if (maxWaitMs > 0L) delay(maxWaitMs)
            return readScreenAuthorized(sessionId, displayId, executor)
        }
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        var previous = readScreenAuthorized(sessionId, displayId, executor)
        var stableReads = 0
        while (true) {
            val screen = previous.screen ?: return previous
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return previous
            delay(minOf(SETTLE_POLL_INTERVAL_MS, remainingMs))
            val current = readScreenAuthorized(sessionId, displayId, executor)
            val currentScreen = current.screen ?: return current
            val packageReady = expectedPackage.isNullOrBlank() ||
                currentScreen.tree.packageName == expectedPackage
            stableReads = if (packageReady && currentScreen.tree.nodes == screen.tree.nodes) stableReads + 1 else 0
            previous = current
            if (stableReads >= SETTLE_STABLE_READS) return current
        }
    }

    companion object {
        private const val SETTLE_POLL_INTERVAL_MS = 80L
        private const val SETTLE_STABLE_READS = 1
        private val PLACEHOLDER_REGEX = Regex("\\{([A-Za-z][A-Za-z0-9_]*)\\}")
        private const val REPLAY_AGENT_NAME = "droidkit-skill-replayer"
        private const val APPROVAL_WAIT_TIMEOUT_MS = 65_000L
        private val COORDINATE_TOOLS = setOf("tap", "long_press", "swipe")
        private val ENVELOPE_OPENING_REGEX = Regex("\\A<<<UNTRUSTED_DATA\\s+([^>\\n]*)>>>\\n")
        private val ENVELOPE_ATTRIBUTE_REGEX = Regex("\\b(source|nonce)=\"([^\"]*)\"")
    }

    suspend fun replay(
        skill: SkillScript,
        params: Map<String, String>,
        sessionId: String,
        displayId: Int,
        executor: ToolExecutor
    ): SkillReplayResult {
        validateRequiredParameters(skill, params)
        val preparedSteps = prepareSteps(skill, params)
        val startedAtNanos = System.nanoTime()
        var stepsExecuted = 0
        val stepResults = mutableListOf<SkillReplayStepResult>()

        if (preparedSteps.isEmpty()) {
            val durationMs = elapsedMillisSince(startedAtNanos)
            return SkillReplayResult(
                skillId = skill.id,
                success = true,
                stepsExecuted = 0,
                totalSteps = 0,
                durationMs = durationMs,
                speedupFactor = speedupFactor(skill.stats.baselineLlmDurationMs, durationMs),
                fallbackRequired = false,
                stepResults = emptyList()
            )
        }

        suspend fun failStep(
            prepared: PreparedStep,
            reason: String,
            selectorMatched: Boolean = false,
            fallbackCoordinatesUsed: Boolean = false,
            postConditionMatched: Boolean? = null
        ): SkillReplayResult {
            val failureScreen = readScreenAuthorized(sessionId, displayId, executor).screen
            stepResults += SkillReplayStepResult(
                index = prepared.step.index,
                toolName = prepared.step.toolName,
                success = false,
                selectorMatched = selectorMatched,
                fallbackCoordinatesUsed = fallbackCoordinatesUsed,
                postConditionMatched = postConditionMatched,
                failureReason = reason
            )
            return failureResult(
                skill = skill,
                startedAtNanos = startedAtNanos,
                stepsExecuted = stepsExecuted,
                failedStepIndex = prepared.step.index,
                failureReason = reason,
                actualScreenTree = failureScreen?.wrappedOutput,
                stepResults = stepResults.toList()
            )
        }

        val initialRead = readScreenAuthorized(sessionId, displayId, executor)
        if (initialRead.screen == null) {
            return failureResult(
                skill = skill,
                startedAtNanos = startedAtNanos,
                stepsExecuted = 0,
                failedStepIndex = preparedSteps.first().step.index,
                failureReason = initialRead.error ?: "Authorized read_screen did not return a usable screen",
                actualScreenTree = null,
                stepResults = emptyList()
            )
        }
        var lastScreen = initialRead.screen.tree
        // The verified post-step screen of step N is the pre-step screen of step N+1, so each step
        // costs one authorized read instead of re-reading an unchanged screen.
        var pendingBeforeRead: ScreenReadOutcome? = initialRead

        // expectedPackage is a post-condition (where a step should leave us), so the precondition for a
        // step is the previous step's expectedPackage, not its own.
        var requiredPackageBeforeStep: String? = null
        for (prepared in preparedSteps) {
            val beforeRead = pendingBeforeRead ?: readScreenAuthorized(sessionId, displayId, executor)
            pendingBeforeRead = null
            if (beforeRead.screen == null) {
                return failStep(
                    prepared = prepared,
                    reason = beforeRead.error ?: "Authorized read_screen did not return a usable screen"
                )
            }
            val beforeScreen = beforeRead.screen.tree
            lastScreen = beforeScreen

            val selector = prepared.selector
            val hasStrongAnchor = selector?.hasStrongSemanticAnchor() == true
            val candidateNode = if (selector != null && selector.hasLookupConstraints()) {
                if (hasStrongAnchor) {
                    findStrongSemanticMatch(beforeScreen, selector)
                } else {
                    UiNodeMatcher.findNodeBySelector(beforeScreen, selector)
                }
            } else {
                null
            }
            val selectorMatched = candidateNode != null
            val resolvedNode = candidateNode
            val fallbackCoordinatesUsed = resolvedNode == null &&
                selector?.fallbackX != null &&
                selector.fallbackY != null &&
                prepared.step.toolName in COORDINATE_TOOLS

            if (hasStrongAnchor && resolvedNode == null) {
                return failStep(
                    prepared = prepared,
                    reason = "Selector did not match any node on the current screen",
                    fallbackCoordinatesUsed = false
                )
            }

            val expectedPackage = prepared.expectedPackage
            val preExecutionPackage = lastScreen.packageName
            val requiredBefore = requiredPackageBeforeStep
            if (
                resolvedNode == null &&
                prepared.step.toolName != "open_app" &&
                !requiredBefore.isNullOrBlank() &&
                !preExecutionPackage.isNullOrBlank() &&
                preExecutionPackage != requiredBefore
            ) {
                return failStep(
                    prepared = prepared,
                    reason = "Expected package $requiredBefore before step but found $preExecutionPackage",
                    selectorMatched = selectorMatched,
                    fallbackCoordinatesUsed = fallbackCoordinatesUsed
                )
            }

            val args = applyResolvedCoordinates(
                toolName = prepared.step.toolName,
                args = prepared.args,
                resolvedNode = resolvedNode,
                selector = selector
            )

            val executionResult = try {
                val immediateResult = executor.executeTool(
                    ToolExecutionRequest(
                        sessionId = sessionId,
                        agentName = REPLAY_AGENT_NAME,
                        displayId = displayId,
                        toolName = prepared.step.toolName,
                        args = args,
                        activePackage = lastScreen.packageName,
                        targetNode = resolvedNode
                    )
                )
                awaitTerminalExecution(executor, sessionId, immediateResult)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return failStep(
                    prepared = prepared,
                    reason = "Tool execution threw: ${error.message ?: error.javaClass.simpleName}",
                    selectorMatched = selectorMatched,
                    fallbackCoordinatesUsed = fallbackCoordinatesUsed
                )
            }

            if (!executionResult.success) {
                return failStep(
                    prepared = prepared,
                    reason = "Tool execution failed: ${executionResult.error ?: "unknown error"}",
                    selectorMatched = selectorMatched,
                    fallbackCoordinatesUsed = fallbackCoordinatesUsed
                )
            }

            val postRead = awaitSettledScreen(
                sessionId = sessionId,
                displayId = displayId,
                executor = executor,
                maxWaitMs = prepared.step.delayMs,
                expectedPackage = expectedPackage
            )
            if (postRead.screen == null) {
                return failStep(
                    prepared = prepared,
                    reason = postRead.error ?: "Authorized read_screen did not return a usable screen",
                    selectorMatched = selectorMatched,
                    fallbackCoordinatesUsed = fallbackCoordinatesUsed
                )
            }
            val postScreen = postRead.screen.tree
            lastScreen = postScreen
            pendingBeforeRead = postRead

            val actualPackage = postScreen.packageName
            if (!expectedPackage.isNullOrBlank() && !actualPackage.isNullOrBlank() && actualPackage != expectedPackage) {
                return failStep(
                    prepared = prepared,
                    reason = "Expected package $expectedPackage but found $actualPackage",
                    selectorMatched = selectorMatched,
                    fallbackCoordinatesUsed = fallbackCoordinatesUsed
                )
            }
            requiredPackageBeforeStep = expectedPackage

            val postConditionText = prepared.postConditionText
            if (!postConditionText.isNullOrBlank()) {
                val satisfied = postScreen.containsText(postConditionText)
                if (!satisfied) {
                    return failStep(
                        prepared = prepared,
                        reason = "Post-condition text not found: $postConditionText",
                        selectorMatched = selectorMatched,
                        fallbackCoordinatesUsed = fallbackCoordinatesUsed,
                        postConditionMatched = false
                    )
                }
            }

            stepResults += SkillReplayStepResult(
                index = prepared.step.index,
                toolName = prepared.step.toolName,
                success = true,
                selectorMatched = selectorMatched,
                fallbackCoordinatesUsed = fallbackCoordinatesUsed,
                postConditionMatched = if (postConditionText.isNullOrBlank()) null else true
            )
            stepsExecuted += 1
        }

        val durationMs = elapsedMillisSince(startedAtNanos)
        return SkillReplayResult(
            skillId = skill.id,
            success = true,
            stepsExecuted = stepsExecuted,
            totalSteps = preparedSteps.size,
            durationMs = durationMs,
            speedupFactor = speedupFactor(skill.stats.baselineLlmDurationMs, durationMs),
            fallbackRequired = false,
            stepResults = stepResults.toList()
        )
    }

    /** Alias with engine-oriented naming for callers that use the replayer directly. */
    suspend fun replaySkill(
        skill: SkillScript,
        params: Map<String, String>,
        sessionId: String,
        displayId: Int,
        executor: ToolExecutor
    ): SkillReplayResult = replay(skill, params, sessionId, displayId, executor)

    private suspend fun readScreenAuthorized(
        sessionId: String,
        displayId: Int,
        executor: ToolExecutor
    ): ScreenReadOutcome {
        val result = try {
            val immediate = executor.executeTool(
                ToolExecutionRequest(
                    sessionId = sessionId,
                    agentName = REPLAY_AGENT_NAME,
                    displayId = displayId,
                    toolName = "read_screen"
                )
            )
            awaitTerminalExecution(executor, sessionId, immediate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return ScreenReadOutcome(
                error = "Authorized read_screen threw: ${error.message ?: error.javaClass.simpleName}"
            )
        }

        if (!result.success) {
            return ScreenReadOutcome(
                error = "Authorized read_screen failed: ${result.error ?: "unknown error"}"
            )
        }
        val parsed = parseAuthorizedScreenOutput(result.outputJson)
            ?: return ScreenReadOutcome(
                error = "Authorized read_screen did not return a nonce-matched untrusted-data envelope"
            )
        return ScreenReadOutcome(screen = parsed)
    }

    private suspend fun awaitTerminalExecution(
        executor: ToolExecutor,
        sessionId: String,
        immediateResult: ToolExecutionResult
    ): ToolExecutionResult {
        val approvalId = pendingApprovalId(immediateResult.outputJson) ?: return immediateResult
        if (executor !is ApprovalExecutionTracker) {
            return approvalResolutionFailure("Approval $approvalId is pending but the executor cannot await its outcome")
        }
        return executor.awaitApprovalExecution(sessionId, approvalId, APPROVAL_WAIT_TIMEOUT_MS)
            ?: approvalResolutionFailure("Approval $approvalId did not reach a terminal outcome")
    }

    private fun approvalResolutionFailure(message: String): ToolExecutionResult = ToolExecutionResult(
        success = false,
        outputJson = "{\"success\":false}",
        error = message
    )

    private fun pendingApprovalId(outputJson: String): String? {
        val output = runCatching {
            DroidKitJson.json.parseToJsonElement(outputJson).jsonObject
        }.getOrNull() ?: return null
        val status = output["status"]?.jsonPrimitive?.contentOrNull
        val executed = output["executed"]?.jsonPrimitive?.booleanOrNull
        if (status != "PENDING_APPROVAL" || executed == true) return null
        return output["approvalId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    private fun parseAuthorizedScreenOutput(outputJson: String): AuthorizedScreen? {
        val body = extractUntrustedEnvelopeBody(outputJson, expectedSource = "read_screen") ?: return null
        val screenElement = runCatching {
            DroidKitJson.json.parseToJsonElement(body).jsonObject["screen"]
        }.getOrNull() ?: return null
        val tree = runCatching {
            DroidKitJson.json.decodeFromJsonElement(ScreenTree.serializer(), screenElement)
        }.getOrNull() ?: return null
        return AuthorizedScreen(tree = tree, wrappedOutput = outputJson)
    }

    private fun extractUntrustedEnvelopeBody(text: String, expectedSource: String): String? {
        val opening = ENVELOPE_OPENING_REGEX.find(text) ?: return null
        val attributes = ENVELOPE_ATTRIBUTE_REGEX.findAll(opening.groupValues[1])
            .associate { match -> match.groupValues[1] to match.groupValues[2] }
        if (attributes["source"] != expectedSource) return null
        val nonce = attributes["nonce"]?.takeIf { it.isNotBlank() } ?: return null
        val closing = "\n<<<END_UNTRUSTED_DATA nonce=\"$nonce\">>>"
        if (!text.endsWith(closing)) return null
        return text.substring(opening.value.length, text.length - closing.length)
    }

    private fun validateRequiredParameters(skill: SkillScript, params: Map<String, String>) {
        val missing = skill.parameters
            .filter { it.required && !params.containsKey(it.name) }
            .map { it.name }
        require(missing.isEmpty()) {
            "Missing required skill parameter(s): ${missing.joinToString(", ")}"
        }
    }

    private fun prepareSteps(skill: SkillScript, params: Map<String, String>): List<PreparedStep> {
        val definitions = skill.parameters.associateBy { it.name }
        return skill.steps.sortedBy { it.index }.map { step ->
            PreparedStep(
                step = step,
                args = step.argsTemplate.mapValues { (_, value) ->
                    substituteTemplate(value, params, definitions)
                },
                selector = step.selector?.let { selector ->
                    selector.copy(
                        resourceId = selector.resourceId?.let { substituteTemplate(it, params, definitions) },
                        contentDesc = selector.contentDesc?.let { substituteTemplate(it, params, definitions) },
                        text = selector.text?.let { substituteTemplate(it, params, definitions) },
                        textContains = selector.textContains?.let { substituteTemplate(it, params, definitions) },
                        role = selector.role?.let { substituteTemplate(it, params, definitions) },
                        packageName = selector.packageName?.let { substituteTemplate(it, params, definitions) }
                    )
                },
                expectedPackage = step.expectedPackage?.let { substituteTemplate(it, params, definitions) },
                postConditionText = step.postConditionText?.let { substituteTemplate(it, params, definitions) }
            )
        }
    }

    private fun substituteTemplate(
        template: String,
        params: Map<String, String>,
        definitions: Map<String, dev.droidkit.pocketharness.core.SkillParameter>
    ): String = PLACEHOLDER_REGEX.replace(template) { match ->
        val name = match.groupValues[1]
        when {
            params.containsKey(name) -> params[name].orEmpty()
            definitions[name]?.required == false -> ""
            else -> throw IllegalArgumentException("Missing value for skill parameter '$name'")
        }
    }

    private fun UiSelector.hasLookupConstraints(): Boolean =
        !resourceId.isNullOrBlank() ||
            !contentDesc.isNullOrBlank() ||
            !text.isNullOrBlank() ||
            !textContains.isNullOrBlank() ||
            !role.isNullOrBlank() ||
            !packageName.isNullOrBlank()

    private fun UiSelector.hasStrongSemanticAnchor(): Boolean =
        !resourceId.isNullOrBlank() ||
            !contentDesc.isNullOrBlank() ||
            !text.isNullOrBlank() ||
            !textContains.isNullOrBlank()

    private fun findStrongSemanticMatch(tree: ScreenTree, selector: UiSelector): UiNode? {
        fun flatten(node: UiNode): List<UiNode> = listOf(node) + node.children.flatMap(::flatten)
        val candidates = tree.nodes.flatMap(::flatten).filter { node ->
            val packageMatches = selector.packageName.isNullOrBlank() ||
                node.pkg == selector.packageName ||
                (node.pkg == null && tree.packageName == selector.packageName)
            val roleMatches = selector.role.isNullOrBlank() || node.role.equals(selector.role, ignoreCase = true)
            packageMatches && roleMatches
        }
        return candidates.firstOrNull { node -> matchesStrongSemanticAnchor(node, selector) }
    }

    private fun matchesStrongSemanticAnchor(node: UiNode, selector: UiSelector?): Boolean {
        if (selector == null) return false
        val resourceMatches = selector.resourceId.isNullOrBlank() || node.resourceId == selector.resourceId
        val descMatches = selector.contentDesc.isNullOrBlank() || node.desc == selector.contentDesc
        val textMatches = selector.text.isNullOrBlank() || node.text == selector.text
        val containsMatches = selector.textContains.isNullOrBlank() ||
            node.text?.contains(selector.textContains.orEmpty(), ignoreCase = true) == true
        return resourceMatches && descMatches && textMatches && containsMatches
    }

    private fun applyResolvedCoordinates(
        toolName: String,
        args: Map<String, String>,
        resolvedNode: UiNode?,
        selector: UiSelector?
    ): Map<String, String> {
        val x = resolvedNode?.bounds?.centerX ?: selector?.fallbackX
        val y = resolvedNode?.bounds?.centerY ?: selector?.fallbackY
        if (x == null || y == null) return args

        val updated = args.toMutableMap()
        when (toolName) {
            "tap", "long_press" -> {
                updated["x"] = x.toString()
                updated["y"] = y.toString()
            }
            "swipe" -> {
                updated["x1"] = x.toString()
                updated["y1"] = y.toString()
            }
            else -> {
                if (updated.containsKey("x")) updated["x"] = x.toString()
                if (updated.containsKey("y")) updated["y"] = y.toString()
                if (updated.containsKey("x1")) updated["x1"] = x.toString()
                if (updated.containsKey("y1")) updated["y1"] = y.toString()
            }
        }
        return updated
    }

    private fun ScreenTree.containsText(expected: String): Boolean {
        fun nodeMatches(node: UiNode): Boolean {
            val matches = node.text?.contains(expected, ignoreCase = true) == true ||
                node.desc?.contains(expected, ignoreCase = true) == true
            return matches || node.children.any(::nodeMatches)
        }
        return nodes.any(::nodeMatches)
    }

    private fun failureResult(
        skill: SkillScript,
        startedAtNanos: Long,
        stepsExecuted: Int,
        failedStepIndex: Int,
        failureReason: String,
        actualScreenTree: String?,
        stepResults: List<SkillReplayStepResult>
    ): SkillReplayResult {
        val durationMs = elapsedMillisSince(startedAtNanos)
        return SkillReplayResult(
            skillId = skill.id,
            success = false,
            stepsExecuted = stepsExecuted,
            totalSteps = skill.steps.size,
            durationMs = durationMs,
            speedupFactor = speedupFactor(skill.stats.baselineLlmDurationMs, durationMs),
            fallbackRequired = true,
            failedStepIndex = failedStepIndex,
            failureReason = failureReason,
            actualScreenTree = actualScreenTree,
            stepResults = stepResults
        )
    }

    private fun elapsedMillisSince(startedAtNanos: Long): Long =
        ((System.nanoTime() - startedAtNanos) / 1_000_000L).coerceAtLeast(1L)

    private fun speedupFactor(baselineLlmDurationMs: Long, replayDurationMs: Long): Double =
        if (baselineLlmDurationMs <= 0L || replayDurationMs <= 0L) {
            1.0
        } else {
            baselineLlmDurationMs.toDouble() / replayDurationMs.toDouble()
        }
}

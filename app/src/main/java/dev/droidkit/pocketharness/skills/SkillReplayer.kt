package dev.droidkit.pocketharness.skills

import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.SkillScript
import dev.droidkit.pocketharness.core.SkillStep
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.ToolExecutor
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.core.UiSelector
import dev.droidkit.pocketharness.core.ScreenReaderProvider
import dev.droidkit.pocketharness.core.SkillReplayResult
import dev.droidkit.pocketharness.core.SkillReplayStepResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Deterministically replays a compiled skill without invoking an LLM.
 *
 * Every action still goes through the supplied [ToolExecutor], so policy checks,
 * approvals, auditing, and injection protections remain in force during replay.
 */
class SkillReplayer(
    private val screenReader: ScreenReaderProvider
) {
    private data class PreparedStep(
        val step: SkillStep,
        val args: Map<String, String>,
        val selector: UiSelector?,
        val expectedPackage: String?,
        val postConditionText: String?
    )

    companion object {
        private val PLACEHOLDER_REGEX = Regex("\\{([A-Za-z][A-Za-z0-9_]*)\\}")
        private const val REPLAY_AGENT_NAME = "droidkit-skill-replayer"
        private val COORDINATE_TOOLS = setOf("tap", "long_press", "swipe")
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
        var lastScreen = readScreenSafely(displayId)
        val stepResults = mutableListOf<SkillReplayStepResult>()

        fun failStep(
            prepared: PreparedStep,
            reason: String,
            selectorMatched: Boolean = false,
            fallbackCoordinatesUsed: Boolean = false,
            postConditionMatched: Boolean? = null
        ): SkillReplayResult {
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
                actualScreenTree = lastScreen,
                stepResults = stepResults.toList()
            )
        }

        // expectedPackage is a post-condition (where a step should leave us), so the precondition for a
        // step is the previous step's expectedPackage, not its own.
        var requiredPackageBeforeStep: String? = null
        for (prepared in preparedSteps) {
            val beforeLookup = readScreenSafely(displayId)
            if (beforeLookup != null) lastScreen = beforeLookup

            val selector = prepared.selector
            val hasStrongAnchor = selector?.hasStrongSemanticAnchor() == true
            val candidateNode = if (selector != null && selector.hasLookupConstraints()) {
                if (hasStrongAnchor) {
                    lastScreen?.let { findStrongSemanticMatch(it, selector) }
                } else {
                    findNodeSafely(displayId, selector)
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
            val preExecutionPackage = lastScreen?.packageName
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
                executor.executeTool(
                    ToolExecutionRequest(
                        sessionId = sessionId,
                        agentName = REPLAY_AGENT_NAME,
                        displayId = displayId,
                        toolName = prepared.step.toolName,
                        args = args,
                        activePackage = lastScreen?.packageName,
                        targetNode = resolvedNode
                    )
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastScreen = readScreenSafely(displayId) ?: lastScreen
                return failStep(
                    prepared = prepared,
                    reason = "Tool execution threw: ${error.message ?: error.javaClass.simpleName}",
                    selectorMatched = selectorMatched,
                    fallbackCoordinatesUsed = fallbackCoordinatesUsed
                )
            }

            val afterExecution = readScreenSafely(displayId)
            if (afterExecution != null) lastScreen = afterExecution

            if (!executionResult.success) {
                return failStep(
                    prepared = prepared,
                    reason = "Tool execution failed: ${executionResult.error ?: "unknown error"}",
                    selectorMatched = selectorMatched,
                    fallbackCoordinatesUsed = fallbackCoordinatesUsed
                )
            }

            if (prepared.step.delayMs > 0L) {
                delay(prepared.step.delayMs)
            }

            val postScreen = readScreenSafely(displayId)
            if (postScreen != null) lastScreen = postScreen

            val actualPackage = postScreen?.packageName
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
                val satisfied = postScreen?.containsText(postConditionText) == true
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

    private fun readScreenSafely(displayId: Int): ScreenTree? = try {
        screenReader.readScreen(displayId)
    } catch (_: Exception) {
        null
    }

    private fun findNodeSafely(displayId: Int, selector: UiSelector): UiNode? = try {
        screenReader.findNodeBySelector(displayId, selector)
    } catch (_: Exception) {
        null
    }

    private fun failureResult(
        skill: SkillScript,
        startedAtNanos: Long,
        stepsExecuted: Int,
        failedStepIndex: Int,
        failureReason: String,
        actualScreenTree: ScreenTree?,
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

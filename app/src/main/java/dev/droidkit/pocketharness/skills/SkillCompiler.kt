package dev.droidkit.pocketharness.skills

import dev.droidkit.pocketharness.core.SkillParameter
import dev.droidkit.pocketharness.core.SkillScript
import dev.droidkit.pocketharness.core.SkillStats
import dev.droidkit.pocketharness.core.SkillStep
import dev.droidkit.pocketharness.core.UiNode
import dev.droidkit.pocketharness.core.UiSelector
import java.util.UUID

/**
 * Compiles a successful recorded trajectory into a deterministic, parameterised skill.
 */
class SkillCompiler {
    companion object {
        val ACTIONABLE_TOOLS: Set<String> = setOf(
            "open_app",
            "tap",
            "long_press",
            "swipe",
            "type_text",
            "press_key",
            "set_setting",
            "wait_for",
            "act_on_notification"
        )

        val READ_ONLY_TOOLS: Set<String> = setOf(
            "read_screen",
            "screen_diff",
            "screenshot"
        )

        private val PLACEHOLDER_REGEX = Regex("\\{([A-Za-z][A-Za-z0-9_]*)\\}")
        private val PARAMETER_NAME_REGEX = Regex("[A-Za-z][A-Za-z0-9_]*")
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private val PACKAGE_ARGUMENT_KEYS = listOf(
            "packageName",
            "package",
            "pkg",
            "appPackage",
            "targetPackage"
        )
        private val POST_CONDITION_ARGUMENT_KEYS = listOf(
            "postConditionText",
            "expectedText",
            "waitText"
        )

        fun generateSkillId(): String = "skill-${UUID.randomUUID()}"
    }

    fun compile(
        trajectory: RecordedTrajectory,
        parameterHints: Map<String, String> = emptyMap(),
        llmCallCount: Int = 1,
        baselineLlmDurationMs: Long? = null,
        skillId: String = generateSkillId()
    ): SkillScript? {
        val actionableSteps = trajectory.steps.filter { recorded ->
            normalizeToolName(recorded.toolName) in ACTIONABLE_TOOLS
        }
        if (actionableSteps.isEmpty()) return null

        val parameters = inferParameters(trajectory, parameterHints)
        val substitute = { value: String? -> substituteParameters(value, parameters) }

        val compiledSteps = actionableSteps.mapIndexed { index, recorded ->
            val toolName = normalizeToolName(recorded.toolName)
            val argsTemplate = recorded.args.mapValues { (_, value) -> substitute(value) ?: value }
            val selector = recorded.targetNode?.let { node -> selectorFromNode(node, substitute) }
            val postConditionText = inferPostConditionText(recorded, toolName, argsTemplate, substitute)

            SkillStep(
                index = index,
                toolName = toolName,
                argsTemplate = argsTemplate,
                selector = selector,
                expectedPackage = inferExpectedPackage(recorded, argsTemplate),
                postConditionText = postConditionText,
                delayMs = 200L
            )
        }

        val now = System.currentTimeMillis()
        return SkillScript(
            id = skillId,
            name = substitute(trajectory.session.name) ?: trajectory.session.name,
            description = substitute(trajectory.session.description) ?: trajectory.session.description,
            targetPackage = trajectory.session.targetPackage,
            schemaVersion = 1,
            skillVersion = 1,
            parameters = parameters,
            steps = compiledSteps,
            stats = SkillStats(
                baselineLlmDurationMs = baselineLlmDurationMs?.coerceAtLeast(0L)
                    ?: trajectory.steps.sumOf { it.durationMs.coerceAtLeast(0L) },
                baselineLlmCalls = llmCallCount.coerceAtLeast(0)
            ),
            createdAtMs = now,
            updatedAtMs = now
        )
    }

    fun compile(
        session: SkillRecordingSession,
        steps: List<RecordedSkillStep>,
        parameterHints: Map<String, String> = emptyMap(),
        llmCallCount: Int = 1,
        baselineLlmDurationMs: Long? = null,
        skillId: String = generateSkillId()
    ): SkillScript? = compile(
        trajectory = RecordedTrajectory(session = session, steps = steps),
        parameterHints = parameterHints,
        llmCallCount = llmCallCount,
        baselineLlmDurationMs = baselineLlmDurationMs,
        skillId = skillId
    )

    private fun normalizeToolName(toolName: String): String = toolName.trim().lowercase()

    private fun inferParameters(
        trajectory: RecordedTrajectory,
        parameterHints: Map<String, String>
    ): List<SkillParameter> {
        val examplesByName = linkedMapOf<String, String>()
        val detectedNames = linkedSetOf<String>()

        fun ensureParameter(name: String, example: String = "") {
            if (!isValidParameterName(name)) return
            val existing = examplesByName[name]
            if (existing == null) {
                examplesByName[name] = example
            } else if (existing.isBlank() && example.isNotBlank()) {
                examplesByName[name] = example
            }
        }

        fun collectPlaceholders(value: String?) {
            if (value == null) return
            PLACEHOLDER_REGEX.findAll(value).forEach { match ->
                detectedNames += match.groupValues[1]
            }
        }

        collectPlaceholders(trajectory.session.name)
        collectPlaceholders(trajectory.session.description)
        trajectory.steps.forEach { step ->
            step.args.values.forEach(::collectPlaceholders)
            step.targetNode?.let { node ->
                collectPlaceholders(node.resourceId)
                collectPlaceholders(node.text)
                collectPlaceholders(node.desc)
            }
        }
        detectedNames.forEach { ensureParameter(it) }

        parameterHints.forEach { (rawKey, rawValue) ->
            val keyPlaceholder = singlePlaceholderName(rawKey)
            val valuePlaceholder = singlePlaceholderName(rawValue)
            val keyIsLiteral = rawKey.isNotBlank() && recordingContainsLiteral(trajectory.steps, rawKey)
            val valueIsLiteral = rawValue.isNotBlank() && recordingContainsLiteral(trajectory.steps, rawValue)
            val keyLooksLikeName = isValidParameterName(keyPlaceholder ?: rawKey)
            val valueLooksLikeName = isValidParameterName(valuePlaceholder ?: rawValue)

            val reverseMapping = when {
                valuePlaceholder != null -> true
                keyPlaceholder != null -> false
                detectedNames.contains(rawValue) && !detectedNames.contains(rawKey) -> true
                detectedNames.contains(rawKey) && !detectedNames.contains(rawValue) -> false
                keyIsLiteral && valueLooksLikeName && (!valueIsLiteral || !keyLooksLikeName) -> true
                else -> false
            }

            if (reverseMapping) {
                val name = valuePlaceholder ?: rawValue
                if (isValidParameterName(name)) ensureParameter(name, rawKey)
            } else {
                val name = keyPlaceholder ?: rawKey
                if (isValidParameterName(name)) ensureParameter(name, rawValue)
            }
        }

        return examplesByName.map { (name, example) ->
            SkillParameter(
                name = name,
                description = "Runtime value for $name",
                example = example,
                required = true
            )
        }
    }

    private fun substituteParameters(value: String?, parameters: List<SkillParameter>): String? {
        var substituted = value ?: return null
        parameters
            .filter { it.example.isNotBlank() }
            .sortedByDescending { it.example.length }
            .forEach { parameter ->
                substituted = substituted.replace(parameter.example, "{${parameter.name}}")
            }
        return substituted
    }

    private fun selectorFromNode(
        node: UiNode,
        substitute: (String?) -> String?
    ): UiSelector {
        val ownAnchor = !node.resourceId.isNullOrBlank() || !node.desc.isNullOrBlank() || !node.text.isNullOrBlank()
        if (!ownAnchor) {
            // A tapped list row is usually an unlabeled container whose label lives in a child. Anchor
            // on that label so replay finds the row wherever it moved, and reports a fallback when it
            // is genuinely gone, instead of blindly re-tapping stale coordinates.
            descendantLabel(node)?.let { label ->
                return UiSelector(
                    text = substitute(label),
                    packageName = node.pkg,
                    fallbackX = node.bounds.centerX,
                    fallbackY = node.bounds.centerY
                )
            }
        }
        return UiSelector(
            resourceId = substitute(node.resourceId),
            contentDesc = substitute(node.desc),
            text = substitute(node.text),
            role = node.role,
            packageName = node.pkg,
            fallbackX = node.bounds.centerX,
            fallbackY = node.bounds.centerY
        )
    }

    private fun descendantLabel(node: UiNode): String? {
        for (child in node.children) {
            child.text?.takeIf { it.isNotBlank() }?.let { return it }
            descendantLabel(child)?.let { return it }
        }
        return null
    }

    private fun inferExpectedPackage(
        recorded: RecordedSkillStep,
        argsTemplate: Map<String, String>
    ): String? {
        PACKAGE_ARGUMENT_KEYS.forEach { key ->
            val value = argsTemplate[key]
            if (!value.isNullOrBlank()) return value
        }
        // System UI (shade, scrims, recents, transition overlays) is transient chrome, not the app a
        // step leaves us in; pinning it makes replays fail on animation timing.
        // If the post-step screen was only System UI, the real destination is unknown: leave it unchecked
        // rather than guessing from the pre-step screen (wrong for BACK/HOME-style steps).
        val post = recorded.postScreen?.packageName
        if (post == SYSTEM_UI_PACKAGE) return null
        return listOf(post, recorded.targetNode?.pkg, recorded.preScreen?.packageName)
            .firstOrNull { !it.isNullOrBlank() && it != SYSTEM_UI_PACKAGE }
    }

    private fun inferPostConditionText(
        recorded: RecordedSkillStep,
        toolName: String,
        argsTemplate: Map<String, String>,
        substitute: (String?) -> String?
    ): String? {
        POST_CONDITION_ARGUMENT_KEYS.forEach { key ->
            val value = argsTemplate[key]
            if (!value.isNullOrBlank()) return value
        }

        if (toolName == "wait_for") {
            listOf("text", "textContains", "expectedText").forEach { key ->
                val value = argsTemplate[key]
                if (!value.isNullOrBlank()) return value
            }
        }

        val preTexts = textSet(recorded.preScreen?.nodes.orEmpty())
        val postTexts = textSet(recorded.postScreen?.nodes.orEmpty())
        val addedTexts = (postTexts - preTexts).toList()
        return if (addedTexts.size == 1) substitute(addedTexts.first()) else null
    }

    private fun textSet(nodes: List<UiNode>): Set<String> {
        val result = linkedSetOf<String>()
        fun visit(node: UiNode) {
            node.text?.trim()?.takeIf { it.isNotEmpty() }?.let(result::add)
            node.children.forEach(::visit)
        }
        nodes.forEach(::visit)
        return result
    }

    private fun recordingContainsLiteral(steps: List<RecordedSkillStep>, literal: String): Boolean {
        fun String?.containsLiteral(): Boolean = this?.contains(literal) == true
        return steps.any { step ->
            step.args.values.any { it.containsLiteral() } ||
                step.targetNode?.text.containsLiteral() ||
                step.targetNode?.desc.containsLiteral()
        }
    }

    private fun singlePlaceholderName(value: String): String? {
        val match = PLACEHOLDER_REGEX.matchEntire(value.trim()) ?: return null
        return match.groupValues[1]
    }

    private fun isValidParameterName(name: String): Boolean =
        PARAMETER_NAME_REGEX.matches(name)
}

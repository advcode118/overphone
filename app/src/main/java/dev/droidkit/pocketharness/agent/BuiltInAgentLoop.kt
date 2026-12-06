package dev.droidkit.pocketharness.agent

import dev.droidkit.pocketharness.core.BuiltInAgentController
import dev.droidkit.pocketharness.core.ChatMessage
import dev.droidkit.pocketharness.core.LlmConfig
import dev.droidkit.pocketharness.core.SkillEngine
import dev.droidkit.pocketharness.core.SkillParameter
import dev.droidkit.pocketharness.core.SkillReplayResult
import dev.droidkit.pocketharness.core.SkillScript
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.ToolExecutionResult
import dev.droidkit.pocketharness.core.ToolExecutor
import dev.droidkit.pocketharness.core.TrustEngine
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class BuiltInAgentLoop(
    private val toolExecutor: ToolExecutor,
    private val skillEngine: SkillEngine,
    private val trustEngine: TrustEngine,
    private val voiceCommandController: VoiceCommandController? = null,
    private val llmClientFactory: (LlmConfig) -> LlmProviderClient = { config -> LlmProviderClient(config) },
    externalScope: CoroutineScope? = null,
    private val sessionId: String = "builtin-agent",
    private val agentName: String = "DroidKit Built-in Agent",
    private val maxIterations: Int = 15
) : BuiltInAgentController {
    private val scope = externalScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runMutex = Mutex()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isListeningVoice = MutableStateFlow(false)
    override val isListeningVoice: StateFlow<Boolean> = _isListeningVoice.asStateFlow()

    private val _llmConfig = MutableStateFlow(LlmConfig())
    override val llmConfig: StateFlow<LlmConfig> = _llmConfig.asStateFlow()

    private val conversation = mutableListOf<LlmMessage>()

    @Volatile
    private var stopRequested = false

    @Volatile
    private var currentRunJob: Job? = null

    init {
        voiceCommandController?.onFinalCommand = { command ->
            scope.launch { sendUserPrompt(command, isVoice = true) }
        }
        voiceCommandController?.onListeningStateChanged = { listening ->
            _isListeningVoice.value = listening
        }
    }

    override fun updateConfig(config: LlmConfig) {
        _llmConfig.value = config
    }

    override suspend fun sendUserPrompt(prompt: String, isVoice: Boolean) {
        if (prompt.isBlank()) return
        var jobReference: Job? = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runMutex.withLock {
                stopRequested = false
                _isRunning.value = true
                try {
                    executePrompt(prompt, isVoice)
                } finally {
                    repairIncompleteToolCalls("Run stopped before this tool result was produced.")
                    _isRunning.value = false
                    if (currentRunJob === jobReference) currentRunJob = null
                }
            }
        }
        jobReference = job
        currentRunJob = job
        job.start()
        try {
            job.join()
        } catch (cancelled: CancellationException) {
            if (!stopRequested && !trustEngine.killSwitchActive.value) throw cancelled
        }
    }

    override fun stopCurrentRun() {
        stopRequested = true
        currentRunJob?.cancel()
    }

    override fun startVoiceInput() {
        voiceCommandController?.startListening()
    }

    override fun stopVoiceInput() {
        voiceCommandController?.stopListening()
    }

    private suspend fun executePrompt(prompt: String, isVoice: Boolean) {
        ensureSystemMessage()
        appendChatMessage(role = "user", content = prompt, isVoice = isVoice)
        val skillMatch = findMatchingSkill(prompt)
        val modelPrompt = if (skillMatch == null) {
            prompt
        } else {
            "User requested ${opaqueSkillReference(skillMatch.skill.id)}. Invocation details are available only in wrapped untrusted tool output."
        }
        synchronized(conversation) {
            conversation += LlmMessage(role = "user", content = modelPrompt)
        }

        try {
            coroutineScope {
                val killSwitchMonitor = launch {
                    trustEngine.killSwitchActive.collect { active ->
                        if (active) stopCurrentRun()
                    }
                }
                try {
                    executePromptWithStopChecks(prompt, isVoice, skillMatch)
                } finally {
                    killSwitchMonitor.cancel()
                }
            }
        } catch (cancelled: CancellationException) {
            if (!stopRequested && !trustEngine.killSwitchActive.value) throw cancelled
            appendStoppedMessage()
        }
    }

    private suspend fun executePromptWithStopChecks(prompt: String, isVoice: Boolean, skillMatch: SkillMatch?) {
        checkNotStopped()

        if (skillMatch != null) {
            val session = trustEngine.createOrGetSession(sessionId, agentName)
            appendSkillInvocationToolOutput(prompt, skillMatch.skill.id, session.sessionId)
            val replayResult = skillEngine.replaySkill(
                skillId = skillMatch.skill.id,
                params = skillMatch.params,
                sessionId = session.sessionId,
                displayId = session.displayId,
                executor = toolExecutor
            )
            checkNotStopped()
            if (replayResult.success && !replayResult.fallbackRequired) {
                val speedup = if (replayResult.speedupFactor > 1.0) {
                    " (${formatDecimal(replayResult.speedupFactor)}x faster than the LLM baseline)"
                } else {
                    ""
                }
                val text = "Done — replayed ${opaqueSkillReference(skillMatch.skill.id)}$speedup."
                appendChatMessage(role = "assistant", content = text)
                synchronized(conversation) {
                    conversation += LlmMessage(role = "assistant", content = text)
                }
                if (isVoice) voiceCommandController?.speakSummary(text)
                return
            }
            appendReplayFallbackDiagnostics(
                skillMatch = skillMatch,
                replayResult = replayResult,
                sessionId = session.sessionId
            )
        }

        val client = llmClientFactory(_llmConfig.value)
        try {
            val finalText = runLlmLoop(client)
            if (isVoice && finalText.isNotBlank()) {
                voiceCommandController?.speakSummary(finalText)
            }
        } finally {
            client.close()
        }
    }

    private fun appendSkillInvocationToolOutput(prompt: String, skillId: String, sessionId: String) {
        val invocationJson = buildString {
            append("{\"event\":\"skill_invocation\"")
            append(",\"skillReference\":").append(jsonString(opaqueSkillReference(skillId)))
            append(",\"invocationText\":").append(jsonString(prompt))
            append("}")
        }
        val (wrapped, scan) = trustEngine.wrapUntrustedText("user_invocation", invocationJson)
        if (scan.flagged) {
            trustEngine.markSessionTainted(sessionId, scan)
        }
        val toolCallId = "skill-invocation-${System.nanoTime()}"
        synchronized(conversation) {
            conversation += LlmMessage(
                role = "assistant",
                toolCalls = listOf(
                    LlmToolCall(
                        id = toolCallId,
                        name = "user_invocation",
                        arguments = emptyMap()
                    )
                )
            )
            conversation += LlmMessage(
                role = "tool",
                toolCallId = toolCallId,
                name = "user_invocation",
                content = wrapped
            )
        }
    }

    private fun appendReplayFallbackDiagnostics(
        skillMatch: SkillMatch,
        replayResult: SkillReplayResult,
        sessionId: String
    ) {
        val diagnostics = buildString {
            append("{\"event\":\"skill_replay_fallback\"")
            append(",\"skillName\":").append(jsonString(skillMatch.skill.name))
            append(",\"skillId\":").append(jsonString(skillMatch.skill.id))
            replayResult.failedStepIndex?.let { append(",\"failedStepIndex\":").append(it) }
            replayResult.failureReason?.takeIf { it.isNotBlank() }?.let {
                append(",\"failureReason\":").append(jsonString(it))
            }
            append(",\"stepsExecuted\":").append(replayResult.stepsExecuted)
            append(",\"message\":").append(
                jsonString("Deterministic replay did not complete; continue with the normal tool loop.")
            )
            append("}")
        }
        val (wrappedDiagnostics, scan) = trustEngine.wrapUntrustedText("skill_replay_diagnostics", diagnostics)
        if (scan.flagged) {
            trustEngine.markSessionTainted(sessionId, scan)
        }
        val callId = "skill-replay-diagnostics-${UUID.randomUUID()}"
        synchronized(conversation) {
            conversation += LlmMessage(
                role = "assistant",
                toolCalls = listOf(
                    LlmToolCall(
                        id = callId,
                        name = "skill_replay_diagnostics",
                        arguments = emptyMap()
                    )
                )
            )
            conversation += LlmMessage(
                role = "tool",
                content = wrappedDiagnostics.truncateForLlm(),
                toolCallId = callId,
                name = "skill_replay_diagnostics"
            )
        }
    }

    private suspend fun runLlmLoop(client: LlmProviderClient): String {
        var iterations = 0
        var finalText = ""

        while (iterations < maxIterations) {
            checkNotStopped()
            val completion = client.complete(conversationSnapshot(), AgentToolDefinitions.all)
            iterations += 1
            checkNotStopped()

            if (completion.text.isNotBlank() || completion.toolCalls.isNotEmpty()) {
                synchronized(conversation) {
                    conversation += LlmMessage(
                        role = "assistant",
                        content = completion.text,
                        toolCalls = completion.toolCalls
                    )
                }
                if (completion.text.isNotBlank()) {
                    appendChatMessage(
                        role = "assistant",
                        content = completion.text,
                        toolCalls = completion.toolCalls.map { it.name }
                    )
                }
            }

            if (completion.toolCalls.isEmpty()) {
                finalText = completion.text.ifBlank { "I could not produce a response." }
                if (completion.text.isBlank()) {
                    appendChatMessage(role = "assistant", content = finalText)
                    synchronized(conversation) {
                        conversation += LlmMessage(role = "assistant", content = finalText)
                    }
                }
                return finalText
            }

            var terminalSummary: String? = null
            completion.toolCalls.forEach { call ->
                checkNotStopped()
                val result = executeToolCall(call)
                val llmContent = toolContentForLlm(result)
                synchronized(conversation) {
                    conversation += LlmMessage(
                        role = "tool",
                        content = llmContent,
                        toolCallId = call.id,
                        name = call.name
                    )
                }
                appendChatMessage(
                    role = "tool",
                    content = toolContentForUi(result),
                    toolCalls = listOf(call.name)
                )
                if (call.name == "finish_task" && result.success) {
                    terminalSummary = call.arguments["summary"]?.takeIf { it.isNotBlank() }
                        ?: completion.text.takeIf { it.isNotBlank() }
                        ?: "Task complete."
                }
            }

            terminalSummary?.let { summary ->
                appendChatMessage(role = "assistant", content = summary)
                synchronized(conversation) {
                    conversation += LlmMessage(role = "assistant", content = summary)
                }
                return summary
            }
        }

        finalText = "I stopped after reaching the $maxIterations-step safety limit before completing the task."
        appendChatMessage(role = "assistant", content = finalText)
        synchronized(conversation) {
            conversation += LlmMessage(role = "assistant", content = finalText)
        }
        return finalText
    }

    private suspend fun executeToolCall(call: LlmToolCall): ToolExecutionResult {
        if (call.name == "finish_task") {
            val summary = call.arguments["summary"].orEmpty()
            return ToolExecutionResult(
                success = true,
                outputJson = "{\"success\":true,\"summary\":${jsonString(summary)}}"
            )
        }
        val session = trustEngine.createOrGetSession(sessionId, agentName)
        val request = ToolExecutionRequest(
            sessionId = session.sessionId,
            agentName = agentName,
            displayId = session.displayId,
            toolName = call.name,
            args = call.arguments
        )
        return try {
            toolExecutor.executeTool(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            ToolExecutionResult(
                success = false,
                outputJson = "{}",
                error = error.message ?: error.javaClass.simpleName
            )
        }
    }

    private fun findMatchingSkill(prompt: String): SkillMatch? {
        val normalizedPrompt = normalize(prompt)
        if (normalizedPrompt.isBlank()) return null
        val promptTokens = significantTokens(normalizedPrompt)

        return skillEngine.skills.value
            .mapNotNull { skill ->
                val normalizedName = normalize(skill.name)
                val nameTokens = significantTokens(normalizedName)
                val descriptionTokens = significantTokens(normalize(skill.description))
                val packageTokens = skill.targetPackage
                    .split('.', '-', '_')
                    .map { it.lowercase() }
                    .filter { it.length > 2 && it !in setOf("com", "android", "app") }
                    .toSet()

                val overlap = promptTokens.intersect(nameTokens + descriptionTokens + packageTokens).size
                val exactName = normalizedName.isNotBlank() && normalizedPrompt.contains(normalizedName)
                val score = overlap * 2 + if (exactName) 5 else 0
                if (score < 3) return@mapNotNull null

                val params = extractParameters(prompt, skill)
                val missingRequired = skill.parameters
                    .filter { it.required }
                    .map { it.name }
                    .filter { params[it].isNullOrBlank() }
                if (missingRequired.isNotEmpty()) return@mapNotNull null

                SkillMatch(skill = skill, score = score, params = params)
            }
            .maxByOrNull { it.score }
    }

    private fun extractParameters(prompt: String, skill: SkillScript): Map<String, String> {
        val output = mutableMapOf<String, String>()
        skill.parameters.forEach { parameter ->
            explicitParameterValue(prompt, parameter.name)?.let { output[parameter.name] = it }
        }

        skill.parameters.forEach { parameter ->
            if (!output[parameter.name].isNullOrBlank()) return@forEach
            inferParameterValue(prompt, parameter, skill)?.let { output[parameter.name] = it }
        }

        return output
    }

    private fun explicitParameterValue(prompt: String, parameterName: String): String? {
        val escapedName = Regex.escape(parameterName)
        val regex = Regex(
            "(?:^|\\s)$escapedName\\s*[=:]\\s*(?:\"([^\"]+)\"|'([^']+)'|([^,;\\n]+))",
            RegexOption.IGNORE_CASE
        )
        val match = regex.find(prompt) ?: return null
        return match.groupValues.asSequence()
            .drop(1)
            .firstOrNull { it.isNotBlank() }
            ?.trim()
    }

    private fun inferParameterValue(prompt: String, parameter: SkillParameter, skill: SkillScript): String? {
        return when (normalize(parameter.name).replace(' ', '_')) {
            "destination", "dest", "location", "address", "dropoff", "drop_off" ->
                valueAfterAny(prompt, listOf(" to ", " into ", " towards "))
            "origin", "pickup", "pick_up", "start", "from" ->
                valueAfterAny(prompt, listOf(" from "))
            "query", "search", "search_query", "term" ->
                valueAfterAny(prompt, listOf(" for ", " search "))
            "message", "text", "body", "content" ->
                valueAfterAny(prompt, listOf(" saying ", " that says ", " message "))
            "recipient", "contact", "person", "name" ->
                valueAfterAny(prompt, listOf(" to "))
            "app", "application", "package", "package_name" ->
                skill.targetPackage.takeIf { it.isNotBlank() }
            else -> null
        }?.cleanParameterValue()
    }

    private fun valueAfterAny(prompt: String, markers: List<String>): String? {
        val lowerPrompt = prompt.lowercase()
        return markers.asSequence()
            .mapNotNull { marker ->
                val index = lowerPrompt.lastIndexOf(marker.lowercase())
                if (index < 0) null else prompt.substring(index + marker.length).trim()
            }
            .firstOrNull { it.isNotBlank() }
    }

    private fun String.cleanParameterValue(): String =
        trim().trimEnd('.', '!', '?', ',', ';').trim()

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun opaqueSkillReference(skillId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(skillId.toByteArray(Charsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
        return "skill-${digest.take(16)}"
    }

    private fun significantTokens(normalizedText: String): Set<String> =
        normalizedText.split(' ')
            .filter { it.length > 2 && it !in stopWords }
            .toSet()

    private fun ensureSystemMessage() {
        synchronized(conversation) {
            if (conversation.none { it.role == "system" }) {
                conversation += LlmMessage(role = "system", content = systemPrompt)
            }
        }
    }

    private fun conversationSnapshot(): List<LlmMessage> = synchronized(conversation) { conversation.toList() }

    private fun appendChatMessage(
        role: String,
        content: String,
        toolCalls: List<String> = emptyList(),
        isVoice: Boolean = false
    ): ChatMessage {
        val message = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = role,
            content = content,
            toolCalls = toolCalls,
            isVoice = isVoice
        )
        _messages.value = _messages.value + message
        return message
    }

    private fun appendStoppedMessage() {
        val reason = if (trustEngine.killSwitchActive.value) {
            "Stopped because the kill switch is active."
        } else {
            "Stopped."
        }
        if (_messages.value.lastOrNull()?.content != reason) {
            appendChatMessage(role = "assistant", content = reason)
        }
    }

    private fun repairIncompleteToolCalls(reason: String) {
        synchronized(conversation) {
            val answeredToolIds = conversation.mapNotNull { message ->
                if (message.role == "tool") message.toolCallId else null
            }.toMutableSet()
            val repaired = mutableListOf<LlmMessage>()
            conversation.forEach { message ->
                repaired += message
                if (message.role == "assistant") {
                    message.toolCalls.forEach { call ->
                        if (call.id !in answeredToolIds) {
                            repaired += LlmMessage(
                                role = "tool",
                                content = reason,
                                toolCallId = call.id,
                                name = call.name
                            )
                            answeredToolIds += call.id
                        }
                    }
                }
            }
            conversation.clear()
            conversation.addAll(repaired)
        }
    }

    private fun checkNotStopped() {
        if (stopRequested || trustEngine.killSwitchActive.value) {
            throw CancellationException("Built-in agent run stopped")
        }
    }

    private fun toolContentForLlm(result: ToolExecutionResult): String {
        val content = when {
            result.success -> result.outputJson.ifBlank { "{\"success\":true}" }
            else -> buildString {
                append("{\"success\":false")
                result.error?.let { append(",\"error\":").append(jsonString(it)) }
                append("}")
            }
        }
        return content.truncateForLlm()
    }

    private fun toolContentForUi(result: ToolExecutionResult): String {
        val content = if (result.success) {
            result.outputJson.ifBlank { "Tool completed successfully" }
        } else {
            "Tool failed: ${result.error ?: "unknown error"}"
        }
        return if (content.length > 1_000) content.take(1_000) + "…" else content
    }

    private fun String.truncateForLlm(): String {
        if (length <= 6_000) return this
        val envelope = splitUntrustedEnvelope()
            ?: return take(6_000) + "…[truncated]"
        val suffix = "\n…[truncated]"
        val maxBodyLength = 6_000 - envelope.opening.length - envelope.closing.length
        if (maxBodyLength <= suffix.length) return take(6_000) + "…[truncated]"
        val truncatedBody = envelope.body.take(maxBodyLength - suffix.length) + suffix
        return envelope.opening + truncatedBody + envelope.closing
    }

    private data class UntrustedEnvelopeParts(
        val opening: String,
        val body: String,
        val closing: String
    )

    private fun String.splitUntrustedEnvelope(): UntrustedEnvelopeParts? {
        if (!startsWith("<<<UNTRUSTED_DATA ")) return null
        val openingEndMarker = indexOf(">>>\n")
        if (openingEndMarker < 0) return null
        val openingEnd = openingEndMarker + ">>>\n".length
        val opening = substring(0, openingEnd)
        val nonce = Regex("\\bnonce=\"([^\"]+)\"").find(opening)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val closing = "\n<<<END_UNTRUSTED_DATA nonce=\"$nonce\">>>"
        if (!endsWith(closing) || length < openingEnd + closing.length) return null
        return UntrustedEnvelopeParts(
            opening = opening,
            body = substring(openingEnd, length - closing.length),
            closing = closing
        )
    }

    private fun jsonString(value: String): String {
        val escaped = buildString(value.length + 2) {
            append('"')
            value.forEach { char ->
                when (char) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(char)
                }
            }
            append('"')
        }
        return escaped
    }

    private fun formatDecimal(value: Double): String =
        if (value >= 10.0) value.toInt().toString() else String.format(Locale.US, "%.1f", value)

    private data class SkillMatch(
        val skill: SkillScript,
        val score: Int,
        val params: Map<String, String>
    )

    companion object {
        private val stopWords = setOf(
            "the", "and", "for", "with", "please", "hey", "harness", "droidkit",
            "cheapest", "best", "now", "can", "you", "that", "this"
        )

        private const val systemPrompt = """
You are the built-in DroidKit Android automation agent. Complete the user's request by calling the provided device-control tools. Use read_screen before choosing tap, swipe, or typing coordinates, and re-read the screen when it may have changed. Keep the number of steps small. Every device action must go through the provided tools; do not claim an action happened unless the corresponding tool succeeded. When the task is complete, provide a concise final answer or call finish_task with a concise summary. If a tool is denied or fails, adapt when safe or explain the blocker to the user.
"""
    }
}

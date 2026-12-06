package dev.droidkit.pocketharness.skills

import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.ScreenReaderProvider
import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.SkillEngine
import dev.droidkit.pocketharness.core.SkillReplayResult
import dev.droidkit.pocketharness.core.SkillScript
import dev.droidkit.pocketharness.core.SkillStats
import dev.droidkit.pocketharness.core.SkillStep
import dev.droidkit.pocketharness.core.SkillStorage
import dev.droidkit.pocketharness.core.ToolExecutor
import dev.droidkit.pocketharness.core.UiNode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Skill lifecycle engine: record, compile, replay, self-heal, persist, import, and export.
 */
class DroidKitSkillEngine(
    screenReader: ScreenReaderProvider,
    private val storage: SkillStorage? = null,
    private val estimatedCostPerLlmCallUsd: Double = 0.015
) : SkillEngine {
    private val recorder = SkillRecorder()
    private val compiler = SkillCompiler()
    private val replayer = SkillReplayer(screenReader)

    private val mutex = Mutex()
    private val skillsById = LinkedHashMap<String, SkillScript>()
    private val mutableSkills = MutableStateFlow<List<SkillScript>>(emptyList())

    override val skills: StateFlow<List<SkillScript>> = mutableSkills.asStateFlow()

    /** Loads skills persisted by [storage] into memory. Safe to call more than once. */
    suspend fun loadPersistedSkills() {
        val persisted = storage?.loadAllSkills().orEmpty()
        mutex.withLock {
            persisted.forEach { skill -> skillsById[skill.id] = skill }
            publishLocked()
        }
    }

    override fun startRecording(
        sessionId: String,
        name: String,
        description: String,
        targetPackage: String
    ) {
        recorder.startRecording(sessionId, name, description, targetPackage)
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
        recorder.recordStep(
            sessionId = sessionId,
            toolName = toolName,
            args = args,
            preScreen = preScreen,
            postScreen = postScreen,
            targetNode = targetNode,
            durationMs = durationMs
        )
    }

    override suspend fun finishAndCompile(
        sessionId: String,
        parameterHints: Map<String, String>,
        llmCallCount: Int,
        baselineLlmDurationMs: Long?
    ): SkillScript? {
        val trajectory = recorder.finishRecording(sessionId) ?: return null
        val compiled = compiler.compile(
            trajectory = trajectory,
            parameterHints = parameterHints,
            llmCallCount = llmCallCount,
            baselineLlmDurationMs = baselineLlmDurationMs
        ) ?: return null

        upsertSkill(compiled)
        return compiled
    }

    override suspend fun replaySkill(
        skillId: String,
        params: Map<String, String>,
        sessionId: String,
        displayId: Int,
        executor: ToolExecutor
    ): SkillReplayResult {
        val skill = mutex.withLock { skillsById[skillId] }
            ?: throw NoSuchElementException("Skill not found: $skillId")

        val result = replayer.replay(
            skill = skill,
            params = params,
            sessionId = sessionId,
            displayId = displayId,
            executor = executor
        )

        val updatedSkill = mutex.withLock {
            val current = skillsById[skillId] ?: skill
            val updated = current.copy(
                stats = updatedStatsAfterReplay(current.stats, result),
                updatedAtMs = System.currentTimeMillis()
            )
            skillsById[skillId] = updated
            publishLocked()
            updated
        }
        storage?.saveSkill(updatedSkill)
        return result
    }

    override suspend fun healSkill(
        skillId: String,
        failedStepIndex: Int,
        replacementSteps: List<SkillStep>
    ): SkillScript? {
        val healed = mutex.withLock {
            val skill = skillsById[skillId] ?: return@withLock null
            var replacementPosition = skill.steps.indexOfFirst { it.index == failedStepIndex }
            if (replacementPosition < 0 && failedStepIndex in skill.steps.indices) {
                replacementPosition = failedStepIndex
            }
            if (replacementPosition < 0) return@withLock null

            val patchedSteps = skill.steps.toMutableList()
            patchedSteps.removeAt(replacementPosition)
            patchedSteps.addAll(replacementPosition, replacementSteps)

            val reindexedSteps = patchedSteps.mapIndexed { index, step ->
                step.copy(index = index)
            }

            val updated = skill.copy(
                skillVersion = skill.skillVersion + 1,
                steps = reindexedSteps,
                stats = skill.stats.copy(healCount = skill.stats.healCount + 1),
                updatedAtMs = System.currentTimeMillis()
            )
            skillsById[skillId] = updated
            publishLocked()
            updated
        }

        if (healed != null) {
            storage?.saveSkill(healed)
        }
        return healed
    }

    override suspend fun importSkillJson(json: String): SkillScript {
        val decoded = try {
            DroidKitJson.json.decodeFromString(SkillScript.serializer(), json)
        } catch (error: Exception) {
            throw IllegalArgumentException("Invalid skill JSON: ${error.message}", error)
        }

        validateSkillSchema(decoded)
        upsertSkill(decoded)
        return decoded
    }

    override suspend fun exportSkillJson(skillId: String): String? {
        val skill = mutex.withLock { skillsById[skillId] } ?: return null
        return DroidKitJson.prettyJson.encodeToString(SkillScript.serializer(), skill)
    }

    override suspend fun deleteSkill(skillId: String) {
        mutex.withLock {
            skillsById.remove(skillId)
            publishLocked()
        }
        storage?.deleteSkillById(skillId)
    }

    private suspend fun upsertSkill(skill: SkillScript) {
        mutex.withLock {
            skillsById[skill.id] = skill
            publishLocked()
        }
        storage?.saveSkill(skill)
    }

    private fun validateSkillSchema(skill: SkillScript) {
        require(skill.schemaVersion == 1) {
            "Unsupported skill schemaVersion ${skill.schemaVersion}; expected 1"
        }
        require(skill.id.isNotBlank()) { "Skill id must not be blank" }
        require(skill.steps.isNotEmpty()) { "Skill must contain at least one step" }
    }

    private fun updatedStatsAfterReplay(stats: SkillStats, result: SkillReplayResult): SkillStats {
        val newReplayCount = stats.replayCount + 1
        val newAverageDuration = (
            (stats.avgReplayDurationMs * stats.replayCount.toLong()) + result.durationMs
            ) / newReplayCount.toLong()
        val newLlmCallsSaved = stats.totalLlmCallsSaved +
            if (result.success) stats.baselineLlmCalls else 0

        return stats.copy(
            replayCount = newReplayCount,
            replaySuccessCount = stats.replaySuccessCount + if (result.success) 1 else 0,
            fallbackCount = stats.fallbackCount + if (result.fallbackRequired) 1 else 0,
            avgReplayDurationMs = newAverageDuration,
            totalLlmCallsSaved = newLlmCallsSaved,
            estimatedCostSavedUsd = newLlmCallsSaved * estimatedCostPerLlmCallUsd
        )
    }

    private fun publishLocked() {
        mutableSkills.value = skillsById.values.toList()
    }
}

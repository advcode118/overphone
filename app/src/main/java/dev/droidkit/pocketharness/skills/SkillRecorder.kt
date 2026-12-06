package dev.droidkit.pocketharness.skills

import dev.droidkit.pocketharness.core.ScreenTree
import dev.droidkit.pocketharness.core.UiNode

/** A single tool invocation captured while an agent performs a task. */
data class RecordedSkillStep(
    val sequence: Int,
    val toolName: String,
    val args: Map<String, String>,
    val preScreen: ScreenTree?,
    val postScreen: ScreenTree?,
    val targetNode: UiNode?,
    val durationMs: Long,
    val recordedAtMs: Long = System.currentTimeMillis()
)

/** Metadata for one active recording session. */
data class SkillRecordingSession(
    val sessionId: String,
    val name: String,
    val description: String,
    val targetPackage: String,
    val startedAtMs: Long = System.currentTimeMillis()
)

/** An immutable snapshot of a recorded agent trajectory. */
data class RecordedTrajectory(
    val session: SkillRecordingSession,
    val steps: List<RecordedSkillStep>
)

/**
 * Thread-safe in-memory recording buffer keyed by agent session id.
 *
 * The recorder deliberately does not know whether a trajectory was successful;
 * callers finish and compile only trajectories they consider successful.
 */
class SkillRecorder {
    private data class MutableRecording(
        val session: SkillRecordingSession,
        val steps: MutableList<RecordedSkillStep> = mutableListOf()
    )

    private val lock = Any()
    private val activeRecordings = LinkedHashMap<String, MutableRecording>()

    fun startRecording(
        sessionId: String,
        name: String,
        description: String,
        targetPackage: String
    ) {
        synchronized(lock) {
            activeRecordings[sessionId] = MutableRecording(
                SkillRecordingSession(
                    sessionId = sessionId,
                    name = name,
                    description = description,
                    targetPackage = targetPackage
                )
            )
        }
    }

    fun isRecording(sessionId: String): Boolean = synchronized(lock) {
        activeRecordings.containsKey(sessionId)
    }

    /** Returns false when there is no active recording for [sessionId]. */
    fun recordStep(
        sessionId: String,
        toolName: String,
        args: Map<String, String>,
        preScreen: ScreenTree?,
        postScreen: ScreenTree?,
        targetNode: UiNode?,
        durationMs: Long
    ): Boolean = synchronized(lock) {
        val recording = activeRecordings[sessionId] ?: return@synchronized false
        recording.steps += RecordedSkillStep(
            sequence = recording.steps.size,
            toolName = toolName,
            args = args.toMap(),
            preScreen = preScreen,
            postScreen = postScreen,
            targetNode = targetNode,
            durationMs = durationMs
        )
        true
    }

    /** Returns an immutable snapshot without ending the recording. */
    fun peekRecording(sessionId: String): RecordedTrajectory? = synchronized(lock) {
        activeRecordings[sessionId]?.toTrajectory()
    }

    /** Ends the recording and returns its immutable trajectory, if one existed. */
    fun finishRecording(sessionId: String): RecordedTrajectory? = synchronized(lock) {
        activeRecordings.remove(sessionId)?.toTrajectory()
    }

    /** Alias for [finishRecording], useful for callers that treat the buffer as a queue. */
    fun takeRecording(sessionId: String): RecordedTrajectory? = finishRecording(sessionId)

    /** Discards a recording without returning it. Returns true when one was active. */
    fun cancelRecording(sessionId: String): Boolean = synchronized(lock) {
        activeRecordings.remove(sessionId) != null
    }

    fun activeSessionCount(): Int = synchronized(lock) { activeRecordings.size }

    private fun MutableRecording.toTrajectory(): RecordedTrajectory = RecordedTrajectory(
        session = session,
        steps = steps.sortedBy { it.sequence }
    )
}

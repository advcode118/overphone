package dev.droidkit.pocketharness.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class UiBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun contains(x: Int, y: Int): Boolean = x in left..right && y in top..bottom
}

@Serializable
data class UiNode(
    val id: String,
    val resourceId: String? = null,
    val role: String,
    val text: String? = null,
    val desc: String? = null,
    val pkg: String? = null,
    val bounds: UiBounds,
    val actions: List<String> = emptyList(),
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checked: Boolean? = null,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val children: List<UiNode> = emptyList(),
    val windowTitle: String? = null,
    val windowLayer: Int? = null,
    val windowOrder: Int? = null
)

@Serializable
data class ScreenWindowInfo(
    val packageName: String? = null,
    val title: String? = null,
    val layer: Int? = null,
    val windowId: Int? = null,
    val order: Int? = null,
    val bounds: UiBounds? = null
)

@Serializable
data class ScreenTree(
    val displayId: Int = 0,
    val timestampMs: Long = System.currentTimeMillis(),
    val packageName: String? = null,
    val activityName: String? = null,
    val screenWidth: Int = 1080,
    val screenHeight: Int = 2400,
    val nodes: List<UiNode> = emptyList(),
    val untrustedEnvelopeNonce: String? = null,
    @Transient val visibleWindows: List<ScreenWindowInfo> = emptyList()
)

@Serializable
data class UiNodeChange(
    val id: String,
    val resourceId: String? = null,
    val role: String,
    val changedFields: Map<String, String>
)

@Serializable
data class ScreenDiff(
    val displayId: Int = 0,
    val fromTimestampMs: Long,
    val toTimestampMs: Long,
    val packageName: String? = null,
    val added: List<UiNode> = emptyList(),
    val removed: List<String> = emptyList(),
    val changed: List<UiNodeChange> = emptyList(),
    val unchangedCount: Int = 0
)

@Serializable
data class NotificationActionItem(
    val index: Int,
    val title: String,
    val hasRemoteInput: Boolean = false
)

@Serializable
data class NotificationItem(
    val key: String,
    val packageName: String,
    val opPackageName: String? = null,
    val title: String? = null,
    val text: String? = null,
    val subText: String? = null,
    val postTimeMs: Long = 0L,
    val isOngoing: Boolean = false,
    val isClearable: Boolean = true,
    val actions: List<NotificationActionItem> = emptyList()
)

@Serializable
data class AppInfo(
    val packageName: String,
    val label: String,
    val versionName: String? = null,
    val isSystemApp: Boolean = false,
    val launchable: Boolean = true
)

@Serializable
enum class SettingNamespace {
    SYSTEM,
    SECURE,
    GLOBAL;

    fun cliName(): String = name.lowercase()

    companion object {
        fun fromString(raw: String): SettingNamespace = when (raw.trim().lowercase()) {
            "system" -> SYSTEM
            "secure" -> SECURE
            "global" -> GLOBAL
            else -> throw IllegalArgumentException("Unknown setting namespace: $raw (expected system, secure, or global)")
        }
    }
}

@Serializable
data class GhostDisplayInfo(
    val displayId: Int,
    val sessionId: String,
    val name: String,
    val width: Int,
    val height: Int,
    val dpi: Int,
    val activePackage: String? = null,
    val isVirtual: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis(),
    val isFallbackMainDisplay: Boolean = false
)

@Serializable
enum class SessionStatus {
    ACTIVE,
    PAUSED,
    WAITING_APPROVAL,
    KILLED,
    BUDGET_EXCEEDED,
    CLOSED
}

@Serializable
data class SessionBudgetDefaults(
    val maxSteps: Int = 200,
    val maxDurationMs: Long = 1_800_000L
)

@Serializable
data class AgentSession(
    val sessionId: String,
    val agentName: String,
    val clientInfo: String? = null,
    val displayId: Int = 0,
    val appAllowlist: Set<String> = emptySet(),
    val maxSteps: Int = 200,
    val stepsUsed: Int = 0,
    val maxDurationMs: Long = 1_800_000L,
    val createdAtMs: Long = System.currentTimeMillis(),
    val lastActiveMs: Long = System.currentTimeMillis(),
    val currentAction: String? = null,
    val status: SessionStatus = SessionStatus.ACTIVE,
    val totalToolCalls: Int = 0,
    val ghostOnly: Boolean = false,
    val taintedByInjection: Boolean = false,
    val taintReason: String? = null
)

@Serializable
enum class PolicyDecision {
    ALLOW,
    REQUIRE_APPROVAL,
    HARD_DENY
}

@Serializable
enum class RiskCategory {
    NONE,
    MESSAGING,
    INSTALL_UNINSTALL,
    DELETION,
    PERMISSION_GRANT,
    SECURITY_ACCOUNT,
    PAYMENT,
    DENYLISTED_APP,
    PROTECTED_SYSTEM,
    FACTORY_RESET,
    ALLOWLIST_VIOLATION,
    BUDGET_EXCEEDED,
    KILL_SWITCH_ACTIVE,
    PROMPT_INJECTION
}

@Serializable
data class PolicyEvaluation(
    val decision: PolicyDecision,
    val category: RiskCategory = RiskCategory.NONE,
    val reason: String,
    val targetPackage: String? = null,
    val requiresUserSummary: String? = null
)

@Serializable
enum class ApprovalStatus {
    PENDING,
    APPROVED,
    DENIED,
    TIMED_OUT,
    CANCELLED_BY_KILL_SWITCH,
    INVALIDATED_STALE
}

@Serializable
data class ApprovalRequest(
    val id: String,
    val sessionId: String,
    val agentName: String,
    val toolName: String,
    val argsJson: String,
    val targetPackage: String? = null,
    val riskCategory: RiskCategory,
    val summary: String,
    val reason: String,
    val screenshotBase64: String? = null,
    val displayId: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
    val status: ApprovalStatus = ApprovalStatus.PENDING,
    val approvalScreenDigest: String? = null
)

@Serializable
data class InjectionScanResult(
    val flagged: Boolean,
    val severity: String = "NONE",
    val matchedPatterns: List<String> = emptyList(),
    val source: String = "",
    val excerpt: String? = null
)

@Serializable
data class AuditChainVerification(
    val valid: Boolean,
    val chainBroken: Boolean,
    val legacyEntries: Int,
    val legacyCoverage: String
)

@Serializable
data class AuditEntryModel(
    val id: Long = 0,
    val timestampMs: Long = System.currentTimeMillis(),
    val sessionId: String,
    val agentName: String,
    val displayId: Int = 0,
    val toolName: String,
    val argsJson: String,
    val policyDecision: PolicyDecision,
    val policyReason: String,
    val riskCategory: RiskCategory = RiskCategory.NONE,
    val injectionFlagged: Boolean = false,
    val injectionReason: String? = null,
    val resultSummary: String,
    val success: Boolean,
    val durationMs: Long = 0L,
    val beforeScreenshotPath: String? = null,
    val afterScreenshotPath: String? = null,
    val beforeScreenshotSha256: String? = null,
    val afterScreenshotSha256: String? = null,
    val prevHash: String = "",
    val entryHash: String = "",
    val hashVersion: Int = 2
)

@Serializable
data class SkillParameter(
    val name: String,
    val description: String,
    val example: String,
    val required: Boolean = true
)

@Serializable
data class UiSelector(
    val resourceId: String? = null,
    val contentDesc: String? = null,
    val text: String? = null,
    val textContains: String? = null,
    val role: String? = null,
    val packageName: String? = null,
    val fallbackX: Int? = null,
    val fallbackY: Int? = null
)

@Serializable
data class SkillStep(
    val index: Int,
    val toolName: String,
    val argsTemplate: Map<String, String> = emptyMap(),
    val selector: UiSelector? = null,
    val expectedPackage: String? = null,
    val postConditionText: String? = null,
    val delayMs: Long = 200L
)

@Serializable
data class SkillStats(
    val replayCount: Int = 0,
    val replaySuccessCount: Int = 0,
    val fallbackCount: Int = 0,
    val healCount: Int = 0,
    val baselineLlmDurationMs: Long = 0L,
    val avgReplayDurationMs: Long = 0L,
    val baselineLlmCalls: Int = 0,
    val totalLlmCallsSaved: Int = 0,
    val estimatedCostSavedUsd: Double = 0.0
) {
    val successRate: Double
        get() = if (replayCount == 0) 0.0 else replaySuccessCount.toDouble() / replayCount.toDouble()

    val speedupFactor: Double
        get() = if (avgReplayDurationMs <= 0L || baselineLlmDurationMs <= 0L) 1.0
        else baselineLlmDurationMs.toDouble() / avgReplayDurationMs.toDouble()
}

@Serializable
data class SkillScript(
    val id: String,
    val name: String,
    val description: String,
    val targetPackage: String,
    val schemaVersion: Int = 1,
    val skillVersion: Int = 1,
    val parameters: List<SkillParameter> = emptyList(),
    val steps: List<SkillStep> = emptyList(),
    val stats: SkillStats = SkillStats(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Serializable
data class SkillReplayStepResult(
    val index: Int,
    val toolName: String,
    val success: Boolean,
    val selectorMatched: Boolean = false,
    val fallbackCoordinatesUsed: Boolean = false,
    val postConditionMatched: Boolean? = null,
    val failureReason: String? = null
)

@Serializable
data class SkillReplayResult(
    val skillId: String,
    val success: Boolean,
    val stepsExecuted: Int,
    val totalSteps: Int,
    val durationMs: Long,
    val speedupFactor: Double = 1.0,
    val fallbackRequired: Boolean = false,
    val failedStepIndex: Int? = null,
    val failureReason: String? = null,
    val actualScreenTree: String? = null,
    val stepResults: List<SkillReplayStepResult> = emptyList()
)

@Serializable
data class ToolExecutionRequest(
    val sessionId: String,
    val agentName: String,
    val displayId: Int = 0,
    val toolName: String,
    val args: Map<String, String> = emptyMap(),
    val activePackage: String? = null,
    val targetNode: UiNode? = null,
    val notificationPublisher: String? = null,
    val notificationOpPublisher: String? = null,
    val notificationActionHasRemoteInput: Boolean? = null,
    val notificationPostTimeMs: Long? = null,
    val notificationActionTitle: String? = null,
    val targetNodeFingerprint: String? = null,
    val swipeEndTargetNode: UiNode? = null,
    val swipeEndTargetNodeFingerprint: String? = null,
    val approvalScreenDigest: String? = null
)

@Serializable
data class ToolExecutionResult(
    val success: Boolean,
    val outputJson: String,
    val error: String? = null,
    val screenshotBase64: String? = null,
    val policyEvaluation: PolicyEvaluation? = null,
    val injectionScan: InjectionScanResult? = null,
    val durationMs: Long = 0L
)

@Serializable
enum class LlmProviderType {
    OPENAI_COMPATIBLE,
    ANTHROPIC,
    GEMINI
}

@Serializable
data class LlmConfig(
    val provider: LlmProviderType = LlmProviderType.OPENAI_COMPATIBLE,
    val apiKey: String = "",
    val baseUrl: String = "https://api.openai.com/v1",
    val model: String = "gpt-4o-mini"
)

@Serializable
data class ChatMessage(
    val id: String,
    val role: String, // "user", "assistant", "tool", "system"
    val content: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val toolCalls: List<String> = emptyList(),
    val isVoice: Boolean = false
)

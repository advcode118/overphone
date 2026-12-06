package dev.droidkit.pocketharness.audit

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.RiskCategory

@Entity(
    tableName = "audit_entries",
    indices = [
        Index(value = ["sessionId"]),
        Index(value = ["timestampMs"])
    ]
)
data class AuditEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val timestampMs: Long,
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
    val prevHash: String = "",
    val entryHash: String = ""
)

fun AuditEntity.toModel(): AuditEntryModel = AuditEntryModel(
    id = id,
    timestampMs = timestampMs,
    sessionId = sessionId,
    agentName = agentName,
    displayId = displayId,
    toolName = toolName,
    argsJson = argsJson,
    policyDecision = policyDecision,
    policyReason = policyReason,
    riskCategory = riskCategory,
    injectionFlagged = injectionFlagged,
    injectionReason = injectionReason,
    resultSummary = resultSummary,
    success = success,
    durationMs = durationMs,
    beforeScreenshotPath = beforeScreenshotPath,
    afterScreenshotPath = afterScreenshotPath,
    prevHash = prevHash,
    entryHash = entryHash
)

fun AuditEntryModel.toEntity(): AuditEntity = AuditEntity(
    id = id,
    timestampMs = timestampMs,
    sessionId = sessionId,
    agentName = agentName,
    displayId = displayId,
    toolName = toolName,
    argsJson = argsJson,
    policyDecision = policyDecision,
    policyReason = policyReason,
    riskCategory = riskCategory,
    injectionFlagged = injectionFlagged,
    injectionReason = injectionReason,
    resultSummary = resultSummary,
    success = success,
    durationMs = durationMs,
    beforeScreenshotPath = beforeScreenshotPath,
    afterScreenshotPath = afterScreenshotPath,
    prevHash = prevHash,
    entryHash = entryHash
)

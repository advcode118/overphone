package dev.droidkit.pocketharness.audit

import dev.droidkit.pocketharness.core.AuditEntryModel
import java.security.MessageDigest

object AuditHashChain {
    const val GENESIS_PREV_HASH: String = "0000000000000000000000000000000000000000000000000000000000000000"

    fun computeHash(entry: AuditEntryModel, prevHash: String = entry.prevHash): String {
        val payload = listOf(
            prevHash,
            entry.timestampMs.toString(),
            entry.sessionId,
            entry.agentName,
            entry.displayId.toString(),
            entry.toolName,
            entry.argsJson,
            entry.policyDecision.name,
            entry.policyReason,
            entry.riskCategory.name,
            entry.injectionFlagged.toString(),
            entry.resultSummary,
            entry.success.toString()
        ).joinToString(separator = "|")

        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    fun computeEntryHash(entry: AuditEntryModel, prevHash: String = entry.prevHash): String =
        computeHash(entry, prevHash)

    fun withHash(entry: AuditEntryModel, prevHash: String): AuditEntryModel {
        val chained = entry.copy(prevHash = prevHash, entryHash = "")
        return chained.copy(entryHash = computeHash(chained, prevHash))
    }

    fun verifyChain(entries: List<AuditEntryModel>): Boolean {
        var expectedPrevHash = GENESIS_PREV_HASH
        for (entry in entries) {
            if (entry.prevHash != expectedPrevHash) return false
            if (entry.entryHash != computeHash(entry, entry.prevHash)) return false
            expectedPrevHash = entry.entryHash
        }
        return true
    }
}

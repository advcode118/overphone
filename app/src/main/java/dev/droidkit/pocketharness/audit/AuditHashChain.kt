package dev.droidkit.pocketharness.audit

import dev.droidkit.pocketharness.core.AuditEntryModel
import java.security.MessageDigest

object AuditHashChain {
    const val GENESIS_PREV_HASH: String = "0000000000000000000000000000000000000000000000000000000000000000"
    const val HASH_VERSION_LEGACY: Int = 1
    const val HASH_VERSION_CANONICAL: Int = 2

    fun computeHash(entry: AuditEntryModel, prevHash: String = entry.prevHash): String {
        val payload = when (entry.hashVersion) {
            HASH_VERSION_LEGACY -> legacyPayload(entry, prevHash)
            HASH_VERSION_CANONICAL -> canonicalPayloadV2(entry, prevHash)
            else -> throw IllegalArgumentException("Unsupported audit hash version ${entry.hashVersion}")
        }
        return sha256Hex(payload.toByteArray(Charsets.UTF_8))
    }

    fun computeEntryHash(entry: AuditEntryModel, prevHash: String = entry.prevHash): String =
        computeHash(entry, prevHash)

    fun withHash(entry: AuditEntryModel, prevHash: String): AuditEntryModel {
        val chained = entry.copy(
            prevHash = prevHash,
            entryHash = "",
            hashVersion = HASH_VERSION_CANONICAL
        )
        return chained.copy(entryHash = computeHash(chained, prevHash))
    }

    fun verifyChain(
        entries: List<AuditEntryModel>,
        screenshotDigestProvider: ((String) -> String?)? = null,
        anchor: AuditChainAnchor? = null
    ): Boolean {
        var expectedPrevHash = GENESIS_PREV_HASH
        for (entry in entries) {
            if (entry.prevHash != expectedPrevHash) return false
            if (entry.hashVersion != HASH_VERSION_LEGACY && entry.hashVersion != HASH_VERSION_CANONICAL) return false
            if (entry.entryHash != computeHash(entry, entry.prevHash)) return false
            if (entry.hashVersion == HASH_VERSION_CANONICAL && !screenshotEvidenceIntact(entry, screenshotDigestProvider)) {
                return false
            }
            expectedPrevHash = entry.entryHash
        }

        if (anchor == null) {
            if (entries.any { entry -> entry.hashVersion == HASH_VERSION_CANONICAL }) return false
        } else {
            if (entries.size != anchor.entryCount) return false
            val headHash = entries.lastOrNull()?.entryHash ?: GENESIS_PREV_HASH
            if (headHash != anchor.headHash) return false
        }
        return true
    }

    private fun screenshotEvidenceIntact(
        entry: AuditEntryModel,
        screenshotDigestProvider: ((String) -> String?)?
    ): Boolean {
        fun intact(path: String?, recordedDigest: String?): Boolean {
            if (path == null) return recordedDigest == null
            if (recordedDigest == null) return false
            val currentDigest = screenshotDigestProvider?.invoke(path) ?: return false
            return currentDigest.equals(recordedDigest, ignoreCase = true)
        }
        return intact(entry.beforeScreenshotPath, entry.beforeScreenshotSha256) &&
            intact(entry.afterScreenshotPath, entry.afterScreenshotSha256)
    }

    private fun canonicalPayloadV2(entry: AuditEntryModel, prevHash: String): String = buildString {
        append("droidkit-audit-hash/v2\n")
        lengthPrefixedField("prevHash", prevHash)
        lengthPrefixedField("timestampMs", entry.timestampMs.toString())
        lengthPrefixedField("sessionId", entry.sessionId)
        lengthPrefixedField("agentName", entry.agentName)
        lengthPrefixedField("displayId", entry.displayId.toString())
        lengthPrefixedField("toolName", entry.toolName)
        lengthPrefixedField("argsJson", entry.argsJson)
        lengthPrefixedField("policyDecision", entry.policyDecision.name)
        lengthPrefixedField("policyReason", entry.policyReason)
        lengthPrefixedField("riskCategory", entry.riskCategory.name)
        lengthPrefixedField("injectionFlagged", entry.injectionFlagged.toString())
        lengthPrefixedField("injectionReason", entry.injectionReason)
        lengthPrefixedField("resultSummary", entry.resultSummary)
        lengthPrefixedField("success", entry.success.toString())
        lengthPrefixedField("durationMs", entry.durationMs.toString())
        lengthPrefixedField("beforeScreenshotPath", entry.beforeScreenshotPath)
        lengthPrefixedField("afterScreenshotPath", entry.afterScreenshotPath)
        lengthPrefixedField("beforeScreenshotSha256", entry.beforeScreenshotSha256)
        lengthPrefixedField("afterScreenshotSha256", entry.afterScreenshotSha256)
    }

    private fun StringBuilder.lengthPrefixedField(name: String, value: String?) {
        append(name).append('=')
        if (value == null) {
            append("-1:\n")
        } else {
            append(value.toByteArray(Charsets.UTF_8).size).append(':').append(value).append('\n')
        }
    }

    private fun legacyPayload(entry: AuditEntryModel, prevHash: String): String = listOf(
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

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
}

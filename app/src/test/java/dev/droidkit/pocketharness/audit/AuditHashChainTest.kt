package dev.droidkit.pocketharness.audit

import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.RiskCategory
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditHashChainTest {
    @Test
    fun computeHashUsesCanonicalFieldOrderAndGenesisHash() {
        val entry = baseEntry().copy(prevHash = AuditHashChain.GENESIS_PREV_HASH)

        assertEquals(
            "e027c34cc8a90daa3bc06f3f7627007c79c8e1261c80439c8a3be03c2894b9cf",
            AuditHashChain.computeHash(entry)
        )
    }

    @Test
    fun verifyChainAcceptsValidChain() {
        val first = AuditHashChain.withHash(baseEntry(id = 1), AuditHashChain.GENESIS_PREV_HASH)
        val second = AuditHashChain.withHash(
            baseEntry(id = 2, timestampMs = 1_700_000_000_001L, toolName = "swipe", resultSummary = "swipe completed"),
            first.entryHash
        )

        assertTrue(AuditHashChain.verifyChain(listOf(first, second)))
    }

    @Test
    fun verifyChainRejectsTamperedContent() {
        val first = AuditHashChain.withHash(baseEntry(id = 1), AuditHashChain.GENESIS_PREV_HASH)
        val second = AuditHashChain.withHash(
            baseEntry(id = 2, timestampMs = 1_700_000_000_001L),
            first.entryHash
        )
        val tamperedSecond = second.copy(resultSummary = "tampered result")

        assertFalse(AuditHashChain.verifyChain(listOf(first, tamperedSecond)))
    }

    @Test
    fun verifyChainRejectsBrokenPreviousHashLink() {
        val first = AuditHashChain.withHash(baseEntry(id = 1), AuditHashChain.GENESIS_PREV_HASH)
        val second = AuditHashChain.withHash(
            baseEntry(id = 2, timestampMs = 1_700_000_000_001L),
            AuditHashChain.GENESIS_PREV_HASH
        )

        assertFalse(AuditHashChain.verifyChain(listOf(first, second)))
    }

    @Test
    fun verifyChainRejectsNonGenesisFirstHash() {
        val first = AuditHashChain.withHash(baseEntry(id = 1), "not-the-genesis-hash")

        assertFalse(AuditHashChain.verifyChain(listOf(first)))
    }

    @Test
    fun inMemoryRepositoryChainsConcurrentAppends() = runTest {
        val rootDir = Files.createTempDirectory("audit-repository-test").toFile()
        val repository = InMemoryAuditRepository(rootDir)

        coroutineScope {
            (1..50).map { index ->
                async(Dispatchers.Default) {
                    repository.append(
                        baseEntry(
                            timestampMs = 1_700_000_000_000L + index,
                            resultSummary = "entry $index"
                        )
                    )
                }
            }.awaitAll()
        }

        assertEquals(50, repository.getEntriesForSession("session-1").size)
        assertTrue(repository.verifyHashChain())
    }

    private fun baseEntry(
        id: Long = 0,
        timestampMs: Long = 1_700_000_000_000L,
        toolName: String = "tap",
        resultSummary: String = "tap completed"
    ): AuditEntryModel = AuditEntryModel(
        id = id,
        timestampMs = timestampMs,
        sessionId = "session-1",
        agentName = "agent-one",
        displayId = 2,
        toolName = toolName,
        argsJson = "{\"x\":1,\"y\":2}",
        policyDecision = PolicyDecision.ALLOW,
        policyReason = "within policy",
        riskCategory = RiskCategory.NONE,
        injectionFlagged = false,
        resultSummary = resultSummary,
        success = true
    )
}

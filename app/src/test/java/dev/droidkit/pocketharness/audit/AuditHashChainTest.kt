package dev.droidkit.pocketharness.audit

import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.RiskCategory
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditHashChainTest {
    @Test
    fun computeHashUsesCanonicalFieldOrderAndGenesisHash() {
        val entry = baseEntry().copy(prevHash = AuditHashChain.GENESIS_PREV_HASH)

        assertEquals(
            "d887496f9707349e1ca684d45083695d22188f73ee2734ab17b512c21543b2a5",
            AuditHashChain.computeHash(entry)
        )
    }

    @Test
    fun lengthPrefixedCanonicalHashSeparatesVariableLengthFields() {
        val first = baseEntry(sessionId = "agent|one", agentName = "name")
        val second = baseEntry(sessionId = "agent", agentName = "one|name")

        assertNotEquals(
            AuditHashChain.computeHash(first),
            AuditHashChain.computeHash(second)
        )
    }

    @Test
    fun verifyChainAcceptsValidChain() {
        val first = AuditHashChain.withHash(baseEntry(id = 1), AuditHashChain.GENESIS_PREV_HASH)
        val second = AuditHashChain.withHash(
            baseEntry(id = 2, timestampMs = 1_700_000_000_001L, toolName = "swipe", resultSummary = "swipe completed"),
            first.entryHash
        )

        val entries = listOf(first, second)
        assertTrue(
            AuditHashChain.verifyChain(
                entries,
                anchor = AuditChainAnchor(entries.size, second.entryHash)
            )
        )
    }

    @Test
    fun verifyChainAcceptsLegacyEntriesAndMixedUpgradeChains() {
        val legacyUnsigned = baseEntry(id = 1).copy(
            prevHash = AuditHashChain.GENESIS_PREV_HASH,
            hashVersion = AuditHashChain.HASH_VERSION_LEGACY
        )
        val legacy = legacyUnsigned.copy(entryHash = AuditHashChain.computeHash(legacyUnsigned))
        val upgraded = AuditHashChain.withHash(
            baseEntry(id = 2, timestampMs = 1_700_000_000_001L),
            legacy.entryHash
        )

        assertTrue(AuditHashChain.verifyChain(listOf(legacy)))
        val upgradedEntries = listOf(legacy, upgraded)
        assertTrue(
            AuditHashChain.verifyChain(
                upgradedEntries,
                anchor = AuditChainAnchor(upgradedEntries.size, upgraded.entryHash)
            )
        )
    }

    @Test
    fun verifyChainRejectsTamperedContent() {
        val first = AuditHashChain.withHash(baseEntry(id = 1), AuditHashChain.GENESIS_PREV_HASH)
        val second = AuditHashChain.withHash(
            baseEntry(id = 2, timestampMs = 1_700_000_000_001L),
            first.entryHash
        )
        val tamperedSecond = second.copy(resultSummary = "tampered result")

        val entries = listOf(first, tamperedSecond)
        assertFalse(
            AuditHashChain.verifyChain(
                entries,
                anchor = AuditChainAnchor(entries.size, tamperedSecond.entryHash)
            )
        )
    }

    @Test
    fun verifyChainRejectsEditedInjectionReason() {
        val first = AuditHashChain.withHash(
            baseEntry(id = 1, injectionFlagged = true, injectionReason = "original reason"),
            AuditHashChain.GENESIS_PREV_HASH
        )

        assertFalse(
            AuditHashChain.verifyChain(
                listOf(first.copy(injectionReason = "attacker-edited reason")),
                anchor = AuditChainAnchor(1, first.entryHash)
            )
        )
    }

    @Test
    fun verifyChainRejectsEditedDuration() {
        val first = AuditHashChain.withHash(
            baseEntry(id = 1, durationMs = 42L),
            AuditHashChain.GENESIS_PREV_HASH
        )

        assertFalse(
            AuditHashChain.verifyChain(
                listOf(first.copy(durationMs = 1L)),
                anchor = AuditChainAnchor(1, first.entryHash)
            )
        )
    }

    @Test
    fun verifyChainRejectsBrokenPreviousHashLink() {
        val first = AuditHashChain.withHash(baseEntry(id = 1), AuditHashChain.GENESIS_PREV_HASH)
        val second = AuditHashChain.withHash(
            baseEntry(id = 2, timestampMs = 1_700_000_000_001L),
            AuditHashChain.GENESIS_PREV_HASH
        )

        val entries = listOf(first, second)
        assertFalse(
            AuditHashChain.verifyChain(
                entries,
                anchor = AuditChainAnchor(entries.size, second.entryHash)
            )
        )
    }

    @Test
    fun verifyChainRejectsNonGenesisFirstHash() {
        val first = AuditHashChain.withHash(baseEntry(id = 1), "not-the-genesis-hash")

        assertFalse(
            AuditHashChain.verifyChain(
                listOf(first),
                anchor = AuditChainAnchor(1, first.entryHash)
            )
        )
    }

    @Test
    fun swappingScreenshotFileContentsInvalidatesRepositoryChain() = runTest {
        val rootDir = Files.createTempDirectory("audit-screenshot-tamper-test").toFile()
        val repository = InMemoryAuditRepository(rootDir)
        val beforePath = repository.saveScreenshot("session-1", "before", byteArrayOf(1, 2, 3))
        val afterPath = repository.saveScreenshot("session-1", "after", byteArrayOf(4, 5, 6))
        repository.append(
            baseEntry(
                beforeScreenshotPath = beforePath,
                afterScreenshotPath = afterPath
            )
        )

        assertTrue(repository.verifyHashChain().valid)
        File(beforePath).writeBytes(byteArrayOf(9, 9, 9))

        assertFalse(repository.verifyHashChain().valid)
    }

    @Test
    fun truncatingTailInvalidatesRepositoryVerificationThroughAnchor() = runTest {
        val rootDir = Files.createTempDirectory("audit-tail-truncation-test").toFile()
        val repository = InMemoryAuditRepository(rootDir)
        repository.append(baseEntry(timestampMs = 1_700_000_000_000L))
        repository.append(baseEntry(timestampMs = 1_700_000_000_001L))
        assertTrue(repository.verifyHashChain().valid)

        mutableEntries(repository).removeAt(1)

        assertFalse(repository.verifyHashChain().valid)
    }

    @Test
    fun emptyLogWithoutAnchorIsValid() = runTest {
        val rootDir = Files.createTempDirectory("audit-empty-no-anchor-test").toFile()
        val repository = InMemoryAuditRepository(rootDir)

        val verification = repository.verifyHashChain()

        assertTrue(verification.valid)
        assertFalse(verification.chainBroken)
    }

    @Test
    fun firstAppendCreatesAnchorAndVerifiesValid() = runTest {
        val rootDir = Files.createTempDirectory("audit-first-anchor-test").toFile()
        val repository = InMemoryAuditRepository(rootDir)

        repository.append(baseEntry())

        assertTrue(File(rootDir, AuditChainAnchorStore.ANCHOR_FILE_NAME).isFile)
        assertTrue(repository.verifyHashChain().valid)
    }

    @Test
    fun nonEmptyCanonicalLogWithoutAnchorIsInvalidAndLatchesChainBreak() = runTest {
        val rootDir = Files.createTempDirectory("audit-missing-anchor-test").toFile()
        val repository = InMemoryAuditRepository(rootDir)
        repository.append(baseEntry())
        assertTrue(repository.verifyHashChain().valid)
        assertTrue(File(rootDir, AuditChainAnchorStore.ANCHOR_FILE_NAME).delete())

        val verification = repository.verifyHashChain()

        assertFalse(verification.valid)
        assertTrue(verification.chainBroken)
        assertTrue(File(rootDir, AuditChainAnchorStore.BROKEN_MARKER_FILE_NAME).isFile)

        assertTrue(repository.acknowledgeChainBreak())
        val acknowledged = repository.verifyHashChain()
        assertTrue(acknowledged.valid)
        assertFalse(acknowledged.chainBroken)
    }

    @Test
    fun legacyOnlyLogWithoutAnchorRemainsValidUpgradePath() = runTest {
        val rootDir = Files.createTempDirectory("audit-legacy-no-anchor-test").toFile()
        val repository = InMemoryAuditRepository(rootDir)
        val unsignedLegacy = baseEntry(id = 1).copy(
            prevHash = AuditHashChain.GENESIS_PREV_HASH,
            hashVersion = AuditHashChain.HASH_VERSION_LEGACY
        )
        val legacy = unsignedLegacy.copy(entryHash = AuditHashChain.computeHash(unsignedLegacy))
        mutableEntries(repository).add(legacy)

        val verification = repository.verifyHashChain()

        assertTrue(verification.valid)
        assertFalse(verification.chainBroken)
        assertEquals(1, verification.legacyEntries)
        assertEquals("partial", verification.legacyCoverage)

        repository.append(baseEntry(id = 2, timestampMs = 1_700_000_000_001L))

        assertTrue(File(rootDir, AuditChainAnchorStore.ANCHOR_FILE_NAME).isFile)
        val afterUpgradeAppend = repository.verifyHashChain()
        assertTrue(afterUpgradeAppend.valid)
        assertFalse(afterUpgradeAppend.chainBroken)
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
        assertTrue(repository.verifyHashChain().valid)
    }

    @Test
    fun truncatedPrefixIsNotLegitimizedByNextAppendUntilOwnerAcknowledgement() = runTest {
        val rootDir = Files.createTempDirectory("audit-truncation-ack-test").toFile()
        val repository = InMemoryAuditRepository(rootDir)
        repository.append(baseEntry(timestampMs = 1_700_000_000_000L))
        repository.append(baseEntry(timestampMs = 1_700_000_000_001L))
        mutableEntries(repository).removeAt(1)

        assertFalse(repository.verifyHashChain().valid)
        assertFalse(repository.verifyHashChain().chainBroken)

        repository.append(baseEntry(timestampMs = 1_700_000_000_002L, resultSummary = "post-truncation append"))

        val broken = repository.verifyHashChain()
        assertFalse(broken.valid)
        assertTrue(broken.chainBroken)
        assertTrue(File(rootDir, AuditChainAnchorStore.BROKEN_MARKER_FILE_NAME).isFile)

        repository.append(baseEntry(timestampMs = 1_700_000_000_003L, resultSummary = "still unacknowledged"))
        val stillBroken = repository.verifyHashChain()
        assertFalse(stillBroken.valid)
        assertTrue(stillBroken.chainBroken)

        assertTrue(repository.acknowledgeChainBreak())
        val acknowledged = repository.verifyHashChain()
        assertTrue(acknowledged.valid)
        assertFalse(acknowledged.chainBroken)
    }

    @Test
    fun legacyEntriesAreReportedAsPartialCoverageWhileStillVerifying() = runTest {
        val rootDir = Files.createTempDirectory("audit-legacy-coverage-test").toFile()
        val repository = InMemoryAuditRepository(rootDir)
        val unsignedLegacy = baseEntry(id = 1).copy(
            prevHash = AuditHashChain.GENESIS_PREV_HASH,
            hashVersion = AuditHashChain.HASH_VERSION_LEGACY
        )
        val legacy = unsignedLegacy.copy(entryHash = AuditHashChain.computeHash(unsignedLegacy))
        mutableEntries(repository).add(legacy)
        AuditChainAnchorStore.forRootDir(rootDir).write(AuditChainAnchor(1, legacy.entryHash))

        val verification = repository.verifyHashChain()

        assertTrue(verification.valid)
        assertEquals(1, verification.legacyEntries)
        assertEquals("partial", verification.legacyCoverage)
    }

    @Test
    fun chainBreakMarkerSurvivesAnchorStoreRecreation() {
        val rootDir = Files.createTempDirectory("audit-chain-marker-test").toFile()
        val store = AuditChainAnchorStore.forRootDir(rootDir)

        store.markChainBroken()

        assertTrue(AuditChainAnchorStore.forRootDir(rootDir).isChainBroken())
    }

    @Suppress("UNCHECKED_CAST")
    private fun mutableEntries(repository: InMemoryAuditRepository): MutableList<AuditEntryModel> {
        val field = InMemoryAuditRepository::class.java.getDeclaredField("entries")
        field.isAccessible = true
        return field.get(repository) as MutableList<AuditEntryModel>
    }

    private fun baseEntry(
        id: Long = 0,
        timestampMs: Long = 1_700_000_000_000L,
        sessionId: String = "session-1",
        agentName: String = "agent-one",
        toolName: String = "tap",
        injectionFlagged: Boolean = false,
        injectionReason: String? = null,
        resultSummary: String = "tap completed",
        durationMs: Long = 0L,
        beforeScreenshotPath: String? = null,
        afterScreenshotPath: String? = null
    ): AuditEntryModel = AuditEntryModel(
        id = id,
        timestampMs = timestampMs,
        sessionId = sessionId,
        agentName = agentName,
        displayId = 2,
        toolName = toolName,
        argsJson = "{\"x\":1,\"y\":2}",
        policyDecision = PolicyDecision.ALLOW,
        policyReason = "within policy",
        riskCategory = RiskCategory.NONE,
        injectionFlagged = injectionFlagged,
        injectionReason = injectionReason,
        resultSummary = resultSummary,
        success = true,
        durationMs = durationMs,
        beforeScreenshotPath = beforeScreenshotPath,
        afterScreenshotPath = afterScreenshotPath
    )
}

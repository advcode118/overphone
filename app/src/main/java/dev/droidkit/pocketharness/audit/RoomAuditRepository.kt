package dev.droidkit.pocketharness.audit

import dev.droidkit.pocketharness.core.AuditChainVerification
import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.AuditRepository
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class RoomAuditRepository(
    private val auditDao: AuditDao,
    private val screenshotStore: ScreenshotStore,
    private val recentLimit: Int = DEFAULT_RECENT_LIMIT,
    repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val anchorStore: AuditChainAnchorStore = AuditChainAnchorStore.forRootDir(screenshotStore.rootDir)
) : AuditRepository {
    constructor(
        database: DroidKitDatabase,
        screenshotStore: ScreenshotStore,
        recentLimit: Int = DEFAULT_RECENT_LIMIT,
        repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    ) : this(database.auditDao(), screenshotStore, recentLimit, repositoryScope)

    constructor(
        database: DroidKitDatabase,
        rootDir: File,
        recentLimit: Int = DEFAULT_RECENT_LIMIT,
        repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    ) : this(database, ScreenshotStore(rootDir), recentLimit, repositoryScope)

    private val appendMutex = Mutex()
    private val mutableRecentEntries = MutableStateFlow<List<AuditEntryModel>>(emptyList())

    @Volatile
    private var chainBrokenInMemory = false

    override val recentEntries: StateFlow<List<AuditEntryModel>> = mutableRecentEntries.asStateFlow()

    init {
        require(recentLimit > 0) { "recentLimit must be positive" }
        repositoryScope.launch {
            auditDao.observeRecent(recentLimit).collect { entities ->
                mutableRecentEntries.value = entities.map { entity -> entity.toModel() }
            }
        }
    }

    override suspend fun append(entry: AuditEntryModel): AuditEntryModel = appendMutex.withLock {
        val lastEntry = auditDao.getLastEntry()
        val countBeforeAppend = auditDao.getCount()
        val headBeforeAppend = lastEntry?.entryHash ?: AuditHashChain.GENESIS_PREV_HASH
        var chainBroken = chainBrokenInMemory || anchorStore.isChainBroken()
        val allLegacyEntries = countBeforeAppend > 0 &&
            auditDao.getCountByHashVersion(AuditHashChain.HASH_VERSION_LEGACY) == countBeforeAppend
        if (!chainBroken && !anchorMatches(anchorStore.read(), countBeforeAppend, headBeforeAppend, allLegacyEntries)) {
            markChainBroken(anchorStore) { chainBrokenInMemory = true }
            chainBroken = true
        }

        val evidenceEntry = withScreenshotDigests(entry.copy(id = 0))
        val chainedEntry = AuditHashChain.withHash(evidenceEntry, headBeforeAppend)
        val rowId = auditDao.insert(chainedEntry.toEntity())
        val storedEntry = chainedEntry.copy(id = rowId)
        if (!chainBroken) {
            anchorStore.write(AuditChainAnchor(auditDao.getCount(), storedEntry.entryHash))
        }
        mutableRecentEntries.value = (listOf(storedEntry) + mutableRecentEntries.value)
            .distinctBy { entryModel -> entryModel.id }
            .take(recentLimit)
        storedEntry
    }

    override suspend fun getEntriesForSession(sessionId: String): List<AuditEntryModel> =
        auditDao.getBySession(sessionId).map { entity -> entity.toModel() }

    override suspend fun getAllSessionIds(): List<String> = auditDao.getDistinctSessionIds()

    override suspend fun verifyHashChain(): AuditChainVerification = appendMutex.withLock {
        val entries = auditDao.getAllOrdered().map { entity -> entity.toModel() }
        val anchor = anchorStore.read()
        var chainBroken = chainBrokenInMemory || anchorStore.isChainBroken()
        if (!chainBroken && missingCanonicalAnchor(entries, anchor)) {
            markChainBroken(anchorStore) { chainBrokenInMemory = true }
            chainBroken = true
        }
        val hashChainValid = AuditHashChain.verifyChain(
            entries = entries,
            screenshotDigestProvider = screenshotStore::screenshotSha256,
            anchor = anchor
        )
        auditChainVerification(entries, hashChainValid, chainBroken)
    }

    override suspend fun acknowledgeChainBreak(): Boolean = appendMutex.withLock {
        val chainBroken = chainBrokenInMemory || anchorStore.isChainBroken()
        if (!chainBroken) return@withLock false
        val entries = auditDao.getAllOrdered()
        val headHash = entries.lastOrNull()?.entryHash ?: AuditHashChain.GENESIS_PREV_HASH
        anchorStore.write(AuditChainAnchor(entries.size, headHash))
        anchorStore.clearChainBroken()
        chainBrokenInMemory = false
        true
    }

    override fun saveScreenshot(sessionId: String, label: String, pngBytes: ByteArray): String =
        screenshotStore.saveScreenshot(sessionId, label, pngBytes)

    override fun loadScreenshotBytes(path: String): ByteArray? =
        screenshotStore.loadScreenshotBytes(path)

    private fun withScreenshotDigests(entry: AuditEntryModel): AuditEntryModel = entry.copy(
        beforeScreenshotSha256 = requiredScreenshotDigest(entry.beforeScreenshotPath),
        afterScreenshotSha256 = requiredScreenshotDigest(entry.afterScreenshotPath)
    )

    private fun requiredScreenshotDigest(path: String?): String? {
        if (path == null) return null
        return screenshotStore.screenshotSha256(path)
            ?: throw IOException("Audit screenshot is unreadable: $path")
    }

    companion object {
        const val DEFAULT_RECENT_LIMIT = 200
    }
}

class InMemoryAuditRepository(
    private val screenshotStore: ScreenshotStore,
    private val recentLimit: Int = DEFAULT_IN_MEMORY_RECENT_LIMIT,
    private val anchorStore: AuditChainAnchorStore = AuditChainAnchorStore.forRootDir(screenshotStore.rootDir)
) : AuditRepository {
    constructor(
        rootDir: File,
        recentLimit: Int = DEFAULT_IN_MEMORY_RECENT_LIMIT
    ) : this(ScreenshotStore(rootDir), recentLimit)

    constructor(
        rootDir: String,
        recentLimit: Int = DEFAULT_IN_MEMORY_RECENT_LIMIT
    ) : this(ScreenshotStore(rootDir), recentLimit)

    private val appendMutex = Mutex()
    private val entries = mutableListOf<AuditEntryModel>()
    private val mutableRecentEntries = MutableStateFlow<List<AuditEntryModel>>(emptyList())

    @Volatile
    private var chainBrokenInMemory = false

    override val recentEntries: StateFlow<List<AuditEntryModel>> = mutableRecentEntries.asStateFlow()

    init {
        require(recentLimit > 0) { "recentLimit must be positive" }
    }

    override suspend fun append(entry: AuditEntryModel): AuditEntryModel = appendMutex.withLock {
        val headBeforeAppend = entries.lastOrNull()?.entryHash ?: AuditHashChain.GENESIS_PREV_HASH
        var chainBroken = chainBrokenInMemory || anchorStore.isChainBroken()
        val allLegacyEntries = entries.isNotEmpty() &&
            entries.all { entry -> entry.hashVersion == AuditHashChain.HASH_VERSION_LEGACY }
        if (!chainBroken && !anchorMatches(anchorStore.read(), entries.size, headBeforeAppend, allLegacyEntries)) {
            markChainBroken(anchorStore) { chainBrokenInMemory = true }
            chainBroken = true
        }

        val nextId = (entries.lastOrNull()?.id ?: 0L) + 1L
        val evidenceEntry = withScreenshotDigests(entry.copy(id = nextId))
        val chainedEntry = AuditHashChain.withHash(evidenceEntry, headBeforeAppend)
        entries.add(chainedEntry)
        if (!chainBroken) {
            anchorStore.write(AuditChainAnchor(entries.size, chainedEntry.entryHash))
        }
        mutableRecentEntries.value = (listOf(chainedEntry) + mutableRecentEntries.value).take(recentLimit)
        chainedEntry
    }

    override suspend fun getEntriesForSession(sessionId: String): List<AuditEntryModel> =
        appendMutex.withLock { entries.filter { entry -> entry.sessionId == sessionId } }

    override suspend fun getAllSessionIds(): List<String> =
        appendMutex.withLock { entries.map { entry -> entry.sessionId }.distinct().sorted() }

    override suspend fun verifyHashChain(): AuditChainVerification = appendMutex.withLock {
        val snapshot = entries.toList()
        val anchor = anchorStore.read()
        var chainBroken = chainBrokenInMemory || anchorStore.isChainBroken()
        if (!chainBroken && missingCanonicalAnchor(snapshot, anchor)) {
            markChainBroken(anchorStore) { chainBrokenInMemory = true }
            chainBroken = true
        }
        val hashChainValid = AuditHashChain.verifyChain(
            entries = snapshot,
            screenshotDigestProvider = screenshotStore::screenshotSha256,
            anchor = anchor
        )
        auditChainVerification(snapshot, hashChainValid, chainBroken)
    }

    override suspend fun acknowledgeChainBreak(): Boolean = appendMutex.withLock {
        val chainBroken = chainBrokenInMemory || anchorStore.isChainBroken()
        if (!chainBroken) return@withLock false
        val headHash = entries.lastOrNull()?.entryHash ?: AuditHashChain.GENESIS_PREV_HASH
        anchorStore.write(AuditChainAnchor(entries.size, headHash))
        anchorStore.clearChainBroken()
        chainBrokenInMemory = false
        true
    }

    override fun saveScreenshot(sessionId: String, label: String, pngBytes: ByteArray): String =
        screenshotStore.saveScreenshot(sessionId, label, pngBytes)

    override fun loadScreenshotBytes(path: String): ByteArray? =
        screenshotStore.loadScreenshotBytes(path)

    private fun withScreenshotDigests(entry: AuditEntryModel): AuditEntryModel = entry.copy(
        beforeScreenshotSha256 = requiredScreenshotDigest(entry.beforeScreenshotPath),
        afterScreenshotSha256 = requiredScreenshotDigest(entry.afterScreenshotPath)
    )

    private fun requiredScreenshotDigest(path: String?): String? {
        if (path == null) return null
        return screenshotStore.screenshotSha256(path)
            ?: throw IOException("Audit screenshot is unreadable: $path")
    }

    companion object {
        const val DEFAULT_IN_MEMORY_RECENT_LIMIT = 200
    }
}

private fun missingCanonicalAnchor(entries: List<AuditEntryModel>, anchor: AuditChainAnchor?): Boolean =
    anchor == null && entries.any { entry -> entry.hashVersion == AuditHashChain.HASH_VERSION_CANONICAL }

private fun anchorMatches(
    anchor: AuditChainAnchor?,
    entryCount: Int,
    headHash: String,
    allLegacyEntries: Boolean
): Boolean = when {
    anchor == null -> entryCount == 0 || allLegacyEntries
    anchor.entryCount != entryCount -> false
    else -> anchor.headHash == headHash
}

private fun auditChainVerification(
    entries: List<AuditEntryModel>,
    hashChainValid: Boolean,
    chainBroken: Boolean
): AuditChainVerification {
    val legacyEntries = entries.count { entry -> entry.hashVersion == AuditHashChain.HASH_VERSION_LEGACY }
    return AuditChainVerification(
        valid = hashChainValid && !chainBroken,
        chainBroken = chainBroken,
        legacyEntries = legacyEntries,
        legacyCoverage = if (legacyEntries > 0) "partial" else "full"
    )
}

private fun markChainBroken(anchorStore: AuditChainAnchorStore, markInMemory: () -> Unit) {
    markInMemory()
    runCatching { anchorStore.markChainBroken() }.onFailure { failure ->
        System.err.println(
            "Audit chain break could not be persisted; verification remains failed in this process: " +
                (failure.message ?: failure.javaClass.simpleName)
        )
    }
}

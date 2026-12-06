package dev.droidkit.pocketharness.audit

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
        val prevHash = auditDao.getLastEntry()?.entryHash ?: AuditHashChain.GENESIS_PREV_HASH
        val evidenceEntry = withScreenshotDigests(entry.copy(id = 0))
        val chainedEntry = AuditHashChain.withHash(evidenceEntry, prevHash)
        val rowId = auditDao.insert(chainedEntry.toEntity())
        val storedEntry = chainedEntry.copy(id = rowId)
        anchorStore.write(AuditChainAnchor(auditDao.getCount(), storedEntry.entryHash))
        mutableRecentEntries.value = (listOf(storedEntry) + mutableRecentEntries.value)
            .distinctBy { entryModel -> entryModel.id }
            .take(recentLimit)
        storedEntry
    }

    override suspend fun getEntriesForSession(sessionId: String): List<AuditEntryModel> =
        auditDao.getBySession(sessionId).map { entity -> entity.toModel() }

    override suspend fun getAllSessionIds(): List<String> = auditDao.getDistinctSessionIds()

    override suspend fun verifyHashChain(): Boolean =
        AuditHashChain.verifyChain(
            entries = auditDao.getAllOrdered().map { entity -> entity.toModel() },
            screenshotDigestProvider = screenshotStore::screenshotSha256,
            anchor = anchorStore.read()
        )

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

    override val recentEntries: StateFlow<List<AuditEntryModel>> = mutableRecentEntries.asStateFlow()

    init {
        require(recentLimit > 0) { "recentLimit must be positive" }
    }

    override suspend fun append(entry: AuditEntryModel): AuditEntryModel = appendMutex.withLock {
        val prevHash = entries.lastOrNull()?.entryHash ?: AuditHashChain.GENESIS_PREV_HASH
        val nextId = (entries.lastOrNull()?.id ?: 0L) + 1L
        val evidenceEntry = withScreenshotDigests(entry.copy(id = nextId))
        val chainedEntry = AuditHashChain.withHash(evidenceEntry, prevHash)
        entries.add(chainedEntry)
        anchorStore.write(AuditChainAnchor(entries.size, chainedEntry.entryHash))
        mutableRecentEntries.value = (listOf(chainedEntry) + mutableRecentEntries.value).take(recentLimit)
        chainedEntry
    }

    override suspend fun getEntriesForSession(sessionId: String): List<AuditEntryModel> =
        appendMutex.withLock { entries.filter { entry -> entry.sessionId == sessionId } }

    override suspend fun getAllSessionIds(): List<String> =
        appendMutex.withLock { entries.map { entry -> entry.sessionId }.distinct().sorted() }

    override suspend fun verifyHashChain(): Boolean =
        appendMutex.withLock {
            AuditHashChain.verifyChain(
                entries = entries.toList(),
                screenshotDigestProvider = screenshotStore::screenshotSha256,
                anchor = anchorStore.read()
            )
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

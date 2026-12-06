package dev.droidkit.pocketharness.audit

import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.AuditRepository
import java.io.File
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
    repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
        val chainedEntry = AuditHashChain.withHash(entry.copy(id = 0), prevHash)
        val rowId = auditDao.insert(chainedEntry.toEntity())
        val storedEntry = chainedEntry.copy(id = rowId)
        mutableRecentEntries.value = (listOf(storedEntry) + mutableRecentEntries.value)
            .distinctBy { entryModel -> entryModel.id }
            .take(recentLimit)
        storedEntry
    }

    override suspend fun getEntriesForSession(sessionId: String): List<AuditEntryModel> =
        auditDao.getBySession(sessionId).map { entity -> entity.toModel() }

    override suspend fun getAllSessionIds(): List<String> = auditDao.getDistinctSessionIds()

    override suspend fun verifyHashChain(): Boolean =
        AuditHashChain.verifyChain(auditDao.getAllOrdered().map { entity -> entity.toModel() })

    override fun saveScreenshot(sessionId: String, label: String, pngBytes: ByteArray): String =
        screenshotStore.saveScreenshot(sessionId, label, pngBytes)

    override fun loadScreenshotBytes(path: String): ByteArray? =
        screenshotStore.loadScreenshotBytes(path)

    companion object {
        const val DEFAULT_RECENT_LIMIT = 200
    }
}

class InMemoryAuditRepository(
    private val screenshotStore: ScreenshotStore,
    private val recentLimit: Int = DEFAULT_IN_MEMORY_RECENT_LIMIT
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
        val chainedEntry = AuditHashChain.withHash(entry.copy(id = nextId), prevHash)
        entries.add(chainedEntry)
        mutableRecentEntries.value = (listOf(chainedEntry) + mutableRecentEntries.value).take(recentLimit)
        chainedEntry
    }

    override suspend fun getEntriesForSession(sessionId: String): List<AuditEntryModel> =
        appendMutex.withLock { entries.filter { entry -> entry.sessionId == sessionId } }

    override suspend fun getAllSessionIds(): List<String> =
        appendMutex.withLock { entries.map { entry -> entry.sessionId }.distinct().sorted() }

    override suspend fun verifyHashChain(): Boolean =
        appendMutex.withLock { AuditHashChain.verifyChain(entries.toList()) }

    override fun saveScreenshot(sessionId: String, label: String, pngBytes: ByteArray): String =
        screenshotStore.saveScreenshot(sessionId, label, pngBytes)

    override fun loadScreenshotBytes(path: String): ByteArray? =
        screenshotStore.loadScreenshotBytes(path)

    companion object {
        const val DEFAULT_IN_MEMORY_RECENT_LIMIT = 200
    }
}

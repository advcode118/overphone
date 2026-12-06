package dev.droidkit.pocketharness.trust

import dev.droidkit.pocketharness.core.AgentSession
import dev.droidkit.pocketharness.core.ApprovalRequest
import dev.droidkit.pocketharness.core.ApprovalStatus
import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.InjectionScanResult
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.PolicyEvaluation
import dev.droidkit.pocketharness.core.SessionBudgetDefaults
import dev.droidkit.pocketharness.core.SessionStatus
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.TrustEngine
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

class DroidKitTrustEngine(
    private val timeProvider: () -> Long = { System.currentTimeMillis() },
    onKillSwitchTriggered: ((reason: String) -> Unit)? = null,
    private val tokenAuthManager: TokenAuthManager = TokenAuthManager(),
    private val sessionBudgetFile: File? = null,
    private val trustStateStore: TrustStateStore? = null
) : TrustEngine {
    private data class CredentialSecurityState(
        val taintedByInjection: Boolean = false,
        val taintReason: String? = null,
        val budgetExhausted: Boolean = false
    )

    private data class PendingApprovalRecord(
        val approval: ApprovalRequest,
        val deferred: CompletableDeferred<ApprovalStatus>
    )

    private data class PendingCompletion(
        val deferred: CompletableDeferred<ApprovalStatus>,
        val status: ApprovalStatus
    )

    private val restoredTrustState = trustStateStore?.load() ?: TrustStateStore.State()

    private val lock = Any()
    private val pendingApprovalRecords = mutableMapOf<String, PendingApprovalRecord>()
    private val consumedApprovalIds = mutableSetOf<String>()
    private val killSwitchListeners = CopyOnWriteArraySet<(String) -> Unit>()
    private val sessionCredentialKeys = mutableMapOf<String, String>()
    private val credentialSecurityStates = restoredTrustState.credentialRestrictions
        .mapValues { (_, state) ->
            CredentialSecurityState(
                taintedByInjection = state.taintedByInjection,
                taintReason = state.taintReason,
                budgetExhausted = state.budgetExhausted
            )
        }
        .toMutableMap()
    private val refundableCredentialExhaustions = mutableMapOf<String, String>()
    private var defaultSessionBudget: SessionBudgetDefaults = loadDefaultSessionBudget()
    private val ownerDenylistedPackages = restoredTrustState.ownerDenylistedPackages.toMutableSet()
    private var killGeneration = if (restoredTrustState.killSwitchActive) 1L else 0L

    private val _killSwitchActive = MutableStateFlow(restoredTrustState.killSwitchActive)
    override val killSwitchActive: StateFlow<Boolean> = _killSwitchActive.asStateFlow()

    private val _killPersistFailed = MutableStateFlow(false)
    override val killPersistFailed: StateFlow<Boolean> = _killPersistFailed.asStateFlow()

    private val _activeSessions = MutableStateFlow<List<AgentSession>>(emptyList())
    override val activeSessions: StateFlow<List<AgentSession>> = _activeSessions.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<ApprovalRequest>>(emptyList())
    override val pendingApprovals: StateFlow<List<ApprovalRequest>> = _pendingApprovals.asStateFlow()

    private val _approvalHistory = MutableStateFlow<List<ApprovalRequest>>(emptyList())
    override val approvalHistory: StateFlow<List<ApprovalRequest>> = _approvalHistory.asStateFlow()

    private val _denylistedPackages = MutableStateFlow(
        PolicyRules.DEFAULT_DENYLISTED_PACKAGES + restoredTrustState.ownerDenylistedPackages
    )
    override val denylistedPackages: StateFlow<Set<String>> = _denylistedPackages.asStateFlow()

    init {
        onKillSwitchTriggered?.let { killSwitchListeners.add(it) }
    }

    override fun createOrGetSession(
        sessionId: String?,
        agentName: String,
        clientInfo: String?,
        appAllowlist: Set<String>,
        maxSteps: Int,
        maxDurationMs: Long,
        preferredDisplayId: Int?,
        credentialKey: String?,
        ghostOnly: Boolean
    ): AgentSession {
        val requestedId = sessionId?.trim()?.takeIf { it.isNotEmpty() }
        synchronized(lock) {
            if (requestedId != null) {
                _activeSessions.value.firstOrNull { it.sessionId == requestedId }?.let { return it }
            }

            val now = timeProvider()
            val newSessionId = requestedId ?: UUID.randomUUID().toString()
            val inherited = credentialKey?.let { credentialSecurityStates[it] }
            val session = AgentSession(
                sessionId = newSessionId,
                agentName = agentName,
                clientInfo = clientInfo,
                displayId = preferredDisplayId ?: 0,
                appAllowlist = appAllowlist,
                maxSteps = maxSteps,
                stepsUsed = if (inherited?.budgetExhausted == true) maxSteps else 0,
                maxDurationMs = maxDurationMs,
                ghostOnly = ghostOnly,
                createdAtMs = now,
                lastActiveMs = now,
                status = if (inherited?.budgetExhausted == true) SessionStatus.BUDGET_EXCEEDED else SessionStatus.ACTIVE,
                taintedByInjection = inherited?.taintedByInjection == true,
                taintReason = inherited?.taintReason
            )
            if (credentialKey != null) {
                sessionCredentialKeys[newSessionId] = credentialKey
            }
            _activeSessions.value = _activeSessions.value + session
            return session
        }
    }

    override fun getSession(sessionId: String): AgentSession? = synchronized(lock) {
        _activeSessions.value.firstOrNull { it.sessionId == sessionId }
            ?.let(::applyCredentialRestrictionsLocked)
    }

    override fun getSessionCredentialKey(sessionId: String): String? = synchronized(lock) {
        sessionCredentialKeys[sessionId]
    }

    override fun getDefaultSessionBudget(): SessionBudgetDefaults = synchronized(lock) {
        defaultSessionBudget
    }

    override fun updateDefaultSessionBudget(defaults: SessionBudgetDefaults) {
        require(defaults.maxSteps > 0) { "maxSteps must be positive" }
        require(defaults.maxDurationMs > 0L) { "maxDurationMs must be positive" }
        synchronized(lock) {
            defaultSessionBudget = defaults
            writeDefaultSessionBudget(defaults)
        }
    }

    override fun clearCredentialRestrictions(credentialKey: String) {
        synchronized(lock) {
            refundableCredentialExhaustions.remove(credentialKey)
            if (credentialSecurityStates.remove(credentialKey) != null) {
                persistTrustStateLocked()
            }
        }
    }

    override fun updateSessionAction(sessionId: String, action: String?, incrementStep: Boolean) {
        synchronized(lock) {
            val updated = replaceSessionLocked(sessionId) { current ->
                val now = timeProvider()
                val updatedSteps = current.stepsUsed + if (incrementStep) 1 else 0
                val updatedToolCalls = current.totalToolCalls + if (incrementStep) 1 else 0
                val budgetNowExceeded = incrementStep && updatedSteps >= current.maxSteps
                val updatedStatus = if (
                    budgetNowExceeded &&
                    current.status != SessionStatus.KILLED &&
                    current.status != SessionStatus.CLOSED
                ) {
                    SessionStatus.BUDGET_EXCEEDED
                } else {
                    current.status
                }

                current.copy(
                    currentAction = action,
                    lastActiveMs = now,
                    stepsUsed = updatedSteps,
                    totalToolCalls = updatedToolCalls,
                    status = updatedStatus
                )
            }
            if (updated?.status == SessionStatus.BUDGET_EXCEEDED) {
                markCredentialBudgetExhaustedLocked(sessionId)
            }
        }
    }

    override fun killSwitchGeneration(): Long = synchronized(lock) { killGeneration }

    override fun tryReserveStep(sessionId: String, action: String?): Boolean = synchronized(lock) {
        if (_killSwitchActive.value) return@synchronized false
        val sessions = _activeSessions.value
        val index = sessions.indexOfFirst { it.sessionId == sessionId }
        if (index < 0) return@synchronized false
        val current = sessions[index]
        val restricted = applyCredentialRestrictionsLocked(current)
        val terminal = restricted.status == SessionStatus.KILLED ||
            restricted.status == SessionStatus.CLOSED ||
            restricted.status == SessionStatus.BUDGET_EXCEEDED
        if (
            terminal ||
            restricted.stepsUsed >= restricted.maxSteps ||
            timeProvider() - restricted.createdAtMs > restricted.maxDurationMs
        ) {
            return@synchronized false
        }

        val now = timeProvider()
        val updatedSteps = current.stepsUsed + 1
        val updated = current.copy(
            currentAction = action,
            lastActiveMs = now,
            stepsUsed = updatedSteps,
            totalToolCalls = current.totalToolCalls + 1,
            status = if (updatedSteps >= current.maxSteps) SessionStatus.BUDGET_EXCEEDED else current.status
        )
        val mutableSessions = sessions.toMutableList()
        mutableSessions[index] = updated
        _activeSessions.value = mutableSessions
        if (updated.status == SessionStatus.BUDGET_EXCEEDED) {
            markCredentialBudgetExhaustedLocked(sessionId, refundableReservation = true)
        }
        true
    }

    override fun refundReservedStep(sessionId: String) {
        synchronized(lock) {
            var credentialKeyToRestore: String? = null
            replaceSessionLocked(sessionId) { current ->
                val refundedSteps = (current.stepsUsed - 1).coerceAtLeast(0)
                val refundedCalls = (current.totalToolCalls - 1).coerceAtLeast(0)
                val credentialKey = sessionCredentialKeys[sessionId]
                if (
                    current.stepsUsed > 0 &&
                    credentialKey != null &&
                    refundableCredentialExhaustions[credentialKey] == sessionId
                ) {
                    refundableCredentialExhaustions.remove(credentialKey)
                    credentialKeyToRestore = credentialKey
                }
                current.copy(
                    stepsUsed = refundedSteps,
                    totalToolCalls = refundedCalls,
                    lastActiveMs = timeProvider(),
                    status = if (
                        current.status == SessionStatus.BUDGET_EXCEEDED &&
                        refundedSteps < current.maxSteps
                    ) {
                        SessionStatus.ACTIVE
                    } else {
                        current.status
                    }
                )
            }
            credentialKeyToRestore?.let { credentialKey ->
                credentialSecurityStates[credentialKey]?.let { currentState ->
                    if (currentState.budgetExhausted) {
                        credentialSecurityStates[credentialKey] = currentState.copy(budgetExhausted = false)
                        persistTrustStateLocked()
                    }
                }
            }
        }
    }

    override fun markApprovalInvalidated(approvalId: String, reason: String): Boolean = synchronized(lock) {
        if (approvalId in consumedApprovalIds) return@synchronized false
        val history = _approvalHistory.value
        val index = history.indexOfFirst { it.id == approvalId && it.status == ApprovalStatus.APPROVED }
        if (index < 0) return@synchronized false
        val current = history[index]
        val mutableHistory = history.toMutableList()
        mutableHistory[index] = current.copy(
            status = ApprovalStatus.INVALIDATED_STALE,
            reason = "${current.reason} [INVALIDATED_STALE: $reason]"
        )
        _approvalHistory.value = mutableHistory
        true
    }

    override fun invalidatePendingApproval(approvalId: String, reason: String): Boolean {
        val completion = synchronized(lock) {
            removeAndRecordApprovalLocked(
                approvalId,
                ApprovalStatus.INVALIDATED_STALE,
                invalidationReason = reason
            )
        } ?: return false
        return completion.deferred.complete(completion.status)
    }

    override fun getApproval(approvalId: String): ApprovalRequest? = synchronized(lock) {
        pendingApprovalRecords[approvalId]?.approval
            ?: _approvalHistory.value.firstOrNull { it.id == approvalId }
    }

    override fun consumeApprovedApproval(approvalId: String, sessionId: String): Boolean = synchronized(lock) {
        val approval = _approvalHistory.value.firstOrNull { it.id == approvalId }
        if (
            approval?.sessionId == sessionId &&
            approval.status == ApprovalStatus.APPROVED &&
            consumedApprovalIds.add(approvalId)
        ) {
            true
        } else {
            false
        }
    }

    override fun closeSession(sessionId: String) {
        val completions = mutableListOf<PendingCompletion>()
        synchronized(lock) {
            replaceSessionLocked(sessionId) { current ->
                current.copy(
                    status = SessionStatus.CLOSED,
                    currentAction = null,
                    lastActiveMs = timeProvider()
                )
            }

            val approvalIds = pendingApprovalRecords.values
                .filter { it.approval.sessionId == sessionId }
                .map { it.approval.id }
            approvalIds.forEach { approvalId ->
                removeAndRecordApprovalLocked(approvalId, ApprovalStatus.DENIED)?.let { completions.add(it) }
            }
        }
        completions.forEach { it.deferred.complete(it.status) }
    }

    override fun evaluateToolCall(request: ToolExecutionRequest): PolicyEvaluation {
        val session = getSession(request.sessionId) ?: createOrGetSession(
            sessionId = request.sessionId,
            agentName = request.agentName,
            preferredDisplayId = request.displayId
        )
        val now = timeProvider()
        val restrictedSession = synchronized(lock) { applyCredentialRestrictionsLocked(session) }
        val evaluation = PolicyRules.evaluate(
            request = request,
            session = restrictedSession,
            killSwitchActive = _killSwitchActive.value,
            denylistedPackages = _denylistedPackages.value,
            approvalPending = _pendingApprovals.value.isNotEmpty(),
            nowMs = now
        )
        val budgetExhausted = restrictedSession.status == SessionStatus.BUDGET_EXCEEDED ||
            restrictedSession.stepsUsed >= restrictedSession.maxSteps ||
            now - restrictedSession.createdAtMs > restrictedSession.maxDurationMs
        if (budgetExhausted && session.status != SessionStatus.CLOSED) {
            synchronized(lock) { markCredentialBudgetExhaustedLocked(session.sessionId) }
        }
        return evaluation
    }

    override fun submitApproval(
        request: ToolExecutionRequest,
        evaluation: PolicyEvaluation,
        screenshotBase64: String?
    ): ApprovalRequest? {
        if (evaluation.decision == PolicyDecision.HARD_DENY) {
            return null
        }

        if (getSession(request.sessionId) == null) {
            createOrGetSession(
                sessionId = request.sessionId,
                agentName = request.agentName,
                preferredDisplayId = request.displayId
            )
        }

        val approval = ApprovalRequest(
            id = UUID.randomUUID().toString(),
            sessionId = request.sessionId,
            agentName = request.agentName,
            toolName = request.toolName,
            argsJson = encodeArgs(request.args),
            targetPackage = evaluation.targetPackage,
            riskCategory = evaluation.category,
            summary = evaluation.requiresUserSummary ?: evaluation.reason,
            reason = evaluation.reason,
            screenshotBase64 = screenshotBase64,
            displayId = request.displayId,
            createdAtMs = timeProvider(),
            approvalScreenDigest = request.approvalScreenDigest
        )
        val deferred = CompletableDeferred<ApprovalStatus>()

        return synchronized(lock) {
            if (_killSwitchActive.value) {
                val cancelled = approval.copy(status = ApprovalStatus.CANCELLED_BY_KILL_SWITCH)
                _approvalHistory.value = _approvalHistory.value + cancelled
                cancelled
            } else {
                pendingApprovalRecords[approval.id] = PendingApprovalRecord(approval, deferred)
                _pendingApprovals.value = _pendingApprovals.value + approval
                replaceSessionLocked(request.sessionId) { current ->
                    if (current.status == SessionStatus.ACTIVE || current.status == SessionStatus.PAUSED) {
                        current.copy(status = SessionStatus.WAITING_APPROVAL, lastActiveMs = timeProvider())
                    } else {
                        current
                    }
                }
                approval
            }
        }
    }

    override suspend fun awaitApproval(approvalId: String, timeoutMs: Long): ApprovalStatus {
        val deferred = synchronized(lock) {
            pendingApprovalRecords[approvalId]?.deferred
        }
        if (deferred == null) {
            return terminalApprovalStatus(approvalId) ?: ApprovalStatus.DENIED
        }

        val completedStatus = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (completedStatus != null) return completedStatus

        completeApproval(approvalId, ApprovalStatus.TIMED_OUT)
        return terminalApprovalStatus(approvalId) ?: ApprovalStatus.TIMED_OUT
    }

    override fun resolveApproval(approvalId: String, approved: Boolean): Boolean =
        completeApproval(
            approvalId,
            if (approved) ApprovalStatus.APPROVED else ApprovalStatus.DENIED
        )

    override fun triggerKillSwitch(reason: String) {
        val completions = mutableListOf<PendingCompletion>()
        synchronized(lock) {
            killGeneration += 1L
            _killSwitchActive.value = true
            val now = timeProvider()
            _activeSessions.value = _activeSessions.value.map { session ->
                session.copy(
                    status = SessionStatus.KILLED,
                    currentAction = null,
                    lastActiveMs = now
                )
            }

            if (pendingApprovalRecords.isNotEmpty()) {
                val terminalApprovals = pendingApprovalRecords.values.map { record ->
                    record.approval.copy(status = ApprovalStatus.CANCELLED_BY_KILL_SWITCH)
                }
                pendingApprovalRecords.values.forEach { record ->
                    completions.add(
                        PendingCompletion(record.deferred, ApprovalStatus.CANCELLED_BY_KILL_SWITCH)
                    )
                }
                pendingApprovalRecords.clear()
                _pendingApprovals.value = emptyList()
                _approvalHistory.value = _approvalHistory.value + terminalApprovals
            }
        }

        completions.forEach { it.deferred.complete(it.status) }
        killSwitchListeners.forEach { listener ->
            runCatching { listener(reason) }
        }

        val persistFailure = synchronized(lock) {
            val failure = runCatching { persistTrustState(trustStateSnapshotLocked()) }.exceptionOrNull()
            _killPersistFailed.value = failure != null
            failure
        }
        if (persistFailure != null) {
            System.err.println(
                "DroidKitTrustEngine: kill switch is active in memory but could not be persisted: " +
                    (persistFailure.message ?: persistFailure.javaClass.simpleName)
            )
        }
    }

    override fun resetKillSwitch() {
        synchronized(lock) {
            persistTrustState(trustStateSnapshotLocked(killSwitchActive = false))
            _killSwitchActive.value = false
        }
    }

    fun addKillSwitchListener(listener: (reason: String) -> Unit): () -> Unit {
        killSwitchListeners.add(listener)
        return { killSwitchListeners.remove(listener) }
    }

    fun removeKillSwitchListener(listener: (reason: String) -> Unit) {
        killSwitchListeners.remove(listener)
    }

    override fun wrapUntrustedText(source: String, rawText: String): Pair<String, InjectionScanResult> =
        PromptInjectionGuard.wrapUntrustedText(source, rawText)

    override fun scanForInjection(source: String, text: String): InjectionScanResult =
        PromptInjectionGuard.scan(source, text)

    override fun markSessionTainted(sessionId: String, scanResult: InjectionScanResult) {
        if (!scanResult.flagged) return
        val reason = buildString {
            append(scanResult.severity)
            append(" prompt-injection signal")
            if (scanResult.source.isNotBlank()) {
                append(" from ")
                append(scanResult.source)
            }
            if (scanResult.matchedPatterns.isNotEmpty()) {
                append(": ")
                append(scanResult.matchedPatterns.joinToString(","))
            }
        }
        val updated = mutateSession(sessionId) { current ->
            current.copy(
                taintedByInjection = true,
                taintReason = reason,
                lastActiveMs = timeProvider()
            )
        }
        if (updated?.taintedByInjection == true) {
            synchronized(lock) {
                sessionCredentialKeys[sessionId]?.let { credentialKey ->
                    val currentState = credentialSecurityStates[credentialKey] ?: CredentialSecurityState()
                    credentialSecurityStates[credentialKey] = currentState.copy(
                        taintedByInjection = true,
                        taintReason = reason
                    )
                    persistTrustStateLocked()
                }
            }
        }
    }

    override fun addDenylistedPackage(packageName: String) {
        val normalized = packageName.trim().lowercase()
        if (normalized.isEmpty()) return
        synchronized(lock) {
            if (normalized in PolicyRules.DEFAULT_DENYLISTED_PACKAGES || normalized in ownerDenylistedPackages) {
                _denylistedPackages.value = PolicyRules.DEFAULT_DENYLISTED_PACKAGES + ownerDenylistedPackages
                return@synchronized
            }
            val nextOwnerDenylist = ownerDenylistedPackages.toSet() + normalized
            persistTrustState(trustStateSnapshotLocked(ownerDenylistedPackages = nextOwnerDenylist))
            ownerDenylistedPackages.clear()
            ownerDenylistedPackages.addAll(nextOwnerDenylist)
            _denylistedPackages.value = PolicyRules.DEFAULT_DENYLISTED_PACKAGES + ownerDenylistedPackages
        }
    }

    override fun removeDenylistedPackage(packageName: String) {
        val normalized = packageName.trim().lowercase()
        if (normalized.isEmpty() || isDenylistedPackageLocked(normalized)) return
        synchronized(lock) {
            if (normalized !in ownerDenylistedPackages) {
                _denylistedPackages.value = PolicyRules.DEFAULT_DENYLISTED_PACKAGES + ownerDenylistedPackages
                return@synchronized
            }
            val nextOwnerDenylist = ownerDenylistedPackages.toSet() - normalized
            persistTrustState(trustStateSnapshotLocked(ownerDenylistedPackages = nextOwnerDenylist))
            ownerDenylistedPackages.clear()
            ownerDenylistedPackages.addAll(nextOwnerDenylist)
            _denylistedPackages.value = PolicyRules.DEFAULT_DENYLISTED_PACKAGES + ownerDenylistedPackages
        }
    }

    override fun isDenylistedPackageLocked(packageName: String): Boolean =
        packageName.trim().lowercase() in PolicyRules.DEFAULT_DENYLISTED_PACKAGES

    override fun validateBindHost(host: String) {
        NetworkBindGuard.validateBindHost(host)
    }

    override fun getPairingToken(): String = tokenAuthManager.getPairingToken()

    override fun validateBearerToken(headerOrToken: String?): Boolean =
        tokenAuthManager.validateBearerToken(headerOrToken)

    override fun validateOwnerToken(headerOrToken: String?): Boolean =
        tokenAuthManager.validateOwnerToken(headerOrToken)

    override fun rotatePairingToken(): String = tokenAuthManager.rotateToken()

    override fun issueSessionToken(sessionId: String): String = tokenAuthManager.issueSessionToken(sessionId)

    override fun validateSessionToken(headerOrToken: String?): String? =
        tokenAuthManager.validateSessionToken(headerOrToken)

    override fun revokeSessionToken(sessionId: String) {
        tokenAuthManager.revokeSessionToken(sessionId)
    }

    private fun applyCredentialRestrictionsLocked(session: AgentSession): AgentSession {
        val credentialKey = sessionCredentialKeys[session.sessionId] ?: return session
        val state = credentialSecurityStates[credentialKey] ?: return session
        val budgetRestricted = state.budgetExhausted &&
            session.status != SessionStatus.KILLED &&
            session.status != SessionStatus.CLOSED
        return session.copy(
            stepsUsed = if (budgetRestricted) session.maxSteps else session.stepsUsed,
            status = if (budgetRestricted) SessionStatus.BUDGET_EXCEEDED else session.status,
            taintedByInjection = session.taintedByInjection || state.taintedByInjection,
            taintReason = state.taintReason ?: session.taintReason
        )
    }

    private fun markCredentialBudgetExhaustedLocked(
        sessionId: String,
        refundableReservation: Boolean = false
    ) {
        val credentialKey = sessionCredentialKeys[sessionId] ?: return
        val currentState = credentialSecurityStates[credentialKey] ?: CredentialSecurityState()
        val updatedState = currentState.copy(budgetExhausted = true)
        if (updatedState != currentState) {
            if (refundableReservation) {
                refundableCredentialExhaustions[credentialKey] = sessionId
            } else {
                refundableCredentialExhaustions.remove(credentialKey)
            }
            credentialSecurityStates[credentialKey] = updatedState
            persistTrustStateLocked()
        }
    }

    private fun loadDefaultSessionBudget(): SessionBudgetDefaults {
        val file = sessionBudgetFile ?: return SessionBudgetDefaults()
        if (!file.isFile) return SessionBudgetDefaults()
        return runCatching {
            DroidKitJson.json.decodeFromString<SessionBudgetDefaults>(file.readText())
        }.getOrDefault(SessionBudgetDefaults()).takeIf {
            it.maxSteps > 0 && it.maxDurationMs > 0L
        } ?: SessionBudgetDefaults()
    }

    private fun writeDefaultSessionBudget(defaults: SessionBudgetDefaults) {
        val file = sessionBudgetFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(DroidKitJson.json.encodeToString(defaults))
            file.setReadable(false, false)
            file.setReadable(true, true)
        }
    }

    private fun trustStateSnapshotLocked(
        killSwitchActive: Boolean = _killSwitchActive.value,
        ownerDenylistedPackages: Set<String> = this.ownerDenylistedPackages.toSet()
    ): TrustStateStore.State = TrustStateStore.State(
        killSwitchActive = killSwitchActive,
        ownerDenylistedPackages = ownerDenylistedPackages,
        credentialRestrictions = credentialSecurityStates.mapValues { (_, state) ->
            TrustStateStore.CredentialRestrictionState(
                taintedByInjection = state.taintedByInjection,
                taintReason = state.taintReason,
                budgetExhausted = state.budgetExhausted
            )
        }
    )

    private fun persistTrustState(state: TrustStateStore.State) {
        trustStateStore?.save(state)
    }

    private fun persistTrustStateLocked() {
        persistTrustState(trustStateSnapshotLocked())
    }

    private fun terminalApprovalStatus(approvalId: String): ApprovalStatus? = synchronized(lock) {
        _approvalHistory.value.firstOrNull { it.id == approvalId }?.status
    }

    private fun completeApproval(approvalId: String, status: ApprovalStatus): Boolean {
        val completion = synchronized(lock) {
            removeAndRecordApprovalLocked(approvalId, status)
        } ?: return false
        return completion.deferred.complete(completion.status)
    }

    private fun removeAndRecordApprovalLocked(
        approvalId: String,
        status: ApprovalStatus,
        restoreWaitingSession: Boolean = true,
        invalidationReason: String? = null
    ): PendingCompletion? {
        val record = pendingApprovalRecords.remove(approvalId) ?: return null
        val terminalApproval = record.approval.copy(
            status = status,
            reason = invalidationReason ?: record.approval.reason
        )
        _pendingApprovals.value = _pendingApprovals.value.filterNot { it.id == approvalId }
        _approvalHistory.value = _approvalHistory.value + terminalApproval

        val hasOtherPendingForSession = _pendingApprovals.value.any {
            it.sessionId == record.approval.sessionId
        }
        if (
            restoreWaitingSession &&
            status != ApprovalStatus.CANCELLED_BY_KILL_SWITCH &&
            !hasOtherPendingForSession
        ) {
            replaceSessionLocked(record.approval.sessionId) { current ->
                if (current.status == SessionStatus.WAITING_APPROVAL) {
                    current.copy(
                        status = SessionStatus.ACTIVE,
                        currentAction = null,
                        lastActiveMs = timeProvider()
                    )
                } else {
                    current
                }
            }
        }
        return PendingCompletion(record.deferred, status)
    }

    private fun mutateSession(sessionId: String, transform: (AgentSession) -> AgentSession): AgentSession? {
        synchronized(lock) {
            return replaceSessionLocked(sessionId, transform)
        }
    }

    private fun replaceSessionLocked(
        sessionId: String,
        transform: (AgentSession) -> AgentSession
    ): AgentSession? {
        val sessions = _activeSessions.value
        val index = sessions.indexOfFirst { it.sessionId == sessionId }
        if (index < 0) return null
        val updated = transform(sessions[index])
        val mutableSessions = sessions.toMutableList()
        mutableSessions[index] = updated
        _activeSessions.value = mutableSessions
        return updated
    }

    private fun encodeArgs(args: Map<String, String>): String =
        runCatching { DroidKitJson.json.encodeToString(args) }.getOrDefault("{}")
}

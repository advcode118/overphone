package dev.droidkit.pocketharness.mcp

import dev.droidkit.pocketharness.BuildConfig
import dev.droidkit.pocketharness.core.AgentSession
import dev.droidkit.pocketharness.core.ApprovalExecutionTracker
import dev.droidkit.pocketharness.core.ApprovalRequest
import dev.droidkit.pocketharness.core.ApprovalStatus
import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.AuditRepository
import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.GhostDisplayController
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.ServerControl
import dev.droidkit.pocketharness.core.SessionBudgetDefaults
import dev.droidkit.pocketharness.core.SessionStatus
import dev.droidkit.pocketharness.core.SkillEngine
import dev.droidkit.pocketharness.core.SkillStep
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.ToolExecutor
import dev.droidkit.pocketharness.core.TrustEngine
import dev.droidkit.pocketharness.trust.NetworkBindGuard
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class ServerConnectorBinding(val host: String, val port: Int)

interface ServerRuntime {
    val connectorBindings: List<ServerConnectorBinding>
    fun start()
    fun stop()
}

typealias ServerRuntimeFactory = (String, Int, Application.() -> Unit) -> ServerRuntime

private class KtorServerRuntime(
    private val host: String,
    private val port: Int,
    private val applicationModule: Application.() -> Unit
) : ServerRuntime {
    private var server: EmbeddedServer<*, *>? = null

    override var connectorBindings: List<ServerConnectorBinding> = emptyList()
        private set

    override fun start() {
        val created = embeddedServer(
            factory = CIO,
            port = port,
            host = host
        ) {
            applicationModule(this)
        }
        try {
            created.start(wait = false)
            connectorBindings = runBlocking {
                created.engine.resolvedConnectors().map { connector ->
                    ServerConnectorBinding(connector.host, connector.port)
                }
            }
            server = created
        } catch (failure: Throwable) {
            runCatching { created.stop(1_000L, 2_000L) }
            throw failure
        }
    }

    override fun stop() {
        server?.stop(1_000L, 2_000L)
        server = null
        connectorBindings = emptyList()
    }
}

class DroidKitMcpServer(
    private val trustEngine: TrustEngine,
    private val auditRepository: AuditRepository,
    private val ghostDisplays: GhostDisplayController,
    private val skillEngine: SkillEngine,
    private val toolExecutor: ToolExecutor,
    private val backendModeProvider: () -> String = { "unknown" },
    private val mcpServerFactory: McpServerFactory = McpServerFactory(toolExecutor),
    initialBindHost: String = DEFAULT_BIND_HOST,
    initialPort: Int = DEFAULT_PORT,
    private val tailscaleHostProvider: () -> String? = ::detectTailscaleAddress,
    private val tailscaleOwnershipVerifier: () -> NetworkBindGuard.TailscaleOwnershipVerification = {
        NetworkBindGuard.TailscaleOwnershipVerification.failure(
            "Tailscale VPN ownership verification is not configured"
        )
    },
    private val auditScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val serverRuntimeFactory: ServerRuntimeFactory = { host, port, module ->
        KtorServerRuntime(host, port, module)
    }
) : ServerControl {

    private enum class CredentialKind {
        OWNER,
        PAIRING,
        SESSION
    }

    private data class AuthContext(
        val kind: CredentialKind,
        val sessionId: String? = null
    ) {
        val credentialKey: String
            get() = when (kind) {
                CredentialKind.OWNER -> OWNER_CREDENTIAL_KEY
                CredentialKind.PAIRING -> PAIRING_CREDENTIAL_KEY
                CredentialKind.SESSION -> sessionCredentialKey(
                    sessionId ?: throw AuthorizationException(HttpStatusCode.Unauthorized, "invalid session credential")
                )
            }
    }

    private data class SessionPlan(
        val sessionId: String,
        val existing: AgentSession?
    )

    private class AuthorizationException(
        val statusCode: HttpStatusCode,
        override val message: String
    ) : RuntimeException(message)

    private val _isRunning = MutableStateFlow(false)
    override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _bindHost = MutableStateFlow(initialBindHost)
    override val bindHost: StateFlow<String> = _bindHost.asStateFlow()

    private val _port = MutableStateFlow(initialPort)
    override val port: StateFlow<Int> = _port.asStateFlow()

    private val _tailscaleEnabled = MutableStateFlow(false)
    override val tailscaleEnabled: StateFlow<Boolean> = _tailscaleEnabled.asStateFlow()

    @Volatile
    private var serverRuntime: ServerRuntime? = null

    @Synchronized
    override fun startServer() {
        if (serverRuntime != null) return
        serverRuntime = startVerifiedRuntime(_bindHost.value)
        _isRunning.value = true
    }

    @Synchronized
    override fun stopServer() {
        serverRuntime?.stop()
        serverRuntime = null
        _isRunning.value = false
    }

    @Synchronized
    override fun setTailscaleEnabled(enabled: Boolean): Result<String> = runCatching {
        val host = if (enabled) {
            val detectedHost = tailscaleHostProvider()
                ?: throw IllegalStateException("No Tailscale IPv4 address detected on a Tailscale interface")
            val ownership = tailscaleOwnershipVerifier()
            if (!ownership.verified) {
                throw IllegalStateException(
                    "Refusing Tailscale bind because VPN ownership cannot be proven; keeping loopback. " +
                        ownership.reason
                )
            }
            detectedHost
        } else {
            DEFAULT_BIND_HOST
        }
        validateBindHostStrictly(host)
        trustEngine.validateBindHost(host)

        val runningRuntime = serverRuntime
        if (runningRuntime == null) {
            _tailscaleEnabled.value = enabled
            _bindHost.value = host
            return@runCatching host
        }

        val previousHost = _bindHost.value
        try {
            runningRuntime.stop()
        } catch (failure: Throwable) {
            throw IllegalStateException("Existing listener could not be stopped; bind left unchanged", failure)
        }
        serverRuntime = null
        _isRunning.value = false

        try {
            serverRuntime = startVerifiedRuntime(host)
            _bindHost.value = host
            _tailscaleEnabled.value = enabled
            _isRunning.value = true
        } catch (failure: Throwable) {
            runCatching {
                serverRuntime = startVerifiedRuntime(previousHost)
                _isRunning.value = true
            }.onFailure { rollbackFailure -> failure.addSuppressed(rollbackFailure) }
            throw failure
        }
        host
    }

    private fun startVerifiedRuntime(host: String): ServerRuntime {
        validateBindHostStrictly(host)
        trustEngine.validateBindHost(host)
        val runtime = serverRuntimeFactory(host, _port.value) { configureApplication() }
        runtime.start()
        try {
            verifyConnectorBindings(runtime.connectorBindings, host, _port.value)
        } catch (failure: Throwable) {
            runCatching { runtime.stop() }
            throw failure
        }
        return runtime
    }

    private fun verifyConnectorBindings(
        bindings: List<ServerConnectorBinding>,
        expectedHost: String,
        expectedPort: Int
    ) {
        require(bindings.isNotEmpty()) { "MCP server started without any connectors" }
        val normalizedExpectedHost = normalizedBindHost(expectedHost)
        bindings.forEach { binding ->
            validateBindHostStrictly(binding.host)
            require(normalizedBindHost(binding.host) == normalizedExpectedHost) {
                "MCP server listener bound to ${binding.host}, expected $expectedHost"
            }
            if (expectedPort == 0) {
                require(binding.port in 1..65535) {
                    "MCP server listener did not resolve an ephemeral port"
                }
            } else {
                require(binding.port == expectedPort) {
                    "MCP server listener bound to port ${binding.port}, expected $expectedPort"
                }
            }
        }
    }

    private fun normalizedBindHost(host: String): String =
        host.trim().lowercase().removePrefix("[").removeSuffix("]")

    fun createApplicationModule(): Application.() -> Unit = {
        configureApplication()
    }

    internal fun Application.configureApplication() {
        install(HttpRequestLifecycle) {
            cancelCallOnClose = false
        }
        install(ContentNegotiation) {
            json(DroidKitJson.json)
        }
        install(StatusPages) {
            exception<AuthorizationException> { call, cause ->
                call.respondJson(
                    cause.statusCode,
                    buildJsonObject { put("error", cause.message) }
                )
            }
            exception<IllegalArgumentException> { call, cause ->
                call.respondJson(
                    HttpStatusCode.BadRequest,
                    buildJsonObject {
                        put("error", cause.message ?: "Invalid request")
                    }
                )
            }
            exception<Throwable> { call, cause ->
                if (cause is CancellationException) throw cause
                call.respondJson(
                    HttpStatusCode.InternalServerError,
                    buildJsonObject {
                        put("error", cause.message ?: "Internal server error")
                    }
                )
            }
        }

        val routeAuthentication = createRouteScopedPlugin("DroidKitRouteAuthentication") {
            onCall { call ->
                if (call.authContextOrNull() == null) {
                    val authContext = authenticate(call.request.header(HttpHeaders.Authorization))
                    if (authContext == null) {
                        call.respondJson(
                            HttpStatusCode.Unauthorized,
                            buildJsonObject { put("error", "unauthorized") }
                        )
                    } else {
                        call.attributes.put(AUTH_CONTEXT_ATTRIBUTE, authContext)
                    }
                }
            }
        }

        intercept(ApplicationCallPipeline.Plugins) {
            if (call.request.path() != "/health") {
                val authContext = authenticate(call.request.header(HttpHeaders.Authorization))
                if (authContext == null) {
                    call.respondJson(
                        HttpStatusCode.Unauthorized,
                        buildJsonObject { put("error", "unauthorized") }
                    )
                    finish()
                    return@intercept
                }
                call.attributes.put(AUTH_CONTEXT_ATTRIBUTE, authContext)
            }
        }

        mcpStreamableHttp(
            path = "/mcp",
            enableDnsRebindingProtection = false,
            allowedHosts = allowedMcpHosts()
        ) {
            createMcpServerForCall(call)
        }

        routing {
            get("/health") {
                call.respondText(
                    text = "{\"status\":\"ok\",\"service\":\"droidkit\"}",
                    contentType = ContentType.Application.Json
                )
            }

            route("/mcp") {
                install(routeAuthentication)
            }

            route("/api") {
                install(routeAuthentication)

                get("/status") {
                    val authContext = call.requireAuthContext()
                    val activeSessionCount = visibleSessions(authContext).count { session ->
                        session.status == SessionStatus.ACTIVE ||
                            session.status == SessionStatus.PAUSED ||
                            session.status == SessionStatus.WAITING_APPROVAL
                    }
                    call.respondJson(
                        buildJsonObject {
                            put("service", "droidkit")
                            put("version", BuildConfig.VERSION_NAME)
                            put("backendMode", backendModeProvider())
                            put("activeSessionCount", activeSessionCount)
                            put("killSwitchActive", trustEngine.killSwitchActive.value)
                            put("killPersistFailed", trustEngine.killPersistFailed.value)
                            put("ghostDisplayCount", ghostDisplays.displays.value.count { it.isVirtual })
                        }
                    )
                }

                post("/pair/verify") {
                    call.requireAuthContext()
                    call.respondJson(
                        buildJsonObject {
                            put("service", "droidkit")
                            put("version", "1.0.0")
                            put("bindHost", _bindHost.value)
                            put("port", _port.value)
                            put("ghostModeSupported", ghostDisplays.isGhostModeSupported())
                            put("capabilities", JsonArray(DroidKitToolNames.ALL.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                        }
                    )
                }

                post("/token/rotate") {
                    val authContext = call.requireAuthContext()
                    requireOwner(authContext)
                    call.respondJson(
                        buildJsonObject {
                            put("token", trustEngine.rotatePairingToken())
                        }
                    )
                }

                get("/security/session-defaults") {
                    val authContext = call.requireAuthContext()
                    requireOwner(authContext)
                    call.respondJson(
                        buildJsonObject {
                            put("defaults", DroidKitJson.json.encodeToJsonElement(trustEngine.getDefaultSessionBudget()))
                        }
                    )
                }

                put("/security/session-defaults") {
                    val authContext = call.requireAuthContext()
                    requireOwner(authContext)
                    val body = call.receiveJsonObjectOrEmpty()
                    val current = trustEngine.getDefaultSessionBudget()
                    val defaults = SessionBudgetDefaults(
                        maxSteps = body.int("maxSteps") ?: current.maxSteps,
                        maxDurationMs = body.long("maxDurationMs") ?: current.maxDurationMs
                    )
                    trustEngine.updateDefaultSessionBudget(defaults)
                    call.respondJson(
                        buildJsonObject {
                            put("defaults", DroidKitJson.json.encodeToJsonElement(defaults))
                        }
                    )
                }

                post("/security/pairing/clear-restrictions") {
                    val authContext = call.requireAuthContext()
                    requireOwner(authContext)
                    trustEngine.clearCredentialRestrictions(PAIRING_CREDENTIAL_KEY)
                    call.respondJson(buildJsonObject { put("cleared", true) })
                }

                get("/sessions") {
                    val authContext = call.requireAuthContext()
                    call.respondJson(
                        buildJsonObject {
                            put("sessions", DroidKitJson.json.encodeToJsonElement(visibleSessions(authContext)))
                        }
                    )
                }

                post("/sessions") {
                    val authContext = call.requireAuthContext()
                    requireOwner(authContext)
                    val body = call.receiveJsonObjectOrEmpty()
                    val sessionId = body.string("sessionId") ?: UUID.randomUUID().toString()
                    if (trustEngine.getSession(sessionId) != null) {
                        throw AuthorizationException(HttpStatusCode.Conflict, "sessionId already exists")
                    }
                    val ghostMode = body.boolean("ghostMode") ?: body.boolean("ghostDisplay") ?: false
                    var displayId = body.int("displayId") ?: 0
                    var displayCreated = false
                    if (ghostMode) {
                        val displayResult = runCatching {
                            ghostDisplays.createDisplayForSession(
                                sessionId = sessionId,
                                width = body.int("width") ?: 1080,
                                height = body.int("height") ?: 2400,
                                dpi = body.int("dpi") ?: 420
                            )
                        }
                        val display = displayResult.getOrNull()
                        val allocationError = displayResult.exceptionOrNull()?.let { failure ->
                            failure.message ?: failure.javaClass.simpleName
                        } ?: if (display?.isFallbackMainDisplay == true) {
                            "Ghost-only sessions cannot fall back to the physical display"
                        } else {
                            null
                        }
                        if (allocationError != null) {
                            ghostDisplays.destroyDisplayForSession(sessionId)
                            call.respondJson(
                                buildJsonObject {
                                    put("success", false)
                                    put("error", "GHOST_ALLOCATION_FAILED: $allocationError")
                                    put("ghostDisplayCreated", false)
                                },
                                status = HttpStatusCode.ServiceUnavailable
                            )
                            return@post
                        }
                        if (display != null) {
                            displayId = display.displayId
                            displayCreated = true
                        }
                    }
                    val defaults = trustEngine.getDefaultSessionBudget()
                    val session = trustEngine.createOrGetSession(
                        sessionId = sessionId,
                        agentName = body.string("agentName") ?: "api-agent",
                        clientInfo = body.string("clientInfo"),
                        appAllowlist = body.stringSet("appAllowlist"),
                        maxSteps = body.int("maxSteps") ?: defaults.maxSteps,
                        maxDurationMs = body.long("maxDurationMs") ?: defaults.maxDurationMs,
                        preferredDisplayId = displayId,
                        credentialKey = sessionCredentialKey(sessionId),
                        ghostOnly = ghostMode
                    )
                    val sessionToken = trustEngine.issueSessionToken(session.sessionId)
                    call.response.header(HEADER_SESSION_ID, session.sessionId)
                    call.respondJson(
                        buildJsonObject {
                            put("session", DroidKitJson.json.encodeToJsonElement(session))
                            put("sessionToken", sessionToken)
                            put("ghostDisplayCreated", displayCreated)
                            put("displayId", displayId)
                        }
                    )
                }

                delete("/sessions/{id}") {
                    val authContext = call.requireAuthContext()
                    val sessionId = call.parameters["id"] ?: throw IllegalArgumentException("Missing session id")
                    planSession(authContext, sessionId)
                    trustEngine.closeSession(sessionId)
                    trustEngine.revokeSessionToken(sessionId)
                    ghostDisplays.destroyDisplayForSession(sessionId)
                    call.respondJson(buildJsonObject { put("closed", true) })
                }

                get("/approvals") {
                    val authContext = call.requireAuthContext()
                    val includeOwnerEvidence = authContext.kind == CredentialKind.OWNER
                    val pending = trustEngine.pendingApprovals.value.filter { canAccessSession(authContext, it.sessionId) }
                    val history = trustEngine.approvalHistory.value.filter { canAccessSession(authContext, it.sessionId) }
                    call.respondJson(
                        buildJsonObject {
                            put("pending", JsonArray(pending.map { approvalJson(it, includeOwnerEvidence) }))
                            put("history", JsonArray(history.map { approvalJson(it, includeOwnerEvidence) }))
                        }
                    )
                }

                post("/approvals/{id}/resolve") {
                    val authContext = call.requireAuthContext()
                    requireOwner(authContext)
                    val approvalId = call.parameters["id"] ?: throw IllegalArgumentException("Missing approval id")
                    val body = call.receiveJsonObjectOrEmpty()
                    val approved = body.boolean("approved")
                        ?: body.string("status")?.equals("APPROVED", ignoreCase = true)
                        ?: throw IllegalArgumentException("Missing required boolean field: approved")
                    val resolvedNow = trustEngine.resolveApproval(approvalId, approved)
                    if (!resolvedNow) {
                        val priorTerminal = trustEngine.approvalHistory.value.firstOrNull { it.id == approvalId }
                        if (priorTerminal == null) {
                            call.respondJson(
                                HttpStatusCode.NotFound,
                                buildJsonObject { put("error", "unknown approvalId") }
                            )
                        } else {
                            call.respondJson(
                                HttpStatusCode.Conflict,
                                buildJsonObject {
                                    put("resolved", false)
                                    put("approvalId", approvalId)
                                    put("status", priorTerminal.status.name)
                                    put("error", "approval is already resolved")
                                }
                            )
                        }
                        return@post
                    }

                    val execution = (toolExecutor as? ApprovalExecutionTracker)
                        ?.awaitApprovalExecution(approvalId, APPROVAL_RESOLUTION_WAIT_MS)
                    val terminalStatus = if (approved) ApprovalStatus.APPROVED else ApprovalStatus.DENIED
                    call.respondJson(
                        buildJsonObject {
                            put("resolved", true)
                            put("approvalId", approvalId)
                            put("approved", approved)
                            put("status", terminalStatus.name)
                            put("executionCompleted", execution != null)
                            execution?.let { result ->
                                put("executionSuccess", result.success)
                                runCatching { DroidKitJson.json.parseToJsonElement(result.outputJson) }.getOrNull()?.let {
                                    put("execution", it)
                                }
                                result.error?.let { put("executionError", it) }
                            }
                        }
                    )
                }

                post("/kill") {
                    call.requireAuthContext()
                    val body = runCatching { call.receive<JsonObject>() }.getOrNull()
                    val reason = body?.string("reason") ?: "API kill switch activated"
                    val frozenSessions = trustEngine.activeSessions.value.filter {
                        it.status == SessionStatus.ACTIVE ||
                            it.status == SessionStatus.WAITING_APPROVAL ||
                            it.status == SessionStatus.PAUSED
                    }
                    trustEngine.triggerKillSwitch(reason)
                    auditScope.launch {
                        frozenSessions.forEach { session ->
                            runCatching {
                                auditRepository.append(
                                    AuditEntryModel(
                                        sessionId = session.sessionId,
                                        agentName = session.agentName,
                                        displayId = session.displayId,
                                        toolName = "__kill_switch",
                                        argsJson = "{}",
                                        policyDecision = PolicyDecision.HARD_DENY,
                                        policyReason = reason,
                                        riskCategory = RiskCategory.KILL_SWITCH_ACTIVE,
                                        resultSummary = "KILL_SWITCH_ACTIVE: $reason",
                                        success = false,
                                        durationMs = 0
                                    )
                                )
                            }
                        }
                    }
                    call.respondJson(
                        buildJsonObject {
                            put("killSwitchActive", true)
                            put("frozenSessions", frozenSessions.size)
                        }
                    )
                }

                post("/kill/reset") {
                    val authContext = call.requireAuthContext()
                    requireOwner(authContext)
                    trustEngine.resetKillSwitch()
                    call.respondJson(
                        buildJsonObject {
                            put("killSwitchActive", false)
                        }
                    )
                }

                get("/audit") {
                    val authContext = call.requireAuthContext()
                    val sessionId = call.request.queryParameters["sessionId"]
                    if (!sessionId.isNullOrBlank()) {
                        if (trustEngine.getSession(sessionId) == null) {
                            throw AuthorizationException(HttpStatusCode.Forbidden, "unknown sessionId")
                        }
                        if (!canAccessSession(authContext, sessionId)) {
                            throw AuthorizationException(HttpStatusCode.Forbidden, "sessionId belongs to a different credential")
                        }
                    }
                    val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 1_000) ?: 100
                    // Always the newest `limit` entries, returned oldest-first. recentEntries is newest-first
                    // (ORDER BY id DESC) while per-session entries are oldest-first, so normalise both.
                    val entries = if (sessionId.isNullOrBlank()) {
                        auditRepository.recentEntries.value
                            .filter { canAccessSession(authContext, it.sessionId) }
                            .take(limit)
                            .reversed()
                    } else {
                        auditRepository.getEntriesForSession(sessionId).takeLast(limit)
                    }
                    val includeOwnerEvidence = authContext.kind == CredentialKind.OWNER
                    val verification = auditRepository.verifyHashChain()
                    call.respondJson(
                        buildJsonObject {
                            put("entries", JsonArray(entries.map { auditJson(it, includeOwnerEvidence) }))
                            put("count", entries.size)
                            put("hashChainValid", verification.valid)
                            put("chainBroken", verification.chainBroken)
                            put("legacyEntries", verification.legacyEntries)
                            put("legacyCoverage", verification.legacyCoverage)
                        }
                    )
                }

                get("/skills") {
                    call.requireAuthContext()
                    call.respondJson(
                        buildJsonObject {
                            put("skills", DroidKitJson.json.encodeToJsonElement(skillEngine.skills.value))
                        }
                    )
                }

                post("/skills/import") {
                    requireOwner(call.requireAuthContext())
                    val rawBody = call.receiveText()
                    val json = runCatching {
                        val obj = DroidKitJson.json.parseToJsonElement(rawBody).jsonObject
                        obj["json"]?.jsonPrimitive?.contentOrNull ?: rawBody
                    }.getOrDefault(rawBody)
                    val skill = skillEngine.importSkillJson(json)
                    call.respondJson(
                        buildJsonObject {
                            put("skill", DroidKitJson.json.encodeToJsonElement(skill))
                        }
                    )
                }

                post("/skills/{id}/replay") {
                    val authContext = call.requireAuthContext()
                    val skillId = call.parameters["id"] ?: throw IllegalArgumentException("Missing skill id")
                    val body = call.receiveJsonObjectOrEmpty()
                    rejectClientSessionControls(body, authContext)
                    val plan = planSession(authContext, body.string("sessionId"))
                    val session = materializeSession(
                        plan = plan,
                        authContext = authContext,
                        agentName = body.string("agentName") ?: "skill-replay",
                        clientInfo = "skill-replay-api",
                        preferredDisplayId = body.int("displayId") ?: 0
                    )
                    val result = skillEngine.replaySkill(
                        skillId = skillId,
                        params = body.stringMap("params"),
                        sessionId = session.sessionId,
                        displayId = body.int("displayId") ?: session.displayId,
                        executor = toolExecutor
                    )
                    call.response.header(HEADER_SESSION_ID, session.sessionId)
                    call.respondJson(
                        buildJsonObject {
                            put("sessionId", session.sessionId)
                            put("result", DroidKitJson.json.encodeToJsonElement(result))
                        }
                    )
                }

                post("/skills/{id}/heal") {
                    requireOwner(call.requireAuthContext())
                    val skillId = call.parameters["id"] ?: throw IllegalArgumentException("Missing skill id")
                    val body = call.receiveJsonObjectOrEmpty()
                    val failedStepIndex = body.int("failedStepIndex")
                        ?: throw IllegalArgumentException("Missing required field: failedStepIndex")
                    val stepsElement = body["replacementSteps"]
                        ?: throw IllegalArgumentException("Missing required field: replacementSteps")
                    val replacementSteps = DroidKitJson.json.decodeFromJsonElement<List<SkillStep>>(stepsElement)
                    val skill = skillEngine.healSkill(skillId, failedStepIndex, replacementSteps)
                    call.respondJson(
                        buildJsonObject {
                            put("healed", skill != null)
                            if (skill != null) put("skill", DroidKitJson.json.encodeToJsonElement(skill))
                        }
                    )
                }

                post("/tools/{toolName}") {
                    val authContext = call.requireAuthContext()
                    val toolName = call.parameters["toolName"] ?: throw IllegalArgumentException("Missing tool name")
                    val body = call.receiveJsonObjectOrEmpty()
                    rejectClientSessionControls(body, authContext)
                    val requestedDisplayId = body.int("displayId")
                    val plan = planSession(authContext, body.string("sessionId"))
                    val session = materializeSession(
                        plan = plan,
                        authContext = authContext,
                        agentName = body.string("agentName") ?: "api-agent",
                        clientInfo = "direct-tool-api",
                        preferredDisplayId = requestedDisplayId ?: 0
                    )
                    val result = toolExecutor.executeTool(
                        ToolExecutionRequest(
                            sessionId = session.sessionId,
                            agentName = session.agentName,
                            displayId = requestedDisplayId ?: session.displayId,
                            toolName = toolName,
                            args = sanitizedToolArgs(body.stringMap("args"))
                        )
                    )
                    call.response.header(HEADER_SESSION_ID, session.sessionId)
                    call.respondJson(
                        buildJsonObject {
                            put("sessionId", session.sessionId)
                            put("success", result.success)
                            put("outputJson", result.outputJson)
                            runCatching { DroidKitJson.json.parseToJsonElement(result.outputJson) }.getOrNull()?.let {
                                put("output", it)
                            }
                            result.error?.let { put("error", it) }
                            result.policyEvaluation?.let { put("policyEvaluation", DroidKitJson.json.encodeToJsonElement(it)) }
                            result.injectionScan?.let { put("injectionScan", DroidKitJson.json.encodeToJsonElement(it)) }
                            put("durationMs", result.durationMs)
                        },
                        status = HttpStatusCode.OK
                    )
                }
            }
        }
    }

    private fun createMcpServerForCall(call: ApplicationCall) = run {
        val authContext = call.requireAuthContext()
        val requestedSessionId = call.request.header(HEADER_SESSION_ID)?.takeIf { it.isNotBlank() }
        val agentName = call.request.header(HEADER_AGENT_NAME)?.takeIf { it.isNotBlank() } ?: "mcp-agent"
        val hasClientControls = call.request.header(HEADER_APP_ALLOWLIST) != null ||
            call.request.header(HEADER_MAX_STEPS) != null
        if (authContext.kind != CredentialKind.OWNER && hasClientControls) {
            throw AuthorizationException(
                HttpStatusCode.Forbidden,
                "session allowlists and budgets require an owner-created session credential"
            )
        }
        val allowlist = if (authContext.kind == CredentialKind.OWNER) {
            call.request.header(HEADER_APP_ALLOWLIST)
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
        } else {
            null
        }
        val maxSteps = if (authContext.kind == CredentialKind.OWNER) {
            call.request.header(HEADER_MAX_STEPS)?.toIntOrNull()
        } else {
            null
        }
        val ghostMode = call.request.header(HEADER_GHOST_MODE)?.equals("true", ignoreCase = true) == true
        val plan = planSession(authContext, requestedSessionId)
        var displayId = 0
        if (ghostMode && plan.existing == null) {
            val display = ghostDisplays.createDisplayForSession(plan.sessionId)
            if (display.isFallbackMainDisplay) {
                ghostDisplays.destroyDisplayForSession(plan.sessionId)
                throw IllegalStateException("Ghost-only sessions cannot fall back to the physical display")
            }
            displayId = display.displayId
        }
        val session = materializeSession(
            plan = plan,
            authContext = authContext,
            agentName = agentName,
            clientInfo = call.request.header(HttpHeaders.UserAgent),
            preferredDisplayId = displayId,
            appAllowlist = allowlist,
            maxSteps = maxSteps,
            ghostOnly = ghostMode
        )
        call.response.header(HEADER_SESSION_ID, session.sessionId)
        mcpServerFactory.createServer(session).also { server ->
            server.onClose {
                trustEngine.closeSession(session.sessionId)
                if (ghostMode) ghostDisplays.destroyDisplayForSession(session.sessionId)
            }
        }
    }

    private fun allowedMcpHosts(): List<String> = buildList {
        add("localhost")
        add("127.0.0.1")
        add("[::1]")
        if (_bindHost.value.isNotBlank() && _bindHost.value !in this) add(_bindHost.value)
    }

    private suspend fun ApplicationCall.receiveJsonObjectOrEmpty(): JsonObject =
        runCatching { receive<JsonObject>() }.getOrElse { buildJsonObject {} }

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.int(key: String): Int? = this[key]?.jsonPrimitive?.intOrNull

    private fun JsonObject.long(key: String): Long? = this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()

    private fun JsonObject.boolean(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull

    private fun JsonObject.stringSet(key: String): Set<String> {
        val element = this[key] ?: return emptySet()
        return when (element) {
            is JsonArray -> element.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
            else -> element.jsonPrimitive.contentOrNull
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                .orEmpty()
        }
    }

    private fun JsonObject.stringMap(key: String): Map<String, String> {
        val obj = this[key] as? JsonObject ?: return emptyMap()
        return obj.entries.associate { (entryKey, value) ->
            entryKey to (runCatching { value.jsonPrimitive.contentOrNull }.getOrNull() ?: value.toString())
        }
    }

    private suspend fun ApplicationCall.respondJson(
        status: HttpStatusCode,
        element: JsonElement
    ) {
        respondText(element.toString(), ContentType.Application.Json, status)
    }

    private suspend fun ApplicationCall.respondJson(
        element: JsonElement,
        status: HttpStatusCode = HttpStatusCode.OK
    ) {
        respondJson(status, element)
    }

    private fun authenticate(authorization: String?): AuthContext? {
        if (trustEngine.validateOwnerToken(authorization)) {
            return AuthContext(CredentialKind.OWNER)
        }
        trustEngine.validateSessionToken(authorization)?.let { sessionId ->
            return AuthContext(CredentialKind.SESSION, sessionId)
        }
        if (trustEngine.validateBearerToken(authorization)) {
            return AuthContext(CredentialKind.PAIRING)
        }
        return null
    }

    private fun ApplicationCall.authContextOrNull(): AuthContext? =
        if (attributes.contains(AUTH_CONTEXT_ATTRIBUTE)) attributes[AUTH_CONTEXT_ATTRIBUTE] else null

    private fun ApplicationCall.requireAuthContext(): AuthContext =
        authContextOrNull() ?: throw AuthorizationException(HttpStatusCode.Unauthorized, "unauthorized")

    private fun requireOwner(authContext: AuthContext) {
        if (authContext.kind != CredentialKind.OWNER) {
            throw AuthorizationException(HttpStatusCode.Forbidden, "owner credential required")
        }
    }

    private fun rejectClientSessionControls(body: JsonObject, authContext: AuthContext) {
        if (authContext.kind == CredentialKind.OWNER) return
        val controlled = listOf("appAllowlist", "maxSteps", "maxDurationMs").firstOrNull(body::containsKey)
        if (controlled != null) {
            throw AuthorizationException(
                HttpStatusCode.Forbidden,
                "session allowlists and budgets require an owner-created session credential"
            )
        }
    }

    private fun planSession(authContext: AuthContext, requestedSessionId: String?): SessionPlan {
        val requestedId = requestedSessionId?.trim()?.takeIf { it.isNotEmpty() }
        if (authContext.kind == CredentialKind.SESSION) {
            val boundSessionId = authContext.sessionId
                ?: throw AuthorizationException(HttpStatusCode.Unauthorized, "invalid session credential")
            if (requestedId != null && requestedId != boundSessionId) {
                throw AuthorizationException(HttpStatusCode.Forbidden, "session credential is pinned to a different session")
            }
            val existing = trustEngine.getSession(boundSessionId)
                ?: throw AuthorizationException(HttpStatusCode.Forbidden, "unknown sessionId")
            return SessionPlan(boundSessionId, existing)
        }

        if (requestedId != null) {
            val existing = trustEngine.getSession(requestedId)
                ?: throw AuthorizationException(HttpStatusCode.Forbidden, "unknown sessionId")
            if (!canAccessSession(authContext, requestedId)) {
                throw AuthorizationException(HttpStatusCode.Forbidden, "sessionId belongs to a different credential")
            }
            return SessionPlan(requestedId, existing)
        }
        return SessionPlan(UUID.randomUUID().toString(), existing = null)
    }

    private fun materializeSession(
        plan: SessionPlan,
        authContext: AuthContext,
        agentName: String,
        clientInfo: String?,
        preferredDisplayId: Int?,
        appAllowlist: Set<String>? = null,
        maxSteps: Int? = null,
        ghostOnly: Boolean = false
    ): AgentSession {
        plan.existing?.let { return it }
        val defaults = trustEngine.getDefaultSessionBudget()
        return trustEngine.createOrGetSession(
            sessionId = plan.sessionId,
            agentName = agentName,
            clientInfo = clientInfo,
            appAllowlist = appAllowlist ?: emptySet(),
            maxSteps = maxSteps ?: defaults.maxSteps,
            maxDurationMs = defaults.maxDurationMs,
            preferredDisplayId = preferredDisplayId,
            credentialKey = authContext.credentialKey,
            ghostOnly = ghostOnly
        )
    }

    private fun canAccessSession(authContext: AuthContext, sessionId: String): Boolean = when {
        authContext.kind == CredentialKind.OWNER -> true
        authContext.kind == CredentialKind.SESSION -> authContext.sessionId == sessionId
        else -> trustEngine.getSessionCredentialKey(sessionId) == authContext.credentialKey
    }

    private fun visibleSessions(authContext: AuthContext): List<AgentSession> =
        trustEngine.activeSessions.value.filter { canAccessSession(authContext, it.sessionId) }

    private fun approvalJson(approval: ApprovalRequest, includeOwnerEvidence: Boolean): JsonElement {
        if (includeOwnerEvidence) return DroidKitJson.json.encodeToJsonElement(approval)
        return buildJsonObject {
            put("id", approval.id)
            put("sessionId", approval.sessionId)
            put("agentName", approval.agentName)
            put("toolName", approval.toolName)
            put("riskCategory", approval.riskCategory.name)
            put("summary", approval.summary)
            put("createdAtMs", approval.createdAtMs)
            put("status", approval.status.name)
        }
    }

    private fun auditJson(entry: AuditEntryModel, includeOwnerEvidence: Boolean): JsonElement {
        val encoded = DroidKitJson.json.encodeToJsonElement(entry).jsonObject
        if (includeOwnerEvidence) return encoded
        return JsonObject(
            encoded.filterKeys { key ->
                key != "beforeScreenshotPath" && key != "afterScreenshotPath"
            }
        )
    }

    private fun sanitizedToolArgs(args: Map<String, String>): Map<String, String> =
        args.filterKeys { key ->
            val normalized = key.replace("_", "").lowercase()
            normalized != "activepackage" && normalized != "targetnode"
        }

    private fun validateBindHostStrictly(host: String) {
        require(host.isNotBlank()) { "Bind host must not be blank" }
        val normalized = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        require(normalized != "0.0.0.0" && normalized != "::" && normalized != "*") {
            "Refusing to bind MCP server to a wildcard address: $host"
        }
    }

    companion object {
        const val DEFAULT_BIND_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 8765
        const val HEADER_SESSION_ID = "X-DroidKit-Session-Id"
        private const val OWNER_CREDENTIAL_KEY = "owner"
        private const val PAIRING_CREDENTIAL_KEY = "pairing"
        private val AUTH_CONTEXT_ATTRIBUTE = AttributeKey<AuthContext>("DroidKitAuthContext")
        const val HEADER_AGENT_NAME = "X-DroidKit-Agent-Name"
        const val HEADER_APP_ALLOWLIST = "X-DroidKit-App-Allowlist"
        const val HEADER_MAX_STEPS = "X-DroidKit-Max-Steps"
        const val HEADER_GHOST_MODE = "X-DroidKit-Ghost-Mode"
        private const val APPROVAL_RESOLUTION_WAIT_MS = 10_000L

        private fun sessionCredentialKey(sessionId: String): String = "session:$sessionId"

        private fun detectTailscaleAddress(): String? = NetworkBindGuard.findTailscaleIp()
    }
}

object DroidKitToolNames {
    val ALL = listOf(
        "read_screen",
        "screen_diff",
        "screenshot",
        "tap",
        "long_press",
        "swipe",
        "type_text",
        "press_key",
        "open_app",
        "list_apps",
        "get_setting",
        "set_setting",
        "create_alarm",
        "wait_for",
        "read_notifications",
        "act_on_notification",
        "list_ghost_displays",
        "create_ghost_display",
        "destroy_ghost_display",
        "list_displays",
        "create_display",
        "destroy_display",
        "list_skills",
        "replay_skill",
        "start_recording_skill",
        "finish_recording_skill",
        "session_info",
        "await_approval",
        "send_sms"
    )
}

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
import dev.droidkit.pocketharness.core.InjectionScanResult
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.ServerControl
import dev.droidkit.pocketharness.core.SessionBudgetDefaults
import dev.droidkit.pocketharness.core.SessionStatus
import dev.droidkit.pocketharness.core.SkillEngine
import dev.droidkit.pocketharness.core.skillMetadataJson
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
import java.util.concurrent.ConcurrentHashMap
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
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

    private data class TransportBinding(
        val credentialKey: String,
        val sessionId: String
    )

    private val transportBindings = ConcurrentHashMap<String, TransportBinding>()
    private val transportIdsByBindingToken = ConcurrentHashMap<String, String>()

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
        val verified = startVerifiedRuntime(_bindHost.value)
        serverRuntime = verified.runtime
        if (verified.effectiveHost != _bindHost.value) {
            _bindHost.value = verified.effectiveHost
            _tailscaleEnabled.value = false
        }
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
            val effectiveHost = reverifyNonLoopbackOwnership(host)
            _tailscaleEnabled.value = enabled && effectiveHost == host && !isLoopbackHost(effectiveHost)
            _bindHost.value = effectiveHost
            return@runCatching effectiveHost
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
            val verified = startVerifiedRuntime(host)
            serverRuntime = verified.runtime
            _bindHost.value = verified.effectiveHost
            _tailscaleEnabled.value = enabled && verified.effectiveHost == host
            _isRunning.value = true
            return@runCatching verified.effectiveHost
        } catch (failure: Throwable) {
            runCatching {
                val rollback = startVerifiedRuntime(previousHost)
                serverRuntime = rollback.runtime
                _bindHost.value = rollback.effectiveHost
                _tailscaleEnabled.value = !isLoopbackHost(rollback.effectiveHost)
                _isRunning.value = true
            }.onFailure { rollbackFailure -> failure.addSuppressed(rollbackFailure) }
            throw failure
        }
    }

    private data class VerifiedRuntime(val runtime: ServerRuntime, val effectiveHost: String)

    private fun isLoopbackHost(host: String): Boolean =
        normalizedBindHost(host) == "127.0.0.1" || normalizedBindHost(host) == "::1" || normalizedBindHost(host) == "localhost"

    private fun reverifyNonLoopbackOwnership(host: String): String {
        if (isLoopbackHost(host)) return host
        val ownership = tailscaleOwnershipVerifier()
        return if (ownership.verified) {
            host
        } else {
            DEFAULT_BIND_HOST
        }
    }

    private fun startVerifiedRuntime(host: String): VerifiedRuntime {
        validateBindHostStrictly(host)
        val effectiveHost = reverifyNonLoopbackOwnership(host)
        validateBindHostStrictly(effectiveHost)
        trustEngine.validateBindHost(effectiveHost)
        val runtime = serverRuntimeFactory(effectiveHost, _port.value) { configureApplication() }
        runtime.start()
        try {
            verifyConnectorBindings(runtime.connectorBindings, effectiveHost, _port.value)
        } catch (failure: Throwable) {
            runCatching { runtime.stop() }
            throw failure
        }
        return VerifiedRuntime(runtime, effectiveHost)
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

        // Transport-ID binding enforcement lives in a route-scoped plugin on the resolved
        // /mcp route rather than a raw path string comparison: Ktor routing decodes and
        // normalizes path segments, so variants like /mcp/, /%6Dcp, or //mcp resolve to the
        // same route and must not bypass the credential binding check. The plugin fires for
        // every HTTP method routed to /mcp. Requests carrying an mcp-session-id must present
        // one with a live binding owned by the caller's credential; only an initialize POST
        // without a session id may create a new binding (recorded in onCallRespond).
        val transportBindingGuard = createRouteScopedPlugin("DroidKitMcpTransportBindingGuard") {
            onCall { call ->
                val authContext = call.authContextOrNull() ?: return@onCall
                val transportId = call.request.header(MCP_SESSION_ID_HEADER)
                if (transportId.isNullOrBlank()) return@onCall
                val binding = transportBindings[transportId]
                    ?: throw AuthorizationException(HttpStatusCode.NotFound, "unknown MCP transport session")
                if (binding.credentialKey != authContext.credentialKey) {
                    throw AuthorizationException(
                        HttpStatusCode.Forbidden,
                        "MCP transport is bound to a different credential"
                    )
                }
            }
            onCallRespond { call ->
                if (call.request.header(MCP_SESSION_ID_HEADER) == null) {
                    val transportId = call.response.headers[MCP_SESSION_ID_HEADER]
                    val sessionId = call.response.headers[HEADER_SESSION_ID]
                    val authContext = call.authContextOrNull()
                    val bindingToken = if (call.attributes.contains(TRANSPORT_BINDING_TOKEN_ATTRIBUTE)) {
                        call.attributes[TRANSPORT_BINDING_TOKEN_ATTRIBUTE]
                    } else {
                        null
                    }
                    if (!transportId.isNullOrBlank() && !sessionId.isNullOrBlank() && authContext != null && bindingToken != null) {
                        transportBindings[transportId] = TransportBinding(authContext.credentialKey, sessionId)
                        transportIdsByBindingToken[bindingToken] = transportId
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
                install(transportBindingGuard)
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
                    val body = call.receiveStrictJsonObject()
                    val current = trustEngine.getDefaultSessionBudget()
                    val defaults = SessionBudgetDefaults(
                        maxSteps = body.strictInt("maxSteps") ?: current.maxSteps,
                        maxDurationMs = body.strictLong("maxDurationMs") ?: current.maxDurationMs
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
                    val body = call.receiveStrictJsonObject()
                    rejectUnknownFields(body, SESSION_CREATE_FIELDS)
                    validateSessionCreateFieldTypes(body)
                    val sessionId = body.strictString("sessionId") ?: UUID.randomUUID().toString()
                    if (trustEngine.getSession(sessionId) != null || sessionId in auditRepository.getAllSessionIds()) {
                        throw AuthorizationException(HttpStatusCode.Conflict, "sessionId already exists")
                    }
                    val ghostMode = body.strictBoolean("ghostMode") ?: body.strictBoolean("ghostDisplay") ?: false
                    var displayId = body.strictInt("displayId") ?: 0
                    var displayCreated = false
                    if (ghostMode) {
                        val displayResult = runCatching {
                            ghostDisplays.createDisplayForSession(
                                sessionId = sessionId,
                                width = body.strictInt("width") ?: 1080,
                                height = body.strictInt("height") ?: 2400,
                                dpi = body.strictInt("dpi") ?: 420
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
                        agentName = body.strictString("agentName") ?: "api-agent",
                        clientInfo = body.strictString("clientInfo"),
                        appAllowlist = body.strictStringSet("appAllowlist"),
                        maxSteps = body.strictInt("maxSteps") ?: defaults.maxSteps,
                        maxDurationMs = body.strictLong("maxDurationMs") ?: defaults.maxDurationMs,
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
                    val body = call.receiveStrictJsonObject()
                    if (body.containsKey("status")) body.strictString("status")
                    val approved = when {
                        body.containsKey("approved") -> body.strictBoolean("approved")!!
                        body.containsKey("status") -> when (body.strictString("status")?.uppercase()) {
                            "APPROVED" -> true
                            "DENIED" -> false
                            else -> throw IllegalArgumentException("Field 'status' must be APPROVED or DENIED")
                        }
                        else -> throw IllegalArgumentException("Missing required boolean field: approved")
                    }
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

                    val approvalSessionId = trustEngine.getApproval(approvalId)?.sessionId
                    val execution = approvalSessionId?.let { sessionId ->
                        (toolExecutor as? ApprovalExecutionTracker)
                            ?.awaitApprovalExecution(sessionId, approvalId, APPROVAL_RESOLUTION_WAIT_MS)
                    }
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
                    val body = call.receiveOptionalStrictJsonObject()
                    val reason = body.strictString("reason") ?: "API kill switch activated"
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
                    if (!sessionId.isNullOrBlank() && authContext.kind != CredentialKind.OWNER) {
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
                    val authContext = call.requireAuthContext()
                    val skills = skillEngine.skills.value
                    call.respondJson(
                        buildJsonObject {
                            if (authContext.kind == CredentialKind.OWNER) {
                                put("skills", DroidKitJson.json.encodeToJsonElement(skills))
                            } else {
                                put("skills", JsonArray(skills.map { skillMetadataJson(it) }))
                            }
                        }
                    )
                }

                post("/skills/import") {
                    requireOwner(call.requireAuthContext())
                    val rawBody = call.receiveText()
                    val obj = parseStrictJsonObject(rawBody)
                    val json = if (obj.containsKey("json")) {
                        obj.strictString("json")
                            ?: throw IllegalArgumentException("Missing required string field: json")
                    } else {
                        rawBody
                    }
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
                    val body = call.receiveOptionalStrictJsonObject()
                    rejectClientSessionControls(body, authContext)
                    val requestedDisplayId = body.strictInt("displayId")
                    val replayParams = body.strictStringMap("params")
                    val plan = planSession(authContext, body.strictString("sessionId"))
                    val session = materializeSession(
                        plan = plan,
                        authContext = authContext,
                        agentName = body.strictString("agentName") ?: "skill-replay",
                        clientInfo = "skill-replay-api",
                        preferredDisplayId = requestedDisplayId ?: 0
                    )
                    val result = toolExecutor.executeTool(
                        ToolExecutionRequest(
                            sessionId = session.sessionId,
                            agentName = session.agentName,
                            displayId = requestedDisplayId ?: session.displayId,
                            toolName = "replay_skill",
                            args = mapOf(
                                "skillId" to skillId,
                                "params" to DroidKitJson.json.encodeToString(replayParams)
                            )
                        )
                    )
                    val replayOutput = parsePossiblyEnvelopedJsonObject(result.outputJson)
                    call.response.header(HEADER_SESSION_ID, session.sessionId)
                    call.respondJson(
                        buildJsonObject {
                            put("sessionId", session.sessionId)
                            put("success", result.success)
                            replayOutput?.let { output ->
                                SAFE_REPLAY_METADATA_FIELDS.forEach { key ->
                                    output[key]?.let { value -> put(key, value) }
                                }
                                put("durationMs", output["durationMs"] ?: JsonPrimitive(result.durationMs))
                            } ?: put("durationMs", result.durationMs)
                            put("outputJson", result.outputJson)
                            result.error?.let { error ->
                                put("error", if (result.outputJson.startsWith("<<<UNTRUSTED_DATA")) "replay_skill failed" else error)
                            }
                            result.injectionScan?.let { put("injectionScan", agentVisibleInjectionScanJson(it)) }
                        }
                    )
                }

                post("/skills/{id}/heal") {
                    requireOwner(call.requireAuthContext())
                    val skillId = call.parameters["id"] ?: throw IllegalArgumentException("Missing skill id")
                    val body = call.receiveStrictJsonObject()
                    val failedStepIndex = body.strictInt("failedStepIndex")
                        ?: throw IllegalArgumentException("Missing required field: failedStepIndex")
                    val stepsElement = body["replacementSteps"]
                        ?: throw IllegalArgumentException("Missing required field: replacementSteps")
                    if (stepsElement !is JsonArray) {
                        throw IllegalArgumentException("Field 'replacementSteps' must be an array")
                    }
                    val replacementSteps = runCatching {
                        DroidKitJson.json.decodeFromJsonElement<List<SkillStep>>(stepsElement)
                    }.getOrElse {
                        throw IllegalArgumentException("Field 'replacementSteps' must contain valid skill steps")
                    }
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
                    val body = call.receiveOptionalStrictJsonObject()
                    rejectClientSessionControls(body, authContext)
                    val requestedDisplayId = body.strictInt("displayId")
                    val toolArgs = sanitizedToolArgs(body.strictStringMap("args"))
                    if (toolName == "await_approval") {
                        val approvalId = toolArgs["approvalId"]
                        if (approvalId != null && !canAccessApproval(authContext, approvalId)) {
                            throw AuthorizationException(HttpStatusCode.NotFound, "unknown approvalId")
                        }
                    }
                    val plan = planSession(authContext, body.strictString("sessionId"))
                    val session = materializeSession(
                        plan = plan,
                        authContext = authContext,
                        agentName = body.strictString("agentName") ?: "api-agent",
                        clientInfo = "direct-tool-api",
                        preferredDisplayId = requestedDisplayId ?: 0
                    )
                    val result = toolExecutor.executeTool(
                        ToolExecutionRequest(
                            sessionId = session.sessionId,
                            agentName = session.agentName,
                            displayId = requestedDisplayId ?: session.displayId,
                            toolName = toolName,
                            args = toolArgs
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
                            result.injectionScan?.let { put("injectionScan", agentVisibleInjectionScanJson(it)) }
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
        val transportBindingToken = UUID.randomUUID().toString()
        call.attributes.put(TRANSPORT_BINDING_TOKEN_ATTRIBUTE, transportBindingToken)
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
        if (ghostMode && plan.existing?.ghostOnly == false) {
            throw AuthorizationException(
                HttpStatusCode.Conflict,
                "ghost mode cannot be applied to an existing non-ghost session"
            )
        }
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
        mcpServerFactory.createServer(session) { approvalId ->
            canAccessApproval(authContext, approvalId)
        }.also { server ->
            server.onClose {
                transportIdsByBindingToken.remove(transportBindingToken)?.let { transportId ->
                    transportBindings.remove(transportId)
                }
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

    private suspend fun ApplicationCall.receiveStrictJsonObject(): JsonObject =
        parseStrictJsonObject(receiveText())

    private suspend fun ApplicationCall.receiveOptionalStrictJsonObject(): JsonObject {
        val rawBody = receiveText()
        if (rawBody.isBlank()) return buildJsonObject {}
        return parseStrictJsonObject(rawBody)
    }

    private fun parseStrictJsonObject(rawBody: String): JsonObject {
        if (rawBody.isBlank()) throw IllegalArgumentException("Malformed JSON body")
        val element = runCatching { DroidKitJson.json.parseToJsonElement(rawBody) }.getOrElse {
            throw IllegalArgumentException("Malformed JSON body")
        }
        return element as? JsonObject
            ?: throw IllegalArgumentException("JSON body must be an object")
    }

    private fun rejectUnknownFields(body: JsonObject, allowedFields: Set<String>) {
        val unknown = body.keys - allowedFields
        if (unknown.isNotEmpty()) {
            throw IllegalArgumentException("Unknown field(s): ${unknown.sorted().joinToString(",")}")
        }
    }

    private fun validateSessionCreateFieldTypes(body: JsonObject) {
        listOf("sessionId", "agentName", "clientInfo").forEach { key ->
            if (body.containsKey(key)) body.strictString(key)
        }
        listOf("displayId", "width", "height", "dpi", "maxSteps").forEach { key ->
            if (body.containsKey(key)) body.strictInt(key)
        }
        if (body.containsKey("maxDurationMs")) body.strictLong("maxDurationMs")
        listOf("ghostMode", "ghostDisplay").forEach { key ->
            if (body.containsKey(key)) body.strictBoolean(key)
        }
        if (body.containsKey("appAllowlist")) body.strictStringSet("appAllowlist")
    }

    private fun JsonObject.strictPrimitive(key: String): JsonPrimitive? {
        val element = this[key] ?: return null
        return element as? JsonPrimitive
            ?: throw IllegalArgumentException("Field '$key' must be a JSON scalar")
    }

    private fun JsonObject.strictString(key: String): String? {
        val primitive = strictPrimitive(key) ?: return null
        if (!primitive.isString) throw IllegalArgumentException("Field '$key' must be a string")
        return primitive.content
    }

    private fun JsonObject.strictInt(key: String): Int? {
        val primitive = strictPrimitive(key) ?: return null
        if (primitive.isString) throw IllegalArgumentException("Field '$key' must be a number")
        return primitive.intOrNull ?: throw IllegalArgumentException("Field '$key' must be an integer")
    }

    private fun JsonObject.strictLong(key: String): Long? {
        val primitive = strictPrimitive(key) ?: return null
        if (primitive.isString) throw IllegalArgumentException("Field '$key' must be a number")
        return primitive.content.toLongOrNull()
            ?: throw IllegalArgumentException("Field '$key' must be an integer")
    }

    private fun JsonObject.strictBoolean(key: String): Boolean? {
        val primitive = strictPrimitive(key) ?: return null
        if (primitive.isString) throw IllegalArgumentException("Field '$key' must be a boolean")
        return when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("Field '$key' must be a boolean")
        }
    }

    private fun JsonObject.strictStringSet(key: String): Set<String> {
        val element = this[key] ?: return emptySet()
        if (element !is JsonArray) throw IllegalArgumentException("Field '$key' must be an array of strings")
        return element.map { item ->
            val primitive = item as? JsonPrimitive
            if (primitive?.isString != true) {
                throw IllegalArgumentException("Field '$key' must be an array of strings")
            }
            primitive.content
        }.toSet()
    }

    private fun JsonObject.strictStringMap(key: String): Map<String, String> {
        val element = this[key] ?: return emptyMap()
        if (element !is JsonObject) throw IllegalArgumentException("Field '$key' must be an object")
        return element.entries.associate { (entryKey, value) ->
            val primitive = value as? JsonPrimitive
            if (primitive == null || value == JsonNull) {
                throw IllegalArgumentException("Field '$key.$entryKey' must be a JSON scalar")
            }
            entryKey to primitive.content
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

    private fun canAccessApproval(authContext: AuthContext, approvalId: String): Boolean {
        val approval = trustEngine.getApproval(approvalId) ?: return false
        return canAccessSession(authContext, approval.sessionId)
    }

    private fun visibleSessions(authContext: AuthContext): List<AgentSession> =
        trustEngine.activeSessions.value
            .mapNotNull { trustEngine.getSession(it.sessionId) }
            .filter { canAccessSession(authContext, it.sessionId) }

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

    private fun agentVisibleInjectionScanJson(scan: InjectionScanResult): JsonElement = buildJsonObject {
        put("flagged", scan.flagged)
        put("severity", scan.severity)
        put("matchedPatterns", JsonArray(scan.matchedPatterns.map { JsonPrimitive(it) }))
        put("source", scan.source)
    }

    private fun parsePossiblyEnvelopedJsonObject(outputJson: String): JsonObject? {
        runCatching { DroidKitJson.json.parseToJsonElement(outputJson).jsonObject }.getOrNull()?.let { return it }
        val opening = ENVELOPE_OPENING_REGEX.find(outputJson) ?: return null
        val attributes = ENVELOPE_ATTRIBUTE_REGEX.findAll(opening.groupValues[1])
            .associate { match -> match.groupValues[1] to match.groupValues[2] }
        if (attributes["source"] != "replay_skill") return null
        val nonce = attributes["nonce"]?.takeIf { it.isNotBlank() } ?: return null
        val closing = "\n<<<END_UNTRUSTED_DATA nonce=\"$nonce\">>>"
        if (!outputJson.endsWith(closing)) return null
        val body = outputJson.substring(opening.value.length, outputJson.length - closing.length)
        return runCatching { DroidKitJson.json.parseToJsonElement(body).jsonObject }.getOrNull()
    }

    private fun auditJson(entry: AuditEntryModel, includeOwnerEvidence: Boolean): JsonElement {
        val encoded = DroidKitJson.json.encodeToJsonElement(entry).jsonObject
        if (includeOwnerEvidence) return encoded
        return JsonObject(encoded.filterKeys { key -> key in AGENT_AUDIT_FIELDS })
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
        private val TRANSPORT_BINDING_TOKEN_ATTRIBUTE = AttributeKey<String>("DroidKitTransportBindingToken")
        const val HEADER_AGENT_NAME = "X-DroidKit-Agent-Name"
        const val HEADER_APP_ALLOWLIST = "X-DroidKit-App-Allowlist"
        const val HEADER_MAX_STEPS = "X-DroidKit-Max-Steps"
        const val HEADER_GHOST_MODE = "X-DroidKit-Ghost-Mode"
        private const val MCP_SESSION_ID_HEADER = "Mcp-Session-Id"
        private const val APPROVAL_RESOLUTION_WAIT_MS = 10_000L
        private val ENVELOPE_OPENING_REGEX = Regex("\\A<<<UNTRUSTED_DATA\\s+([^>\\n]*)>>>\\n")
        private val ENVELOPE_ATTRIBUTE_REGEX = Regex("\\b(source|nonce)=\"([^\"]*)\"")
        private val SAFE_REPLAY_METADATA_FIELDS = setOf(
            "stepsExecuted",
            "totalSteps",
            "speedupFactor",
            "fallbackRequired",
            "failedStepIndex"
        )
        private val AGENT_AUDIT_FIELDS = setOf(
            "id",
            "timestampMs",
            "sessionId",
            "displayId",
            "toolName",
            "policyDecision",
            "success",
            "riskCategory",
            "prevHash",
            "entryHash",
            "hashVersion"
        )
        private val SESSION_CREATE_FIELDS = setOf(
            "sessionId",
            "agentName",
            "clientInfo",
            "appAllowlist",
            "maxSteps",
            "maxDurationMs",
            "ghostMode",
            "ghostDisplay",
            "displayId",
            "width",
            "height",
            "dpi"
        )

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

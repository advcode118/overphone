package dev.droidkit.pocketharness.mcp

import dev.droidkit.pocketharness.BuildConfig
import dev.droidkit.pocketharness.core.AgentSession
import dev.droidkit.pocketharness.core.ApprovalExecutionTracker
import dev.droidkit.pocketharness.core.ApprovalStatus
import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.AuditRepository
import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.GhostDisplayController
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.ServerControl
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
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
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
    private val auditScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val serverRuntimeFactory: ServerRuntimeFactory = { host, port, module ->
        KtorServerRuntime(host, port, module)
    }
) : ServerControl {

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
            tailscaleHostProvider()
                ?: throw IllegalStateException("No Tailscale IPv4 address detected on a Tailscale interface")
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

        intercept(ApplicationCallPipeline.Plugins) {
            val path = call.request.path()
            val authorization = call.request.header(HttpHeaders.Authorization)
            val agentAuthenticated = trustEngine.validateBearerToken(authorization)
            val ownerAuthenticated = trustEngine.validateOwnerToken(authorization)
            if (requiresAuthentication(path) && !agentAuthenticated && !ownerAuthenticated) {
                call.respondJson(
                    HttpStatusCode.Unauthorized,
                    buildJsonObject { put("error", "unauthorized") }
                )
                finish()
                return@intercept
            }
            if (path.endsWith("/resolve") && path.startsWith("/api/approvals/") && !ownerAuthenticated) {
                call.respondJson(
                    HttpStatusCode.Forbidden,
                    buildJsonObject { put("error", "owner credential required") }
                )
                finish()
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

            get("/api/status") {
                val activeSessionCount = trustEngine.activeSessions.value.count { session ->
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
                        put("ghostDisplayCount", ghostDisplays.displays.value.count { it.isVirtual })
                    }
                )
            }

            post("/api/pair/verify") {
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

            post("/api/token/rotate") {
                call.respondJson(
                    buildJsonObject {
                        put("token", trustEngine.rotatePairingToken())
                    }
                )
            }

            get("/api/sessions") {
                call.respondJson(
                    buildJsonObject {
                        put("sessions", DroidKitJson.json.encodeToJsonElement(trustEngine.activeSessions.value))
                    }
                )
            }

            post("/api/sessions") {
                val body = call.receiveJsonObjectOrEmpty()
                val requestedSessionId = body.string("sessionId")
                val sessionId = requestedSessionId ?: UUID.randomUUID().toString()
                val ghostMode = body.boolean("ghostMode") ?: body.boolean("ghostDisplay") ?: false
                var displayId = body.int("displayId") ?: 0
                var displayCreated = false
                if (ghostMode) {
                    val display = runCatching {
                        ghostDisplays.createDisplayForSession(
                            sessionId = sessionId,
                            width = body.int("width") ?: 1080,
                            height = body.int("height") ?: 2400,
                            dpi = body.int("dpi") ?: 420
                        )
                    }.getOrNull()
                    if (display != null) {
                        displayId = display.displayId
                        displayCreated = true
                    }
                }
                val session = trustEngine.createOrGetSession(
                    sessionId = sessionId,
                    agentName = body.string("agentName") ?: "api-agent",
                    clientInfo = body.string("clientInfo"),
                    appAllowlist = body.stringSet("appAllowlist"),
                    maxSteps = body.int("maxSteps") ?: 200,
                    maxDurationMs = body.long("maxDurationMs") ?: 1_800_000L,
                    preferredDisplayId = displayId
                )
                call.respondJson(
                    buildJsonObject {
                        put("session", DroidKitJson.json.encodeToJsonElement(session))
                        put("ghostDisplayCreated", displayCreated)
                        put("displayId", displayId)
                    }
                )
            }

            delete("/api/sessions/{id}") {
                val sessionId = call.parameters["id"] ?: throw IllegalArgumentException("Missing session id")
                trustEngine.closeSession(sessionId)
                ghostDisplays.destroyDisplayForSession(sessionId)
                call.respondJson(buildJsonObject { put("closed", true) })
            }

            get("/api/approvals") {
                call.respondJson(
                    buildJsonObject {
                        put("pending", DroidKitJson.json.encodeToJsonElement(trustEngine.pendingApprovals.value))
                        put("history", DroidKitJson.json.encodeToJsonElement(trustEngine.approvalHistory.value))
                    }
                )
            }

            post("/api/approvals/{id}/resolve") {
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

            post("/api/kill") {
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

            post("/api/kill/reset") {
                trustEngine.resetKillSwitch()
                call.respondJson(
                    buildJsonObject {
                        put("killSwitchActive", false)
                    }
                )
            }

            get("/api/audit") {
                val sessionId = call.request.queryParameters["sessionId"]
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 1_000) ?: 100
                // Always the newest `limit` entries, returned oldest-first. recentEntries is newest-first
                // (ORDER BY id DESC) while per-session entries are oldest-first, so normalise both.
                val entries = if (sessionId.isNullOrBlank()) {
                    auditRepository.recentEntries.value.take(limit).reversed()
                } else {
                    auditRepository.getEntriesForSession(sessionId).takeLast(limit)
                }
                call.respondJson(
                    buildJsonObject {
                        put("entries", DroidKitJson.json.encodeToJsonElement(entries))
                        put("count", entries.size)
                        put("hashChainValid", auditRepository.verifyHashChain())
                    }
                )
            }

            get("/api/skills") {
                call.respondJson(
                    buildJsonObject {
                        put("skills", DroidKitJson.json.encodeToJsonElement(skillEngine.skills.value))
                    }
                )
            }

            post("/api/skills/import") {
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

            post("/api/skills/{id}/replay") {
                val skillId = call.parameters["id"] ?: throw IllegalArgumentException("Missing skill id")
                val body = call.receiveJsonObjectOrEmpty()
                val sessionId = body.string("sessionId") ?: UUID.randomUUID().toString()
                val session = trustEngine.createOrGetSession(
                    sessionId = sessionId,
                    agentName = body.string("agentName") ?: "skill-replay",
                    preferredDisplayId = body.int("displayId") ?: 0
                )
                val result = skillEngine.replaySkill(
                    skillId = skillId,
                    params = body.stringMap("params"),
                    sessionId = session.sessionId,
                    displayId = body.int("displayId") ?: session.displayId,
                    executor = toolExecutor
                )
                call.respondJson(
                    buildJsonObject {
                        put("result", DroidKitJson.json.encodeToJsonElement(result))
                    }
                )
            }

            post("/api/skills/{id}/heal") {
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

            post("/api/tools/{toolName}") {
                val toolName = call.parameters["toolName"] ?: throw IllegalArgumentException("Missing tool name")
                val body = call.receiveJsonObjectOrEmpty()
                val sessionId = body.string("sessionId") ?: UUID.randomUUID().toString()
                val requestedDisplayId = body.int("displayId")
                val session = trustEngine.createOrGetSession(
                    sessionId = sessionId,
                    agentName = body.string("agentName") ?: "api-agent",
                    clientInfo = "direct-tool-api",
                    appAllowlist = body.stringSet("appAllowlist"),
                    maxSteps = body.int("maxSteps") ?: 200,
                    preferredDisplayId = requestedDisplayId ?: 0
                )
                val result = toolExecutor.executeTool(
                    ToolExecutionRequest(
                        sessionId = session.sessionId,
                        agentName = session.agentName,
                        displayId = requestedDisplayId ?: session.displayId,
                        toolName = toolName,
                        args = body.stringMap("args"),
                        activePackage = body.string("activePackage")
                    )
                )
                call.respondJson(
                    buildJsonObject {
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

    private fun createMcpServerForCall(call: ApplicationCall) = run {
        val requestedSessionId = call.request.header(HEADER_SESSION_ID)?.takeIf { it.isNotBlank() }
        val agentName = call.request.header(HEADER_AGENT_NAME)?.takeIf { it.isNotBlank() } ?: "mcp-agent"
        val allowlist = call.request.header(HEADER_APP_ALLOWLIST)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val maxSteps = call.request.header(HEADER_MAX_STEPS)?.toIntOrNull() ?: 200
        val ghostMode = call.request.header(HEADER_GHOST_MODE)?.equals("true", ignoreCase = true) == true
        val sessionId = requestedSessionId ?: UUID.randomUUID().toString()
        var displayId = 0
        if (ghostMode) {
            displayId = runCatching { ghostDisplays.createDisplayForSession(sessionId).displayId }.getOrDefault(0)
        }
        val session = trustEngine.createOrGetSession(
            sessionId = sessionId,
            agentName = agentName,
            clientInfo = call.request.header(HttpHeaders.UserAgent),
            appAllowlist = allowlist,
            maxSteps = maxSteps,
            preferredDisplayId = displayId
        )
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

    private fun requiresAuthentication(path: String): Boolean =
        path == "/mcp" || path.startsWith("/mcp/") || path == "/api" || path.startsWith("/api/")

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
        const val HEADER_AGENT_NAME = "X-DroidKit-Agent-Name"
        const val HEADER_APP_ALLOWLIST = "X-DroidKit-App-Allowlist"
        const val HEADER_MAX_STEPS = "X-DroidKit-Max-Steps"
        const val HEADER_GHOST_MODE = "X-DroidKit-Ghost-Mode"
        private const val APPROVAL_RESOLUTION_WAIT_MS = 10_000L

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

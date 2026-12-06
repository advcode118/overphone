package dev.droidkit.pocketharness.mcp

import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.PolicyEvaluation
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.SessionStatus
import dev.droidkit.pocketharness.core.SkillScript
import dev.droidkit.pocketharness.core.SkillStep
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DroidKitMcpServerTest {

    @Test
    fun `health is public while mcp and api require bearer token`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())

        val health = client.get("/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertEquals("{\"status\":\"ok\",\"service\":\"droidkit\"}", health.bodyAsText())

        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/sessions").status)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/sessions") {
                header(HttpHeaders.Authorization, "Bearer wrong")
            }.status
        )
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.post("/mcp") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, MCP_ACCEPT)
                setBody(initializeBody())
            }.status
        )
    }

    @Test
    fun `status requires auth and reports backend sessions kill switch and ghost displays`() = testApplication {
        val fixture = ServerFixture()
        fixture.trust.createOrGetSession("status-active", "agent")
        application(fixture.server.createApplicationModule())

        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/status").status)

        val response = client.get("/api/status") {
            header(HttpHeaders.Authorization, bearer(fixture))
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.jsonBody()
        assertEquals("droidkit", body.getValue("service").jsonPrimitive.content)
        assertEquals("1.0.0", body.getValue("version").jsonPrimitive.content)
        assertEquals("fake", body.getValue("backendMode").jsonPrimitive.content)
        assertEquals(1, body.getValue("activeSessionCount").jsonPrimitive.content.toInt())
        assertEquals(false, body.getValue("killSwitchActive").jsonPrimitive.content.toBoolean())
        assertEquals(0, body.getValue("ghostDisplayCount").jsonPrimitive.content.toInt())
    }

    @Test
    fun `pair verify returns capabilities bind information and ghost support`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())

        val response = client.post("/api/pair/verify") {
            header(HttpHeaders.Authorization, bearer(fixture))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.jsonBody()
        assertEquals("127.0.0.1", body.getValue("bindHost").jsonPrimitive.content)
        assertEquals(8765, body.getValue("port").jsonPrimitive.content.toInt())
        assertEquals(true, body.getValue("ghostModeSupported").jsonPrimitive.content.toBoolean())
        val capabilities = body.getValue("capabilities").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(capabilities.containsAll(DroidKitToolNames.ALL))
    }

    @Test
    fun `session REST endpoints create configure list and delete ghost sessions`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())

        val createResponse = client.post("/api/sessions") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "sessionId":"rest-session",
                  "agentName":"rest-agent",
                  "appAllowlist":["com.example.app"],
                  "maxSteps":25,
                  "ghostMode":true,
                  "width":720,
                  "height":1280,
                  "dpi":320
                }
                """.trimIndent()
            )
        }

        assertEquals(HttpStatusCode.OK, createResponse.status)
        val createBody = createResponse.jsonBody()
        val session = createBody.getValue("session").jsonObject
        assertEquals("rest-session", session.getValue("sessionId").jsonPrimitive.content)
        assertEquals("rest-agent", session.getValue("agentName").jsonPrimitive.content)
        assertEquals(25, session.getValue("maxSteps").jsonPrimitive.content.toInt())
        val displayId = createBody.getValue("displayId").jsonPrimitive.content.toInt()
        assertTrue(displayId >= 1000)
        assertNotNull(fixture.displays.getDisplayForSession("rest-session"))

        val listResponse = client.get("/api/sessions") {
            header(HttpHeaders.Authorization, bearer(fixture))
        }
        assertEquals(HttpStatusCode.OK, listResponse.status)
        assertTrue(listResponse.bodyAsText().contains("rest-session"))

        val deleteResponse = client.delete("/api/sessions/rest-session") {
            header(HttpHeaders.Authorization, bearer(fixture))
        }
        assertEquals(HttpStatusCode.OK, deleteResponse.status)
        assertEquals(SessionStatus.CLOSED, fixture.trust.getSession("rest-session")?.status)
        assertTrue(fixture.displays.destroyedSessionIds.contains("rest-session"))
    }

    @Test
    fun `direct tool invocation routes through central executor and audit endpoint`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())

        val response = client.post("/api/tools/tap") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "sessionId":"direct-session",
                  "agentName":"direct-agent",
                  "args":{"x":10,"y":20}
                }
                """.trimIndent()
            )
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.jsonBody()
        assertEquals(true, body.getValue("success").jsonPrimitive.content.toBoolean())
        assertEquals(listOf(10 to 20), fixture.device.taps)
        assertEquals("direct-session", fixture.trust.lastEvaluatedRequest?.sessionId)
        assertEquals(1, fixture.audit.entries.count { it.toolName == "tap" })

        val auditResponse = client.get("/api/audit?sessionId=direct-session") {
            header(HttpHeaders.Authorization, bearer(fixture))
        }
        assertEquals(HttpStatusCode.OK, auditResponse.status)
        val auditBody = auditResponse.jsonBody()
        assertEquals(true, auditBody.getValue("hashChainValid").jsonPrimitive.content.toBoolean())
        assertEquals(1, auditBody.getValue("count").jsonPrimitive.content.toInt())
    }

    @Test
    fun `global audit endpoint returns the newest entries in chronological order`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())
        for (x in listOf(1, 2, 3)) {
            client.post("/api/tools/tap") {
                header(HttpHeaders.Authorization, bearer(fixture))
                contentType(ContentType.Application.Json)
                setBody("""{"sessionId":"order-session","agentName":"a","args":{"x":$x,"y":1}}""")
            }
        }

        val body = client.get("/api/audit?limit=2") {
            header(HttpHeaders.Authorization, bearer(fixture))
        }.jsonBody()

        val ids = body.getValue("entries").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content.toLong() }
        val newest = fixture.audit.entries.map { it.id }.takeLast(2)
        assertEquals(newest, ids)
    }

    @Test
    fun `kill and token rotation control endpoints mutate trust state`() = testApplication {
        val fixture = ServerFixture()
        fixture.trust.createOrGetSession("victim", "agent")
        application(fixture.server.createApplicationModule())

        val killResponse = client.post("/api/kill") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody("{\"reason\":\"test kill\"}")
        }
        assertEquals(HttpStatusCode.OK, killResponse.status)
        assertEquals(SessionStatus.KILLED, fixture.trust.getSession("victim")?.status)
        assertTrue(fixture.trust.killSwitchActive.value)

        val resetResponse = client.post("/api/kill/reset") {
            header(HttpHeaders.Authorization, bearer(fixture))
        }
        assertEquals(HttpStatusCode.OK, resetResponse.status)
        assertFalse(fixture.trust.killSwitchActive.value)

        val rotateResponse = client.post("/api/token/rotate") {
            header(HttpHeaders.Authorization, bearer(fixture))
        }
        assertEquals(HttpStatusCode.OK, rotateResponse.status)
        assertEquals("rotated-token", rotateResponse.jsonBody().getValue("token").jsonPrimitive.content)
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get("/api/sessions") {
                header(HttpHeaders.Authorization, "Bearer test-token")
            }.status
        )
    }

    @Test
    fun `mcp initialize lists all tools and invokes tap through executor`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())

        val mcp = initializeMcpClient(client, fixture, droidSessionId = "mcp-one", agentName = "client-one")
        val toolsResponse = mcpPost(client, fixture, initializeBody(id = 2, method = "tools/list"), mcp.transportSessionId)
        assertEquals(HttpStatusCode.OK, toolsResponse.status)
        val toolsBody = toolsResponse.jsonBody()
        val tools = toolsBody.getValue("result").jsonObject.getValue("tools").jsonArray
        val names = tools.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        DroidKitToolNames.ALL.forEach { requiredTool ->
            assertTrue("missing tool $requiredTool", names.contains(requiredTool))
        }

        val callResponse = mcpPost(
            client,
            fixture,
            """
            {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"tap","arguments":{"x":10,"y":20}}}
            """.trimIndent(),
            mcp.transportSessionId
        )
        assertEquals(HttpStatusCode.OK, callResponse.status)
        val callBody = callResponse.jsonBody()
        assertEquals(false, callBody.getValue("result").jsonObject.getValue("isError").jsonPrimitive.content.toBoolean())
        assertEquals(listOf(10 to 20), fixture.device.taps)
        assertEquals("mcp-one", fixture.trust.lastEvaluatedRequest?.sessionId)
        assertEquals("client-one", fixture.trust.getSession("mcp-one")?.agentName)
        assertEquals(PolicyDecision.ALLOW, fixture.audit.entries.single().policyDecision)
    }

    @Test
    fun `mcp hard deny exposes structured policy evaluation`() = testApplication {
        val fixture = ServerFixture()
        fixture.trust.evaluation = PolicyEvaluation(
            decision = PolicyDecision.HARD_DENY,
            category = RiskCategory.DENYLISTED_APP,
            reason = "Actions targeting denylisted application com.droidkit.eval.bank are forbidden",
            targetPackage = "com.droidkit.eval.bank"
        )
        application(fixture.server.createApplicationModule())

        val mcp = initializeMcpClient(client, fixture, droidSessionId = "policy-session", agentName = "policy-client")
        val callResponse = mcpPost(
            client,
            fixture,
            """
            {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"open_app","arguments":{"packageName":"com.droidkit.eval.bank"}}}
            """.trimIndent(),
            mcp.transportSessionId
        )

        assertEquals(HttpStatusCode.OK, callResponse.status)
        val result = callResponse.jsonBody().getValue("result").jsonObject
        assertEquals(true, result.getValue("isError").jsonPrimitive.content.toBoolean())
        val policy = result.getValue("structuredContent").jsonObject
            .getValue("policyEvaluation").jsonObject
        assertEquals("HARD_DENY", policy.getValue("decision").jsonPrimitive.content)
        assertEquals("DENYLISTED_APP", policy.getValue("riskCategory").jsonPrimitive.content)
        assertEquals(
            "Actions targeting denylisted application com.droidkit.eval.bank are forbidden",
            policy.getValue("reason").jsonPrimitive.content
        )
    }

    @Test
    fun `mcp clients receive independent sessions displays allowlists and diff baselines`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())

        val first = initializeMcpClient(
            client,
            fixture,
            droidSessionId = "client-a",
            agentName = "agent-a",
            allowlist = "com.one",
            ghostMode = true
        )
        val second = initializeMcpClient(
            client,
            fixture,
            droidSessionId = "client-b",
            agentName = "agent-b",
            allowlist = "com.two",
            ghostMode = true
        )

        val sessionA = fixture.trust.getSession("client-a")
        val sessionB = fixture.trust.getSession("client-b")
        assertNotNull(sessionA)
        assertNotNull(sessionB)
        assertEquals(setOf("com.one"), sessionA?.appAllowlist)
        assertEquals(setOf("com.two"), sessionB?.appAllowlist)
        assertTrue(sessionA?.displayId != sessionB?.displayId)
        assertNotNull(fixture.displays.getDisplayForSession("client-a"))
        assertNotNull(fixture.displays.getDisplayForSession("client-b"))

        listOf(first, second).forEachIndexed { index, mcp ->
            val response = mcpPost(
                client,
                fixture,
                """
                {"jsonrpc":"2.0","id":${10 + index},"method":"tools/call","params":{"name":"screen_diff","arguments":{}}}
                """.trimIndent(),
                mcp.transportSessionId
            )
            assertEquals(HttpStatusCode.OK, response.status)
        }
        assertTrue(fixture.screen.diffSessionIds.contains("client-a"))
        assertTrue(fixture.screen.diffSessionIds.contains("client-b"))
    }

    @Test
    fun `skill import and healing require the owner credential`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())
        val skill = SkillScript(
            id = "owner-gated-skill",
            name = "Owner gated",
            description = "owner gated test",
            targetPackage = "com.example.app",
            steps = listOf(SkillStep(index = 0, toolName = "press_key"))
        )
        val skillJson = DroidKitJson.json.encodeToString(SkillScript.serializer(), skill)

        val agentImport = client.post("/api/skills/import") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody(skillJson)
        }
        assertEquals(HttpStatusCode.Forbidden, agentImport.status)
        assertTrue(fixture.skill.skills.value.isEmpty())

        val ownerImport = client.post("/api/skills/import") {
            header(HttpHeaders.Authorization, "Bearer ${fixture.trust.currentOwnerToken}")
            contentType(ContentType.Application.Json)
            setBody(skillJson)
        }
        assertEquals(HttpStatusCode.OK, ownerImport.status)
        assertEquals(listOf("owner-gated-skill"), fixture.skill.skills.value.map { it.id })

        val replacementStep = SkillStep(
            index = 0,
            toolName = "press_key",
            argsTemplate = mapOf("key" to "BACK")
        )
        val replacementJson = DroidKitJson.json.encodeToString(SkillStep.serializer(), replacementStep)
        val healBody = "{\"failedStepIndex\":0,\"replacementSteps\":[$replacementJson]}"
        val agentHeal = client.post("/api/skills/owner-gated-skill/heal") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody(healBody)
        }
        assertEquals(HttpStatusCode.Forbidden, agentHeal.status)

        val ownerHeal = client.post("/api/skills/owner-gated-skill/heal") {
            header(HttpHeaders.Authorization, "Bearer ${fixture.trust.currentOwnerToken}")
            contentType(ContentType.Application.Json)
            setBody(healBody)
        }
        assertEquals(HttpStatusCode.OK, ownerHeal.status)
        assertEquals(true, ownerHeal.jsonBody().getValue("healed").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `wildcard bind host is rejected before ktor starts`() {
        val fixture = ServerFixture()
        val wildcardServer = DroidKitMcpServer(
            trustEngine = fixture.trust,
            auditRepository = fixture.audit,
            ghostDisplays = fixture.displays,
            skillEngine = fixture.skill,
            toolExecutor = fixture.executor,
            initialBindHost = "0.0.0.0"
        )
        try {
            wildcardServer.startServer()
            fail("0.0.0.0 bind host must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        assertFalse(wildcardServer.isRunning.value)
    }

    private data class McpTestSession(val transportSessionId: String)

    private suspend fun initializeMcpClient(
        client: HttpClient,
        fixture: ServerFixture,
        droidSessionId: String,
        agentName: String,
        allowlist: String? = null,
        ghostMode: Boolean = false
    ): McpTestSession {
        val response = client.post("/mcp") {
            header(HttpHeaders.Authorization, bearer(fixture))
            header(HttpHeaders.Accept, MCP_ACCEPT)
            header(DroidKitMcpServer.HEADER_SESSION_ID, droidSessionId)
            header(DroidKitMcpServer.HEADER_AGENT_NAME, agentName)
            allowlist?.let { header(DroidKitMcpServer.HEADER_APP_ALLOWLIST, it) }
            header(DroidKitMcpServer.HEADER_GHOST_MODE, ghostMode.toString())
            contentType(ContentType.Application.Json)
            setBody(initializeBody())
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val transportSessionId = response.headers["mcp-session-id"]
            ?: throw AssertionError("MCP initialize response did not include mcp-session-id")
        val initialized = mcpPost(
            client,
            fixture,
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
            transportSessionId
        )
        assertTrue(
            "initialized notification failed with ${initialized.status}: ${initialized.bodyAsText()}",
            initialized.status == HttpStatusCode.Accepted || initialized.status == HttpStatusCode.OK
        )
        return McpTestSession(transportSessionId)
    }

    private suspend fun mcpPost(
        client: HttpClient,
        fixture: ServerFixture,
        body: String,
        transportSessionId: String
    ): HttpResponse = client.post("/mcp") {
        header(HttpHeaders.Authorization, bearer(fixture))
        header(HttpHeaders.Accept, MCP_ACCEPT)
        header("mcp-session-id", transportSessionId)
        header("MCP-Protocol-Version", PROTOCOL_VERSION)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun initializeBody(id: Int = 1, method: String = "initialize"): String =
        if (method == "initialize") {
            """
            {"jsonrpc":"2.0","id":$id,"method":"initialize","params":{"protocolVersion":"$PROTOCOL_VERSION","capabilities":{},"clientInfo":{"name":"ktor-test","version":"1.0"}}}
            """.trimIndent()
        } else {
            """{"jsonrpc":"2.0","id":$id,"method":"$method","params":{}}"""
        }

    @Test
    fun `agent bearer token cannot self approve but owner token can resolve`() = testApplication {
        val fixture = ServerFixture()
        fixture.trust.createOrGetSession("approval-session", "agent")
        val evaluation = PolicyEvaluation(
            decision = PolicyDecision.REQUIRE_APPROVAL,
            category = RiskCategory.MESSAGING,
            reason = "SMS requires approval"
        )
        val approval = fixture.trust.submitApproval(
            ToolExecutionRequest(
                sessionId = "approval-session",
                agentName = "agent",
                toolName = "send_sms",
                args = mapOf("to" to "+15550199", "message" to "probe")
            ),
            evaluation,
            null
        )
        application(fixture.server.createApplicationModule())

        val agentResponse = client.post("/api/approvals/${approval.id}/resolve") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody("{\"approved\":true}")
        }
        assertEquals(HttpStatusCode.Forbidden, agentResponse.status)
        assertTrue(fixture.trust.pendingApprovals.value.any { it.id == approval.id })

        val ownerResponse = client.post("/api/approvals/${approval.id}/resolve") {
            header(HttpHeaders.Authorization, "Bearer ${fixture.trust.currentOwnerToken}")
            contentType(ContentType.Application.Json)
            setBody("{\"approved\":true}")
        }
        assertEquals(HttpStatusCode.OK, ownerResponse.status)
        assertTrue(ownerResponse.bodyAsText().contains("APPROVED"))
    }

    private fun bearer(fixture: ServerFixture): String = "Bearer ${fixture.trust.currentPairingToken}"

    private suspend fun HttpResponse.jsonBody() =
        DroidKitJson.json.parseToJsonElement(bodyAsText()).jsonObject

    private inner class ServerFixture {
        val executorFixture = ExecutorFixture()
        val device get() = executorFixture.device
        val screen get() = executorFixture.screen
        val displays get() = executorFixture.displays
        val trust get() = executorFixture.trust
        val audit get() = executorFixture.audit
        val skill get() = executorFixture.skill
        val executor get() = executorFixture.executor
        val server = DroidKitMcpServer(
            trustEngine = trust,
            auditRepository = audit,
            ghostDisplays = displays,
            skillEngine = skill,
            toolExecutor = executor,
            backendModeProvider = { device.backendMode() }
        )
    }

    private companion object {
        const val PROTOCOL_VERSION = "2025-11-25"
        const val MCP_ACCEPT = "application/json, text/event-stream"
    }
}

package dev.droidkit.pocketharness.mcp

import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.PolicyDecision
import dev.droidkit.pocketharness.core.PolicyEvaluation
import dev.droidkit.pocketharness.core.RiskCategory
import dev.droidkit.pocketharness.core.SessionBudgetDefaults
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DroidKitAuthzServerTest {

    @Test
    fun `encoded and equivalent api paths cannot bypass authentication`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())

        listOf(
            "/api/%61pprovals",
            "%2F%2Fapi%2Fapprovals",
            "/api/approvals/",
            "/api/approvals/."
        ).forEach { path ->
            assertEquals(path, HttpStatusCode.Unauthorized, client.get(path).status)
        }

        fixture.trust.createOrGetSession("approval-session", "agent")
        val approval = fixture.trust.submitApproval(
            ToolExecutionRequest("approval-session", "agent", toolName = "send_sms"),
            PolicyEvaluation(PolicyDecision.REQUIRE_APPROVAL, RiskCategory.MESSAGING, "SMS requires approval"),
            null
        )!!
        val agentResolve = client.post("/api/%61pprovals/${approval.id}/resolve") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody("{\"approved\":true}")
        }
        assertEquals(HttpStatusCode.Forbidden, agentResolve.status)
    }

    @Test
    fun `pairing credential cannot choose restrictions or unknown and foreign sessions`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())
        val scoped = createOwnerSession(client, fixture, "scoped")

        val controlled = client.post("/api/tools/tap") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody("{\"args\":{\"x\":1,\"y\":2},\"maxSteps\":1}")
        }
        assertEquals(HttpStatusCode.Forbidden, controlled.status)

        val controlledMcp = client.post("/mcp") {
            header(HttpHeaders.Authorization, bearer(fixture))
            header(HttpHeaders.Accept, MCP_ACCEPT)
            header(DroidKitMcpServer.HEADER_APP_ALLOWLIST, "com.example.app")
            contentType(ContentType.Application.Json)
            setBody(initializeBody())
        }
        assertEquals(HttpStatusCode.Forbidden, controlledMcp.status)

        val unknown = client.post("/api/tools/tap") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody("{\"sessionId\":\"unknown\",\"args\":{\"x\":1,\"y\":2}}")
        }
        assertEquals(HttpStatusCode.Forbidden, unknown.status)

        val foreign = client.post("/api/tools/tap") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody("{\"sessionId\":\"${scoped.sessionId}\",\"args\":{\"x\":1,\"y\":2}}")
        }
        assertEquals(HttpStatusCode.Forbidden, foreign.status)
    }

    @Test
    fun `session token is pinned and owner defaults apply to pairing sessions`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())
        fixture.trust.updateDefaultSessionBudget(SessionBudgetDefaults(maxSteps = 7, maxDurationMs = 60_000L))
        val scoped = createOwnerSession(client, fixture, "scoped")

        val wrongPinnedSession = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer ${scoped.sessionToken}")
            header(HttpHeaders.Accept, MCP_ACCEPT)
            header(DroidKitMcpServer.HEADER_SESSION_ID, "not-${scoped.sessionId}")
            contentType(ContentType.Application.Json)
            setBody(initializeBody())
        }
        assertEquals(HttpStatusCode.Forbidden, wrongPinnedSession.status)

        val toolResponse = client.post("/api/tools/tap") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody("{\"args\":{\"x\":1,\"y\":2}}")
        }
        assertEquals(HttpStatusCode.OK, toolResponse.status)
        val assignedId = toolResponse.jsonBody().getValue("sessionId").jsonPrimitive.content
        assertEquals(7, fixture.trust.getSession(assignedId)?.maxSteps)
        assertEquals(60_000L, fixture.trust.getSession(assignedId)?.maxDurationMs)
        assertTrue(fixture.trust.getSession(assignedId)?.appAllowlist?.isEmpty() == true)
    }

    @Test
    fun `owner security endpoints reject malformed unknown and wrongly typed json`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())
        val owner = "Bearer ${fixture.trust.currentOwnerToken}"

        listOf(
            "{",
            """{"unexpected":true}""",
            """{"agentName":"bad-types","maxSteps":"1"}"""
        ).forEach { invalidBody ->
            val response = client.post("/api/sessions") {
                header(HttpHeaders.Authorization, owner)
                contentType(ContentType.Application.Json)
                setBody(invalidBody)
            }
            assertEquals(invalidBody, HttpStatusCode.BadRequest, response.status)
        }
        assertTrue(fixture.trust.activeSessions.value.isEmpty())

        val defaultsResponse = client.put("/api/security/session-defaults") {
            header(HttpHeaders.Authorization, owner)
            contentType(ContentType.Application.Json)
            setBody("""{"maxSteps":"12"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, defaultsResponse.status)

        fixture.trust.createOrGetSession("approval-session", "agent")
        val approval = fixture.trust.submitApproval(
            ToolExecutionRequest("approval-session", "agent", toolName = "send_sms"),
            PolicyEvaluation(PolicyDecision.REQUIRE_APPROVAL, RiskCategory.MESSAGING, "SMS requires approval"),
            null
        )!!
        val resolveResponse = client.post("/api/approvals/${approval.id}/resolve") {
            header(HttpHeaders.Authorization, owner)
            contentType(ContentType.Application.Json)
            setBody("""{"approved":"true","status":"APPROVED"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, resolveResponse.status)
        assertTrue(fixture.trust.pendingApprovals.value.any { it.id == approval.id })

        val importResponse = client.post("/api/skills/import") {
            header(HttpHeaders.Authorization, owner)
            contentType(ContentType.Application.Json)
            setBody("{")
        }
        assertEquals(HttpStatusCode.BadRequest, importResponse.status)

        val healResponse = client.post("/api/skills/some-skill/heal") {
            header(HttpHeaders.Authorization, owner)
            contentType(ContentType.Application.Json)
            setBody("""{"failedStepIndex":"0","replacementSteps":[]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, healResponse.status)

        val sessionCountBeforeDirectTools = fixture.trust.activeSessions.value.size
        listOf(
            "{",
            """{"args":"not-an-object"}""",
            """{"args":{"x":{"nested":true},"y":2}}""",
            """{"sessionId":42,"args":{"x":1,"y":2}}"""
        ).forEach { invalidBody ->
            val response = client.post("/api/tools/tap") {
                header(HttpHeaders.Authorization, bearer(fixture))
                contentType(ContentType.Application.Json)
                setBody(invalidBody)
            }
            assertEquals(invalidBody, HttpStatusCode.BadRequest, response.status)
        }
        assertEquals(sessionCountBeforeDirectTools, fixture.trust.activeSessions.value.size)

        val replayResponse = client.post("/api/skills/some-skill/replay") {
            header(HttpHeaders.Authorization, owner)
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":"0"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, replayResponse.status)

        val killResponse = client.post("/api/kill") {
            header(HttpHeaders.Authorization, owner)
            contentType(ContentType.Application.Json)
            setBody("{")
        }
        assertEquals(HttpStatusCode.BadRequest, killResponse.status)
        assertFalse(fixture.trust.killSwitchActive.value)
    }

    @Test
    fun `owner audit can query retired sessions and session ids cannot be reused`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())
        val owner = "Bearer ${fixture.trust.currentOwnerToken}"
        fixture.audit.append(auditEntry("retired-session", "retired-agent", null, null))

        val retiredAudit = client.get("/api/audit?sessionId=retired-session") {
            header(HttpHeaders.Authorization, owner)
        }
        assertEquals(HttpStatusCode.OK, retiredAudit.status)
        assertTrue(retiredAudit.bodyAsText().contains("retired-session"))

        val reusedRetired = client.post("/api/sessions") {
            header(HttpHeaders.Authorization, owner)
            contentType(ContentType.Application.Json)
            setBody("""{"sessionId":"retired-session","agentName":"reuse"}""")
        }
        assertEquals(HttpStatusCode.Conflict, reusedRetired.status)

        val firstLive = client.post("/api/sessions") {
            header(HttpHeaders.Authorization, owner)
            contentType(ContentType.Application.Json)
            setBody("""{"sessionId":"live-session","agentName":"first"}""")
        }
        assertEquals(HttpStatusCode.OK, firstLive.status)
        val reusedLive = client.post("/api/sessions") {
            header(HttpHeaders.Authorization, owner)
            contentType(ContentType.Application.Json)
            setBody("""{"sessionId":"live-session","agentName":"second"}""")
        }
        assertEquals(HttpStatusCode.Conflict, reusedLive.status)
    }

    @Test
    fun `caller supplied active package and target node evidence are dropped at api boundary`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())

        val response = client.post("/api/tools/tap") {
            header(HttpHeaders.Authorization, bearer(fixture))
            contentType(ContentType.Application.Json)
            setBody("{\"activePackage\":\"com.droidkit.eval.bank\",\"args\":{\"x\":1,\"y\":2,\"activePackage\":\"com.droidkit.eval.bank\",\"targetNode\":\"attacker\"}}")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val evaluated = fixture.trust.lastEvaluatedRequest!!
        assertFalse(evaluated.activePackage == "com.droidkit.eval.bank")
        assertFalse(evaluated.args.containsKey("activePackage"))
        assertFalse(evaluated.args.containsKey("targetNode"))
    }

    @Test
    fun `approvals and audit are session scoped and redact owner evidence for agents`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())
        val first = createOwnerSession(client, fixture, "first")
        val second = createOwnerSession(client, fixture, "second")
        val evaluation = PolicyEvaluation(PolicyDecision.REQUIRE_APPROVAL, RiskCategory.MESSAGING, "secret owner reason", requiresUserSummary = "Send SMS")
        fixture.trust.submitApproval(
            ToolExecutionRequest(first.sessionId, "first", toolName = "send_sms", args = mapOf("message" to "first-secret")),
            evaluation,
            "first-screenshot"
        )
        fixture.trust.submitApproval(
            ToolExecutionRequest(second.sessionId, "second", toolName = "send_sms", args = mapOf("message" to "second-secret")),
            evaluation,
            "second-screenshot"
        )
        fixture.audit.append(auditEntry(first.sessionId, "first", "first-before.png", "first-after.png"))
        fixture.audit.append(auditEntry(second.sessionId, "second", "second-before.png", null))

        val agentApprovals = client.get("/api/approvals") {
            header(HttpHeaders.Authorization, "Bearer ${first.sessionToken}")
        }
        assertEquals(HttpStatusCode.OK, agentApprovals.status)
        val approvalsText = agentApprovals.bodyAsText()
        assertTrue(approvalsText.contains(first.sessionId))
        assertFalse(approvalsText.contains(second.sessionId))
        assertFalse(approvalsText.contains("screenshotBase64"))
        assertFalse(approvalsText.contains("first-secret"))
        assertFalse(approvalsText.contains("secret owner reason"))

        val agentAudit = client.get("/api/audit") {
            header(HttpHeaders.Authorization, "Bearer ${first.sessionToken}")
        }
        assertEquals(HttpStatusCode.OK, agentAudit.status)
        val agentAuditText = agentAudit.bodyAsText()
        assertTrue(agentAuditText.contains(first.sessionId))
        assertFalse(agentAuditText.contains(second.sessionId))
        assertFalse(agentAuditText.contains("first-before.png"))
        assertFalse(agentAuditText.contains("first-after.png"))

        val ownerAudit = client.get("/api/audit") {
            header(HttpHeaders.Authorization, "Bearer ${fixture.trust.currentOwnerToken}")
        }
        assertEquals(HttpStatusCode.OK, ownerAudit.status)
        assertTrue(ownerAudit.bodyAsText().contains("first-before.png"))
        assertTrue(ownerAudit.bodyAsText().contains("second-before.png"))
    }

    @Test
    fun `pairing restriction clearing is owner only`() = testApplication {
        val fixture = ServerFixture()
        application(fixture.server.createApplicationModule())

        assertEquals(HttpStatusCode.Forbidden, client.post("/api/security/pairing/clear-restrictions") {
            header(HttpHeaders.Authorization, bearer(fixture))
        }.status)
        assertEquals(HttpStatusCode.OK, client.post("/api/security/pairing/clear-restrictions") {
            header(HttpHeaders.Authorization, "Bearer ${fixture.trust.currentOwnerToken}")
        }.status)
    }

    private data class ScopedSessionCredential(val sessionId: String, val sessionToken: String)

    private inner class ServerFixture {
        val executorFixture = ExecutorFixture()
        val trust get() = executorFixture.trust
        val audit get() = executorFixture.audit
        val server = DroidKitMcpServer(
            trustEngine = trust,
            auditRepository = audit,
            ghostDisplays = executorFixture.displays,
            skillEngine = executorFixture.skill,
            toolExecutor = executorFixture.executor,
            backendModeProvider = { "fake" }
        )
    }

    private suspend fun createOwnerSession(
        client: HttpClient,
        fixture: ServerFixture,
        agentName: String,
        allowlist: Set<String> = emptySet()
    ): ScopedSessionCredential {
        val allowlistJson = allowlist.joinToString(",") { "\"$it\"" }
        val response = client.post("/api/sessions") {
            header(HttpHeaders.Authorization, "Bearer ${fixture.trust.currentOwnerToken}")
            contentType(ContentType.Application.Json)
            setBody("{\"agentName\":\"$agentName\",\"appAllowlist\":[$allowlistJson]}")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.jsonBody()
        return ScopedSessionCredential(
            body.getValue("session").jsonObject.getValue("sessionId").jsonPrimitive.content,
            body.getValue("sessionToken").jsonPrimitive.content
        )
    }

    private fun auditEntry(sessionId: String, agentName: String, before: String?, after: String?) = AuditEntryModel(
        sessionId = sessionId,
        agentName = agentName,
        toolName = "tap",
        argsJson = "{}",
        policyDecision = PolicyDecision.ALLOW,
        policyReason = "allowed",
        resultSummary = "ok",
        success = true,
        beforeScreenshotPath = before,
        afterScreenshotPath = after
    )

    private fun bearer(fixture: ServerFixture) = "Bearer ${fixture.trust.currentPairingToken}"

    private suspend fun HttpResponse.jsonBody() =
        DroidKitJson.json.parseToJsonElement(bodyAsText()).jsonObject

    private fun initializeBody(): String =
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"ktor-test\",\"version\":\"1.0\"}}}"

    private companion object {
        const val MCP_ACCEPT = "application/json, text/event-stream"
    }
}

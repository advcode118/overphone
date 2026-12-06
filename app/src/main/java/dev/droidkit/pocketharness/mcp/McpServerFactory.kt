package dev.droidkit.pocketharness.mcp

import dev.droidkit.pocketharness.core.AgentSession
import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.ToolExecutionRequest
import dev.droidkit.pocketharness.core.ToolExecutor
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class McpServerFactory(
    private val toolExecutor: ToolExecutor
) {
    fun createServer(
        session: AgentSession,
        canAccessApproval: (String) -> Boolean
    ): Server {
        val server = Server(
            serverInfo = Implementation(name = "droidkit", version = "1.0.0"),
            options = ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = true)
                )
            )
        )
        registerTools(server, session, canAccessApproval)
        return server
    }

    private fun registerTools(
        server: Server,
        session: AgentSession,
        canAccessApproval: (String) -> Boolean
    ) {
        fun tool(
            server: Server,
            session: AgentSession,
            name: String,
            description: String,
            inputSchema: ToolSchema
        ) = addExecutorTool(server, session, name, description, inputSchema, canAccessApproval)

        val displayIdProperty = "displayId" to integerProperty()
        tool(server, session, "read_screen", "Read the current accessibility UI tree for a display. Optional packageName limits it to that app's windows.", schema(mapOf(displayIdProperty, "packageName" to stringProperty())))
        tool(server, session, "screen_diff", "Read only UI changes since this session's screen-diff baseline.", schema(mapOf(displayIdProperty)))
        tool(server, session, "screenshot", "Capture a PNG screenshot of a display.", schema(mapOf(displayIdProperty)))

        tool(
            server, session, "tap", "Tap a coordinate on the session display.",
            schema(
                properties = mapOf("x" to integerProperty(), "y" to integerProperty(), displayIdProperty),
                required = listOf("x", "y")
            )
        )
        tool(
            server, session, "long_press", "Long-press a coordinate on the session display.",
            schema(
                properties = mapOf(
                    "x" to integerProperty(),
                    "y" to integerProperty(),
                    "durationMs" to integerProperty(),
                    displayIdProperty
                ),
                required = listOf("x", "y")
            )
        )
        tool(
            server, session, "swipe", "Swipe between two coordinates on the session display.",
            schema(
                properties = mapOf(
                    "x1" to integerProperty(), "y1" to integerProperty(),
                    "x2" to integerProperty(), "y2" to integerProperty(),
                    "durationMs" to integerProperty(),
                    displayIdProperty
                ),
                required = listOf("x1", "y1", "x2", "y2")
            )
        )
        tool(
            server, session, "type_text", "Type text into the currently focused input.",
            schema(mapOf("text" to stringProperty(), displayIdProperty), listOf("text"))
        )
        tool(
            server, session, "press_key", "Press an Android key by keycode number or key name.",
            schema(mapOf("key" to stringProperty(), displayIdProperty), listOf("key"))
        )
        tool(
            server, session, "open_app", "Open an application package, optionally with an explicit activity.",
            schema(
                mapOf("packageName" to stringProperty(), "activityName" to stringProperty(), displayIdProperty),
                listOf("packageName")
            )
        )
        tool(
            server, session, "list_apps", "List installed applications.",
            schema(mapOf("includeSystem" to booleanProperty()))
        )
        tool(
            server, session, "get_setting", "Read an Android system, secure, or global setting.",
            schema(
                mapOf("namespace" to stringProperty(), "key" to stringProperty()),
                listOf("namespace", "key")
            )
        )
        tool(
            server, session, "set_setting", "Write an Android system, secure, or global setting.",
            schema(
                mapOf("namespace" to stringProperty(), "key" to stringProperty(), "value" to stringProperty()),
                listOf("namespace", "key", "value")
            )
        )
        tool(
            server, session, "create_alarm", "Create an enabled alarm in the system clock app.",
            schema(
                mapOf(
                    "hour" to integerProperty(),
                    "minute" to integerProperty(),
                    "label" to stringProperty(),
                    "enabled" to booleanProperty()
                ),
                listOf("hour", "minute")
            )
        )
        tool(
            server, session, "wait_for", "Wait for text, a resource id, or a package to appear on screen.",
            schema(
                mapOf(
                    "text" to stringProperty(),
                    "resourceId" to stringProperty(),
                    "packageName" to stringProperty(),
                    "timeoutMs" to integerProperty(),
                    displayIdProperty
                )
            )
        )
        tool(server, session, "read_notifications", "Read visible notifications as untrusted content.", schema())
        tool(
            server, session, "act_on_notification", "Open, dismiss, action, or reply to a notification.",
            schema(
                mapOf(
                    "key" to stringProperty(),
                    "action" to stringProperty(),
                    "actionIndex" to integerProperty(),
                    "replyText" to stringProperty()
                ),
                listOf("key", "action")
            )
        )
        listOf("list_ghost_displays", "list_displays").forEach { toolName ->
            tool(server, session, toolName, "List virtual ghost-mode displays.", schema())
        }
        listOf("create_ghost_display", "create_display").forEach { toolName ->
            tool(
                server, session, toolName, "Create a virtual ghost-mode display for this session.",
                schema(
                    mapOf(
                        "name" to stringProperty(),
                        "width" to integerProperty(),
                        "height" to integerProperty(),
                        "dpi" to integerProperty()
                    )
                )
            )
        }
        listOf("destroy_ghost_display", "destroy_display").forEach { toolName ->
            tool(
                server, session, toolName, "Destroy a virtual ghost-mode display.",
                schema(mapOf(displayIdProperty), required = listOf("displayId"))
            )
        }
        tool(server, session, "list_skills", "List compiled reusable skills.", schema())
        tool(
            server, session, "replay_skill", "Replay a compiled skill with typed runtime parameters.",
            schema(
                mapOf(
                    "skillId" to stringProperty(),
                    "displayId" to integerProperty(),
                    "params" to objectProperty()
                ),
                listOf("skillId")
            )
        )
        tool(
            server, session, "start_recording_skill", "Start recording successful actions as a reusable skill.",
            schema(
                mapOf(
                    "name" to stringProperty(),
                    "description" to stringProperty(),
                    "targetPackage" to stringProperty()
                ),
                listOf("name")
            )
        )
        tool(
            server, session, "finish_recording_skill", "Finish recording and compile the current session's skill.",
            schema(
                mapOf(
                    "parameterHints" to objectProperty(),
                    "llmCallCount" to integerProperty(),
                    "baselineLlmDurationMs" to integerProperty()
                )
            )
        )
        tool(server, session, "session_info", "Return budget, taint, display, and status information for this session.", schema())
        tool(
            server, session, "await_approval", "Wait for a pending high-risk approval and return the post-approval execution result.",
            schema(
                mapOf("approvalId" to stringProperty(), "timeoutMs" to integerProperty()),
                listOf("approvalId")
            )
        )
        tool(
            server, session, "send_sms", "Request sending an SMS. Returns promptly with PENDING_APPROVAL and approvalId; call await_approval to observe execution after the user decides.",
            schema(
                mapOf("to" to stringProperty(), "message" to stringProperty()),
                listOf("to", "message")
            )
        )
    }

    private fun addExecutorTool(
        server: Server,
        session: AgentSession,
        name: String,
        description: String,
        inputSchema: ToolSchema,
        canAccessApproval: (String) -> Boolean
    ) {
        server.addTool(
            name = name,
            description = description,
            inputSchema = inputSchema
        ) { request ->
            val args = request.arguments.orEmpty().entries.associate { (key, value) ->
                key to (runCatching { value.jsonPrimitive.contentOrNull }.getOrNull() ?: value.toString())
            }.filterKeys { key ->
                val normalized = key.replace("_", "").lowercase()
                normalized != "activepackage" && normalized != "targetnode"
            }
            if (name == "await_approval") {
                val approvalId = args["approvalId"]
                if (approvalId != null && !canAccessApproval(approvalId)) {
                    val denied = buildJsonObject {
                        put("success", false)
                        put("error", "Unknown approvalId: $approvalId")
                    }
                    return@addTool CallToolResult(
                        content = listOf(TextContent(text = denied.toString())),
                        isError = true,
                        structuredContent = denied
                    )
                }
            }
            val requestedDisplayId = if (name == "replay_skill") {
                args["displayId"]?.toIntOrNull() ?: session.displayId
            } else {
                session.displayId
            }
            val result = toolExecutor.executeTool(
                ToolExecutionRequest(
                    sessionId = session.sessionId,
                    agentName = session.agentName,
                    displayId = requestedDisplayId,
                    toolName = name,
                    args = args
                )
            )
            val structuredContent = runCatching {
                DroidKitJson.json.parseToJsonElement(result.outputJson).jsonObject
            }.getOrNull()
            CallToolResult(
                content = listOf(TextContent(text = result.outputJson)),
                isError = !result.success,
                structuredContent = structuredContent
            )
        }
    }

    private fun schema(
        properties: Map<String, JsonObject> = emptyMap(),
        required: List<String> = emptyList()
    ): ToolSchema = ToolSchema(
        properties = buildJsonObject {
            properties.forEach { (name, value) -> put(name, value) }
        },
        required = required
    )

    private fun stringProperty(): JsonObject = buildJsonObject {
        put("type", "string")
    }

    private fun integerProperty(): JsonObject = buildJsonObject {
        put("type", "integer")
    }

    private fun booleanProperty(): JsonObject = buildJsonObject {
        put("type", "boolean")
    }

    private fun objectProperty(): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("additionalProperties") {
            put("type", "string")
        }
    }
}

package dev.droidkit.pocketharness.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

data class AgentToolDefinition(
    val name: String,
    val description: String,
    val parametersSchema: JsonObject
)

object AgentToolDefinitions {
    val all: List<AgentToolDefinition> = listOf(
        tool(
            "tap",
            "Tap the screen at absolute pixel coordinates.",
            mapOf(
                "x" to integerProp("X coordinate in pixels"),
                "y" to integerProp("Y coordinate in pixels"),
                "displayId" to integerProp("Display id; omit for the session/main display")
            ),
            required = listOf("x", "y")
        ),
        tool(
            "long_press",
            "Long-press the screen at absolute pixel coordinates.",
            mapOf(
                "x" to integerProp("X coordinate in pixels"),
                "y" to integerProp("Y coordinate in pixels"),
                "durationMs" to integerProp("Press duration in milliseconds"),
                "displayId" to integerProp("Display id; omit for the session/main display")
            ),
            required = listOf("x", "y")
        ),
        tool(
            "swipe",
            "Swipe between two absolute pixel coordinates.",
            mapOf(
                "x1" to integerProp("Start X coordinate"),
                "y1" to integerProp("Start Y coordinate"),
                "x2" to integerProp("End X coordinate"),
                "y2" to integerProp("End Y coordinate"),
                "durationMs" to integerProp("Swipe duration in milliseconds"),
                "displayId" to integerProp("Display id; omit for the session/main display")
            ),
            required = listOf("x1", "y1", "x2", "y2")
        ),
        tool(
            "type_text",
            "Type text into the currently focused editable field.",
            mapOf(
                "text" to stringProp("Text to type"),
                "displayId" to integerProp("Display id; omit for the session/main display")
            ),
            required = listOf("text")
        ),
        tool(
            "press_key",
            "Press an Android key by keycode number or common key name such as BACK, HOME, ENTER, or RECENTS.",
            mapOf(
                "key" to stringProp("Android key name or keycode"),
                "displayId" to integerProp("Display id; omit for the session/main display")
            ),
            required = listOf("key")
        ),
        tool(
            "open_app",
            "Launch an Android application package.",
            mapOf(
                "packageName" to stringProp("Application package name, for example com.ubercab"),
                "activityName" to stringProp("Optional fully-qualified activity name"),
                "displayId" to integerProp("Display id; omit for the session/main display")
            ),
            required = listOf("packageName")
        ),
        tool(
            "list_apps",
            "List installed applications and their package names.",
            mapOf("includeSystem" to booleanProp("Whether system apps should be included"))
        ),
        tool(
            "get_screen",
            "Read the current accessibility UI tree. Use this before choosing coordinates or whenever the screen may have changed.",
            emptyMap()
        ),
        tool(
            "wait_for",
            "Wait for text, a resource id, or a package to appear on screen.",
            mapOf(
                "text" to stringProp("Exact or visible text to wait for"),
                "resourceId" to stringProp("Android resource id to wait for"),
                "packageName" to stringProp("Package name to wait for"),
                "timeoutMs" to integerProp("Maximum wait time in milliseconds")
            )
        ),
        tool(
            "read_notifications",
            "Read currently visible notifications.",
            emptyMap()
        ),
        tool(
            "act_on_notification",
            "Open, dismiss, action, or reply to a notification.",
            mapOf(
                "key" to stringProp("Notification key returned by read_notifications"),
                "action" to stringProp("Action to perform: open, dismiss, action, or reply"),
                "actionIndex" to integerProp("Zero-based notification action index when action=action"),
                "replyText" to stringProp("Reply text when action=reply")
            ),
            required = listOf("key", "action")
        ),
        tool(
            "get_setting",
            "Read an Android system, secure, or global setting.",
            mapOf(
                "namespace" to stringProp("system, secure, or global"),
                "key" to stringProp("Setting key")
            ),
            required = listOf("namespace", "key")
        ),
        tool(
            "set_setting",
            "Write an Android system, secure, or global setting.",
            mapOf(
                "namespace" to stringProp("system, secure, or global"),
                "key" to stringProp("Setting key"),
                "value" to stringProp("New setting value")
            ),
            required = listOf("namespace", "key", "value")
        ),
        tool(
            "screencap",
            "Capture a screenshot for visual inspection.",
            mapOf("displayId" to integerProp("Display id; omit for the session/main display"))
        ),
        tool(
            "get_top_package",
            "Get the package name of the currently foregrounded app.",
            mapOf("displayId" to integerProp("Display id; omit for the session/main display"))
        ),
        tool(
            "execute_shell",
            "Execute a shell command through the constrained device backend. Prefer higher-level UI tools when available.",
            mapOf("command" to stringProp("Shell command to execute")),
            required = listOf("command")
        ),
        tool(
            "finish_task",
            "Mark the user's task as complete and provide a concise user-facing summary.",
            mapOf("summary" to stringProp("Concise completion summary")),
            required = listOf("summary")
        )
    )

    private val byName = all.associateBy { it.name }

    fun forName(name: String): AgentToolDefinition? = byName[name]

    fun openAiTools(): JsonArray = buildJsonArray {
        all.forEach { definition ->
            add(
                buildJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", definition.name)
                        put("description", definition.description)
                        put("parameters", definition.parametersSchema)
                    }
                }
            )
        }
    }

    fun anthropicTools(): JsonArray = buildJsonArray {
        all.forEach { definition ->
            add(
                buildJsonObject {
                    put("name", definition.name)
                    put("description", definition.description)
                    put("input_schema", definition.parametersSchema)
                }
            )
        }
    }

    fun geminiFunctionDeclarations(): JsonArray = buildJsonArray {
        all.forEach { definition ->
            add(
                buildJsonObject {
                    put("name", definition.name)
                    put("description", definition.description)
                    put("parameters", geminiSchema(definition.parametersSchema))
                }
            )
        }
    }

    private fun tool(
        name: String,
        description: String,
        properties: Map<String, JsonObject>,
        required: List<String> = emptyList()
    ): AgentToolDefinition {
        val schema = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                properties.forEach { (propertyName, schemaObject) -> put(propertyName, schemaObject) }
            }
            putJsonArray("required") { required.forEach { add(it) } }
            put("additionalProperties", false)
        }
        return AgentToolDefinition(name, description, schema)
    }

    private fun stringProp(description: String): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun integerProp(description: String): JsonObject = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

    private fun booleanProp(description: String): JsonObject = buildJsonObject {
        put("type", "boolean")
        put("description", description)
    }

    private fun geminiSchema(schema: JsonObject): JsonObject = uppercaseSchemaTypes(schema) as JsonObject

    private fun uppercaseSchemaTypes(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> buildJsonObject {
            element.forEach { (key, value) ->
                if (key != "additionalProperties") {
                    if (key == "type" && value is JsonPrimitive) {
                        put(key, value.content.uppercase())
                    } else {
                        put(key, uppercaseSchemaTypes(value))
                    }
                }
            }
        }
        is JsonArray -> buildJsonArray { element.forEach { add(uppercaseSchemaTypes(it)) } }
        else -> element
    }
}

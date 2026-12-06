package dev.droidkit.pocketharness.agent

import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.LlmConfig
import dev.droidkit.pocketharness.core.LlmProviderType
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

fun argumentsMapToJsonObject(arguments: Map<String, String>): JsonObject = buildJsonObject {
    arguments.forEach { (key, value) -> put(key, value) }
}

fun jsonObjectToStringArguments(jsonObject: JsonObject): Map<String, String> =
    jsonObject.entries.associate { (key, value) -> key to jsonElementToArgumentString(value) }

private fun jsonElementToArgumentString(element: JsonElement): String = when (element) {
    JsonNull -> ""
    is JsonPrimitive -> element.content
    else -> element.toString()
}

data class LlmToolCall(
    val id: String,
    val name: String,
    val arguments: Map<String, String> = emptyMap(),
    val argumentsJson: JsonObject = argumentsMapToJsonObject(arguments)
) {
    val rawArgumentsJson: String get() = argumentsJson.toString()
}

data class LlmMessage(
    val role: String,
    val content: String = "",
    val toolCalls: List<LlmToolCall> = emptyList(),
    val toolCallId: String? = null,
    val name: String? = null
)

data class LlmCompletion(
    val text: String,
    val toolCalls: List<LlmToolCall> = emptyList(),
    val finishReason: String? = null,
    val rawResponse: JsonObject? = null
)

class LlmProviderException(
    message: String,
    val statusCode: Int? = null,
    val responseBody: String? = null
) : Exception(message)

open class LlmProviderClient(
    initialConfig: LlmConfig,
    httpClient: HttpClient? = null,
    private val requestTimeoutMs: Long = 60_000L
) : AutoCloseable {
    @Volatile
    private var currentConfig: LlmConfig = initialConfig

    private val ownsClient = httpClient == null
    private val clientLazy = lazy {
        httpClient ?: HttpClient(CIO) {
            install(HttpTimeout) {
                requestTimeoutMillis = requestTimeoutMs
                connectTimeoutMillis = 15_000L
                socketTimeoutMillis = requestTimeoutMs
            }
        }
    }

    protected val client: HttpClient
        get() = clientLazy.value

    val config: LlmConfig
        get() = currentConfig

    open fun updateConfig(config: LlmConfig) {
        currentConfig = config
    }

    open suspend fun complete(
        messages: List<LlmMessage>,
        tools: List<AgentToolDefinition> = AgentToolDefinitions.all
    ): LlmCompletion {
        val config = currentConfig
        val (endpoint, payload, headers) = when (config.provider) {
            LlmProviderType.OPENAI_COMPATIBLE -> Triple(
                openAiEndpoint(config),
                buildOpenAiPayload(config, messages, tools),
                buildMap {
                    if (config.apiKey.isNotBlank()) put(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
                }
            )
            LlmProviderType.ANTHROPIC -> Triple(
                anthropicEndpoint(config),
                buildAnthropicPayload(config, messages, tools),
                buildMap {
                    put("x-api-key", config.apiKey)
                    put("anthropic-version", "2023-06-01")
                }
            )
            LlmProviderType.GEMINI -> Triple(
                geminiEndpoint(config),
                buildGeminiPayload(config, messages, tools),
                emptyMap()
            )
        }

        val response = client.post(endpoint) {
            contentType(ContentType.Application.Json)
            headers.forEach { (name, value) ->
                if (value.isNotBlank()) header(name, value)
            }
            setBody(payload.toString())
        }
        val body = response.bodyAsText()
        if (response.status.value !in 200..299) {
            throw LlmProviderException(
                "LLM provider request failed with HTTP ${response.status.value}: ${body.take(500)}",
                statusCode = response.status.value,
                responseBody = body
            )
        }

        return parseResponse(config.provider, body)
    }

    override fun close() {
        if (ownsClient && clientLazy.isInitialized()) {
            clientLazy.value.close()
        }
    }

    private fun openAiEndpoint(config: LlmConfig): String =
        "${config.baseUrl.trimEnd('/')}/chat/completions"

    private fun anthropicEndpoint(config: LlmConfig): String {
        val base = config.baseUrl.trimEnd('/')
        return if (base.endsWith("/v1")) "$base/messages" else "$base/v1/messages"
    }

    private fun geminiEndpoint(config: LlmConfig): String {
        val base = config.baseUrl.trimEnd('/')
        val versionedBase = if (base.endsWith("/v1beta")) base else "$base/v1beta"
        val modelName = config.model.removePrefix("models/")
        val encodedModel = URLEncoder.encode(modelName, StandardCharsets.UTF_8).replace("+", "%20")
        val key = URLEncoder.encode(config.apiKey, StandardCharsets.UTF_8).replace("+", "%20")
        return "$versionedBase/models/$encodedModel:generateContent" + if (key.isNotBlank()) "?key=$key" else ""
    }

    private fun buildOpenAiPayload(
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<AgentToolDefinition>
    ): JsonObject = buildJsonObject {
        put("model", config.model)
        putJsonArray("messages") {
            messages.forEach { add(openAiMessage(it)) }
        }
        if (tools.isNotEmpty()) {
            putJsonArray("tools") {
                tools.forEach { definition ->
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
            put("tool_choice", "auto")
        }
    }

    private fun openAiMessage(message: LlmMessage): JsonObject = buildJsonObject {
        val role = when (message.role.lowercase()) {
            "system", "assistant", "tool" -> message.role.lowercase()
            else -> "user"
        }
        put("role", role)
        if (message.content.isNotEmpty() || role != "assistant" || message.toolCalls.isEmpty()) {
            put("content", message.content)
        } else {
            put("content", JsonNull)
        }
        if (role == "assistant" && message.toolCalls.isNotEmpty()) {
            putJsonArray("tool_calls") {
                message.toolCalls.forEach { call ->
                    add(
                        buildJsonObject {
                            put("id", call.id)
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", call.name)
                                put("arguments", call.rawArgumentsJson)
                            }
                        }
                    )
                }
            }
        }
        if (role == "tool") {
            message.toolCallId?.let { put("tool_call_id", it) }
        }
    }

    private fun buildAnthropicPayload(
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<AgentToolDefinition>
    ): JsonObject {
        val systemText = messages
            .filter { it.role.equals("system", ignoreCase = true) }
            .joinToString("\n\n") { it.content }
            .trim()

        return buildJsonObject {
            put("model", config.model)
            put("max_tokens", 4096)
            if (systemText.isNotEmpty()) put("system", systemText)
            putJsonArray("messages") {
                anthropicMessages(messages).forEach { add(it) }
            }
            if (tools.isNotEmpty()) {
                putJsonArray("tools") {
                    tools.forEach { definition ->
                        add(
                            buildJsonObject {
                                put("name", definition.name)
                                put("description", definition.description)
                                put("input_schema", definition.parametersSchema)
                            }
                        )
                    }
                }
            }
        }
    }

    private fun anthropicMessages(messages: List<LlmMessage>): List<JsonObject> {
        val output = mutableListOf<JsonObject>()
        val pendingToolResults = mutableListOf<JsonObject>()

        fun flushToolResults() {
            if (pendingToolResults.isEmpty()) return
            val results = pendingToolResults.toList()
            pendingToolResults.clear()
            output += buildJsonObject {
                put("role", "user")
                putJsonArray("content") { results.forEach { add(it) } }
            }
        }

        messages.filterNot { it.role.equals("system", ignoreCase = true) }.forEach { message ->
            when {
                message.role.equals("tool", ignoreCase = true) -> {
                    pendingToolResults += buildJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", message.toolCallId ?: "")
                        put("content", message.content)
                    }
                }
                message.role.equals("assistant", ignoreCase = true) -> {
                    flushToolResults()
                    output += buildJsonObject {
                        put("role", "assistant")
                        putJsonArray("content") {
                            if (message.content.isNotBlank()) {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", message.content)
                                })
                            }
                            message.toolCalls.forEach { call ->
                                add(buildJsonObject {
                                    put("type", "tool_use")
                                    put("id", call.id)
                                    put("name", call.name)
                                    put("input", call.argumentsJson)
                                })
                            }
                            if (message.content.isBlank() && message.toolCalls.isEmpty()) {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", "")
                                })
                            }
                        }
                    }
                }
                else -> {
                    flushToolResults()
                    output += buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", message.content)
                            })
                        }
                    }
                }
            }
        }
        flushToolResults()
        return output
    }

    private fun buildGeminiPayload(
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<AgentToolDefinition>
    ): JsonObject {
        val systemText = messages
            .filter { it.role.equals("system", ignoreCase = true) }
            .joinToString("\n\n") { it.content }
            .trim()

        return buildJsonObject {
            if (systemText.isNotEmpty()) {
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", systemText) })
                    }
                }
            }
            putJsonArray("contents") {
                geminiContents(messages).forEach { add(it) }
            }
            if (tools.isNotEmpty()) {
                putJsonArray("tools") {
                    add(buildJsonObject {
                        putJsonArray("functionDeclarations") {
                            tools.forEach { definition ->
                                add(buildJsonObject {
                                    put("name", definition.name)
                                    put("description", definition.description)
                                    put("parameters", geminiSchema(definition.parametersSchema))
                                })
                            }
                        }
                    })
                }
                putJsonObject("toolConfig") {
                    putJsonObject("functionCallingConfig") {
                        put("mode", "AUTO")
                    }
                }
            }
        }
    }

    private fun geminiContents(messages: List<LlmMessage>): List<JsonObject> {
        val output = mutableListOf<JsonObject>()
        val pendingToolParts = mutableListOf<JsonObject>()

        fun flushToolParts() {
            if (pendingToolParts.isEmpty()) return
            val parts = pendingToolParts.toList()
            pendingToolParts.clear()
            output += buildJsonObject {
                put("role", "user")
                putJsonArray("parts") { parts.forEach { add(it) } }
            }
        }

        messages.filterNot { it.role.equals("system", ignoreCase = true) }.forEach { message ->
            if (message.role.equals("tool", ignoreCase = true)) {
                pendingToolParts += buildJsonObject {
                    putJsonObject("functionResponse") {
                        put("name", message.name ?: "tool")
                        put("response", parseToolResponse(message.content))
                    }
                }
            } else {
                flushToolParts()
                output += geminiContent(message)
            }
        }
        flushToolParts()
        return output
    }

    private fun geminiContent(message: LlmMessage): JsonObject = if (message.role.equals("assistant", ignoreCase = true)) {
        buildJsonObject {
            put("role", "model")
            putJsonArray("parts") {
                if (message.content.isNotBlank()) {
                    add(buildJsonObject { put("text", message.content) })
                }
                message.toolCalls.forEach { call ->
                    add(buildJsonObject {
                        putJsonObject("functionCall") {
                            put("name", call.name)
                            put("args", call.argumentsJson)
                        }
                    })
                }
                if (message.content.isBlank() && message.toolCalls.isEmpty()) {
                    add(buildJsonObject { put("text", "") })
                }
            }
        }
    } else {
        buildJsonObject {
            put("role", "user")
            putJsonArray("parts") {
                add(buildJsonObject { put("text", message.content) })
            }
        }
    }

    private fun parseToolResponse(content: String): JsonObject =
        runCatching { DroidKitJson.json.parseToJsonElement(content).jsonObject }
            .getOrElse {
                buildJsonObject { put("result", content) }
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

    companion object {
        fun parseResponse(provider: LlmProviderType, responseBody: String): LlmCompletion {
            val root = DroidKitJson.json.parseToJsonElement(responseBody).jsonObject
            return when (provider) {
                LlmProviderType.OPENAI_COMPATIBLE -> parseOpenAiResponse(root)
                LlmProviderType.ANTHROPIC -> parseAnthropicResponse(root)
                LlmProviderType.GEMINI -> parseGeminiResponse(root)
            }
        }

        fun parseOpenAiResponse(responseBody: String): LlmCompletion =
            parseOpenAiResponse(DroidKitJson.json.parseToJsonElement(responseBody).jsonObject)

        fun parseAnthropicResponse(responseBody: String): LlmCompletion =
            parseAnthropicResponse(DroidKitJson.json.parseToJsonElement(responseBody).jsonObject)

        fun parseGeminiResponse(responseBody: String): LlmCompletion =
            parseGeminiResponse(DroidKitJson.json.parseToJsonElement(responseBody).jsonObject)

        private fun parseOpenAiResponse(root: JsonObject): LlmCompletion {
            val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
                ?: return LlmCompletion(text = "", rawResponse = root)
            val message = choice["message"] as? JsonObject ?: JsonObject(emptyMap())
            val text = extractOpenAiText(message["content"])
            val toolCalls = (message["tool_calls"] as? JsonArray).orEmpty().mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val function = obj["function"] as? JsonObject ?: return@mapNotNull null
                val name = function["name"].stringOrNull() ?: return@mapNotNull null
                val argsJson = parseArguments(function["arguments"])
                LlmToolCall(
                    id = obj["id"].stringOrNull() ?: "call_${UUID.randomUUID()}",
                    name = name,
                    arguments = jsonObjectToStringArguments(argsJson),
                    argumentsJson = argsJson
                )
            }
            return LlmCompletion(
                text = text,
                toolCalls = toolCalls,
                finishReason = choice["finish_reason"].stringOrNull(),
                rawResponse = root
            )
        }

        private fun extractOpenAiText(content: JsonElement?): String = when (content) {
            null, JsonNull -> ""
            is JsonPrimitive -> content.content
            is JsonArray -> content.mapNotNull { part ->
                (part as? JsonObject)?.get("text").stringOrNull()
            }.joinToString("\n")
            else -> content.toString()
        }

        private fun parseAnthropicResponse(root: JsonObject): LlmCompletion {
            val content = (root["content"] as? JsonArray).orEmpty()
            val textParts = mutableListOf<String>()
            val toolCalls = mutableListOf<LlmToolCall>()

            content.forEach { element ->
                val obj = element as? JsonObject ?: return@forEach
                when (obj["type"].stringOrNull()) {
                    "text" -> obj["text"].stringOrNull()?.let(textParts::add)
                    "tool_use" -> {
                        val input = obj["input"] as? JsonObject ?: JsonObject(emptyMap())
                        val name = obj["name"].stringOrNull()
                        if (!name.isNullOrBlank()) {
                            toolCalls += LlmToolCall(
                                id = obj["id"].stringOrNull() ?: "toolu_${UUID.randomUUID()}",
                                name = name,
                                arguments = jsonObjectToStringArguments(input),
                                argumentsJson = input
                            )
                        }
                    }
                }
            }

            return LlmCompletion(
                text = textParts.joinToString("\n"),
                toolCalls = toolCalls,
                finishReason = root["stop_reason"].stringOrNull(),
                rawResponse = root
            )
        }

        private fun parseGeminiResponse(root: JsonObject): LlmCompletion {
            val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
                ?: return LlmCompletion(text = "", rawResponse = root)
            val content = candidate["content"] as? JsonObject
            val parts = (content?.get("parts") as? JsonArray).orEmpty()
            val textParts = mutableListOf<String>()
            val toolCalls = mutableListOf<LlmToolCall>()

            parts.forEach { element ->
                val obj = element as? JsonObject ?: return@forEach
                obj["text"].stringOrNull()?.let(textParts::add)
                val functionCall = obj["functionCall"] as? JsonObject
                if (functionCall != null) {
                    val name = functionCall["name"].stringOrNull()
                    if (!name.isNullOrBlank()) {
                        val args = functionCall["args"] as? JsonObject ?: JsonObject(emptyMap())
                        toolCalls += LlmToolCall(
                            id = "gemini_${UUID.randomUUID()}",
                            name = name,
                            arguments = jsonObjectToStringArguments(args),
                            argumentsJson = args
                        )
                    }
                }
            }

            return LlmCompletion(
                text = textParts.joinToString("\n"),
                toolCalls = toolCalls,
                finishReason = candidate["finishReason"].stringOrNull(),
                rawResponse = root
            )
        }

        private fun parseArguments(element: JsonElement?): JsonObject = when (element) {
            null, JsonNull -> JsonObject(emptyMap())
            is JsonObject -> element
            is JsonPrimitive -> {
                if (element.isString) {
                    runCatching {
                        DroidKitJson.json.parseToJsonElement(element.content).jsonObject
                    }.getOrElse {
                        if (element.content.isBlank()) JsonObject(emptyMap()) else buildJsonObject { put("input", element.content) }
                    }
                } else {
                    buildJsonObject { put("value", element) }
                }
            }
            else -> buildJsonObject { put("value", element.toString()) }
        }

        private fun JsonElement?.stringOrNull(): String? =
            if (this == null || this == JsonNull) null else (this as? JsonPrimitive)?.content

        private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray(emptyList())
    }
}

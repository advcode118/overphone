package dev.droidkit.pocketharness.mcp

internal object ToolArgumentNormalizer {
    private val displayAliases = mapOf("display" to "displayId")
    private val packageAliases = mapOf(
        "package" to "packageName",
        "pkg" to "packageName"
    )

    private data class ToolSpec(
        val canonicalKeys: Set<String>,
        val aliases: Map<String, String> = emptyMap(),
        val rejectUnknownKeys: Boolean = false
    ) {
        val canonicalByNormalizedKey: Map<String, String> =
            canonicalKeys.associateBy { normalizeKey(it) }
        val aliasesByNormalizedKey: Map<String, String> =
            aliases.mapKeys { (alias, _) -> normalizeKey(alias) }
    }

    private fun spec(
        canonicalKeys: Set<String>,
        aliases: Map<String, String> = emptyMap(),
        rejectUnknownKeys: Boolean = false
    ) = ToolSpec(canonicalKeys, aliases + displayAliases, rejectUnknownKeys)

    private val toolSpecs = mapOf(
        "read_screen" to spec(
            setOf("displayId", "packageName"),
            aliases = packageAliases,
            rejectUnknownKeys = true
        ),
        "screen_diff" to spec(setOf("displayId")),
        "screenshot" to spec(setOf("displayId")),
        "tap" to spec(setOf("x", "y", "displayId")),
        "long_press" to spec(setOf("x", "y", "durationMs", "displayId")),
        "swipe" to spec(setOf("x1", "y1", "x2", "y2", "durationMs", "displayId")),
        "type_text" to spec(
            setOf("text", "displayId"),
            aliases = mapOf("value" to "text", "input" to "text")
        ),
        "press_key" to spec(
            setOf("key", "displayId"),
            aliases = mapOf("keyCode" to "key", "key_name" to "key")
        ),
        "open_app" to spec(
            setOf("packageName", "activityName", "displayId"),
            aliases = packageAliases + mapOf("activity" to "activityName"),
            rejectUnknownKeys = true
        ),
        "list_apps" to spec(setOf("includeSystem")),
        "get_setting" to spec(
            setOf("namespace", "key"),
            aliases = mapOf("type" to "namespace", "setting" to "key", "name" to "key")
        ),
        "set_setting" to spec(
            setOf("namespace", "key", "value"),
            aliases = mapOf("type" to "namespace", "setting" to "key", "name" to "key")
        ),
        "create_alarm" to spec(
            setOf("hour", "minute", "label", "enabled"),
            aliases = mapOf("message" to "label")
        ),
        "wait_for" to spec(
            setOf("text", "resourceId", "packageName", "timeoutMs", "displayId"),
            aliases = packageAliases + mapOf("id" to "resourceId"),
            rejectUnknownKeys = true
        ),
        "read_notifications" to spec(emptySet()),
        "act_on_notification" to spec(
            setOf("key", "action", "actionIndex", "replyText"),
            aliases = mapOf("reply" to "replyText", "text" to "replyText")
        ),
        "list_ghost_displays" to spec(emptySet()),
        "list_displays" to spec(emptySet()),
        "create_ghost_display" to spec(setOf("name", "width", "height", "dpi")),
        "create_display" to spec(setOf("name", "width", "height", "dpi")),
        "destroy_ghost_display" to spec(setOf("displayId")),
        "destroy_display" to spec(setOf("displayId")),
        "list_skills" to spec(emptySet()),
        "replay_skill" to spec(setOf("skillId", "displayId", "params")),
        "start_recording_skill" to spec(setOf("name", "description", "targetPackage")),
        "finish_recording_skill" to spec(setOf("parameterHints", "llmCallCount", "baselineLlmDurationMs")),
        "session_info" to spec(emptySet()),
        "await_approval" to spec(setOf("approvalId", "timeoutMs")),
        "send_sms" to spec(
            setOf("to", "message"),
            aliases = mapOf(
                "phoneNumber" to "to",
                "destination" to "to",
                "body" to "message",
                "text" to "message"
            )
        )
    )

    fun normalize(toolName: String, args: Map<String, String>): Map<String, String> {
        val spec = toolSpecs[toolName.trim().lowercase()] ?: return args
        if (args.isEmpty()) return args

        val normalized = linkedMapOf<String, String>()
        args.forEach { (rawKey, value) ->
            val canonicalKey = if (rawKey in spec.canonicalKeys) {
                rawKey
            } else {
                val normalizedKey = normalizeKey(rawKey)
                spec.aliasesByNormalizedKey[normalizedKey]
                    ?: spec.canonicalByNormalizedKey[normalizedKey]
            }

            if (canonicalKey == null) {
                require(!spec.rejectUnknownKeys) {
                    "Unknown argument '$rawKey' for $toolName"
                }
                normalized[rawKey] = value
                return@forEach
            }

            val existing = normalized[canonicalKey]
            require(existing == null || existing == value) {
                "Conflicting values for canonical argument '$canonicalKey'"
            }
            normalized[canonicalKey] = value
        }
        return normalized
    }

    private fun normalizeKey(raw: String): String = raw.lowercase().replace("_", "")
}

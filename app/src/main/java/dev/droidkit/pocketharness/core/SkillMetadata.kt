package dev.droidkit.pocketharness.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/**
 * Agent-safe skill catalog view: metadata only, never script bodies. Full skill scripts
 * embed literal typed arguments, selectors, and parameter examples recorded from other
 * sessions, so step templates and parameter examples are exposed only to the owner token
 * over REST; agents receive this redacted shape from both GET /api/skills and list_skills.
 */
fun skillMetadataJson(skill: SkillScript): JsonObject = buildJsonObject {
    put("id", skill.id)
    put("name", skill.name)
    put("description", skill.description)
    put("targetPackage", skill.targetPackage)
    put("skillVersion", skill.skillVersion)
    put("stepCount", skill.steps.size)
    put("parameterNames", JsonArray(skill.parameters.map { JsonPrimitive(it.name) }))
    put("stats", DroidKitJson.json.encodeToJsonElement(skill.stats))
    put("createdAtMs", skill.createdAtMs)
    put("updatedAtMs", skill.updatedAtMs)
}

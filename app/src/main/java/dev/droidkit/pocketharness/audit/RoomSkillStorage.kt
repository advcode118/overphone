package dev.droidkit.pocketharness.audit

import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.SkillScript
import dev.droidkit.pocketharness.core.SkillStorage
import kotlinx.serialization.encodeToString

class RoomSkillStorage(
    private val skillDao: SkillDao
) : SkillStorage {
    constructor(database: DroidKitDatabase) : this(database.skillDao())

    override suspend fun saveSkill(skill: SkillScript) {
        skillDao.upsert(skill.toEntity())
    }

    override suspend fun loadAllSkills(): List<SkillScript> =
        skillDao.getAll().map { entity -> entity.toSkillScript() }

    override suspend fun deleteSkillById(skillId: String) {
        skillDao.deleteById(skillId)
    }
}

fun SkillScript.toEntity(): SkillEntity = SkillEntity(
    id = id,
    name = name,
    targetPackage = targetPackage,
    skillVersion = skillVersion,
    updatedAtMs = updatedAtMs,
    jsonPayload = DroidKitJson.json.encodeToString(this)
)

fun SkillEntity.toSkillScript(): SkillScript =
    DroidKitJson.json.decodeFromString(jsonPayload)

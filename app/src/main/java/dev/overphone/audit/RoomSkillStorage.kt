package dev.overphone.audit

import dev.overphone.core.OverPhoneJson
import dev.overphone.core.SkillScript
import dev.overphone.core.SkillStorage
import kotlinx.serialization.encodeToString

class RoomSkillStorage(
    private val skillDao: SkillDao
) : SkillStorage {
    constructor(database: OverPhoneDatabase) : this(database.skillDao())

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
    jsonPayload = OverPhoneJson.json.encodeToString(this)
)

fun SkillEntity.toSkillScript(): SkillScript =
    OverPhoneJson.json.decodeFromString(jsonPayload)

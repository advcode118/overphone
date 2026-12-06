package dev.droidkit.pocketharness.audit

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "skills")
data class SkillEntity(
    @PrimaryKey
    val id: String,
    val name: String,
    val targetPackage: String,
    val skillVersion: Int,
    val updatedAtMs: Long,
    val jsonPayload: String
)

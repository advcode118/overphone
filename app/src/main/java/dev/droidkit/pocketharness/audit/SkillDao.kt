package dev.droidkit.pocketharness.audit

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface SkillDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SkillEntity)

    @Query("SELECT * FROM skills ORDER BY updatedAtMs DESC")
    suspend fun getAll(): List<SkillEntity>

    @Query("SELECT * FROM skills WHERE id = :skillId LIMIT 1")
    suspend fun getById(skillId: String): SkillEntity?

    @Query("DELETE FROM skills WHERE id = :skillId")
    suspend fun deleteById(skillId: String): Int
}

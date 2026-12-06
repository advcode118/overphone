package dev.droidkit.pocketharness.audit

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AuditDao {
    @Insert
    suspend fun insert(entity: AuditEntity): Long

    @Query("SELECT * FROM audit_entries ORDER BY id DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<AuditEntity>

    @Query("SELECT * FROM audit_entries ORDER BY id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<AuditEntity>>

    @Query("SELECT * FROM audit_entries WHERE sessionId = :sessionId ORDER BY id ASC")
    suspend fun getBySession(sessionId: String): List<AuditEntity>

    @Query("SELECT * FROM audit_entries ORDER BY id ASC")
    suspend fun getAllOrdered(): List<AuditEntity>

    @Query("SELECT * FROM audit_entries ORDER BY id DESC LIMIT 1")
    suspend fun getLastEntry(): AuditEntity?

    @Query("SELECT COUNT(*) FROM audit_entries")
    suspend fun getCount(): Int

    @Query("SELECT COUNT(*) FROM audit_entries WHERE hashVersion = :hashVersion")
    suspend fun getCountByHashVersion(hashVersion: Int): Int

    @Query("SELECT DISTINCT sessionId FROM audit_entries ORDER BY sessionId ASC")
    suspend fun getDistinctSessionIds(): List<String>
}

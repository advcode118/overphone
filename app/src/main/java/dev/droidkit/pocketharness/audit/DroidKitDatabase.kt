package dev.droidkit.pocketharness.audit

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [AuditEntity::class, SkillEntity::class],
    version = 1,
    exportSchema = true
)
abstract class DroidKitDatabase : RoomDatabase() {
    abstract fun auditDao(): AuditDao
    abstract fun skillDao(): SkillDao

    companion object {
        private const val DATABASE_NAME = "droidkit.db"

        @Volatile
        private var instance: DroidKitDatabase? = null

        @JvmStatic
        fun create(context: Context): DroidKitDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                DroidKitDatabase::class.java,
                DATABASE_NAME
            ).build().also { database ->
                instance = database
            }
        }
    }
}

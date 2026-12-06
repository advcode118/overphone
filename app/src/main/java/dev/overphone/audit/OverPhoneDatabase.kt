package dev.overphone.audit

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [AuditEntity::class, SkillEntity::class],
    version = 2,
    exportSchema = true
)
abstract class OverPhoneDatabase : RoomDatabase() {
    abstract fun auditDao(): AuditDao
    abstract fun skillDao(): SkillDao

    companion object {
        private const val DATABASE_NAME = "overphone.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE audit_entries ADD COLUMN beforeScreenshotSha256 TEXT")
                db.execSQL("ALTER TABLE audit_entries ADD COLUMN afterScreenshotSha256 TEXT")
                db.execSQL("ALTER TABLE audit_entries ADD COLUMN hashVersion INTEGER NOT NULL DEFAULT 1")
            }
        }

        @Volatile
        private var instance: OverPhoneDatabase? = null

        @JvmStatic
        fun create(context: Context): OverPhoneDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                OverPhoneDatabase::class.java,
                DATABASE_NAME
            ).addMigrations(MIGRATION_1_2).build().also { database ->
                instance = database
            }
        }
    }
}

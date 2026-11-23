package com.stambulo.tracker.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [PendingLocationEntity::class, DiagnosticEventEntity::class],
    version = 2,
    exportSchema = false
)
abstract class TrackerDatabase : RoomDatabase() {

    abstract fun pendingLocationDao(): PendingLocationDao
    abstract fun diagnosticEventDao(): DiagnosticEventDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """CREATE TABLE IF NOT EXISTS `diagnostic_events` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `elapsedRealtime` INTEGER NOT NULL,
                        `category` TEXT NOT NULL,
                        `event` TEXT NOT NULL,
                        `details` TEXT NOT NULL
                    )""".trimIndent()
                )
            }
        }

        @Volatile
        private var INSTANCE: TrackerDatabase? = null

        fun getInstance(context: Context): TrackerDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    TrackerDatabase::class.java,
                    "tracker.db"
                ).addMigrations(MIGRATION_1_2).build().also {
                    INSTANCE = it
                }
            }
        }
    }
}

package com.stambulo.tracker.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [DiagnosticEventEntity::class, QueuedLocation::class],
    version = 4,
    exportSchema = true,
)
abstract class TrackerDatabase : RoomDatabase() {
    abstract fun diagnosticEventDao(): DiagnosticEventDao

    abstract fun locationQueueDao(): LocationQueueDao

    companion object {
        @Volatile
        private var INSTANCE: TrackerDatabase? = null

        fun getInstance(context: Context): TrackerDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room
                    .databaseBuilder(
                        context.applicationContext,
                        TrackerDatabase::class.java,
                        "tracker.db",
                    ).build()
                    .also {
                        INSTANCE = it
                    }
            }
    }
}

package com.stambulo.tracker.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface DiagnosticEventDao {
    @Insert
    suspend fun insert(event: DiagnosticEventEntity)

    @Query("DELETE FROM diagnostic_events WHERE id NOT IN (SELECT id FROM diagnostic_events ORDER BY id DESC LIMIT :limit)")
    suspend fun trimTo(limit: Int)

    @Query("SELECT * FROM diagnostic_events ORDER BY id DESC LIMIT :limit")
    suspend fun latest(limit: Int): List<DiagnosticEventEntity>

    @Transaction
    suspend fun insertAndTrim(event: DiagnosticEventEntity, limit: Int = 1_000) {
        insert(event)
        trimTo(limit)
    }
}

package com.stambulo.tracker.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction

@Dao
abstract class DiagnosticEventDao {
    @Insert
    protected abstract suspend fun insertRaw(event: DiagnosticEventEntity)

    @Query("DELETE FROM diagnostic_events WHERE id NOT IN " +
        "(SELECT id FROM diagnostic_events ORDER BY id DESC LIMIT :limit)")
    protected abstract suspend fun trimTo(limit: Int)

    @Query("SELECT * FROM diagnostic_events ORDER BY id DESC LIMIT :limit")
    abstract suspend fun latest(limit: Int): List<DiagnosticEventEntity>

    @Transaction
    open suspend fun insert(event: DiagnosticEventEntity) {
        insertRaw(event)
        trimTo(MAX_EVENTS)
    }

    @Transaction
    open suspend fun insertAndTrim(
        event: DiagnosticEventEntity,
        limit: Int = MAX_EVENTS,
    ) {
        insertRaw(event)
        trimTo(minOf(limit, MAX_EVENTS))
    }

    companion object {
        private const val MAX_EVENTS = 1_000
    }
}

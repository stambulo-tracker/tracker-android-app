package com.stambulo.tracker.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction

data class SyncApplyCounts(
    val acknowledgedDeleted: Int,
    val expiredDeleted: Int,
)

/** Persist first; the caller may only send a point after insert returns successfully. */
@Dao
// Queue operations share one transaction boundary; splitting the DAO would obscure atomic updates.
@Suppress("TooManyFunctions")
abstract class LocationQueueDao {
    @Insert
    abstract suspend fun insert(point: QueuedLocation)

    @Query("SELECT * FROM location_queue WHERE rejectionReason IS NULL " +
        "ORDER BY measuredAtMicros ASC, id ASC LIMIT :limit")
    protected abstract suspend fun selectBatch(limit: Int): List<QueuedLocation>

    suspend fun batch(limit: Int = MAX_BATCH): List<QueuedLocation> {
        require(limit in 1..MAX_BATCH)
        return selectBatch(limit)
    }

    @Query("SELECT * FROM location_queue WHERE rejectionReason IS NULL AND measuredAtMicros >= :cutoff " +
        "AND (:afterTime IS NULL OR measuredAtMicros > :afterTime OR " +
        "(measuredAtMicros = :afterTime AND id > :afterId)) AND " +
        "(measuredAtMicros < :upperTime OR (measuredAtMicros = :upperTime AND id <= :upperId)) " +
        "ORDER BY measuredAtMicros, id LIMIT :limit")
    abstract suspend fun batchAfter(
        cutoff: Long, afterTime: Long?, afterId: String?, upperTime: Long, upperId: String, limit: Int,
    ): List<QueuedLocation>

    @Query("SELECT * FROM location_queue WHERE rejectionReason IS NULL AND measuredAtMicros >= :cutoff " +
        "ORDER BY measuredAtMicros DESC, id DESC LIMIT 1")
    abstract suspend fun lastEligible(cutoff: Long): QueuedLocation?

    @Query("DELETE FROM location_queue WHERE id IN (:ids)")
    protected abstract suspend fun deleteIds(ids: List<String>): Int

    @Transaction
    open suspend fun deleteAcknowledged(ids: Set<String>): Int =
        ids.toList().chunked(MAX_BATCH).sumOf {
            deleteIds(it)
        }

    @Query("UPDATE location_queue SET rejectionReason = :reason WHERE id = :id AND rejectionReason IS NULL")
    protected abstract suspend fun quarantinePoint(
        id: String,
        reason: String,
    ): Int

    @Query("SELECT * FROM location_queue WHERE rejectionReason IS NOT NULL ORDER BY measuredAtMicros, id LIMIT :limit")
    abstract suspend fun rejected(limit: Int): List<QueuedLocation>

    @Query("UPDATE location_queue SET rejectionReason = NULL WHERE id = :id")
    abstract suspend fun retryRejected(id: String): Int

    @Query("SELECT COUNT(*) FROM location_queue WHERE measuredAtMicros < :cutoffMicros")
    protected abstract suspend fun countExpired(cutoffMicros: Long): Int

    @Query("DELETE FROM location_queue WHERE measuredAtMicros < :cutoffMicros")
    protected abstract suspend fun deleteExpired(cutoffMicros: Long): Int

    @Insert
    protected abstract suspend fun record(event: DiagnosticEventEntity)

    @Query("DELETE FROM diagnostic_events WHERE id NOT IN " +
        "(SELECT id FROM diagnostic_events ORDER BY id DESC LIMIT 1000)")
    protected abstract suspend fun trimDiagnostics()

    private suspend fun recordBounded(event: DiagnosticEventEntity) {
        record(event)
        trimDiagnostics()
    }

    @Transaction
    open suspend fun applySyncResult(
        acknowledged: Set<String>,
        expired: Set<String>,
        quarantined: Map<String, String>,
        nowMillis: Long,
        elapsedMillis: Long,
    ): SyncApplyCounts {
        val confirmed = deleteAcknowledged(acknowledged)
        val removed = deleteAcknowledged(expired)
        if (removed > 0) {
            recordBounded(
                DiagnosticEventEntity(
                    timestamp = nowMillis,
                    elapsedRealtime = elapsedMillis,
                    category = "QUEUE_V2",
                    event = "SERVER_EXPIRED",
                    details = "count=$removed",
                ),
            )
        }
        quarantined.forEach { (id, reason) -> quarantine(id, reason, nowMillis, elapsedMillis) }
        return SyncApplyCounts(confirmed, removed)
    }

    @Transaction
    open suspend fun quarantine(
        id: String,
        reason: String,
        nowMillis: Long,
        elapsedMillis: Long,
    ): Boolean {
        require(reason.isNotBlank() && reason.length <= MAX_REASON_LENGTH)
        val changed = quarantinePoint(id, reason) == 1
        if (changed) {
            recordBounded(
                DiagnosticEventEntity(
                    timestamp = nowMillis,
                    elapsedRealtime = elapsedMillis,
                    category = "QUEUE_V2",
                    event = "REJECTED",
                    details = "reason=$reason",
                ),
            )
        }
        return changed
    }

    /** A point exactly 30 days old is retained. The caller supplies an injectable wall clock. */
    @Transaction
    open suspend fun pruneExpired(
        nowMicros: Long,
        nowMillis: Long,
        elapsedMillis: Long,
    ): Int {
        val cutoffMicros = cutoffMicros(nowMicros)
        val count = countExpired(cutoffMicros)
        if (count > 0) {
            deleteExpired(cutoffMicros)
            recordBounded(
                DiagnosticEventEntity(
                    timestamp = nowMillis,
                    elapsedRealtime = elapsedMillis,
                    category = "QUEUE_V2",
                    event = "EXPIRED",
                    details = "count=$count",
                ),
            )
        }
        return count
    }

    companion object {
        private const val MAX_REASON_LENGTH = 200
        const val MAX_BATCH = 500
        const val RETENTION_MICROS = 30L * 24 * 60 * 60 * 1_000_000

        fun cutoffMicros(nowMicros: Long): Long = Math.subtractExact(nowMicros, RETENTION_MICROS)
    }
}

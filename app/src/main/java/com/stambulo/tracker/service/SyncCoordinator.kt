package com.stambulo.tracker.service

import android.os.SystemClock
import com.stambulo.tracker.data.local.LocationQueueDao
import com.stambulo.tracker.data.local.QueuedLocation
import com.stambulo.tracker.network.RejectionKind
import com.stambulo.tracker.network.SyncClient
import com.stambulo.tracker.network.SyncOutcome
import com.stambulo.tracker.network.SyncPoint
import com.stambulo.tracker.network.SyncRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

data class SyncDeviceState(
    val deviceId: String,
    val defaultName: String,
    val batteryLevel: Int?,
)

sealed interface SyncCycleResult {
    data object Complete : SyncCycleResult

    data object Deferred : SyncCycleResult

    data class Failed(
        val outcome: SyncOutcome,
    ) : SyncCycleResult

    data class LocalFailure(val cause: Exception) : SyncCycleResult
}

/** Call again on network recovery; this class does not schedule background work. */
class SyncCoordinator(
    private val queue: LocationQueueDao,
    private val client: SyncClient,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime,
    private val onEvent: (String, String) -> Unit = { _, _ -> },
) {
    suspend fun sync(state: SyncDeviceState): SyncCycleResult = sync(state, sendWhenEmpty = true)

    internal suspend fun syncPending(state: SyncDeviceState): SyncCycleResult =
        sync(state, sendWhenEmpty = false)

    // Keep the bounded pagination and its cursor together; encoding failures may contain sensitive data.
    @Suppress("SwallowedException", "TooGenericExceptionCaught", "CyclomaticComplexMethod", "LongMethod")
    private suspend fun sync(
        state: SyncDeviceState,
        sendWhenEmpty: Boolean,
    ): SyncCycleResult =
        processLock.withLock {
            val now = nowMillis()
            val nowMicros = Math.multiplyExact(now, MICROS_PER_MILLI)
            val cutoff = LocationQueueDao.cutoffMicros(nowMicros)
            val cleanupFailure = try {
                queue.pruneExpired(nowMicros, now, elapsedMillis())
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onEvent("CLEANUP_FAILED", "error=${e.javaClass.simpleName}")
                e
            }
            val upper = queue.lastEligible(cutoff)
            var cursor: QueuedLocation? = null
            var sent = false
            var deferred = false
            val base = SyncRequest(state.deviceId, state.defaultName, state.batteryLevel)
            while (true) {
                val queued = if (upper == null) emptyList() else queue.batchAfter(
                    cutoff, cursor?.measuredAtMicros, cursor?.id, upper.measuredAtMicros, upper.id,
                    LocationQueueDao.MAX_BATCH,
                )
                if (queued.isEmpty() && (sent || !sendWhenEmpty)) {
                    return@withLock when {
                        cleanupFailure != null -> SyncCycleResult.LocalFailure(cleanupFailure)
                        deferred -> SyncCycleResult.Deferred
                        else -> SyncCycleResult.Complete
                    }
                }
                val valid = validEntries(queued)
                if (queued.isNotEmpty() && valid.isEmpty()) {
                    cursor = queued.last()
                    continue
                }
                val points = valid.map { it.toPoint() }
                val count =
                    try {
                        fittingCount(base, points)
                    } catch (e: IllegalArgumentException) {
                        return@withLock SyncCycleResult.Failed(
                            SyncOutcome.InvalidRequest("Request cannot be serialized"),
                        )
                    }
                if (count < 0 || (points.isNotEmpty() && count == 0)) {
                    return@withLock SyncCycleResult.Failed(SyncOutcome.InvalidRequest("Request exceeds 1 MiB"))
                }
                val outcome = sendBatch(base.copy(locations = points.take(count)))
                if (outcome !is SyncOutcome.Success) return@withLock SyncCycleResult.Failed(outcome)
                sent = true
                if (outcome.rejected.values.any { it.kind == RejectionKind.FUTURE_TIMESTAMP ||
                        it.kind == RejectionKind.UNKNOWN
                    }) deferred = true
                if (points.isEmpty()) {
                    return@withLock if (cleanupFailure != null) SyncCycleResult.LocalFailure(cleanupFailure)
                    else if (deferred) SyncCycleResult.Deferred else SyncCycleResult.Complete
                }
                cursor = if (count < valid.size) valid[count - 1] else queued.last()
            }
            @Suppress("UNREACHABLE_CODE")
            SyncCycleResult.Complete
        }

    private suspend fun validEntries(entries: List<QueuedLocation>): List<QueuedLocation> {
        val valid = mutableListOf<QueuedLocation>()
        for (entry in entries) {
            val reason = localRejection(entry)
            if (reason == null) valid.add(entry) else {
                queue.quarantine(entry.id, reason, nowMillis(), elapsedMillis())
                onEvent("LOCAL_REJECTED", "reason=$reason")
            }
        }
        return valid
    }

    private suspend fun sendBatch(request: SyncRequest): SyncOutcome {
        val batchId = UUID.randomUUID().toString()
        onEvent("HTTP_START", "batch=$batchId count=${request.locations.size}")
        val outcome = client.sync(request)
        val status = if (outcome is SyncOutcome.HttpError) " status=${outcome.status}" else ""
        onEvent("HTTP_END", "batch=$batchId outcome=${outcome.javaClass.simpleName}$status")
        if (outcome is SyncOutcome.Success) applyResult(outcome, batchId)
        return outcome
    }

    private suspend fun applyResult(outcome: SyncOutcome.Success, batchId: String) {
        onEvent("ACK_RECEIVED", "batch=$batchId acknowledged=${outcome.acknowledged.size} " +
            "rejected=${outcome.rejected.size}")
        val expired = outcome.rejected.filterValues { it.kind == RejectionKind.EXPIRED }.keys
        val permanent = outcome.rejected.filterValues {
            it.kind != RejectionKind.EXPIRED && it.kind != RejectionKind.FUTURE_TIMESTAMP &&
                it.kind != RejectionKind.UNKNOWN
        }.mapValues { it.value.kind.name.lowercase() }
        val applied = queue.applySyncResult(outcome.acknowledged, expired, permanent, nowMillis(), elapsedMillis())
        onEvent("ACK_APPLIED", "batch=$batchId deleted=${applied.acknowledgedDeleted} " +
            "expired=${applied.expiredDeleted}")
    }

    private fun fittingCount(
        base: SyncRequest,
        points: List<SyncPoint>,
    ): Int {
        if (client.payloadSize(base) > MAX_BYTES) return -1
        var low = 0
        var high = points.size
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (client.payloadSize(base.copy(locations = points.take(middle))) <= MAX_BYTES) {
                low = middle
            } else {
                high = middle - 1
            }
        }
        return low
    }

    private fun QueuedLocation.toPoint() = SyncPoint(id, latitude, longitude, accuracy, measuredAt())

    private fun localRejection(point: QueuedLocation): String? {
        val canonical = try {
            UUID.fromString(point.id).toString() == point.id
        } catch (_: IllegalArgumentException) {
            false
        }
        return when {
            !canonical -> "invalid_id"
            !point.latitude.isFinite() || point.latitude !in -MAX_LATITUDE..MAX_LATITUDE -> "invalid_coordinates"
            !point.longitude.isFinite() || point.longitude !in -MAX_LONGITUDE..MAX_LONGITUDE -> "invalid_coordinates"
            point.accuracy != null && (!point.accuracy.isFinite() || point.accuracy < 0) -> "invalid_accuracy"
            else -> null
        }
    }

    private companion object {
        const val MAX_BYTES = 1_048_576
        const val MAX_LATITUDE = 90.0
        const val MAX_LONGITUDE = 180.0
        val processLock = Mutex()
    }
}

package com.stambulo.tracker.service

import com.stambulo.tracker.data.local.QueuedLocation
import com.stambulo.tracker.location.FreshLocationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant

internal const val MICROS_PER_MILLI = 1_000L

enum class TrackingCycleStage { DEVICE_STATE, LOCATION, PERSIST, SYNC, CLEANUP }

sealed interface TrackingCycleResult {
    data class Completed(
        val location: FreshLocationResult,
        val queuedId: String?,
        val sync: SyncCycleResult,
        val expiredCount: Int,
    ) : TrackingCycleResult

    data class Failed(
        val stage: TrackingCycleStage,
        val cause: Exception,
        val location: FreshLocationResult? = null,
        val queuedId: String? = null,
        val sync: SyncCycleResult? = null,
        val syncFailure: Exception? = null,
        val cleanupFailure: Exception? = null,
    ) : TrackingCycleResult
}

/** Runs only when invoked. The process-wide lock covers all instances of this cycle. */
class TrackingCycle(
    private val deviceState: () -> SyncDeviceState,
    private val location: (suspend () -> FreshLocationResult)? = null,
    private val persist: suspend (QueuedLocation) -> Unit,
    private val synchronize: suspend (SyncDeviceState) -> SyncCycleResult,
    private val cleanup: suspend () -> Int,
    private val onPersistFailure: (Exception) -> Unit = {},
) {
    // Keep the ordered cycle and its failure precedence together at this exception boundary.
    @Suppress("TooGenericExceptionCaught", "LongMethod")
    suspend fun run(update: FreshLocationResult.Success? = null): TrackingCycleResult =
        cycleLock.withLock {
            var stage = TrackingCycleStage.DEVICE_STATE
            var locationResult: FreshLocationResult? = null
            var queuedId: String? = null
            var syncResult: SyncCycleResult? = null
            var persistFailure: Exception? = null
            try {
                currentCoroutineContext().ensureActive()
                val state = deviceState()
                stage = TrackingCycleStage.LOCATION
                val measurement = update ?: checkNotNull(location).invoke()
                locationResult = measurement
                currentCoroutineContext().ensureActive()
                if (measurement is FreshLocationResult.Success) {
                    stage = TrackingCycleStage.PERSIST
                    val point = measurement.toQueuedLocation()
                    try {
                        persist(point)
                        queuedId = point.id
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        persistFailure = e
                        onPersistFailure(e)
                    }
                }
                currentCoroutineContext().ensureActive()
                stage = TrackingCycleStage.SYNC
                syncResult = try {
                    synchronize(state)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (persistFailure != null) {
                        return@withLock TrackingCycleResult.Failed(
                            TrackingCycleStage.PERSIST, persistFailure, measurement, syncFailure = e,
                        )
                    }
                    throw e
                }
                currentCoroutineContext().ensureActive()
                stage = TrackingCycleStage.CLEANUP
                val expiredCount = cleanup()
                if (persistFailure != null) {
                    TrackingCycleResult.Failed(
                        TrackingCycleStage.PERSIST, persistFailure, measurement, sync = syncResult,
                    )
                } else {
                    TrackingCycleResult.Completed(measurement, queuedId, syncResult, expiredCount)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (persistFailure != null) {
                    TrackingCycleResult.Failed(
                        TrackingCycleStage.PERSIST, persistFailure, locationResult, queuedId, syncResult,
                        cleanupFailure = e,
                    )
                } else {
                    TrackingCycleResult.Failed(stage, e, locationResult, queuedId, syncResult)
                }
            }
        }

    private fun FreshLocationResult.Success.toQueuedLocation(): QueuedLocation =
        QueuedLocation.create(
            fix.latitude, fix.longitude, fix.accuracy, Instant.ofEpochMilli(fix.measuredAtMillis),
        )

    companion object {
        private val cycleLock = Mutex()
    }
}

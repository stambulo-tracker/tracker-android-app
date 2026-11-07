package com.stambulo.tracker.service

import com.stambulo.tracker.model.LocationPoint
import com.stambulo.tracker.model.TrackingMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal interface LastLocationStore {
    fun read(): LocationPoint?
    fun save(point: LocationPoint)
}

/** Confined to one dispatcher, including callbacks from the location provider. */
internal class LocationStartScheduler(
    scope: CoroutineScope,
    private val store: LastLocationStore,
    private val now: () -> Long,
    private val subscribe: suspend (Long, (LocationPoint) -> Unit) -> Unit,
    private val onLocation: (LocationPoint) -> Unit,
    private val onFailure: (Exception) -> Unit
) {
    private val commands = Channel<TrackingMode>(Channel.UNLIMITED)
    private var generation = 0L
    private var lastPoint = store.read()?.takeIf { it.timestamp in 1..now() }

    init {
        scope.launch {
            var mode = TrackingMode.IDLE
            var updates: Job? = null
            try {
                for (requestedMode in commands) {
                    if (requestedMode == mode && (mode == TrackingMode.IDLE || updates?.isActive == true)) continue
                    generation++
                    updates?.cancelAndJoin()
                    val previousInterval = trackingIntervalFor(mode)
                    mode = requestedMode
                    trackingIntervalFor(mode)?.let { interval ->
                        val requestGeneration = generation
                        val refreshImmediately = previousInterval != null && interval < previousInterval
                        updates = launch { runSubscription(interval, requestGeneration, refreshImmediately) }
                    }
                }
            } finally {
                generation++
                updates?.cancelAndJoin()
            }
        }
    }

    fun setMode(mode: TrackingMode) {
        commands.trySend(mode)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runSubscription(interval: Long, requestGeneration: Long, refreshImmediately: Boolean) {
        try {
            if (!refreshImmediately) {
                delay(firstLocationDelay(now(), lastPoint?.timestamp, interval))
            }
            subscribe(interval) { point -> acceptPoint(requestGeneration, point) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onFailure(e)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun acceptPoint(requestGeneration: Long, point: LocationPoint) {
        if (requestGeneration != generation || point.timestamp <= 0) return
        val previousTimestamp = lastPoint?.timestamp
        if (previousTimestamp != null && point.timestamp <= previousTimestamp) return
        try {
            store.save(point)
            lastPoint = point
            onLocation(point)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onFailure(e)
        }
    }
}

internal fun firstLocationDelay(now: Long, timestamp: Long?, interval: Long): Long {
    // A missing, invalid or future timestamp must not postpone the first measurement.
    if (timestamp == null || timestamp <= 0 || timestamp > now) return 0
    val age = now - timestamp
    return if (age >= interval) 0 else interval - age
}

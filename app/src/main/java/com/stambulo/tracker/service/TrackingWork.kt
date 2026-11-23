package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackingMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun applyTrackingMode(
    mode: TrackingMode,
    stopLocationUpdates: () -> Unit,
    startLocationUpdates: (TrackingMode) -> Unit
) {
    if (mode == TrackingMode.IDLE) {
        stopLocationUpdates()
    } else {
        startLocationUpdates(mode)
    }
}

@Suppress("TooGenericExceptionCaught")
internal fun CoroutineScope.launchHeartbeatLoop(
    nowMillis: () -> Long,
    sendHeartbeat: suspend () -> Unit,
    onFailure: (Exception) -> Unit,
    networkRecovery: NetworkRecoverySource = NetworkRecoverySource { AutoCloseable {} },
    onRecoveryChanged: (Boolean) -> Unit = {},
    onAttempt: (Boolean, Long) -> Unit = { _, _ -> },
    onWaitCompleted: (Long, Long) -> Unit = { _, _ -> }
) = launch {
    val policy = HeartbeatRetryPolicy(nowMillis)
    val requests = Channel<Unit>(Channel.CONFLATED)
    val wakeup = HeartbeatWakeup(requests, nowMillis)
    var registration: AutoCloseable? = null
    try {
        registration = networkRecovery.subscribe { requests.trySend(Unit) }
        while (isActive) {
            onAttempt(policy.isRecovering, nowMillis())
            val wasRecovering = policy.isRecovering
            try {
                sendHeartbeat()
                policy.succeeded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                policy.failed()
                onFailure(e)
            }
            if (wasRecovering != policy.isRecovering) onRecoveryChanged(policy.isRecovering)

            val plannedDelay = policy.nextDelayMillis()
            val waitStarted = nowMillis()
            wakeup.awaitNext(plannedDelay)
            onWaitCompleted(plannedDelay, (nowMillis() - waitStarted).coerceAtLeast(0))
        }
    } finally {
        requests.close()
        registration?.close()
    }
}

private class HeartbeatWakeup(
    private val requests: Channel<Unit>,
    private val nowMillis: () -> Long
) {
    private var lastNetworkAttemptAt: Long? = null

    suspend fun awaitNext(intervalMillis: Long) {
        val deadline = nowMillis() + intervalMillis
        val requested = withTimeoutOrNull(intervalMillis) { requests.receive(); true } ?: false
        if (!requested) return
        val cooldown = lastNetworkAttemptAt?.let { NETWORK_REQUEST_COOLDOWN_MILLIS - (nowMillis() - it) } ?: 0L
        if (cooldown > 0) delay(minOf(cooldown, (deadline - nowMillis()).coerceAtLeast(0)))
        // This next attempt serves all signals received during a send or the cooldown.
        requests.tryReceive()
        lastNetworkAttemptAt = nowMillis()
    }

    private companion object {
        const val NETWORK_REQUEST_COOLDOWN_MILLIS = 5_000L
    }
}

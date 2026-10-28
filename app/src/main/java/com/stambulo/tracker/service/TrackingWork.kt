package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackingMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
    intervalMillis: Long,
    sendHeartbeat: suspend () -> Unit,
    onFailure: (Exception) -> Unit
) = launch {
    while (isActive) {
        try {
            sendHeartbeat()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onFailure(e)
        }
        delay(intervalMillis)
    }
}

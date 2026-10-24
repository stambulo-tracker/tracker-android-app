package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackingMode

internal fun trackingIntervalFor(mode: TrackingMode): Long? {
    return when (mode) {
        TrackingMode.IDLE -> null
        TrackingMode.COARSE -> COARSE_INTERVAL_MILLIS
        TrackingMode.MEDIUM -> MEDIUM_INTERVAL_MILLIS
        TrackingMode.PRECISE -> PRECISE_INTERVAL_MILLIS
    }
}

private const val COARSE_INTERVAL_MILLIS = 30 * 60 * 1000L
private const val MEDIUM_INTERVAL_MILLIS = 5 * 60 * 1000L
private const val PRECISE_INTERVAL_MILLIS = 30 * 1000L

package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackingMode

internal fun trackingIntervalFor(mode: TrackingMode): Long? {
    return when (mode) {
        TrackingMode.IDLE -> null
        TrackingMode.COARSE -> 10 * 60 * 1000L
        TrackingMode.MEDIUM -> 5 * 60 * 1000L
        TrackingMode.PRECISE -> 60 * 1000L
    }
}

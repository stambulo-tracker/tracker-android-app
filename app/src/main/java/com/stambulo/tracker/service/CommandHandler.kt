package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackingMode

class CommandHandler {
    fun mapTrackingMode(type: String): TrackingMode? {
        return when (type) {
            "COARSE" -> TrackingMode.COARSE
            "MEDIUM" -> TrackingMode.MEDIUM
            "PRECISE" -> TrackingMode.PRECISE
            "STOP" -> TrackingMode.IDLE
            else -> null
        }
    }

}

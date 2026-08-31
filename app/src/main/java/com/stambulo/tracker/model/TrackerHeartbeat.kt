package com.stambulo.tracker.model

import kotlinx.serialization.Serializable

@Serializable
data class TrackerHeartbeat(
    val deviceId: String,
    val name: String,
    val batteryLevel: Int? = null,
    val appVersion: String? = null
)

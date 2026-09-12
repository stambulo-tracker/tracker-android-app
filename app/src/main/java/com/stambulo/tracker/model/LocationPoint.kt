package com.stambulo.tracker.model

import kotlinx.serialization.Serializable

@Serializable
data class LocationPoint(
    val deviceId: String,
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float? = null,
    val timestamp: Long
)

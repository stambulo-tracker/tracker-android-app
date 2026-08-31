package com.stambulo.tracker.model

import kotlinx.serialization.Serializable

@Serializable
data class TrackerCommand(
    val id: Long,
    val deviceId: String,
    val type: String,
    val status: String,
    val createdAt: Long,
    val deliveredAt: Long? = null,
    val executedAt: Long? = null
)

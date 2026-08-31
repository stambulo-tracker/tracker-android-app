package com.stambulo.tracker.model

import kotlinx.serialization.Serializable

@Serializable
data class CommandAck(
    val commandId: Long,
    val success: Boolean
)

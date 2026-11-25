package com.stambulo.tracker.network

import kotlinx.serialization.Serializable

@Serializable
data class SyncPoint(
    val id: String,
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float? = null,
    val measuredAt: String,
)

@Serializable
data class SyncRequest(
    val deviceId: String,
    val defaultName: String,
    val batteryLevel: Int? = null,
    val locations: List<SyncPoint> = emptyList(),
)

@Serializable
data class SyncResponse(
    val acknowledged: List<String>,
    val rejected: Map<String, String>,
)

enum class RejectionKind {
    EXPIRED,
    FUTURE_TIMESTAMP,
    ID_CONFLICT,
    BATCH_ID_CONFLICT,
    INVALID_ID,
    INVALID_MEASURED_AT,
    INVALID_TIMESTAMP_PRECISION,
    INVALID_COORDINATES,
    INVALID_ACCURACY,
    UNKNOWN,
}

data class SyncRejection(
    val reason: String,
    val kind: RejectionKind,
) {
    companion object {
        fun from(reason: String): SyncRejection =
            SyncRejection(
                reason,
                RejectionKind.entries.firstOrNull { it != RejectionKind.UNKNOWN && it.name.lowercase() == reason }
                    ?: RejectionKind.UNKNOWN,
            )
    }
}

sealed interface SyncOutcome {
    data class Success(
        val acknowledged: Set<String>,
        val rejected: Map<String, SyncRejection>,
    ) : SyncOutcome

    data class InvalidRequest(
        val reason: String,
    ) : SyncOutcome

    data class HttpError(
        val status: Int,
    ) : SyncOutcome

    data class NetworkError(
        val cause: Exception,
    ) : SyncOutcome

    data class Timeout(
        val cause: Exception,
    ) : SyncOutcome

    data class InvalidResponse(
        val reason: String,
    ) : SyncOutcome
}

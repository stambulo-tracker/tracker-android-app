package com.stambulo.tracker.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.time.Instant
import java.util.UUID

@Entity(
    tableName = "location_queue",
    indices = [Index(value = ["rejectionReason", "measuredAtMicros", "id"])],
)
data class QueuedLocation(
    @PrimaryKey val id: String,
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float?,
    val measuredAtMicros: Long,
    // Null is eligible for sending; non-null requires explicit review or expiry cleanup.
    val rejectionReason: String? = null,
) {
    fun measuredAt(): String =
        Instant
            .ofEpochSecond(
                Math.floorDiv(measuredAtMicros, MICROS_PER_SECOND),
                Math.floorMod(measuredAtMicros, MICROS_PER_SECOND) * NANOS_PER_MICRO,
            ).toString()

    companion object {
        private const val MICROS_PER_SECOND = 1_000_000L
        private const val NANOS_PER_MICRO = 1_000L
        private const val MAX_LATITUDE = 90.0
        private const val MAX_LONGITUDE = 180.0

        fun create(
            latitude: Double,
            longitude: Double,
            accuracy: Float?,
            measuredAt: Instant,
        ): QueuedLocation {
            require(latitude.isFinite() && latitude in -MAX_LATITUDE..MAX_LATITUDE)
            require(longitude.isFinite() && longitude in -MAX_LONGITUDE..MAX_LONGITUDE)
            require(accuracy == null || (accuracy.isFinite() && accuracy >= 0))
            require(measuredAt.nano % NANOS_PER_MICRO == 0L) { "Measurement precision exceeds microseconds" }
            val micros = Math.addExact(
                Math.multiplyExact(measuredAt.epochSecond, MICROS_PER_SECOND),
                measuredAt.nano / NANOS_PER_MICRO,
            )
            return QueuedLocation(UUID.randomUUID().toString(), latitude, longitude, accuracy, micros)
        }
    }
}

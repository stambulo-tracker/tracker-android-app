package com.stambulo.tracker.location

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float?,
    val measuredAtMillis: Long,
    val elapsedRealtimeNanos: Long,
)

sealed interface FreshLocationResult {
    data class Success(
        val fix: LocationFix,
    ) : FreshLocationResult

    data object Timeout : FreshLocationResult

    data object Unavailable : FreshLocationResult

    data object LocationDisabled : FreshLocationResult

    data object PermissionDenied : FreshLocationResult

    data object StaleOrInvalid : FreshLocationResult

    data class Error(
        val cause: Exception,
    ) : FreshLocationResult
}

/** The source must cancel its underlying request if the coroutine is cancelled. */
interface SingleLocationSource {
    fun hasPermission(): Boolean

    fun isLocationEnabled(): Boolean

    suspend fun currentLocation(): LocationFix?
}

class FreshLocationProvider(
    private val source: SingleLocationSource,
    private val elapsedRealtimeNanos: () -> Long,
    private val timeoutMillis: Long = 30_000L,
) {
    init {
        require(timeoutMillis > 0)
    }

    // Provider failures are translated to a stable result; permission details must not leak into logs.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    suspend fun get(): FreshLocationResult =
        try {
            when {
                !source.hasPermission() -> FreshLocationResult.PermissionDenied
                !source.isLocationEnabled() -> FreshLocationResult.LocationDisabled
                else -> request()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            FreshLocationResult.PermissionDenied
        } catch (e: Exception) {
            FreshLocationResult.Error(e)
        }

    private suspend fun request(): FreshLocationResult {
        val started = elapsedRealtimeNanos()
        // Wrap nullable source result so a provider null and a coroutine timeout remain distinct.
        val received =
            withTimeoutOrNull(timeoutMillis) { Received(source.currentLocation()) }
                ?: return FreshLocationResult.Timeout
        val fix = received.fix
        return if (fix == null) {
            if (source.isLocationEnabled()) {
                FreshLocationResult.Unavailable
            } else {
                FreshLocationResult.LocationDisabled
            }
        } else if (!isFresh(fix, started, elapsedRealtimeNanos()) || !hasValidCoordinates(fix)) {
            FreshLocationResult.StaleOrInvalid
        } else {
            FreshLocationResult.Success(fix)
        }
    }

    private fun isFresh(fix: LocationFix, started: Long, finished: Long): Boolean =
        fix.elapsedRealtimeNanos > 0 && fix.elapsedRealtimeNanos in started..finished && fix.measuredAtMillis > 0

    private fun hasValidCoordinates(fix: LocationFix): Boolean =
        fix.latitude.isFinite() && fix.latitude in -MAX_LATITUDE..MAX_LATITUDE &&
            fix.longitude.isFinite() && fix.longitude in -MAX_LONGITUDE..MAX_LONGITUDE &&
            (fix.accuracy == null || (fix.accuracy.isFinite() && fix.accuracy >= 0))

    private data class Received(
        val fix: LocationFix?,
    )

    private companion object {
        const val MAX_LATITUDE = 90.0
        const val MAX_LONGITUDE = 180.0
    }
}

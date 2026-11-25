package com.stambulo.tracker.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationToken
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class FusedSingleLocationSource(
    context: Context,
    private val client: FusedLocationProviderClient = LocationServices.getFusedLocationProviderClient(context),
) : SingleLocationSource {
    private val appContext = context.applicationContext

    override fun hasPermission(): Boolean =
        listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ).any { ContextCompat.checkSelfPermission(appContext, it) == PackageManager.PERMISSION_GRANTED }

    override fun isLocationEnabled(): Boolean =
        appContext.getSystemService(LocationManager::class.java).isLocationEnabled

    @SuppressLint("MissingPermission")
    override suspend fun currentLocation(): LocationFix? {
        val request =
            CurrentLocationRequest
                .Builder()
                .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
                .setMaxUpdateAgeMillis(0)
                .setDurationMillis(LOCATION_TIMEOUT_MILLIS)
                .build()
        return awaitLocation { client.getCurrentLocation(request, it) }?.toFix()
    }

    private fun Location.toFix() =
        LocationFix(
            latitude,
            longitude,
            if (hasAccuracy()) accuracy else null,
            time,
            elapsedRealtimeNanos,
        )
}

private const val LOCATION_TIMEOUT_MILLIS = 30_000L

internal suspend fun awaitLocation(start: (CancellationToken) -> Task<Location>): Location? {
    val token = CancellationTokenSource()
    try {
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { token.cancel() }
            start(token.token).addOnCompleteListener { task ->
                if (task.isCanceled) {
                    continuation.resume(null)
                } else if (task.isSuccessful) {
                    continuation.resume(task.result)
                } else {
                    continuation.resumeWithException(task.exception ?: IllegalStateException("Location request failed"))
                }
            }
        }
    } finally {
        token.cancel()
    }
}

fun createFreshLocationProvider(context: Context): FreshLocationProvider =
    FreshLocationProvider(FusedSingleLocationSource(context), SystemClock::elapsedRealtimeNanos)

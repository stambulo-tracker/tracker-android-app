package com.stambulo.tracker.location

import android.annotation.SuppressLint
import android.content.Context
import android.os.Looper
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

internal class FusedLocationUpdates(context: Context) {
    private val client = LocationServices.getFusedLocationProviderClient(context.applicationContext)

    @SuppressLint("MissingPermission")
    fun subscribe(
        onFix: (LocationFix) -> Unit,
        onFailure: (Exception) -> Unit,
    ): AutoCloseable {
        val request =
            LocationRequest
                .Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, INTERVAL_MILLIS)
                .setMinUpdateIntervalMillis(INTERVAL_MILLIS)
                .setMaxUpdateAgeMillis(0L)
                .build()
        var closed = false
        val callback =
            object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    if (closed) return
                    result.locations.forEach { location ->
                        onFix(
                            LocationFix(
                                location.latitude,
                                location.longitude,
                                if (location.hasAccuracy()) location.accuracy else null,
                                location.time,
                                location.elapsedRealtimeNanos,
                            ),
                        )
                    }
                }
            }

        // Subscription setup, callbacks and teardown run on the service's main thread.
        try {
            client.requestLocationUpdates(request, callback, Looper.getMainLooper()).addOnCompleteListener { task ->
                if (closed) {
                    if (task.isSuccessful) client.removeLocationUpdates(callback)
                } else if (!task.isSuccessful) {
                    onFailure(task.exception ?: IllegalStateException("Location subscription failed"))
                }
            }
        } catch (error: SecurityException) {
            onFailure(error)
        }
        return AutoCloseable {
            closed = true
            client.removeLocationUpdates(callback)
        }
    }

    companion object {
        private const val INTERVAL_MILLIS = 600_000L
    }
}

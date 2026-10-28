package com.stambulo.tracker.service

import android.annotation.SuppressLint
import android.content.Context
import android.os.Looper
import android.util.Log
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Task
import com.stambulo.tracker.model.LocationPoint
import com.stambulo.tracker.model.TrackingMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class LocationTracker(
    context: Context,
    private val deviceId: String,
    onLocationReceived: (LocationPoint) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)
    private val scheduler = LocationStartScheduler(
        scope = scope,
        store = PreferencesLastLocationStore(context, deviceId),
        now = System::currentTimeMillis,
        subscribe = ::subscribe,
        onLocation = onLocationReceived,
        onFailure = { Log.e(TAG, "Location updates failed", it) }
    )

    fun start(mode: TrackingMode) = scheduler.setMode(mode)

    fun stop() = scheduler.setMode(TrackingMode.IDLE)

    fun close() = scope.cancel()

    @SuppressLint("MissingPermission")
    private suspend fun subscribe(interval: Long, onLocation: (LocationPoint) -> Unit) {
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                onLocation(
                    LocationPoint(
                        deviceId = deviceId,
                        latitude = location.latitude,
                        longitude = location.longitude,
                        accuracy = location.accuracy,
                        timestamp = location.time
                    )
                )
            }
        }
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, interval)
            .setMaxUpdateAgeMillis(0)
            .build()
        try {
            // Complete registration before cancellation cleanup, even if mode changes meanwhile.
            withContext(NonCancellable) {
                fusedLocationClient.requestLocationUpdates(request, callback, Looper.getMainLooper()).awaitCompletion()
            }
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                fusedLocationClient.removeLocationUpdates(callback).awaitCompletion()
            }
        }
    }

    private companion object {
        const val TAG = "TrackerService"
    }
}

private suspend fun Task<Void>.awaitCompletion(): Unit = suspendCancellableCoroutine { continuation ->
    addOnCompleteListener { task ->
        if (task.isSuccessful) {
            continuation.resume(Unit)
        } else {
            continuation.resumeWithException(task.exception ?: IllegalStateException("Location operation cancelled"))
        }
    }
}

package com.stambulo.tracker.service

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.os.Looper
import android.util.Log
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.stambulo.tracker.model.LocationPoint
import com.stambulo.tracker.model.TrackingMode

class LocationTracker(
    context: Context,
    private val deviceId: String,
    private val onLocationReceived: (LocationPoint) -> Unit
) {
    private val fusedLocationClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context)

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(locationResult: LocationResult) {
            val location: Location = locationResult.lastLocation ?: return

            Log.d(
                TAG,
                "Location update: ${location.latitude}, ${location.longitude}, accuracy=${location.accuracy}"
            )

            onLocationReceived(
                LocationPoint(
                    deviceId = deviceId,
                    latitude = location.latitude,
                    longitude = location.longitude,
                    accuracy = location.accuracy,
                    timestamp = System.currentTimeMillis()
                )
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun start(mode: TrackingMode) {
        val intervalMillis = intervalFor(mode) ?: return
        val request = LocationRequest.Builder(
            Priority.PRIORITY_HIGH_ACCURACY,
            intervalMillis
        ).build()

        fusedLocationClient.requestLocationUpdates(
            request,
            locationCallback,
            Looper.getMainLooper()
        )

        Log.d(TAG, "Location updates started, interval=$intervalMillis ms")
    }

    fun stop() {
        fusedLocationClient.removeLocationUpdates(locationCallback)
        Log.d(TAG, "Location updates stopped")
    }

    private fun intervalFor(mode: TrackingMode): Long? {
        return when (mode) {
            TrackingMode.IDLE -> null
            TrackingMode.COARSE -> 10 * 60 * 1000L
            TrackingMode.MEDIUM -> 5 * 60 * 1000L
            TrackingMode.PRECISE -> 60 * 1000L
        }
    }

    private companion object {
        const val TAG = "TrackerService"
    }
}

package com.stambulo.tracker.service

import android.util.Log
import com.stambulo.tracker.data.local.PendingLocationDao
import com.stambulo.tracker.data.local.PendingLocationEntity
import com.stambulo.tracker.model.LocationPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class LocationRepository(
    private val pendingLocationDao: PendingLocationDao,
    private val locationDeliveryApi: LocationDeliveryApi = TrackerLocationDeliveryApi,
    private val onLocationSent: () -> Unit = {}
) {
    private val deliveryLock = Mutex()

    @Suppress("TooGenericExceptionCaught")
    suspend fun deliver(point: LocationPoint) = deliveryLock.withLock {
        try {
            locationDeliveryApi.sendLocation(point)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Location send failed, saving locally", e)

            pendingLocationDao.insert(
                PendingLocationEntity(
                    deviceId = point.deviceId,
                    latitude = point.latitude,
                    longitude = point.longitude,
                    accuracy = point.accuracy,
                    timestamp = point.timestamp
                )
            )

            Log.d(TAG, "Location saved locally")
            return@withLock
        }
        onLocationSent()
        Log.d(TAG, "Location sent: timestamp=${point.timestamp}")
        flushPendingLocations()
    }

    suspend fun retryPending() = deliveryLock.withLock { flushPendingLocations() }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun flushPendingLocations() {
        val pendingLocations = pendingLocationDao.getAll()

        if (pendingLocations.isEmpty()) {
            return
        }

        Log.d(TAG, "Pending locations found: ${pendingLocations.size}")

        for (location in pendingLocations) {
            val point = LocationPoint(
                deviceId = location.deviceId,
                latitude = location.latitude,
                longitude = location.longitude,
                accuracy = location.accuracy,
                timestamp = location.timestamp
            )

            try {
                locationDeliveryApi.sendLocation(point)
                onLocationSent()
                pendingLocationDao.delete(location)
                Log.d(TAG, "Pending location sent and deleted: id=${location.id}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send pending location: id=${location.id}", e)
                break
            }
        }
    }

    private companion object {
        const val TAG = "TrackerService"
    }
}

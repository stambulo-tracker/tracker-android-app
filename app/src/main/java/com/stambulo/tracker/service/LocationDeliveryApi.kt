package com.stambulo.tracker.service

import com.stambulo.tracker.model.LocationPoint
import com.stambulo.tracker.network.TrackerApi

internal interface LocationDeliveryApi {
    suspend fun sendLocation(point: LocationPoint)
}

internal object TrackerLocationDeliveryApi : LocationDeliveryApi {
    override suspend fun sendLocation(point: LocationPoint) {
        TrackerApi.sendLocation(point)
    }
}

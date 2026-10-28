package com.stambulo.tracker.service

import android.content.Context
import com.stambulo.tracker.model.LocationPoint
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class PreferencesLastLocationStore(context: Context, deviceId: String) : LastLocationStore {
    private val preferences = context.getSharedPreferences("last_location", Context.MODE_PRIVATE)
    private val key = "point:$deviceId"

    override fun read(): LocationPoint? = preferences.getString(key, null)?.let { encoded ->
        runCatching { Json.decodeFromString<LocationPoint>(encoded) }.getOrNull()
    }

    override fun save(point: LocationPoint) {
        // Commit before delivery: successful uploads must not erase acquisition history.
        check(preferences.edit().putString(key, Json.encodeToString(point)).commit()) {
            "Could not persist last acquired location"
        }
    }
}

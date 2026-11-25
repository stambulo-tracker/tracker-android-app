package com.stambulo.tracker.device

import android.content.Context
import androidx.core.content.edit
import java.util.UUID

object DeviceIdProvider {
    private const val PREFS_NAME = "tracker_prefs"
    private const val KEY_DEVICE_ID = "device_id"

    fun getDeviceId(context: Context): String {
        val preferences =
            context.getSharedPreferences(
                PREFS_NAME,
                Context.MODE_PRIVATE,
            )

        val existingDeviceId =
            preferences.getString(
                KEY_DEVICE_ID,
                null,
            )

        if (existingDeviceId != null) {
            return existingDeviceId
        }

        val newDeviceId = UUID.randomUUID().toString()

        preferences.edit {
            putString(KEY_DEVICE_ID, newDeviceId)
        }

        return newDeviceId
    }
}

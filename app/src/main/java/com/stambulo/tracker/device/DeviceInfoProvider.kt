package com.stambulo.tracker.device

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build

class DeviceInfoProvider(
    private val context: Context
) {
    fun getDeviceName(): String {
        return "${Build.MANUFACTURER} ${Build.MODEL}"
    }

    fun getBatteryLevel(): Int? {
        val batteryIntent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return null

        val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)

        return calculateBatteryLevel(level, scale)
    }

    fun getAppVersion(): String {
        return context.packageManager
            .getPackageInfo(context.packageName, 0)
            .versionName
            ?: "unknown"
    }

    internal companion object {
        fun calculateBatteryLevel(level: Int, scale: Int): Int? {
            if (level < 0 || scale <= 0) {
                return null
            }

            return level * PERCENT_SCALE / scale
        }

        private const val PERCENT_SCALE = 100
    }
}

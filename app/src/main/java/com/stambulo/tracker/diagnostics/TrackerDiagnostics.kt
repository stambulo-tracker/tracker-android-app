package com.stambulo.tracker.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.stambulo.tracker.data.local.DiagnosticEventEntity
import com.stambulo.tracker.data.local.TrackerDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * A bounded, persistent, best-effort diagnostic journal.
 * Never stores coordinates, device identifiers, URLs, request bodies or exception messages.
 */
internal class TrackerDiagnostics(context: Context, scope: CoroutineScope) {
    private val appContext = context.applicationContext
    private val power = appContext.getSystemService(PowerManager::class.java)
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val dao = TrackerDatabase.getInstance(appContext).diagnosticEventDao()
    private val events = Channel<DiagnosticEventEntity>(capacity = Channel.BUFFERED)

    init {
        scope.launch {
            for (entry in events) {
                try {
                    dao.insertAndTrim(entry)
                } catch (error: Exception) {
                    Log.w(TAG, "Failed to persist diagnostic event", error)
                }
            }
        }
    }

    fun record(category: String, event: String, details: String = "") {
        val entry = DiagnosticEventEntity(
            timestamp = System.currentTimeMillis(),
            elapsedRealtime = SystemClock.elapsedRealtime(),
            category = category,
            event = event,
            details = details
        )
        if (events.trySend(entry).isFailure) Log.w(TAG, "Diagnostic buffer full; event dropped: $event")
        Log.d(TAG, "$category/$event $details")
    }

    fun snapshot(category: String, event: String, extra: String = "") {
        val network = connectivity.activeNetwork
        val capabilities = network?.let { connectivity.getNetworkCapabilities(it) }
        val transport = when {
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
            else -> "none_or_other"
        }
        val validated = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val blocked = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) == false
        val values = "doze=${power.isDeviceIdleMode} interactive=${power.isInteractive} " +
            "powerSave=${power.isPowerSaveMode} batteryExempt=${power.isIgnoringBatteryOptimizations(appContext.packageName)} " +
            "network=$transport validated=$validated suspended=$blocked"
        record(category, event, "$values $extra".trim())
    }

    private companion object {
        const val TAG = "TrackerDiagnostics"
    }
}

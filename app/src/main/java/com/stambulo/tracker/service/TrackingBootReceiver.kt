package com.stambulo.tracker.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.stambulo.tracker.MainActivity
import com.stambulo.tracker.R
import com.stambulo.tracker.data.local.DiagnosticEventEntity
import com.stambulo.tracker.data.local.TrackerDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.UUID

internal object TrackerSession {
    val id: String = UUID.randomUUID().toString()
}

internal inline fun startServiceSafely(start: () -> Unit): String? =
    try {
        start()
        null
    } catch (_: SecurityException) {
        "security"
    } catch (e: IllegalStateException) {
        e.javaClass.simpleName
    }

internal class TrackingPreferences(context: Context) {
    // Keep the enabled state set by Tracker v2 when upgrading an existing installation.
    private val prefs = context.getSharedPreferences("v2_scheduler", Context.MODE_PRIVATE)

    fun isEnabled(): Boolean = prefs.getBoolean("enabled", false)

    fun setEnabled(enabled: Boolean) {
        prefs.edit { putBoolean("enabled", enabled) }
    }
}

class TrackingBootReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || !TrackingPreferences(context).isEnabled()) return
        DeferredSyncJob.schedule(context)
        val error = tryStartBackgroundLocation(context)
        if (error != null) {
            recordUnavailable(context, goAsync(), "BOOT_START_FAILED", "reason=$error")
            showResumeNotification(context)
        }
    }
}

internal fun tryStartBackgroundLocation(context: Context): String? {
    val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val background =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    return when {
        (!fine && !coarse) || !background -> "permission"
        !context.getSystemService(android.location.LocationManager::class.java).isLocationEnabled -> "location_disabled"
        else -> startServiceSafely {
            ContextCompat.startForegroundService(context, Intent(context, TrackerService::class.java))
        }
    }
}

// A failed diagnostic write must not prevent the receiver from completing.
@Suppress("TooGenericExceptionCaught")
private fun recordUnavailable(
    context: Context,
    pending: BroadcastReceiver.PendingResult,
    event: String,
    details: String,
) {
    CoroutineScope(Dispatchers.IO).launch {
        try {
            TrackerDatabase.getInstance(context).diagnosticEventDao().insertAndTrim(
                DiagnosticEventEntity(
                    timestamp = System.currentTimeMillis(),
                    elapsedRealtime = SystemClock.elapsedRealtime(),
                    category = "SERVICE",
                    event = event,
                    details = details,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TrackerService", "Could not record $event: ${e.javaClass.simpleName}")
        } finally {
            pending.finish()
        }
    }
}

internal fun showResumeNotification(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        return
    }
    val manager = context.getSystemService(NotificationManager::class.java)
    val channel = "tracker_resume"
    manager.createNotificationChannel(
        NotificationChannel(channel, "Tracker recovery", NotificationManager.IMPORTANCE_DEFAULT),
    )
    val open =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    manager.notify(
        2,
        NotificationCompat
            .Builder(context, channel)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Tracker")
            .setContentText("Откройте приложение, чтобы возобновить отслеживание")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build(),
    )
}

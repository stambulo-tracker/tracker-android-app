package com.stambulo.tracker.service

import android.Manifest
import android.app.AlarmManager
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.UUID

internal object TrackerSession {
    val id: String = UUID.randomUUID().toString()
}

internal fun nextScheduledTime(
    anchor: Long,
    now: Long,
    interval: Long,
): Long {
    require(interval > 0 && anchor >= 0 && now >= 0)
    if (anchor > now) return anchor
    return Math.addExact(anchor, Math.multiplyExact((now - anchor) / interval + 1, interval))
}

internal fun useExactAlarm(
    preferred: Boolean,
    permitted: Boolean,
) = preferred && permitted

internal data class AlarmSignalDecision(
    val accepted: Boolean,
    val reason: String,
    val nextDue: Long,
)

internal fun decideAlarmSignal(
    plannedDue: Long,
    savedDue: Long,
    actualAlarmReceivedAt: Long,
    interval: Long,
): AlarmSignalDecision = when {
    plannedDue != savedDue -> AlarmSignalDecision(false, "stale_or_duplicate", savedDue)
    actualAlarmReceivedAt < plannedDue -> AlarmSignalDecision(false, "early", savedDue)
    else -> AlarmSignalDecision(
        true,
        "accepted",
        nextScheduledTime(plannedDue, actualAlarmReceivedAt, interval),
    )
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

internal class TrackingAlarm(
    private val context: Context,
) {
    private val manager = context.getSystemService(AlarmManager::class.java)
    private val prefs = context.getSharedPreferences("v2_scheduler", Context.MODE_PRIVATE)

    fun enable() {
        prefs.edit { putBoolean("enabled", true) }
    }

    fun isEnabled() = prefs.getBoolean("enabled", false)

    fun preferExact() = prefs.getBoolean("prefer_exact", true)

    fun setPreferExact(value: Boolean) {
        prefs.edit { putBoolean("prefer_exact", value) }
    }

    fun canUseExact() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()

    fun initialize() {
        val due = SystemClock.elapsedRealtime() + INTERVAL_MILLIS
        prefs.edit().putLong("next_due", due).commit()
        scheduleAt(due)
    }

    fun reschedule() {
        val now = SystemClock.elapsedRealtime()
        val anchor = prefs.getLong("next_due", now + INTERVAL_MILLIS)
        val due = nextScheduledTime(anchor, now, INTERVAL_MILLIS)
        prefs.edit().putLong("next_due", due).commit()
        scheduleAt(due)
    }

    fun handleSignal(plannedDue: Long, actualAlarmReceivedAt: Long): AlarmSignalDecision =
        synchronized(prefs) {
            val savedDue = prefs.getLong("next_due", -1L)
            if (savedDue < 0L) {
                return@synchronized AlarmSignalDecision(false, "missing_schedule", -1L)
            }
            val decision = decideAlarmSignal(plannedDue, savedDue, actualAlarmReceivedAt, INTERVAL_MILLIS)
            if (!decision.accepted) {
                decision
            } else if (prefs.edit().putLong("next_due", decision.nextDue).commit()) {
                decision
            } else {
                AlarmSignalDecision(false, "state_commit_failed", savedDue)
            }
        }

    // Only the asynchronous diagnostic write is best-effort; alarm scheduling errors still propagate.
    @Suppress("TooGenericExceptionCaught")
    fun scheduleAt(triggerAtMillis: Long) {
        val intent = Intent(context, TrackingAlarmReceiver::class.java).putExtra("due", triggerAtMillis)
        val pending = PendingIntent.getBroadcast(
            context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        var exact = useExactAlarm(preferExact(), canUseExact())
        try {
            if (exact) {
                manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pending)
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pending)
            }
        } catch (_: SecurityException) {
            exact = false
            manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtMillis, pending)
        }
        val plannedAt = SystemClock.elapsedRealtime()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                TrackerDatabase.getInstance(app).diagnosticEventDao().insertAndTrim(
                    DiagnosticEventEntity(
                        timestamp = System.currentTimeMillis(),
                        elapsedRealtime = plannedAt,
                        category = "SCHEDULER",
                        event = "PLANNED",
                        details = "session=${TrackerSession.id} plannedDue=$triggerAtMillis " +
                            "triggerAtMillis=$triggerAtMillis nextDue=$triggerAtMillis exact=$exact",
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("TrackerScheduler", "Cannot record alarm plan: ${e.javaClass.simpleName}")
            }
        }
    }

    fun cancel() {
        val pending =
            PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, TrackingAlarmReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )
        if (pending != null) {
            manager.cancel(pending)
            pending.cancel()
        }
    }

    companion object {
        const val INTERVAL_MILLIS = 600_000L
    }
}

class TrackingAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val received = SystemClock.elapsedRealtime()
        val due = intent.getLongExtra("due", -1L)
        val alarm = TrackingAlarm(context)
        if (!alarm.isEnabled()) {
            recordAlarmDecision(context, due, received, -1L, "disabled")
            return
        }
        val decision = alarm.handleSignal(due, received)
        recordAlarmDecision(context, due, received, decision.nextDue, decision.reason)
        if (!decision.accepted) {
            if (decision.reason == "early" && decision.nextDue >= 0L) alarm.scheduleAt(decision.nextDue)
            return
        }
        alarm.scheduleAt(decision.nextDue)
        if (!TrackerService.deliverAlarm(due, received)) {
            DeferredSyncJob.schedule(context)
            val error = tryStartBackgroundLocation(context)
            val delay = (received - due).coerceAtLeast(0)
            recordUnavailable(
                context,
                goAsync(),
                "ALARM_SERVICE_UNAVAILABLE",
                "session=${TrackerSession.id} due=$due received=$received delayMs=$delay " +
                    "reason=${error ?: "start_requested"}",
            )
            if (error != null) showResumeNotification(context)
        }
    }
}

@Suppress("TooGenericExceptionCaught")
private fun recordAlarmDecision(
    context: Context,
    plannedDue: Long,
    actualAlarmReceivedAt: Long,
    nextDue: Long,
    reason: String,
) {
    val app = context.applicationContext
    CoroutineScope(Dispatchers.IO).launch {
        try {
            TrackerDatabase.getInstance(app).diagnosticEventDao().insertAndTrim(
                DiagnosticEventEntity(
                    timestamp = System.currentTimeMillis(),
                    elapsedRealtime = actualAlarmReceivedAt,
                    category = "SCHEDULER",
                    event = if (reason == "accepted") "SIGNAL_ACCEPTED" else "SIGNAL_REJECTED",
                    details = "session=${TrackerSession.id} plannedDue=$plannedDue " +
                        "triggerAtMillis=$plannedDue actualAlarmReceivedAt=$actualAlarmReceivedAt " +
                        "nextDue=$nextDue reason=$reason",
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TrackerScheduler", "Cannot record alarm decision: ${e.javaClass.simpleName}")
        }
    }
}

class TrackingBootReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || !restoreScheduleAfterBoot(context)) return
        DeferredSyncJob.schedule(context)
        val error = tryStartBackgroundLocation(context)
        if (error != null) {
            recordUnavailable(context, goAsync(), "BOOT_START_FAILED", "reason=$error")
            showResumeNotification(context)
        }
    }
}

class ExactAlarmPermissionReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            intent.action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        ) {
            val alarm = TrackingAlarm(context)
            if (alarm.isEnabled()) alarm.reschedule()
        }
    }
}

internal fun restoreScheduleAfterBoot(context: Context): Boolean {
    val alarm = TrackingAlarm(context)
    if (!alarm.isEnabled()) return false
    alarm.initialize()
    return true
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
                    category = "SCHEDULER",
                    event = event,
                    details = details,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TrackerScheduler", "Could not record $event: ${e.javaClass.simpleName}")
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

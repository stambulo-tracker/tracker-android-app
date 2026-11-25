package com.stambulo.tracker.diagnostics

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.stambulo.tracker.data.local.TrackerDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Available only in debug builds. Invoke with:
 * adb shell am broadcast -a com.stambulo.tracker.DUMP_DIAGNOSTICS -p com.stambulo.tracker
 * adb logcat -d -s TrackerDiagnosticsDump:D
 */
class DiagnosticsDumpReceiver : BroadcastReceiver() {
    // Diagnostic dumping is best-effort across Room and logging; always finish the broadcast.
    @Suppress("TooGenericExceptionCaught")
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != "com.stambulo.tracker.DUMP_DIAGNOSTICS") return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val rows = TrackerDatabase.getInstance(context).diagnosticEventDao().latest(MAX_EVENTS)
                Log.d(TAG, "BEGIN count=${rows.size}")
                rows.asReversed().forEach {
                    Log.d(TAG, "${it.timestamp} elapsed=${it.elapsedRealtime} ${it.category}/${it.event} ${it.details}")
                }
                Log.d(TAG, "END")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "Dump failed: ${error.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val MAX_EVENTS = 1_000
        const val TAG = "TrackerDiagnosticsDump"
    }
}

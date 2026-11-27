package com.stambulo.tracker.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.stambulo.tracker.BuildConfig
import com.stambulo.tracker.data.local.DiagnosticEventEntity
import com.stambulo.tracker.data.local.TrackerDatabase
import com.stambulo.tracker.device.DeviceIdProvider
import com.stambulo.tracker.device.DeviceInfoProvider
import com.stambulo.tracker.network.SyncClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** Infrequent OS-managed recovery; never requests a location. */
class DeferredSyncJob : JobService() {
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!TrackingPreferences(this).isEnabled()) return false
        running =
            CoroutineScope(Dispatchers.Main.immediate).launch {
                val retry = withContext(Dispatchers.IO) { uploadPending() }
                running = null
                jobFinished(params, retry)
            }
        return true
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun uploadPending(): Boolean {
        val session = UUID.randomUUID().toString()
        val events = mutableListOf<DiagnosticEventEntity>()
        fun record(event: String, detail: String) {
            events.add(
                DiagnosticEventEntity(
                    timestamp = System.currentTimeMillis(),
                    elapsedRealtime = SystemClock.elapsedRealtime(),
                    category = "SYNC",
                    event = event,
                    details = "session=$session cycle=deferred $detail",
                ),
            )
        }

        val retry = try {
            val database = TrackerDatabase.getInstance(this)
            val info = DeviceInfoProvider(this)
            val result =
                SyncCoordinator(
                    database.locationQueueDao(),
                    SyncClient(BuildConfig.TRACKER_V2_BASE_URL),
                    onEvent = ::record,
                ).syncPending(
                    SyncDeviceState(DeviceIdProvider.getDeviceId(this), info.getDeviceName(), info.getBatteryLevel()),
                )
            if (events.isNotEmpty() || result !is SyncCycleResult.Complete) {
                record("RESULT", "result=${result.javaClass.simpleName}")
            }
            result !is SyncCycleResult.Complete
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            record("FAILED", "error=${e.javaClass.simpleName}")
            true
        }

        if (events.isEmpty()) return retry
        try {
            val dao = TrackerDatabase.getInstance(this).diagnosticEventDao()
            events.forEach { dao.insertAndTrim(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("DeferredSyncJob", "Cannot save diagnostics: ${e.javaClass.simpleName}")
        }
        return retry
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        running = null
        return TrackingPreferences(this).isEnabled()
    }

    override fun onDestroy() {
        running?.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 8791
        private const val SYNC_INTERVAL_MILLIS = 15 * 60_000L

        fun cancel(context: Context) {
            context.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
        }

        fun schedule(context: Context) {
            val job =
                JobInfo
                    .Builder(JOB_ID, ComponentName(context, DeferredSyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(SYNC_INTERVAL_MILLIS)
                    .setPersisted(true)
                    .build()
            context.getSystemService(JobScheduler::class.java).schedule(job)
        }
    }
}

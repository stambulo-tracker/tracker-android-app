package com.stambulo.tracker.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.os.SystemClock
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
import java.util.UUID

/** Infrequent OS-managed recovery; never requests a location. */
class DeferredSyncJob : JobService() {
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running =
            CoroutineScope(Dispatchers.IO).launch {
                var retry = false
                try {
                    val trackingEnabled = TrackingPreferences(this@DeferredSyncJob).isEnabled()
                    if (trackingEnabled && !TrackerService.isRunning()) {
                        val info = DeviceInfoProvider(this@DeferredSyncJob)
                        val dao = TrackerDatabase.getInstance(this@DeferredSyncJob).locationQueueDao()
                        val session = UUID.randomUUID().toString()
                        val events = mutableListOf<DiagnosticEventEntity>()
                        val coordinator =
                            SyncCoordinator(
                                dao,
                                SyncClient(BuildConfig.TRACKER_V2_BASE_URL),
                                onEvent = { event, detail ->
                                    events.add(
                                        DiagnosticEventEntity(
                                            timestamp = System.currentTimeMillis(),
                                            elapsedRealtime = SystemClock.elapsedRealtime(),
                                            category = "SYNC",
                                            event = event,
                                            details = "session=$session cycle=deferred $detail",
                                        ),
                                    )
                                },
                            )
                        retry =
                            coordinator.sync(
                                SyncDeviceState(
                                    DeviceIdProvider.getDeviceId(this@DeferredSyncJob),
                                    info.getDeviceName(),
                                    info.getBatteryLevel(),
                                ),
                            ) !is SyncCycleResult.Complete
                        val diagnosticDao = TrackerDatabase.getInstance(this@DeferredSyncJob).diagnosticEventDao()
                        events.forEach { diagnosticDao.insertAndTrim(it) }
                        val now = System.currentTimeMillis()
                        dao.pruneExpired(Math.multiplyExact(now, MICROS_PER_MILLI), now, SystemClock.elapsedRealtime())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    retry = true
                }
                jobFinished(params, retry)
            }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }

    companion object {
        private const val JOB_ID = 8791
        private const val SYNC_INTERVAL_MILLIS = 15 * 60_000L

        fun cancel(context: android.content.Context) {
            context.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
        }

        fun schedule(context: android.content.Context) {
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

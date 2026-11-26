package com.stambulo.tracker.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.ConnectivityManager
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.stambulo.tracker.BuildConfig
import com.stambulo.tracker.R
import com.stambulo.tracker.data.local.DiagnosticEventEntity
import com.stambulo.tracker.data.local.TrackerDatabase
import com.stambulo.tracker.device.DeviceIdProvider
import com.stambulo.tracker.device.DeviceInfoProvider
import com.stambulo.tracker.diagnostics.TrackerDiagnostics
import com.stambulo.tracker.location.FreshLocationResult
import com.stambulo.tracker.location.FusedLocationUpdates
import com.stambulo.tracker.location.LocationFix
import com.stambulo.tracker.location.hasValidCoordinates
import com.stambulo.tracker.network.SyncClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal typealias LocationSubscription = ((LocationFix) -> Unit, (Exception) -> Unit) -> AutoCloseable

internal data class TrackerStatus(
    val running: Boolean = false,
    val lastCycle: Long? = null,
    val lastLocation: String = "Пока нет данных",
    val lastSync: String = "Пока нет данных",
)

class TrackerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diagnostics by lazy { TrackerDiagnostics(this, scope) }
    private val locations = Channel<LocationFix>(Channel.BUFFERED)
    private var locationRegistration: AutoCloseable? = null
    private var trackingStarted = false
    private var lastFixNanos = 0L
    private val busy = AtomicBoolean(false)
    private val queueSyncInProgress = AtomicBoolean(false)
    private val recoveredDuringCycle = AtomicBoolean(false)

    @Volatile private var retryNeeded = false

    @Volatile private var currentCycle = "none"
    private var networkRegistration: AutoCloseable? = null
    private val cycle by lazy { testCycleFactory?.invoke(this) ?: createCycle() }

    private fun createCycle(): TrackingCycle {
        val dao = TrackerDatabase.getInstance(this).locationQueueDao()
        val info = DeviceInfoProvider(this)
        val coordinator =
            SyncCoordinator(dao, SyncClient(BuildConfig.TRACKER_V2_BASE_URL), onEvent = { event, detail ->
                diagnostics.snapshot("SYNC", event, "session=$session cycle=$currentCycle $detail")
            })
        return TrackingCycle(
            deviceState = {
                SyncDeviceState(DeviceIdProvider.getDeviceId(this), info.getDeviceName(), info.getBatteryLevel())
            },
            persist = {
                dao.insert(it)
                diagnostics.snapshot("ROOM", "INSERTED", "session=$session cycle=$currentCycle")
            },
            onPersistFailure = { error ->
                diagnostics.snapshot(
                    "ROOM", "INSERT_FAILED", "session=$session cycle=$currentCycle error=${error.javaClass.simpleName}",
                )
            },
            synchronize = {
                val start = SystemClock.elapsedRealtime()
                val result = coordinator.sync(it)
                diagnostics.snapshot(
                    "SYNC",
                    "RESULT",
                    "result=${result.javaClass.simpleName} durationMs=${SystemClock.elapsedRealtime() - start}",
                )
                result
            },
            cleanup = {
                val now = System.currentTimeMillis()
                dao.pruneExpired(Math.multiplyExact(now, MICROS_PER_MILLI), now, SystemClock.elapsedRealtime())
            },
        )
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Tracker Service", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action == ACTION_STOP) {
            TrackingPreferences(this).setEnabled(false)
            DeferredSyncJob.cancel(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!TrackingPreferences(this).isEnabled()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!trackingStarted) startTracking()
        return if (trackingStarted) START_STICKY else START_NOT_STICKY
    }

    private fun startTracking() {
        DeferredSyncJob.schedule(this)
        if (!startTypedForeground()) {
            showResumeNotification(this)
            stopSelf()
            return
        }
        trackingStarted = true
        status.update { it.copy(running = true) }
        diagnostics.snapshot("SERVICE", "STARTED")
        networkRegistration =
            AndroidNetworkRecoverySource(getSystemService(ConnectivityManager::class.java)).subscribe {
                if (busy.get()) recoveredDuringCycle.set(true)
                if (retryNeeded) {
                    diagnostics.snapshot("NETWORK", "RECOVERED")
                    if (!busy.get()) synchronizeQueuedLocations("NETWORK_RECOVERY")
                }
            }
        scope.launch {
            for (fix in locations) processLocation(fix)
        }
        val subscribe = testLocationSubscription ?: FusedLocationUpdates(this)::subscribe
        locationRegistration = subscribe(::onLocation, ::onLocationSubscriptionFailure)
    }

    private fun onLocation(fix: LocationFix) {
        if (!trackingStarted || fix.elapsedRealtimeNanos <= lastFixNanos || fix.measuredAtMillis <= 0 ||
            !fix.hasValidCoordinates()
        ) return
        if (locations.trySend(fix).isSuccess) {
            lastFixNanos = fix.elapsedRealtimeNanos
        } else {
            diagnostics.snapshot("GPS", "UPDATE_DROPPED", "reason=queue_full")
        }
    }

    private fun onLocationSubscriptionFailure(error: Exception) {
        if (!trackingStarted) return
        recordFailure(error.javaClass.simpleName)
        status.update { it.copy(lastLocation = "Не удалось подписаться на геолокацию") }
        showResumeNotification(this)
        stopSelf()
    }

    private fun startTypedForeground(): Boolean {
        val locationEnabled =
            getSystemService(LocationManager::class.java).isLocationEnabled &&
                listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                    .any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        val notification =
            NotificationCompat
                .Builder(this, CHANNEL_ID)
                .setContentTitle("Tracker")
                .setContentText("Отслеживание включено")
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .addAction(
                    R.drawable.ic_launcher_foreground,
                    "Остановить",
                    PendingIntent.getService(
                        this,
                        0,
                        Intent(this, TrackerService::class.java).setAction(ACTION_STOP),
                        PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
                .setOngoing(true)
                .build()
        if (!locationEnabled) {
            recordFailure("location_unavailable")
            return false
        }
        return try {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            true
        } catch (e: SecurityException) {
            recordFailure(e.javaClass.simpleName)
            false
        } catch (e: IllegalStateException) {
            recordFailure(e.javaClass.simpleName)
            false
        }
    }

    // Recovery diagnostics are best-effort and must not cause another service failure.
    @Suppress("TooGenericExceptionCaught")
    private fun recordFailure(reason: String) {
        val app = applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                TrackerDatabase.getInstance(app).diagnosticEventDao().insertAndTrim(
                    DiagnosticEventEntity(
                        timestamp = System.currentTimeMillis(),
                        elapsedRealtime = SystemClock.elapsedRealtime(),
                        category = "SERVICE",
                        event = "START_FAILED",
                        details = "session=$session reason=$reason",
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("TrackerService", "Cannot record startup failure: ${e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun processLocation(fix: LocationFix) {
        busy.set(true)
        recoveredDuringCycle.set(false)
        currentCycle = UUID.randomUUID().toString()
        val start = SystemClock.elapsedRealtime()
        diagnostics.snapshot(
            "CYCLE",
            "START",
            "session=$session cycle=$currentCycle source=LOCATION_UPDATE measuredAtMillis=${fix.measuredAtMillis}",
        )
        try {
            when (val result = cycle.run(FreshLocationResult.Success(fix))) {
                is TrackingCycleResult.Completed -> {
                    retryNeeded = result.sync !is SyncCycleResult.Complete
                    status.update {
                        it.copy(
                            lastCycle = System.currentTimeMillis(),
                            lastLocation = result.location.javaClass.simpleName,
                            lastSync = result.sync.javaClass.simpleName,
                        )
                    }
                    diagnostics.snapshot(
                        "CYCLE",
                        "COMPLETED",
                        "gps=${result.location.javaClass.simpleName} sync=${result.sync.javaClass.simpleName} " +
                            "expired=${result.expiredCount} durationMs=${SystemClock.elapsedRealtime() - start}",
                    )
                }
                is TrackingCycleResult.Failed -> {
                    retryNeeded = true
                    status.update {
                        it.copy(lastCycle = System.currentTimeMillis(), lastSync = "Ошибка: ${result.stage}")
                    }
                    diagnostics.snapshot(
                        "CYCLE", "FAILED", "stage=${result.stage} error=${result.cause.javaClass.simpleName}",
                    )
                    result.syncFailure?.let {
                        diagnostics.snapshot("SYNC", "FAILED", "error=${it.javaClass.simpleName}")
                    }
                }
            }
        } finally {
            busy.set(false)
            if (retryNeeded && recoveredDuringCycle.getAndSet(false)) {
                synchronizeQueuedLocations("NETWORK_RECOVERY")
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun synchronizeQueuedLocations(source: String) {
        if (!queueSyncInProgress.compareAndSet(false, true)) return
        scope.launch {
            try {
                val info = DeviceInfoProvider(this@TrackerService)
                val coordinator =
                    SyncCoordinator(
                        TrackerDatabase.getInstance(this@TrackerService).locationQueueDao(),
                        SyncClient(BuildConfig.TRACKER_V2_BASE_URL),
                        onEvent = { event, detail ->
                            diagnostics.snapshot("SYNC", event, "session=$session cycle=$source $detail")
                        },
                    )
                val result =
                    coordinator.sync(
                        SyncDeviceState(
                            DeviceIdProvider.getDeviceId(this@TrackerService),
                            info.getDeviceName(),
                            info.getBatteryLevel(),
                        ),
                    )
                retryNeeded = result !is SyncCycleResult.Complete
                diagnostics.snapshot("SYNC", "RECOVERY_RESULT", "source=$source result=${result.javaClass.simpleName}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                retryNeeded = true
                diagnostics.snapshot("SYNC", "RECOVERY_FAILED", "source=$source error=${e.javaClass.simpleName}")
            } finally {
                queueSyncInProgress.set(false)
            }
        }
    }

    override fun onDestroy() {
        trackingStarted = false
        locationRegistration?.close()
        locations.cancel()
        networkRegistration?.close()
        diagnostics.snapshot("SERVICE", "DESTROYED")
        scope.cancel()
        status.update { it.copy(running = false) }
        super.onDestroy()
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        diagnostics.snapshot("SERVICE", "FOREGROUND_TIMEOUT", "type=$fgsType")
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private val session = TrackerSession.id

        @Volatile internal var testCycleFactory: ((TrackerService) -> TrackingCycle)? = null
        @Volatile internal var testLocationSubscription: LocationSubscription? = null
        private val status = MutableStateFlow(TrackerStatus())
        internal val serviceStatus = status.asStateFlow()
        private const val CHANNEL_ID = "tracker_service_channel"
        private const val ACTION_STOP = "com.stambulo.tracker.STOP"

        internal fun isRunning(): Boolean = status.value.running
    }
}

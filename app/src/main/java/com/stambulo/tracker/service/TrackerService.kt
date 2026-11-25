package com.stambulo.tracker.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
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
import com.stambulo.tracker.location.createFreshLocationProvider
import com.stambulo.tracker.network.SyncClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class TrackerStatus(
    val running: Boolean = false,
    val locationService: Boolean = false,
    val lastCycle: Long? = null,
    val lastLocation: String = "Пока нет данных",
    val lastSync: String = "Пока нет данных",
)

class TrackerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diagnostics by lazy { TrackerDiagnostics(this, scope) }
    private val alarm by lazy { TrackingAlarm(this) }
    private val busy = AtomicBoolean(false)
    private val queueSyncInProgress = AtomicBoolean(false)
    private val recoveredDuringCycle = AtomicBoolean(false)

    @Volatile private var retryNeeded = false

    @Volatile private var currentCycle = "none"
    private var networkRegistration: AutoCloseable? = null
    private val cycle by lazy { testCycleFactory?.invoke(this) ?: createCycle() }

    private fun createCycle(): TrackingCycle {
        val dao = TrackerDatabase.getInstance(this).locationQueueDao()
        val gps = createFreshLocationProvider(this)
        val info = DeviceInfoProvider(this)
        val coordinator =
            SyncCoordinator(dao, SyncClient(BuildConfig.TRACKER_V2_BASE_URL), onEvent = { event, detail ->
                diagnostics.snapshot("SYNC", event, "session=$session cycle=$currentCycle $detail")
            })
        return TrackingCycle(
            deviceState = {
                SyncDeviceState(DeviceIdProvider.getDeviceId(this), info.getDeviceName(), info.getBatteryLevel())
            },
            location = {
                val start = SystemClock.elapsedRealtime()
                diagnostics.snapshot("GPS", "START", "session=$session cycle=$currentCycle")
                val result = gps.get()
                diagnostics.snapshot(
                    "GPS",
                    "RESULT",
                    "session=$session cycle=$currentCycle result=${result.javaClass.simpleName} " +
                        "durationMs=${SystemClock.elapsedRealtime() - start}",
                )
                result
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
        alarm.enable()
        alarm.reschedule()
        DeferredSyncJob.schedule(this)
        if (!startTypedForeground()) {
            DeferredSyncJob.schedule(this)
            showResumeNotification(this)
            stopSelf()
            return
        }
        active = this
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
        requestCycle(SystemClock.elapsedRealtime(), "START")
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action == ACTION_REFRESH_FOREGROUND && !startTypedForeground()) stopSelf()
        return START_STICKY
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
                .setOngoing(true)
                .build()
        if (!locationEnabled) {
            recordFailure("location_unavailable")
            return false
        }
        return try {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            status.update { it.copy(locationService = true) }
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

    @Suppress("LongMethod")
    private fun requestCycle(
        due: Long,
        source: String,
        received: Long = SystemClock.elapsedRealtime(),
    ) {
        if (!busy.compareAndSet(false, true)) {
            diagnostics.snapshot("CYCLE", "BUSY", "source=$source")
            return
        }
        recoveredDuringCycle.set(false)
        currentCycle = UUID.randomUUID().toString()
        scope.launch {
            val start = SystemClock.elapsedRealtime()
            diagnostics.snapshot(
                "CYCLE",
                "START",
                "session=$session cycle=$currentCycle source=$source due=$due received=$received delayMs=${(received - due).coerceAtLeast(
                    0,
                )} start=$start",
            )
            try {
                when (val result = cycle.run()) {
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
                        if (result.location == FreshLocationResult.LocationDisabled ||
                            result.location == FreshLocationResult.PermissionDenied
                        ) {
                            DeferredSyncJob.schedule(this@TrackerService)
                            stopSelf()
                        }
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
        if (active === this) active = null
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
        @Volatile private var active: TrackerService? = null
        private val session = TrackerSession.id

        @Volatile internal var testCycleFactory: ((TrackerService) -> TrackingCycle)? = null
        private val status = MutableStateFlow(TrackerStatus())
        internal val serviceStatus = status.asStateFlow()
        private const val CHANNEL_ID = "tracker_service_channel"
        internal const val ACTION_REFRESH_FOREGROUND = "com.stambulo.tracker.REFRESH_FOREGROUND"

        internal fun deliverAlarm(
            due: Long,
            received: Long = SystemClock.elapsedRealtime(),
        ): Boolean {
            val service = active ?: return false
            service.requestCycle(due, "ALARM", received)
            return true
        }

        internal fun isRunning(): Boolean = active != null
    }
}

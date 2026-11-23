package com.stambulo.tracker.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.net.Network
import android.net.NetworkCapabilities
import android.net.ConnectivityManager
import android.os.PowerManager
import com.stambulo.tracker.diagnostics.TrackerDiagnostics
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.stambulo.tracker.R
import com.stambulo.tracker.data.local.TrackerDatabase
import com.stambulo.tracker.device.DeviceIdProvider
import com.stambulo.tracker.device.DeviceInfoProvider
import com.stambulo.tracker.model.TrackerCommand
import com.stambulo.tracker.model.TrackerHeartbeat
import com.stambulo.tracker.model.TrackingMode
import com.stambulo.tracker.network.TrackerApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

internal data class TrackerStatus(
    val running: Boolean = false,
    val mode: TrackingMode = TrackingMode.IDLE,
    val lastHeartbeat: Long? = null,
    val lastLocationSent: Long? = null
)

class TrackerService : Service() {

    private var trackingMode: TrackingMode = TrackingMode.IDLE
    private var commandPollingStarted = false
    private var heartbeatStarted = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diagnostics by lazy { TrackerDiagnostics(this, serviceScope) }
    private val connectivityManager by lazy { getSystemService(ConnectivityManager::class.java) }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { diagnostics.snapshot("NETWORK", "AVAILABLE") }
        override fun onLost(network: Network) { diagnostics.snapshot("NETWORK", "LOST") }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            diagnostics.snapshot("NETWORK", "CAPABILITIES_CHANGED")
        }
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            diagnostics.snapshot("NETWORK", "BLOCKED_CHANGED", "blocked=$blocked")
        }
    }
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            diagnostics.snapshot("POWER", "DEVICE_IDLE_CHANGED")
        }
    }
    private val deviceId by lazy { DeviceIdProvider.getDeviceId(this) }
    private val modePreferences by lazy { getSharedPreferences("tracker_mode", MODE_PRIVATE) }
    private val deviceInfoProvider by lazy { DeviceInfoProvider(this) }
    private val locationRepository by lazy {
        LocationRepository(TrackerDatabase.getInstance(this).pendingLocationDao()) {
            status.update { it.copy(lastLocationSent = System.currentTimeMillis()) }
        }
    }
    private val locationTracker by lazy {
        LocationTracker(this, deviceId) { point ->
            serviceScope.launch {
                locationRepository.deliver(point)
            }
        }
    }
    private val commandHandler = CommandHandler()
    private val commandProcessor by lazy {
        ServerCommandProcessor(
            commandHandler = commandHandler,
            applyTrackingMode = { command, mode ->
                if (modePreferences.getLong("commandId", Long.MIN_VALUE) != command.id) {
                    check(modePreferences.edit().putString("mode", mode.name)
                        .putLong("commandId", command.id).commit()) { "Could not save tracking mode" }
                    withContext(Dispatchers.Main.immediate) { setTrackingMode(mode) }
                    Log.d(TAG, "Server command applied: id=${command.id} mode=$mode")
                } else {
                    Log.d(TAG, "Retrying ACK: id=${command.id}")
                }
            },
            acknowledgeCommand = { commandId ->
                val started = SystemClock.elapsedRealtime()
                try {
                    TrackerApi.acknowledgeCommand(commandId, success = true)
                    Log.d(TAG, "Command acknowledged: id=$commandId durationMs=${SystemClock.elapsedRealtime() - started}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Command ACK failed: id=$commandId durationMs=${SystemClock.elapsedRealtime() - started}", e)
                    throw e
                }
            }
        )
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service created")
        diagnostics.snapshot("SERVICE", "CREATED")
        registerReceiver(powerReceiver, IntentFilter().apply {
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        })
        connectivityManager.registerDefaultNetworkCallback(networkCallback)
        Log.d(TAG, "Device ID: $deviceId")
        createNotificationChannel()

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Tracker")
            .setContentText("Tracker is running")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()

        startForeground(NOTIFICATION_ID, notification)
        status.update { it.copy(running = true) }
        val savedMode = modePreferences.getString("mode", null)
        savedMode?.let { setTrackingMode(TrackingMode.valueOf(it)) }
        startBackgroundWork()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "Service started: intent=$intent, flags=$flags, startId=$startId")

        return START_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "Service destroyed")
        diagnostics.snapshot("SERVICE", "DESTROYED")
        unregisterReceiver(powerReceiver)
        connectivityManager.unregisterNetworkCallback(networkCallback)
        locationTracker.close()
        serviceScope.cancel()
        status.update { it.copy(running = false) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startBackgroundWork() {
        serviceScope.launch {
            runCatching { TrackerApi.getHealth() }
                .onSuccess { Log.d(TAG, "Server health: $it") }
                .onFailure { Log.e(TAG, "Server health check failed", it) }
        }

        startCommandPolling()
        startHeartbeatLoop()
    }

    private suspend fun sendHeartbeat() {
        val heartbeat = TrackerHeartbeat(
            deviceId = deviceId,
            name = deviceInfoProvider.getDeviceName(),
            batteryLevel = deviceInfoProvider.getBatteryLevel(),
            appVersion = deviceInfoProvider.getAppVersion()
        )

        val started = SystemClock.elapsedRealtime()
        diagnostics.snapshot("HEARTBEAT", "HTTP_START")
        try {
            TrackerApi.sendHeartbeat(heartbeat)
            diagnostics.snapshot("HEARTBEAT", "HTTP_SUCCESS", "durationMs=${SystemClock.elapsedRealtime() - started}")
        } catch (e: CancellationException) {
            diagnostics.snapshot("HEARTBEAT", "HTTP_CANCELLED", "durationMs=${SystemClock.elapsedRealtime() - started}")
            throw e
        } catch (e: Exception) {
            diagnostics.snapshot("HEARTBEAT", "HTTP_FAILED", "durationMs=${SystemClock.elapsedRealtime() - started} error=${e.javaClass.simpleName}")
            throw e
        }
        status.update { it.copy(lastHeartbeat = System.currentTimeMillis()) }

        Log.d(
            TAG,
            "Heartbeat sent"
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Tracker Service",
            NotificationManager.IMPORTANCE_LOW
        )

        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun setTrackingMode(mode: TrackingMode) {
        if (mode == trackingMode) return
        trackingMode = mode
        status.update { it.copy(mode = mode) }
        Log.d(TAG, "Tracking mode changed to: $mode")

        applyTrackingMode(mode, locationTracker::stop, locationTracker::start)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun startCommandPolling() {
        if (commandPollingStarted) {
            return
        }
        commandPollingStarted = true

        serviceScope.launch {
            while (isActive) {
                val started = SystemClock.elapsedRealtime()
                diagnostics.snapshot("COMMAND", "POLL_START")
                try {
                    val command = TrackerApi.getCommand(deviceId)
                    diagnostics.snapshot("COMMAND", "POLL_SUCCESS", "durationMs=${SystemClock.elapsedRealtime() - started} hasCommand=${command != null}")
                    Log.d(TAG, "Command poll completed: id=${command?.id} durationMs=${SystemClock.elapsedRealtime() - started}")

                    if (command == null) {
                        Log.d(TAG, "No pending command")
                    } else {
                        Log.d(TAG, "Command received: id=${command.id} type=${command.type} createdAt=${command.createdAt} deliveredAt=${command.deliveredAt}")
                        applyServerCommand(command)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    diagnostics.snapshot("COMMAND", "POLL_FAILED", "durationMs=${SystemClock.elapsedRealtime() - started} error=${e.javaClass.simpleName}")
                    Log.e(TAG, "Command cycle failed: elapsedMs=${SystemClock.elapsedRealtime() - started}", e)
                }

                val waitingAt = SystemClock.elapsedRealtime()
                delay(COMMAND_POLL_INTERVAL_MILLIS)
                val actualWait = SystemClock.elapsedRealtime() - waitingAt
                if (actualWait > COMMAND_POLL_INTERVAL_MILLIS + 5_000L) {
                    diagnostics.snapshot("COMMAND", "WAKEUP_DELAYED", "expectedMs=$COMMAND_POLL_INTERVAL_MILLIS actualMs=$actualWait")
                }
            }
        }
    }

    private suspend fun applyServerCommand(command: TrackerCommand) {
        if (!commandProcessor.process(command)) {
            Log.e(TAG, "Unknown server command type: ${command.type}")
            return
        }

    }

    private fun startHeartbeatLoop() {
        if (heartbeatStarted) {
            return
        }
        heartbeatStarted = true

        val networkRecovery = AndroidNetworkRecoverySource(connectivityManager)
        serviceScope.launchHeartbeatLoop(
            nowMillis = SystemClock::elapsedRealtime,
            sendHeartbeat = { sendHeartbeat() },
            onFailure = { Log.e(TAG, "Heartbeat failed", it) },
            onAttempt = { recovering, _ -> diagnostics.snapshot("HEARTBEAT", "LOOP_ATTEMPT", "recovering=$recovering") },
            onWaitCompleted = { planned, actual ->
                if (actual > planned + 5_000L) diagnostics.snapshot("HEARTBEAT", "WAKEUP_DELAYED", "expectedMs=$planned actualMs=$actual")
            },
            networkRecovery = networkRecovery,
            onRecoveryChanged = { recovering ->
                Log.i(TAG, if (recovering) "Heartbeat recovery started" else "Heartbeat connection restored")
            }
        )
        serviceScope.launchHeartbeatLoop(
            nowMillis = SystemClock::elapsedRealtime,
            sendHeartbeat = { locationRepository.retryPending() },
            onFailure = { Log.e(TAG, "Pending location retry failed", it) },
            networkRecovery = networkRecovery
        )
    }

    companion object {
        private val status = MutableStateFlow(TrackerStatus())
        internal val serviceStatus = status.asStateFlow()
        private const val TAG = "TrackerService"
        private const val CHANNEL_ID = "tracker_service_channel"
        private const val NOTIFICATION_ID = 1
        private const val COMMAND_POLL_INTERVAL_MILLIS = 30_000L
    }
}

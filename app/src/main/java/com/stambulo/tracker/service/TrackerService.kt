package com.stambulo.tracker.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class TrackerService : Service() {

    private var trackingMode: TrackingMode = TrackingMode.IDLE
    private var commandPollingStarted = false
    private var heartbeatStarted = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deviceId by lazy { DeviceIdProvider.getDeviceId(this) }
    private val deviceInfoProvider by lazy { DeviceInfoProvider(this) }
    private val locationRepository by lazy {
        LocationRepository(TrackerDatabase.getInstance(this).pendingLocationDao())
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
                setTrackingMode(mode)
                Log.d(TAG, "Server command applied: ${command.type} -> $mode")
            },
            acknowledgeCommand = { commandId ->
                TrackerApi.acknowledgeCommand(commandId, success = true)
            }
        )
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service created")
        Log.d(TAG, "Device ID: $deviceId")
        createNotificationChannel()

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Tracker")
            .setContentText("Tracker is running")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .build()

        startForeground(NOTIFICATION_ID, notification)
        startBackgroundWork()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "Service started: intent=$intent, flags=$flags, startId=$startId")

        val modeName = intent?.getStringExtra(EXTRA_TRACKING_MODE)
        Log.d(TAG, "Intent tracking mode: $modeName")

        val mode = modeName
            ?.let { runCatching { TrackingMode.valueOf(it) }.getOrNull() }
            ?: TrackingMode.IDLE

        setTrackingMode(mode)
        return START_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "Service destroyed")
        locationTracker.close()
        serviceScope.cancel()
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

        TrackerApi.sendHeartbeat(heartbeat)

        Log.d(
            TAG,
            "Heartbeat sent: deviceId=$deviceId, " +
                "name=${heartbeat.name}, " +
                "battery=${heartbeat.batteryLevel}, " +
                "version=${heartbeat.appVersion}"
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
        trackingMode = mode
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
                try {
                    val command = TrackerApi.getCommand(deviceId)

                    if (command == null) {
                        Log.d(TAG, "No pending command")
                    } else {
                        Log.d(TAG, "Command received: $command")
                        applyServerCommand(command)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Command polling failed", e)
                }

                delay(COMMAND_POLL_INTERVAL_MILLIS)
            }
        }
    }

    private suspend fun applyServerCommand(command: TrackerCommand) {
        if (!commandProcessor.process(command)) {
            Log.e(TAG, "Unknown server command type: ${command.type}")
            return
        }

        Log.d(TAG, "Command acknowledged: id=${command.id}")
    }

    private fun startHeartbeatLoop() {
        if (heartbeatStarted) {
            return
        }
        heartbeatStarted = true

        serviceScope.launchHeartbeatLoop(
            nowMillis = SystemClock::elapsedRealtime,
            sendHeartbeat = { sendHeartbeat() },
            onFailure = { Log.e(TAG, "Heartbeat failed", it) },
            networkRecovery = AndroidNetworkRecoverySource(getSystemService(ConnectivityManager::class.java)),
            onRecoveryChanged = { recovering ->
                Log.i(TAG, if (recovering) "Heartbeat recovery started" else "Heartbeat connection restored")
            }
        )
    }

    companion object {
        const val EXTRA_TRACKING_MODE = "tracking_mode"
        private const val TAG = "TrackerService"
        private const val CHANNEL_ID = "tracker_service_channel"
        private const val NOTIFICATION_ID = 1
        private const val COMMAND_POLL_INTERVAL_MILLIS = 30_000L
    }
}

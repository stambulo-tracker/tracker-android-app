package com.stambulo.tracker.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.stambulo.tracker.R
import com.stambulo.tracker.data.local.PendingLocationEntity
import com.stambulo.tracker.data.local.TrackerDatabase
import com.stambulo.tracker.device.DeviceIdProvider
import com.stambulo.tracker.model.LocationPoint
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

    private val fusedLocationClient by lazy {
        LocationServices.getFusedLocationProviderClient(this)
    }

    private val pendingLocationDao by lazy {
        TrackerDatabase.getInstance(this).pendingLocationDao()
    }

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(locationResult: LocationResult) {
            val location: Location = locationResult.lastLocation ?: return

            Log.d(
                "TrackerService",
                "Location update: ${location.latitude}, ${location.longitude}, accuracy=${location.accuracy}"
            )

            val point = LocationPoint(
                deviceId = deviceId,
                latitude = location.latitude,
                longitude = location.longitude,
                accuracy = location.accuracy,
                timestamp = System.currentTimeMillis()
            )

            serviceScope.launch {
                try {
                    TrackerApi.sendLocation(point)

                    Log.d(
                        "TrackerService",
                        "Location sent: $point"
                    )

                    flushPendingLocations()

                } catch (e: Exception) {
                    Log.e(
                        "TrackerService",
                        "Location send failed, saving locally",
                        e
                    )

                    pendingLocationDao.insert(
                        PendingLocationEntity(
                            deviceId = point.deviceId,
                            latitude = point.latitude,
                            longitude = point.longitude,
                            accuracy = point.accuracy,
                            timestamp = point.timestamp
                        )
                    )

                    Log.d(
                        "TrackerService",
                        "Location saved locally"
                    )
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.d("TrackerService", "Service created")
        Log.d("TrackerService", "Device ID: $deviceId")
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
        Log.d(
            "TrackerService",
            "Service started: intent=$intent, flags=$flags, startId=$startId"
        )

        val modeName = intent?.getStringExtra(EXTRA_TRACKING_MODE)
        Log.d(
            "TrackerService",
            "Intent tracking mode: $modeName"
        )

        val mode = modeName
            ?.let { runCatching { TrackingMode.valueOf(it) }.getOrNull() }
            ?: TrackingMode.IDLE

        setTrackingMode(mode)
        return START_STICKY
    }

    override fun onDestroy() {
        Log.d("TrackerService", "Service destroyed")
        stopLocationUpdates()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    private fun startBackgroundWork() {
        serviceScope.launch {
            try {
                val health = TrackerApi.getHealth()
                Log.d("TrackerService", "Server health: $health")

                sendHeartbeat()

                startCommandPolling()
                startHeartbeatLoop()

            } catch (e: Exception) {
                Log.e(
                    "TrackerService",
                    "Service startup request failed",
                    e
                )
            }
        }
    }

    private suspend fun sendHeartbeat() {
        val heartbeat = TrackerHeartbeat(
            deviceId = deviceId,
            name = getDeviceName(),
            batteryLevel = getBatteryLevel(),
            appVersion = getAppVersion()
        )

        TrackerApi.sendHeartbeat(heartbeat)

        Log.d(
            "TrackerService",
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

        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun setTrackingMode(mode: TrackingMode) {
        trackingMode = mode

        Log.d("TrackerService", "Tracking mode changed to: $mode")

        stopLocationUpdates()

        if (mode != TrackingMode.IDLE) {
            startLocationUpdates(mode)
        }
    }

    private fun startCommandPolling() {
        if (commandPollingStarted) { return }
        commandPollingStarted = true

        serviceScope.launch {
            while (isActive) {
                try {
                    val command = TrackerApi.getCommand(deviceId)

                    if (command == null) {
                        Log.d("TrackerService", "No pending command")
                    } else {
                        Log.d("TrackerService", "Command received: $command")
                        applyServerCommand(command)
                    }
                } catch (e: Exception) {
                    Log.e("TrackerService", "Command polling failed", e)
                }

                delay(30_000L)
            }
        }
    }

    private suspend fun applyServerCommand(command: TrackerCommand) {
        val mode = when (command.type) {
            "COARSE" -> TrackingMode.COARSE
            "MEDIUM" -> TrackingMode.MEDIUM
            "PRECISE" -> TrackingMode.PRECISE
            "STOP" -> TrackingMode.IDLE
            else -> null
        }

        if (mode == null) {
            Log.e(
                "TrackerService",
                "Unknown server command type: ${command.type}"
            )
            return
        }

        setTrackingMode(mode)

        Log.d(
            "TrackerService",
            "Server command applied: ${command.type} -> $mode"
        )
        TrackerApi.acknowledgeCommand(
            commandId = command.id,
            success = true
        )

        Log.d(
            "TrackerService",
            "Command acknowledged: id=${command.id}"
        )
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates(mode: TrackingMode) {

        val intervalMillis = when (mode) {
            TrackingMode.COARSE -> 10 * 60 * 1000L
            TrackingMode.MEDIUM -> 5 * 60 * 1000L
            TrackingMode.PRECISE -> 60 * 1000L
            TrackingMode.IDLE -> return
        }

        val request = LocationRequest.Builder(
            Priority.PRIORITY_HIGH_ACCURACY,
            intervalMillis
        ).build()

        fusedLocationClient.requestLocationUpdates(
            request,
            locationCallback,
            Looper.getMainLooper()
        )

        Log.d(
            "TrackerService",
            "Location updates started, interval=$intervalMillis ms"
        )
    }

    private fun startHeartbeatLoop() {
        if (heartbeatStarted) {
            return
        }

        heartbeatStarted = true

        serviceScope.launch {
            while (isActive) {
                delay(120_000L)

                try {
                    sendHeartbeat()
                } catch (e: Exception) {
                    Log.e(
                        "TrackerService",
                        "Heartbeat failed",
                        e
                    )
                }
            }
        }
    }

    private fun stopLocationUpdates() {
        fusedLocationClient.removeLocationUpdates(locationCallback)
        Log.d("TrackerService", "Location updates stopped")
    }

    private fun getDeviceName(): String {
        return "${Build.MANUFACTURER} ${Build.MODEL}"
    }

    private fun getBatteryLevel(): Int? {
        val batteryIntent = registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        ) ?: return null

        val level = batteryIntent.getIntExtra(
            BatteryManager.EXTRA_LEVEL,
            -1
        )

        val scale = batteryIntent.getIntExtra(
            BatteryManager.EXTRA_SCALE,
            -1
        )

        if (level < 0 || scale <= 0) {
            return null
        }

        return (level * 100 / scale)
    }

    private fun getAppVersion(): String {
        return packageManager
            .getPackageInfo(packageName, 0)
            .versionName
            ?: "unknown"
    }

    private suspend fun flushPendingLocations() {
        val pendingLocations = pendingLocationDao.getAll()

        if (pendingLocations.isEmpty()) {
            return
        }

        Log.d(
            "TrackerService",
            "Pending locations found: ${pendingLocations.size}"
        )

        for (location in pendingLocations) {
            val point = LocationPoint(
                deviceId = location.deviceId,
                latitude = location.latitude,
                longitude = location.longitude,
                accuracy = location.accuracy,
                timestamp = location.timestamp
            )

            try {
                TrackerApi.sendLocation(point)
                pendingLocationDao.delete(location)

                Log.d(
                    "TrackerService",
                    "Pending location sent and deleted: id=${location.id}"
                )
            } catch (e: Exception) {
                Log.e(
                    "TrackerService",
                    "Failed to send pending location: id=${location.id}",
                    e
                )

                break
            }
        }
    }

    companion object {
        const val EXTRA_TRACKING_MODE = "tracking_mode"
        private const val CHANNEL_ID = "tracker_service_channel"
        private const val NOTIFICATION_ID = 1
    }
}

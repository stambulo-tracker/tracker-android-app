package com.stambulo.tracker

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.stambulo.tracker.service.DeferredSyncJob
import com.stambulo.tracker.service.TrackerService
import com.stambulo.tracker.service.TrackingPreferences
import com.stambulo.tracker.ui.theme.TrackerTheme
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private var permissionGranted by mutableStateOf(false)
    private var locationEnabled by mutableStateOf(false)
    private var notificationsGranted by mutableStateOf(true)
    private var backgroundGranted by mutableStateOf(false)
    private val tracking by lazy { TrackingPreferences(this) }
    private val permissions =
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshLocationStatus() }
    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshLocationStatus() }
    private val backgroundLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshLocationStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val status by TrackerService.serviceStatus.collectAsState()
            TrackerTheme {
                Scaffold { padding ->
                    Column(
                        modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text("Tracker", style = MaterialTheme.typography.headlineMedium)
                        Text(if (status.running) "Отслеживание включено" else "Отслеживание остановлено")
                        val lastCycle = status.lastCycle?.let { DateFormat.getDateTimeInstance().format(Date(it)) }
                        Text("Последний цикл: ${lastCycle ?: "пока нет"}")
                        Text("Координата: ${status.lastLocation}")
                        Text("Синхронизация: ${status.lastSync}")
                        PermissionControls()
                        if (status.running) {
                            Button(onClick = ::stopTracking) { Text("Остановить отслеживание") }
                        } else {
                            Button(
                                onClick = ::startTracking,
                                enabled = permissionGranted && locationEnabled,
                            ) { Text("Начать отслеживание") }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PermissionControls() {
        if (!permissionGranted) {
            Text("Требуется разрешение на геолокацию")
            Button(onClick = { permissionLauncher.launch(permissions) }) { Text("Разрешить геолокацию") }
        }
        if (permissionGranted && !backgroundGranted) {
            Text(
                "Для автоматического восстановления после перезагрузки Tracker нужен доступ " +
                    "к геолокации «Всегда». Отслеживание сопровождается уведомлением.",
            )
            Button(onClick = {
                if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                    backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                } else {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()),
                    )
                }
            }) { Text("Настроить доступ «Всегда»") }
        }
        if (!locationEnabled) {
            Text("Геолокация выключена")
            Button(
                onClick = { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) },
            ) { Text("Настройки геолокации") }
        }
        if (!notificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Button(
                onClick = { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
            ) { Text("Разрешить уведомления") }
        }
    }

    private fun startTracking() {
        if (!permissionGranted || !locationEnabled) return
        tracking.setEnabled(true)
        startForegroundService(Intent(this, TrackerService::class.java))
    }

    private fun stopTracking() {
        tracking.setEnabled(false)
        DeferredSyncJob.cancel(this)
        stopService(Intent(this, TrackerService::class.java))
    }

    override fun onResume() {
        super.onResume()
        refreshLocationStatus()
    }

    private fun refreshLocationStatus() {
        permissionGranted =
            permissions.any {
                ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }
        backgroundGranted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        locationEnabled = getSystemService(LocationManager::class.java).isLocationEnabled
        notificationsGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (permissionGranted && locationEnabled && tracking.isEnabled() && !TrackerService.isRunning()) {
            startTracking()
        } else if ((!permissionGranted || !locationEnabled) && TrackerService.isRunning()) {
            stopService(Intent(this, TrackerService::class.java))
        }
    }
}

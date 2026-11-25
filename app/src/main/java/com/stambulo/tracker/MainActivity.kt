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
import com.stambulo.tracker.service.TrackingAlarm
import com.stambulo.tracker.ui.theme.TrackerTheme
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private var permissionGranted by mutableStateOf(false)
    private var locationEnabled by mutableStateOf(false)
    private var notificationsGranted by mutableStateOf(true)
    private var backgroundGranted by mutableStateOf(false)
    private var exactAllowed by mutableStateOf(false)
    private var preferExact by mutableStateOf(true)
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
                        AlarmControls()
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

    @Composable
    private fun AlarmControls() {
        Text(if (preferExact && exactAllowed) "Планирование: точный alarm" else "Планирование: неточный alarm")
        Button(onClick = {
            val alarm = TrackingAlarm(this@MainActivity)
            preferExact = !preferExact
            alarm.setPreferExact(preferExact)
            alarm.reschedule()
        }) { Text(if (preferExact) "Использовать неточный alarm" else "Использовать точный alarm") }
        if (preferExact && !exactAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Text("Для точных пробуждений требуется специальный доступ. Без него используется неточный alarm.")
            Button(onClick = {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:$packageName".toUri()),
                )
            }) { Text("Разрешить точные alarm") }
        }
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
        val alarm = TrackingAlarm(this)
        exactAllowed = alarm.canUseExact()
        preferExact = alarm.preferExact()
        alarm.enable()
        alarm.reschedule()
        DeferredSyncJob.schedule(this)
        notificationsGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (permissionGranted && locationEnabled && !TrackerService.serviceStatus.value.running) {
            startForegroundService(Intent(this, TrackerService::class.java))
        } else if ((!permissionGranted || !locationEnabled) && TrackerService.serviceStatus.value.running) {
            stopService(Intent(this, TrackerService::class.java))
        } else if (permissionGranted && locationEnabled && !TrackerService.serviceStatus.value.locationService) {
            startService(Intent(this, TrackerService::class.java).setAction(TrackerService.ACTION_REFRESH_FOREGROUND))
        }
    }
}

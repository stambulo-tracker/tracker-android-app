package com.stambulo.tracker

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.stambulo.tracker.model.TrackingMode
import com.stambulo.tracker.service.TrackerService
import com.stambulo.tracker.ui.theme.TrackerTheme
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private var permissionGranted by mutableStateOf(false)
    private var locationEnabled by mutableStateOf(false)
    private val permissions = arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshLocationStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val appInfo = packageManager.getPackageInfo(packageName, 0)
        setContent {
            val status by TrackerService.serviceStatus.collectAsState()
            TrackerTheme {
                Scaffold { padding ->
                    Column(
                        modifier = Modifier.fillMaxSize().padding(padding)
                            .verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text("Tracker", style = MaterialTheme.typography.headlineMedium)
                        Text("Версия ${appInfo.versionName} · сборка ${appInfo.longVersionCode}")
                        Text(if (status.running) "Служба запущена" else "Служба остановлена")
                        val mode = when (status.mode) {
                            TrackingMode.IDLE -> "STOP"
                            TrackingMode.COARSE -> "ECO"
                            TrackingMode.MEDIUM -> "COARSE"
                            TrackingMode.PRECISE -> "PRECISE"
                        }
                        Text("Режим · $mode")
                        Text("Последний heartbeat · ${formatTime(status.lastHeartbeat)}")
                        Text("Последняя отправка позиции · ${formatTime(status.lastLocationSent)}")

                        if (!permissionGranted) {
                            Text("Требуется разрешение на геолокацию")
                            Button(onClick = { permissionLauncher.launch(permissions) }) {
                                Text("Разрешить геолокацию")
                            }
                        }
                        if (!locationEnabled) {
                            Text("Геолокация выключена в настройках Android")
                            Button(onClick = { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }) {
                                Text("Настройки геолокации")
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshLocationStatus()
    }

    private fun refreshLocationStatus() {
        permissionGranted = permissions.any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        locationEnabled = getSystemService(LocationManager::class.java).isLocationEnabled
        if (permissionGranted && !TrackerService.serviceStatus.value.running) {
            startForegroundService(Intent(this, TrackerService::class.java))
        }
    }

    private fun formatTime(timestamp: Long?): String =
        timestamp?.let { DateFormat.getDateTimeInstance().format(Date(it)) } ?: "Пока нет данных"
}

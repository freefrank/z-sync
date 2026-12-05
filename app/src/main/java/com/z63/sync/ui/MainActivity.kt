package com.z63.sync.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Subject
import androidx.compose.material.icons.filled.Sync
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.z63.sync.App
import com.z63.sync.sync.SyncService

class MainActivity : ComponentActivity() {

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        requestBasePermissions()
        // If the system killed the service without restarting it, resume what the user had running.
        SyncService.wanted(this)?.let { action ->
            if (!App.instance.engine.isRunning) SyncService.start(this, action)
        }
        setContent {
            ZTheme {
                Root(this)
                UpdateDialog(this)
            }
        }
    }

    fun requestBasePermissions(withBluetooth: Boolean = false) {
        val want = buildList {
            if (Build.VERSION.SDK_INT >= 33) {
                add(Manifest.permission.POST_NOTIFICATIONS)
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (withBluetooth) {
                if (Build.VERSION.SDK_INT >= 31) {
                    add(Manifest.permission.BLUETOOTH_SCAN)
                    add(Manifest.permission.BLUETOOTH_CONNECT)
                } else {
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                }
            }
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (want.isNotEmpty()) permissionLauncher.launch(want.distinct().toTypedArray())
    }

    fun isIgnoringBatteryOptimizations(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    fun requestIgnoreBatteryOptimizations() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        }.onFailure { openAppDetails() }
    }

    fun openAppDetails() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    fun openWifiSettings() {
        startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
    }
}

@Composable
private fun Root(act: MainActivity) {
    LaunchedEffect(Unit) { com.z63.sync.update.Updater.check(manual = false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val app = App.instance
    // The remote tab is a dark viewfinder: dark bars and light status icons there.
    val dark = tab == 4
    val systemDark = isSystemInDarkTheme()
    SideEffect {
        WindowCompat.getInsetsController(act.window, act.window.decorView).apply {
            isAppearanceLightStatusBars = !dark && !systemDark
            isAppearanceLightNavigationBars = !dark && !systemDark
        }
    }
    Scaffold(
        containerColor = if (dark) Color.Black else MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(
                containerColor = if (dark) Color(0xFF0E0E0E) else MaterialTheme.colorScheme.surfaceContainer,
            ) {
                val itemColors = if (dark) {
                    NavigationBarItemDefaults.colors(
                        selectedIconColor = Color.Black, selectedTextColor = Color(0xFFFFD400),
                        indicatorColor = Color(0xFFFFD400),
                        unselectedIconColor = Color(0xFF9A9A9A), unselectedTextColor = Color(0xFF9A9A9A),
                    )
                } else NavigationBarItemDefaults.colors()
                listOf(
                    Triple("同步", Icons.Default.Sync, 0),
                    Triple("相机", Icons.Default.CameraAlt, 1),
                    Triple("遥控", Icons.Default.Camera, 4),
                    Triple("设置", Icons.Default.Settings, 2),
                    Triple("日志", Icons.Default.Subject, 3),
                ).forEach { (label, icon, i) ->
                    NavigationBarItem(
                        selected = tab == i, onClick = { tab = i },
                        icon = { Icon(icon, null) }, label = { Text(label) },
                        colors = itemColors,
                    )
                }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            Column {
                when (tab) {
                    0 -> SyncScreen(act, app)
                    1 -> CameraScreen(app)
                    2 -> SettingsScreen(act, app)
                    4 -> RemoteScreen(app) { tab = 0 }
                    else -> LogScreen(act)
                }
            }
        }
    }
}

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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.z63.sync.App
import com.z63.sync.sync.SyncService

class MainActivity : ComponentActivity() {

    /** Runs once the permissions asked together with it are granted. */
    private var afterGrant: (() -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val then = afterGrant
            afterGrant = null
            if (then == null) return@registerForActivityResult
            if (result.values.all { it }) {
                then()
            } else {
                android.widget.Toast.makeText(
                    this, "没有“附近的设备”权限，蓝牙用不了。可在 应用详情 → 权限 里打开。", android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }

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

    /** Asks for what is missing; [then] runs right away when nothing is, or after the grant. */
    fun requestBasePermissions(withBluetooth: Boolean = false, then: (() -> Unit)? = null) {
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
        if (want.isEmpty()) {
            then?.invoke()
        } else {
            afterGrant = then
            permissionLauncher.launch(want.distinct().toTypedArray())
        }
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
    // Pages keep their filters, selection and scroll when another tab is shown.
    val pages = rememberSaveableStateHolder()
    var cameraFilter by remember { mutableStateOf<String?>(null) }
    val connect = { SyncService.start(act, SyncService.ACTION_WATCH) }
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
                pages.SaveableStateProvider(tab) {
                    when (tab) {
                        0 -> SyncScreen(
                            act, app,
                            onShowFailed = { cameraFilter = FILTER_FAILED; tab = 1 },
                            onOpenSettings = { tab = 2 },
                        )
                        1 -> CameraScreen(app, cameraFilter, onFilterTaken = { cameraFilter = null }, onConnect = connect)
                        4 -> RemoteScreen(app, onConnect = connect)
                        else -> SettingsScreen(act, app)
                    }
                }
            }
        }
    }
}

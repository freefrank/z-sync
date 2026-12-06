package com.z63.sync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.z63.sync.App
import com.z63.sync.ble.NikonBle
import kotlinx.coroutines.launch

@Composable
fun BleSection(act: MainActivity, app: App) {
    val ble = app.ble
    val st by ble.state.collectAsState()
    val scope = rememberCoroutineScope()
    var confirmForget by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (val s = st) {
            NikonBle.State.Idle -> Text("还没配对相机", style = MaterialTheme.typography.bodyMedium)
            is NikonBle.State.Busy -> Text(s.msg, style = MaterialTheme.typography.bodyMedium)
            is NikonBle.State.Paired -> {
                Text(
                    "已配对：${s.saved.name}" + if (s.saved.serial.isNotBlank()) "（${s.saved.serial}）" else "",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text("蓝牙唤醒、Wi-Fi 传图：可用", style = MaterialTheme.typography.bodySmall)
                if (s.saved.btcAddress.isBlank()) {
                    Text(
                        "关机后蓝牙传图：不可用，请重新配对，并在手机弹出的配对框里点确认",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text("关机后蓝牙传图：可用", style = MaterialTheme.typography.bodySmall)
                }
            }
            is NikonBle.State.Failed -> Text("配对失败：${s.msg}", color = MaterialTheme.colorScheme.error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = st !is NikonBle.State.Busy,
                onClick = {
                    // Pairing needs the Bluetooth permissions: start once they are granted.
                    act.requestBasePermissions(withBluetooth = true) { scope.launch { runCatching { ble.pair() } } }
                },
            ) { Text(if (st is NikonBle.State.Paired) "重新配对" else "开始蓝牙配对") }
            if (st is NikonBle.State.Paired) TextButton(onClick = { confirmForget = true }) { Text("忘记相机") }
        }
        if (st !is NikonBle.State.Paired) Hint("相机上：网络菜单 → 连接智能设备 → 配对（蓝牙）→ 开始")
    }
    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("忘记这台相机？") },
            text = { Text("蓝牙模式和关机后蓝牙传图都要重新配对才能用。已传的照片不受影响。") },
            confirmButton = { TextButton(onClick = { confirmForget = false; ble.forget() }) { Text("忘记") } },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("取消") } },
        )
    }
}

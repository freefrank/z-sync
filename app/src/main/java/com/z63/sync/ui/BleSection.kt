package com.z63.sync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.unit.dp
import com.z63.sync.App
import com.z63.sync.ble.NikonBle
import kotlinx.coroutines.launch

@Composable
fun BleSection(act: MainActivity, app: App) {
    val ble = app.ble
    val st by ble.state.collectAsState()
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (val s = st) {
            NikonBle.State.Idle -> Text("未配对", style = MaterialTheme.typography.bodyMedium)
            is NikonBle.State.Busy -> Text(s.msg, style = MaterialTheme.typography.bodyMedium)
            is NikonBle.State.Paired -> Text(
                "已配对：${s.saved.name}" + (if (s.saved.serial.isNotBlank()) "（${s.saved.serial}）" else "") +
                    if (s.saved.btcAddress.isBlank()) "，经典蓝牙未绑定" else "",
                style = MaterialTheme.typography.bodyMedium,
            )
            is NikonBle.State.Failed -> Text("失败：${s.msg}", color = MaterialTheme.colorScheme.error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = st !is NikonBle.State.Busy,
                onClick = {
                    act.requestBasePermissions(withBluetooth = true)
                    scope.launch { runCatching { ble.pair() } }
                },
            ) { Text(if (st is NikonBle.State.Paired) "重新配对" else "开始蓝牙配对") }
            if (st is NikonBle.State.Paired) TextButton(onClick = { ble.forget() }) { Text("忘记相机") }
        }
        Hint(
            "相机：网络菜单 → 连接智能设备 → 配对（蓝牙）→ 开始。认证完成后手机会弹出经典蓝牙配对框，确认即可。" +
                "蓝牙模式下 App 通过蓝牙让相机打开 Wi-Fi 热点并自动连接，原图走 Wi-Fi。" +
                "0.3.0 起认证改用尼康原生库，之前版本的蓝牙配对需要重做。",
        )
    }
}

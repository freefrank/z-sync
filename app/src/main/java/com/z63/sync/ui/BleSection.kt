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
                "已配对：${s.saved.name}" + if (s.saved.serial.isNotBlank()) "（${s.saved.serial}）" else "",
                style = MaterialTheme.typography.bodyMedium,
            )
            is NikonBle.State.Failed -> Text("失败：${s.msg}", color = MaterialTheme.colorScheme.error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = st !is NikonBle.State.Busy,
                onClick = {
                    act.requestBasePermissions(withBluetooth = true)
                    scope.launch { runCatching { ble.pair(app.identityName) } }
                },
            ) { Text(if (st is NikonBle.State.Paired) "重新配对" else "开始蓝牙配对") }
            if (st is NikonBle.State.Paired) TextButton(onClick = { ble.forget() }) { Text("忘记相机") }
        }
        Hint(
            "相机：网络菜单 → 连接智能设备 → 配对（蓝牙）→ 开始。配对握手完成后手机会弹出经典蓝牙配对框，" +
                "核对数字后确认。蓝牙模式下 App 用蓝牙发现相机，再连相机 Wi-Fi 传原图；相机端仍需开启 Wi-Fi。",
        )
    }
}

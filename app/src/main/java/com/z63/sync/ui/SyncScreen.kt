package com.z63.sync.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.z63.sync.App
import com.z63.sync.ble.NikonBle
import com.z63.sync.data.AppSettings
import com.z63.sync.data.LinkMode
import com.z63.sync.sync.LogUploader
import com.z63.sync.sync.Notifier
import com.z63.sync.sync.Phase
import com.z63.sync.sync.SyncService
import com.z63.sync.sync.SyncState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SyncScreen(act: MainActivity, app: App, onShowFailed: () -> Unit, onOpenSettings: () -> Unit) {
    val st by app.engine.state.collectAsState()
    val settings by app.settings.flow.collectAsState(initial = AppSettings())
    val ble by app.ble.state.collectAsState()
    val scope = rememberCoroutineScope()
    var switchTo by remember { mutableStateOf<LinkMode?>(null) }

    fun setMode(m: LinkMode, restart: Boolean) {
        val apply = {
            scope.launch {
                app.settings.update { it.copy(mode = m) }
                if (restart) app.engine.restart()
            }
        }
        if (m == LinkMode.BLE) act.requestBasePermissions(withBluetooth = true) { apply() } else apply()
    }

    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Z Sync", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)

        // Link mode. While syncing, a change restarts the connection after a confirmation.
        val modes = listOf(LinkMode.AP to "相机热点", LinkMode.STA to "同一局域网", LinkMode.BLE to "蓝牙")
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            modes.forEachIndexed { i, (m, label) ->
                SegmentedButton(
                    selected = settings.mode == m,
                    onClick = {
                        if (m == settings.mode) return@SegmentedButton
                        if (st.running) switchTo = m else setMode(m, restart = false)
                    },
                    shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                ) { Text(label) }
            }
        }
        Text(modeHint(settings), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (settings.mode == LinkMode.BLE && ble !is NikonBle.State.Paired) {
            OutlinedButton(onClick = onOpenSettings) { Text("去设置里蓝牙配对") }
        }
        switchTo?.let { m ->
            AlertDialog(
                onDismissRequest = { switchTo = null },
                title = { Text("换成“${modes.first { it.first == m }.second}”？") },
                text = { Text("会断开现在的连接，用新的方式重新连接相机。正在传的文件之后会续传。") },
                confirmButton = { TextButton(onClick = { switchTo = null; setMode(m, restart = true) }) { Text("切换") } },
                dismissButton = { TextButton(onClick = { switchTo = null }) { Text("取消") } },
            )
        }

        // Pairing request
        st.pairingCode?.let { code ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Column(Modifier.padding(16.dp)) {
                    Text("相机请求配对", fontWeight = FontWeight.SemiBold)
                    Text("相机屏幕上的验证码应为：", style = MaterialTheme.typography.bodyMedium)
                    Text(code, fontSize = 40.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { app.engine.answerPairing(true) }) { Text("一致，确认配对") }
                        TextButton(onClick = { app.engine.answerPairing(false) }) { Text("不一致") }
                    }
                }
            }
        }

        StatusCard(st)
        if (st.running && st.problem != null) ProblemCard(act, app, st)
        if (st.failedFiles.isNotEmpty()) FailedCard(act, app, st, onShowFailed)

        // Controls
        if (!st.running) {
            Button(
                onClick = { SyncService.start(act, SyncService.ACTION_WATCH) },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("开始常驻同步（自动接收新照片）") }
            OutlinedButton(
                onClick = { SyncService.start(act, SyncService.ACTION_ONCE) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("同步一次后断开") }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { app.engine.rescan() }, modifier = Modifier.weight(1f)) {
                    Text(if (st.connections > 0) "检查新照片" else "立即重试")
                }
                Button(
                    onClick = { SyncService.start(act, SyncService.ACTION_STOP) },
                    modifier = Modifier.weight(1f),
                ) { Text("停止") }
            }
        }
        if (settings.mode == LinkMode.AP) {
            TextButton(onClick = { act.openWifiSettings() }) { Text("打开系统 Wi-Fi 设置连接相机热点") }
        }

        if (!act.isIgnoringBatteryOptimizations()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(14.dp)) {
                    Text("建议关闭电池优化", fontWeight = FontWeight.SemiBold)
                    Text(
                        "否则系统可能在息屏后暂停传输。部分国产系统还需在“应用详情 → 耗电/后台”中允许后台运行和自启动。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row {
                        TextButton(onClick = { act.requestIgnoreBatteryOptimizations() }) { Text("关闭电池优化") }
                        TextButton(onClick = { act.openAppDetails() }) { Text("应用详情") }
                    }
                }
            }
        }

        if (st.recent.isNotEmpty()) {
            Text("最近传输", style = MaterialTheme.typography.titleSmall)
            st.recent.take(12).forEach { Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
        }
    }
}

@Composable
private fun StatusCard(st: SyncState) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(phaseLabel(st.phase), fontWeight = FontWeight.SemiBold, color = phaseColor(st.phase))
                Spacer(Modifier.width(8.dp))
                st.camera?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            Text(st.message, style = MaterialTheme.typography.bodyMedium)
            if (st.via != null && st.running && st.connections > 0) {
                Text(
                    "${st.via} · ${st.connections} 条连接" + if (st.speed > 0) " · ${Notifier.fmtSpeed(st.speed)}" else "",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            st.active.forEach { a ->
                Text(a.name, style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(
                    progress = { if (a.size > 0) a.done.toFloat() / a.size else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Stat("已完成", st.done)
                Stat("排队", st.queued)
                Stat("已跳过", st.skipped)
                Stat("没保存", st.failed)
            }
        }
    }
}

/** Why the connection keeps failing and what to do, instead of an endless "connecting". */
@Composable
private fun ProblemCard(act: MainActivity, app: App, st: SyncState) {
    val scope = rememberCoroutineScope()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(st.retryAt) {
        while (st.retryAt > now) {
            delay(500)
            now = System.currentTimeMillis()
        }
    }
    var uploading by remember { mutableStateOf(false) }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                if (st.problemCount > 1) "连接失败（连续 ${st.problemCount} 次）" else "连接失败",
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(st.problem.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            val left = ((st.retryAt - now + 999) / 1000).toInt()
            if (left > 0 && st.phase != Phase.CONNECTING) {
                Text("$left 秒后自动重试", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            } else if (st.phase == Phase.CONNECTING) {
                Text("正在重试…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { app.engine.rescan() }) { Text("立即重试") }
                if (LogUploader.configured) {
                    TextButton(enabled = !uploading, onClick = {
                        uploading = true
                        scope.launch {
                            val r = LogUploader.upload("manual")
                            uploading = false
                            Toast.makeText(act, r.fold({ "日志已上传" }, { "上传失败：${it.message}" }), Toast.LENGTH_LONG).show()
                        }
                    }) { Text(if (uploading) "正在上传…" else "上传日志给开发者") }
                }
            }
        }
    }
}

/** Files that were tried and not saved, so "done" never hides them. */
@Composable
private fun FailedCard(act: MainActivity, app: App, st: SyncState, onShowFailed: () -> Unit) {
    val files = st.failedFiles
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${files.size} 个文件没保存", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error)
            val paused = files.count { it.paused }
            Text(
                when {
                    paused == files.size -> "已连续失败 3 次，暂停自动重试。"
                    paused > 0 -> "${files.size - paused} 个会自动重试，$paused 个已暂停（连续失败 3 次）。"
                    else -> "下次检查时会自动重试。"
                },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            files.take(5).forEach { f ->
                Text(
                    "${f.name}：${f.reason}", style = MaterialTheme.typography.bodySmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            if (files.size > 5) Text("还有 ${files.size - 5} 个…", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    val n = app.engine.retryFailed()
                    if (!st.running) SyncService.start(act, SyncService.ACTION_ONCE)
                    Toast.makeText(act, "$n 个文件会重新传", Toast.LENGTH_SHORT).show()
                }) { Text("全部重试") }
                TextButton(onClick = onShowFailed) { Text("在相机页查看") }
            }
        }
    }
}

@Composable
private fun Stat(label: String, v: Int) {
    Column {
        Text("$v", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun modeHint(s: AppSettings) = when (s.mode) {
    LinkMode.AP -> "相机：网络菜单 → 连接智能设备 → Wi-Fi 连接（相机作为热点）。" +
        if (s.apSsid.isBlank()) "可在设置里填写相机 SSID/密码，App 会自动连接；否则请先在系统 Wi-Fi 里连上相机。" else "将自动连接 ${s.apSsid}。"
    LinkMode.STA -> "相机：网络菜单 → 连接到计算机 → 新建配置，连上与手机相同的路由器。首次连接需在 App 与相机上核对验证码。"
    LinkMode.BLE -> "用蓝牙找到开机的相机并让它打开 Wi-Fi，照片走相机的 Wi-Fi 传，不用在相机上操作。需要先在设置里蓝牙配对。"
}

private fun phaseLabel(p: Phase) = when (p) {
    Phase.IDLE -> "空闲"
    Phase.CONNECTING -> "连接中"
    Phase.PAIRING -> "等待配对"
    Phase.SCANNING -> "读取列表"
    Phase.TRANSFERRING -> "传输中"
    Phase.WATCHING -> "等待新照片"
    Phase.RETRY_WAIT -> "等待重连"
    Phase.ERROR -> "错误"
}

@Composable
private fun phaseColor(p: Phase) = when (p) {
    Phase.ERROR -> MaterialTheme.colorScheme.error
    Phase.TRANSFERRING, Phase.WATCHING -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurface
}

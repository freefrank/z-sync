package com.z63.sync.ui

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.z63.sync.App
import com.z63.sync.data.AppSettings
import com.z63.sync.data.Destination
import com.z63.sync.data.Pick
import com.z63.sync.data.SyncScope
import com.z63.sync.sync.LogUploader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(act: MainActivity, app: App) {
    val s by app.settings.flow.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    fun upd(f: (AppSettings) -> AppSettings) = scope.launch { app.settings.update(f) }
    var confirmClear by remember { mutableStateOf(false) }
    var showLog by rememberSaveable { mutableStateOf(false) }
    // Declared before the log page can return early, so coming back keeps the scroll position.
    val scroll = rememberScrollState()
    if (showLog) {
        BackHandler { showLog = false }
        LogScreen(act) { showLog = false }
        return
    }
    var historyCount by remember { mutableStateOf(0L) }
    LaunchedEffect(confirmClear) { historyCount = withContext(Dispatchers.IO) { app.history.count() } }

    val pickTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            act.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            val label = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault(uri.toString())
            upd { it.copy(destination = Destination.Tree(uri.toString(), label)) }
        }
    }

    Column(
        Modifier.verticalScroll(scroll).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Section("自动同步哪些文件")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pick.entries.forEach { p ->
                FilterChip(
                    selected = p in s.picks,
                    onClick = {
                        val newest = app.engine.newestCapture()
                        upd { togglePick(it, p, newest) }
                    },
                    label = { Text(if (p == Pick.ORIGINAL) "原片 JPEG/HEIF" else p.label) },
                )
            }
        }
        Hint(
            "2MP / 8MP：每张照片另存一张缩小的 JPEG（原名_2MP.JPG），保留拍摄信息；相机不提供缩图时，" +
                "手机先取 JPEG/HEIF 原片再缩小。只拍 RAW 的照片只能用相机给的缩图。2MP 和 8MP 只能选一个。" +
                "新勾选的项只对之后拍的照片生效（“同步卡上全部照片”除外）。",
        )
        Choice("只同步新拍的照片", s.scope == SyncScope.NEW_ONLY) { upd { it.copy(scope = SyncScope.NEW_ONLY) } }
        Choice("同步卡上全部照片", s.scope == SyncScope.ALL) { upd { it.copy(scope = SyncScope.ALL) } }
        Hint("“新照片”指第一次连接这台相机之后拍的照片。已传过、或目标位置已有同名同大小的文件，都会跳过。连续失败 3 次的文件会暂停重试，可在“相机”页手动选中重下。")
        TextButton(onClick = {
            scope.launch(Dispatchers.IO) { app.history.resetSince() }
        }) { Text("把“新照片”的起点重设为现在") }

        Section("保存位置")
        val dest = s.destination
        Choice("系统相册（Pictures 下的文件夹）", dest is Destination.Media) {
            upd { it.copy(destination = Destination.Media("Pictures/ZSync")) }
        }
        if (dest is Destination.Media) {
            var dir by remember(dest.relativeDir) { mutableStateOf(dest.relativeDir.removePrefix("Pictures/")) }
            OutlinedTextField(
                value = dir, onValueChange = { dir = it.replace("..", "").trim('/') },
                label = { Text("Pictures/ 下的文件夹名") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            TextButton(onClick = { upd { it.copy(destination = Destination.Media("Pictures/" + dir.ifBlank { "ZSync" })) } }) {
                Text("保存文件夹名")
            }
            Hint("HIF 文件存入相册时扩展名改为 .HEIC（同一格式）；如需保留原名，请选择自定义文件夹。")
        }
        Choice("自定义文件夹（可选 SD 卡 / U 盘）", dest is Destination.Tree) { pickTree.launch(null) }
        if (dest is Destination.Tree) {
            Text(dest.label, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { pickTree.launch(null) }) { Text("更换文件夹") }
        }
        Toggle("按拍摄日期分文件夹", s.separateByDate) { v -> upd { it.copy(separateByDate = v) } }
        Toggle("按类型分文件夹（JPEG / RAW …）", s.separateByKind) { v -> upd { it.copy(separateByKind = v) } }

        Section("Wi-Fi 传输")
        Text("并行连接数：${s.threads}", fontWeight = FontWeight.Medium)
        Slider(
            value = s.threads.toFloat(), onValueChange = { v -> upd { it.copy(threads = v.toInt()) } },
            valueRange = 1f..4f, steps = 2,
        )
        Hint("单连接时也会边下载边写入（双线程流水线）。大于 1 时尝试向相机开多条连接；相机不接受会自动退回单连接并记住。")
        TextButton(onClick = { app.engine.resetParallel() }) {
            Text("重新尝试并行连接")
        }

        Section("相机热点（AP 模式）")
        var ssid by remember(s.apSsid) { mutableStateOf(s.apSsid) }
        var pass by remember(s.apPassword) { mutableStateOf(s.apPassword) }
        OutlinedTextField(ssid, { ssid = it }, label = { Text("相机 SSID（留空则使用手机已连接的热点）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            pass, { pass = it }, label = { Text("密码") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        TextButton(onClick = { upd { it.copy(apSsid = ssid.trim(), apPassword = pass) } }) { Text("保存") }

        Section("局域网（STA 模式）")
        var host by remember(s.staHost) { mutableStateOf(s.staHost) }
        OutlinedTextField(
            host, { host = it }, label = { Text("相机 IP（留空自动查找）") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        TextButton(onClick = { upd { it.copy(staHost = host.trim()) } }) { Text("保存") }

        Section("蓝牙")
        BleSection(act, app)
        Toggle("相机关机后经蓝牙接收照片（需开启常驻同步）", s.btBackground) { v ->
            if (v) act.requestBasePermissions(withBluetooth = true)
            upd { it.copy(btBackground = v) }
        }
        if (s.btBackground) {
            Choice("2MP 小图（快，约十几秒一张）", s.btSize == com.z63.sync.data.BtImageSize.PREVIEW) {
                upd { it.copy(btSize = com.z63.sync.data.BtImageSize.PREVIEW) }
            }
            Choice("原图（慢，JPEG 约 1 分钟一张，RAW 不建议）", s.btSize == com.z63.sync.data.BtImageSize.ORIGINAL) {
                upd { it.copy(btSize = com.z63.sync.data.BtImageSize.ORIGINAL) }
            }
            val bt by app.bt.status.collectAsState()
            Hint("状态：${bt.message}" + if (bt.received > 0) "，已收到 ${bt.received} 张" else "")
        }
        Hint(
            "相机端需开启：网络菜单 → 连接智能设备 → 关机时上传。小图存为“原名_2MP.JPG”，" +
                "之后用 Wi-Fi 同步时原图照常传输；已经用 Wi-Fi 传过的照片，蓝牙只让相机清除待传标记。",
        )

        Section("后台与保活")
        Toggle("连上相机时保持唤醒（WakeLock + Wi-Fi 高性能锁）", s.keepAliveWakeLock) { v -> upd { it.copy(keepAliveWakeLock = v) } }
        Toggle("开机后自动开始常驻同步", s.startOnBoot) { v -> upd { it.copy(startOnBoot = v) } }
        Row {
            OutlinedButton(onClick = { act.requestIgnoreBatteryOptimizations() }) {
                Text(if (act.isIgnoringBatteryOptimizations()) "电池优化：已关闭" else "关闭电池优化")
            }
            TextButton(onClick = { act.openAppDetails() }) { Text("应用详情") }
        }
        Hint("App 以前台服务运行，划掉最近任务也不会停止。界面重新打开时直接接上正在进行的传输，不会重启连接。")

        Section("版本")
        VersionRow()

        Section("日志与记录")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showLog = true }) { Text("查看日志") }
            if (LogUploader.configured) {
                TextButton(onClick = {
                    scope.launch {
                        val r = LogUploader.upload("manual")
                        Toast.makeText(act, r.fold({ "日志已上传" }, { "上传失败：${it.message}" }), Toast.LENGTH_LONG).show()
                    }
                }) { Text("上传日志") }
            }
        }
        Toggle("出错或闪退后自动上传日志", s.logAutoUpload) { v -> upd { it.copy(logAutoUpload = v) } }
        Hint("日志发到开发者的服务器，用来排查连接问题。")
        Text("已记录 $historyCount 个已传文件", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { confirmClear = true }) { Text("清除传输记录") }
        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("清除传输记录？") },
                text = { Text("只清除 App 的去重记录，不删除任何照片。之后仍会按目标位置的同名同大小文件跳过。") },
                confirmButton = {
                    TextButton(onClick = {
                        scope.launch(Dispatchers.IO) { app.history.clear() }
                        confirmClear = false
                    }) { Text("清除") }
                },
                dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
            )
        }
    }
}

@Composable
fun Section(t: String) {
    HorizontalDivider(Modifier.padding(top = 6.dp))
    Text(t, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
}

@Composable
fun Hint(t: String) = Text(t, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = value, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = null)
    }
}

/**
 * Adds or removes one auto-sync pick; 2MP and 8MP exclude each other and at least one stays.
 * [newest] is the newest capture on the connected card (camera clock), the new pick's cut-off.
 */
private fun togglePick(cur: AppSettings, p: Pick, newest: String?): AppSettings {
    if (p in cur.picks) {
        val n = cur.picks - p
        return if (n.isEmpty()) cur else cur.copy(picks = n, pickSince = cur.pickSince - p)
    }
    val other = when (p) { Pick.MP2 -> Pick.MP8; Pick.MP8 -> Pick.MP2; else -> null }
    return cur.copy(
        picks = cur.picks + p - setOfNotNull(other),
        pickSince = cur.pickSince - setOfNotNull(other) + (p to (newest ?: com.z63.sync.data.PICK_PENDING)),
    )
}

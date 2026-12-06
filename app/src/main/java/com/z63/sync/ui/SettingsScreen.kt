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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.z63.sync.App
import com.z63.sync.data.AppSettings
import com.z63.sync.data.Destination
import com.z63.sync.data.LinkMode
import com.z63.sync.data.Pick
import com.z63.sync.data.SyncScope
import com.z63.sync.sync.LogUploader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Outlives the screen, so a field committed while leaving the page is still saved. */
private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(act: MainActivity, app: App) {
    val s by app.settings.flow.collectAsState(initial = AppSettings())
    val st by app.engine.state.collectAsState()
    val scope = rememberCoroutineScope()
    fun upd(f: (AppSettings) -> AppSettings) = saveScope.launch { app.settings.update(f) }
    var showLog by rememberSaveable { mutableStateOf(false) }
    // Declared before the log page can return early, so coming back keeps the scroll position.
    val scroll = rememberScrollState()
    if (showLog) {
        BackHandler { showLog = false }
        LogScreen(act) { showLog = false }
        return
    }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var showOtherLinks by rememberSaveable { mutableStateOf(false) }
    var historyCount by remember { mutableStateOf(0L) }
    LaunchedEffect(confirmClear) { historyCount = withContext(Dispatchers.IO) { app.history.count() } }
    // Battery optimisation is changed in a system screen: read it again on return.
    var resumes by remember { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) resumes++ }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val batteryFree = remember(resumes) { act.isIgnoringBatteryOptimizations() }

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
        Section("自动同步哪些文件", first = true)
        Text("缩小副本", fontWeight = FontWeight.Medium)
        val small = s.picks.firstOrNull { it.resized }
        val smallChoices = listOf(null to "不要", Pick.MP2 to "2MP", Pick.MP8 to "8MP")
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            smallChoices.forEachIndexed { i, (p, label) ->
                SegmentedButton(
                    selected = small == p,
                    onClick = {
                        val newest = app.engine.newestCapture()
                        val next = setSmall(s, p, newest)
                        if (next == null) Toast.makeText(act, "至少要同步一种文件", Toast.LENGTH_SHORT).show()
                        else upd { setSmall(it, p, newest) ?: it }
                    },
                    shape = SegmentedButtonDefaults.itemShape(i, smallChoices.size),
                ) { Text(label) }
            }
        }
        Text("原文件", fontWeight = FontWeight.Medium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(Pick.ORIGINAL to "JPEG/HEIF", Pick.RAW to "RAW", Pick.VIDEO to "视频").forEach { (p, label) ->
                FilterChip(
                    selected = p in s.picks,
                    onClick = {
                        val newest = app.engine.newestCapture()
                        val next = togglePick(s, p, newest)
                        if (next == null) Toast.makeText(act, "至少要同步一种文件", Toast.LENGTH_SHORT).show()
                        else upd { togglePick(it, p, newest) ?: it }
                    },
                    label = { Text(label) },
                )
            }
        }
        Choice("只同步新拍的照片", s.scope == SyncScope.NEW_ONLY) { upd { it.copy(scope = SyncScope.NEW_ONLY) } }
        Choice("同步卡上全部照片", s.scope == SyncScope.ALL) { upd { it.copy(scope = SyncScope.ALL) } }
        TextButton(enabled = st.connections > 0, onClick = { confirmReset = true }) { Text("从现在起才算“新照片”") }
        if (st.connections == 0) Hint("连上相机后可用")
        if (confirmReset) {
            val newest = app.engine.newestCapture()
            AlertDialog(
                onDismissRequest = { confirmReset = false },
                title = { Text("从现在起才算新照片？") },
                text = {
                    Text(
                        "${st.camera ?: "这台相机"}卡上最新一张" + (newest?.let { "（${prettyStamp(it)}）" } ?: "") +
                            "及之前的照片都不再自动同步，只影响这台相机。需要时可以在“相机”页手动下载。",
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        confirmReset = false
                        scope.launch {
                            val at = withContext(Dispatchers.IO) { app.engine.resetNewSinceNow() }
                            Toast.makeText(
                                act, at?.let { "已重设：${prettyStamp(it)} 之后拍的才算新照片" } ?: "相机没连上，没有重设", Toast.LENGTH_LONG,
                            ).show()
                        }
                    }) { Text("重设") }
                },
                dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } },
            )
        }

        Section("保存位置")
        val dest = s.destination
        Choice("系统相册", dest is Destination.Media) {
            upd { it.copy(destination = Destination.Media("Pictures/ZSync")) }
        }
        if (dest is Destination.Media) {
            AutoSaveField(
                "Pictures/ 下的文件夹名", dest.relativeDir.removePrefix("Pictures/"),
                clean = { it.replace("..", "").trim('/') },
            ) { v -> upd { it.copy(destination = Destination.Media("Pictures/" + v.ifBlank { "ZSync" })) } }
        }
        Choice("自定义文件夹", dest is Destination.Tree) { pickTree.launch(null) }
        if (dest is Destination.Tree) {
            Text(dest.label, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { pickTree.launch(null) }) { Text("更换文件夹") }
        }
        Toggle("按拍摄日期分文件夹", s.separateByDate) { v -> upd { it.copy(separateByDate = v) } }
        Toggle("按类型分文件夹", s.separateByKind) { v -> upd { it.copy(separateByKind = v) } }

        // Only the way the sync tab uses now; the others fold away.
        LinkSettings(s.mode, s, ::upd)
        TextButton(onClick = { showOtherLinks = !showOtherLinks }) {
            Text(if (showOtherLinks) "收起其他连接方式的设置" else "其他连接方式的设置")
        }
        if (showOtherLinks) LinkMode.entries.filter { it != s.mode }.forEach { LinkSettings(it, s, ::upd) }

        Section("关机后蓝牙传图")
        Toggle("相机关机后用蓝牙接收照片", s.btBackground) { v ->
            if (v) act.requestBasePermissions(withBluetooth = true) { upd { it.copy(btBackground = true) } }
            else upd { it.copy(btBackground = false) }
        }
        if (s.btBackground) {
            Choice("小图（快）", s.btSize == com.z63.sync.data.BtImageSize.PREVIEW) {
                upd { it.copy(btSize = com.z63.sync.data.BtImageSize.PREVIEW) }
            }
            Choice("原图（慢）", s.btSize == com.z63.sync.data.BtImageSize.ORIGINAL) {
                upd { it.copy(btSize = com.z63.sync.data.BtImageSize.ORIGINAL) }
            }
            val bt by app.bt.status.collectAsState()
            Hint("状态：${bt.message}" + if (bt.received > 0) "，已收到 ${bt.received} 张" else "")
        }
        if (s.btBackground) Hint("相机上打开：网络菜单 → 连接智能设备 → 关机时上传")

        Section("蓝牙配对")
        BleSection(act, app)

        Section("后台运行")
        Toggle("传输时不让手机休眠", s.keepAliveWakeLock) { v -> upd { it.copy(keepAliveWakeLock = v) } }
        Toggle("手机开机后自动开始常驻同步", s.startOnBoot) { v -> upd { it.copy(startOnBoot = v) } }
        Row {
            OutlinedButton(enabled = !batteryFree, onClick = { act.requestIgnoreBatteryOptimizations() }) {
                Text(if (batteryFree) "电池优化：已关闭" else "关闭电池优化")
            }
            TextButton(onClick = { act.openAppDetails() }) { Text("应用详情") }
        }

        Section("版本")
        VersionRow()

        Section("排查问题")
        var uploading by remember { mutableStateOf(false) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showLog = true }) { Text("查看日志") }
            if (LogUploader.configured) {
                TextButton(enabled = !uploading, onClick = {
                    uploading = true
                    scope.launch {
                        val r = LogUploader.upload("manual")
                        uploading = false
                        Toast.makeText(act, r.fold({ "日志已上传" }, { "上传失败：${it.message}" }), Toast.LENGTH_LONG).show()
                    }
                }) { Text(if (uploading) "正在上传…" else "上传日志") }
            }
        }
        Toggle("出错或闪退后自动上传日志", s.logAutoUpload) { v -> upd { it.copy(logAutoUpload = v) } }

        Section("传输记录")
        Text("已记录 $historyCount 个已传文件", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { confirmClear = true }) { Text("清除传输记录") }
        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("清除传输记录？") },
                text = { Text("只清除 App 的去重记录，不删除任何照片。之后仍会按保存位置的同名同大小文件跳过。") },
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

/** The settings one link mode needs, under the name the sync tab uses for it. */
@Composable
private fun LinkSettings(mode: LinkMode, s: AppSettings, upd: ((AppSettings) -> AppSettings) -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    when (mode) {
        LinkMode.AP -> {
            Section("连接：相机热点")
            AutoSaveField("相机 Wi-Fi 名称（可不填）", s.apSsid, clean = { it.trim() }) { v -> upd { it.copy(apSsid = v) } }
            AutoSaveField("密码", s.apPassword, password = true) { v -> upd { it.copy(apPassword = v) } }
        }
        LinkMode.STA -> {
            Section("连接：同一局域网")
            AutoSaveField("相机 IP（可不填）", s.staHost, keyboard = KeyboardType.Uri, clean = { it.trim() }) { v -> upd { it.copy(staHost = v) } }
            Text("同时用几条连接下载：${s.threads}", fontWeight = FontWeight.Medium)
            Slider(
                value = s.threads.toFloat(), onValueChange = { v -> upd { it.copy(threads = v.toInt()) } },
                valueRange = 1f..4f, steps = 2,
            )
            TextButton(onClick = {
                com.z63.sync.App.instance.engine.resetParallel()
                Toast.makeText(ctx, "下次传输时会重新试多条连接", Toast.LENGTH_SHORT).show()
            }) { Text("重新试多条连接") }
        }
        LinkMode.BLE -> Unit // Only needs the pairing below.
    }
}

/**
 * A text setting saved when the field loses focus, on the keyboard's Done, or when the page goes
 * away; never on each keystroke, which would fight the input method.
 */
@Composable
private fun AutoSaveField(
    label: String,
    value: String,
    password: Boolean = false,
    keyboard: KeyboardType = KeyboardType.Text,
    clean: (String) -> String = { it },
    onSave: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(value) }
    var saved by remember { mutableStateOf(value) }
    var show by remember { mutableStateOf(false) }
    var justSaved by remember { mutableStateOf(false) }
    // onFocusChanged also reports "not focused" when the field first appears: ignore that one.
    var hadFocus by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    fun commit() {
        val v = clean(text)
        if (v != saved) {
            saved = v
            onSave(v)
            justSaved = true
        }
    }
    // Settings load after the first frame (and can change elsewhere): follow them unless the user has edits pending.
    LaunchedEffect(value) {
        if (value != saved) {
            if (clean(text) == saved) text = value
            saved = value
        }
    }
    val latestCommit by rememberUpdatedState(::commit)
    DisposableEffect(Unit) { onDispose { latestCommit() } }
    LaunchedEffect(justSaved) {
        if (justSaved) { kotlinx.coroutines.delay(2000); justSaved = false }
    }
    OutlinedTextField(
        text, { text = it; justSaved = false },
        label = { Text(label) }, singleLine = true,
        modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) hadFocus = true else if (hadFocus) commit() },
        supportingText = if (justSaved) ({ Text("已保存") }) else null,
        visualTransformation = if (password && !show) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = if (password) ({
            IconButton(onClick = { show = !show }) {
                Icon(if (show) Icons.Default.VisibilityOff else Icons.Default.Visibility, if (show) "隐藏密码" else "显示密码")
            }
        }) else null,
        keyboardOptions = KeyboardOptions(keyboardType = if (password) KeyboardType.Password else keyboard, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { commit(); focus.clearFocus() }),
    )
}

@Composable
fun Section(t: String, first: Boolean = false) {
    if (!first) HorizontalDivider(Modifier.padding(top = 6.dp))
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

private fun prettyStamp(d: String): String =
    if (d.length >= 13) "${d.substring(0, 4)}-${d.substring(4, 6)}-${d.substring(6, 8)} ${d.substring(9, 11)}:${d.substring(11, 13)}" else d

/**
 * Turns one original-file pick on or off. [newest] is the newest capture on the connected card
 * (camera clock), the new pick's cut-off. Null when it would leave nothing to sync.
 */
internal fun togglePick(cur: AppSettings, p: Pick, newest: String?): AppSettings? {
    if (p in cur.picks) {
        val n = cur.picks - p
        return if (n.isEmpty()) null else cur.copy(picks = n, pickSince = cur.pickSince - p)
    }
    return cur.copy(
        picks = cur.picks + p,
        pickSince = cur.pickSince + (p to (newest ?: com.z63.sync.data.PICK_PENDING)),
    )
}

/** Sets the resized copy to [p] (null: none); 2MP and 8MP exclude each other. Null when nothing would be left. */
internal fun setSmall(cur: AppSettings, p: Pick?, newest: String?): AppSettings? {
    val old = cur.picks.firstOrNull { it.resized }
    if (old == p) return cur
    val rest = cur.picks.filterNot { it.resized }.toSet()
    if (p == null) return if (rest.isEmpty()) null else cur.copy(picks = rest, pickSince = cur.pickSince - setOfNotNull(old))
    return cur.copy(
        picks = rest + p,
        pickSince = cur.pickSince - setOfNotNull(old) + (p to (newest ?: com.z63.sync.data.PICK_PENDING)),
    )
}

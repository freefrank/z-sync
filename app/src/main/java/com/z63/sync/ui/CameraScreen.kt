package com.z63.sync.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.z63.sync.App
import com.z63.sync.data.FileKind
import com.z63.sync.data.Pick
import com.z63.sync.sync.CamFile
import com.z63.sync.sync.DownloadPlan
import com.z63.sync.sync.FileStatus
import com.z63.sync.sync.Phase
import com.z63.sync.sync.RequestResult
import com.z63.sync.sync.SyncEngine
import com.z63.sync.sync.SyncState
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.style.TextAlign

// Keyed by file, not handle: handles are reused after a card swap.
private val thumbCache = object : LruCache<String, Bitmap>(24 shl 20) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}
private val previewCache = object : LruCache<String, Bitmap>(64 shl 20) {
    override fun sizeOf(key: String, value: Bitmap) = value.byteCount
}

/** Identifies a file on the card across scans; a reused handle gives a different id. */
private val CamFile.id get() = "${info.handle}|${info.fileName}|${info.captureDate}"

const val FILTER_FAILED = "failed"
private const val FILTER_ALL = "all"
private const val FILTER_PENDING = "pending"

private fun CamFile.notSaved() = status != FileStatus.DONE
private fun CamFile.failed() = status == FileStatus.FAILED || smallStatus == FileStatus.FAILED

private fun matches(f: CamFile, filter: String) = when (filter) {
    FILTER_ALL -> true
    FILTER_PENDING -> f.notSaved()
    FILTER_FAILED -> f.failed()
    else -> f.kind?.name == filter
}

/**
 * Browse what is on the card. Tap opens the large preview, long press starts multi-select;
 * downloads ignore the "new only" rule. [filterRequest] switches the filter once (from the sync tab).
 */
@Composable
fun CameraScreen(app: App, filterRequest: String?, onFilterTaken: () -> Unit, onConnect: () -> Unit) {
    val files by app.engine.files.collectAsState()
    val st by app.engine.state.collectAsState()
    var filter by rememberSaveable { mutableStateOf(FILTER_ALL) }
    LaunchedEffect(filterRequest) {
        if (filterRequest != null) { filter = filterRequest; onFilterTaken() }
    }
    var selected by rememberSaveable { mutableStateOf(setOf<String>()) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var previewAt by remember { mutableStateOf<Int?>(null) }
    val shown = remember(files, filter) { files.filter { matches(it, filter) } }
    // A rescan (or a card swap) drops picks that are no longer on the card.
    LaunchedEffect(files) {
        val ids = files.mapTo(HashSet()) { it.id }
        selected = selected.filterTo(HashSet()) { it in ids }
        if (selected.isEmpty()) selecting = false
    }
    val counts = remember(files) {
        Triple(files.count { it.notSaved() }, files.count { it.failed() }, files.groupingBy { it.kind }.eachCount())
    }
    val connected = st.connections > 0
    val ctx = LocalContext.current
    fun handlesOf(ids: Collection<String>) = files.filter { it.id in ids }.map { it.info.handle }
    val request = { handles: List<Int>, pick: Pick ->
        val r = app.engine.requestFiles(handles, pick)
        Toast.makeText(ctx, requestMessage(r, pick), Toast.LENGTH_LONG).show()
        r != null && r.queued > 0
    }
    BackHandler(enabled = selecting) { selected = emptySet(); selecting = false }

    Column(Modifier.fillMaxSize()) {
        if (files.isEmpty()) {
            EmptyState(st, onConnect)
            return@Column
        }
        if (!connected) {
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (st.running) "正在连接相机，下面是上次读到的内容" else "相机没连上，下面是上次读到的内容",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                )
                if (!st.running) TextButton(onClick = onConnect) { Text("连接") }
            }
        }
        if (selecting) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("已选 ${selected.size}", Modifier.weight(1f))
                TextButton(onClick = { selected = shown.filter { it.notSaved() }.mapTo(HashSet()) { it.id } }) { Text("全选未传") }
                TextButton(onClick = { selected = emptySet(); selecting = false }) { Text("取消") }
                DownloadButton(app, enabled = selected.isNotEmpty(), label = "下载", handles = { handlesOf(selected) }) { pick ->
                    if (request(handlesOf(selected), pick)) { selected = emptySet(); selecting = false }
                }
            }
        } else {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val (pending, failed, byKind) = counts
                FilterChip(selected = filter == FILTER_ALL, onClick = { filter = FILTER_ALL }, label = { Text("全部 ${files.size}") })
                if (pending > 0) FilterChip(selected = filter == FILTER_PENDING, onClick = { filter = FILTER_PENDING }, label = { Text("未传 $pending") })
                if (failed > 0 || filter == FILTER_FAILED) {
                    FilterChip(selected = filter == FILTER_FAILED, onClick = { filter = FILTER_FAILED }, label = { Text("没保存 $failed") })
                }
                FileKind.entries.forEach { k ->
                    val n = byKind[k] ?: 0
                    if (n > 0) FilterChip(selected = filter == k.name, onClick = { filter = k.name }, label = { Text("${k.label} $n") })
                }
            }
            Text(
                "点按看大图，长按多选",
                Modifier.padding(horizontal = 12.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (shown.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("这个分类下没有文件", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Column
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(108.dp),
            contentPadding = PaddingValues(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(shown, key = { it.id }) { f ->
                val id = f.id
                val isSel = id in selected
                Tile(
                    app, f, isSel,
                    onClick = {
                        if (selecting) {
                            selected = if (isSel) selected - id else selected + id
                            if (selected.isEmpty()) selecting = false
                        } else {
                            previewAt = shown.indexOf(f)
                        }
                    },
                    onLongClick = {
                        selecting = true
                        if (!isSel) selected = selected + id
                    },
                )
            }
        }
    }

    previewAt?.let { start ->
        if (shown.isEmpty()) previewAt = null
        else Preview(app, shown, start.coerceIn(0, shown.lastIndex), onClose = { previewAt = null }) { f, pick ->
            request(listOf(f.info.handle), pick)
        }
    }
}

/** No files yet: say whether the camera is missing, being reached, being read, or empty. */
@Composable
private fun EmptyState(st: SyncState, onConnect: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when {
            !st.running -> {
                Text("还没连上相机", style = MaterialTheme.typography.titleMedium)
                Text(
                    "连上后，这里会列出相机存储卡上的照片和视频，可以挑着下载。",
                    Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                )
                Button(onClick = onConnect, modifier = Modifier.padding(top = 16.dp)) { Text("开始同步并连接相机") }
            }
            st.connections == 0 -> {
                CircularProgressIndicator(Modifier.size(32.dp))
                Text("正在连接相机…", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                Text(st.problem ?: st.message, Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            st.phase == Phase.SCANNING -> {
                CircularProgressIndicator(Modifier.size(32.dp))
                Text("正在读取存储卡…", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                Text(st.message, Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            else -> Text("存储卡上没有照片或视频", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun requestMessage(r: RequestResult?, pick: Pick): String = when {
    r == null -> "相机没连上"
    r.queued == 0 && r.videosLeftOut > 0 && r.missing == 0 -> "选中的都是视频，请选“原视频”"
    r.queued == 0 -> "选中的文件没有${pickLabel(pick)}"
    else -> buildString {
        append("已加入下载：${r.queued} 个${pickLabel(pick)}")
        if (r.missing > 0) append("；${r.missing} 个没有这种格式")
        if (r.videosLeftOut > 0) append("；${r.videosLeftOut} 个视频没包含（可单独选“原视频”）")
    }
}

/** Lists only the choices the picked files have, with how many each covers. */
@Composable
private fun DownloadButton(app: App, enabled: Boolean, label: String, handles: () -> List<Int>, onPick: (Pick) -> Unit) {
    var plan by remember { mutableStateOf<DownloadPlan?>(null) }
    var count by remember { mutableStateOf(0) }
    val ctx = LocalContext.current
    Box {
        Button(enabled = enabled, onClick = {
            val hs = handles()
            val p = app.engine.plan(hs)
            count = hs.size
            if (p == null) Toast.makeText(ctx, "相机没连上", Toast.LENGTH_SHORT).show()
            else if (p.perPick.isEmpty()) Toast.makeText(ctx, "选中的文件没有可下载的格式", Toast.LENGTH_SHORT).show()
            else plan = p
        }) {
            Icon(Icons.Default.Download, null, Modifier.size(18.dp))
            Text(label, Modifier.padding(start = 4.dp))
        }
        DropdownMenu(expanded = plan != null, onDismissRequest = { plan = null }) {
            val p = plan ?: return@DropdownMenu
            SyncEngine.DOWNLOAD_PICKS.forEach { pick ->
                val n = p.perPick[pick] ?: return@forEach
                DropdownMenuItem(
                    text = { Text(pickLabel(pick, detail = true) + if (count > 1) " · $n 个" else "") },
                    onClick = { plan = null; onPick(pick) },
                )
            }
        }
    }
}

private fun pickLabel(p: Pick, detail: Boolean = false) = when (p) {
    Pick.MP2 -> if (detail) "2MP 小图（1920 像素）" else "2MP 小图"
    Pick.MP8 -> if (detail) "8MP（3840 像素）" else "8MP 小图"
    Pick.ORIGINAL -> "原片 JPEG/HEIF"
    Pick.RAW -> "RAW"
    Pick.VIDEO -> "原视频"
}

@Composable
private fun rememberThumb(app: App, f: CamFile): Bitmap? {
    val bmp by produceState<Bitmap?>(thumbCache.get(f.id), f.id) {
        if (value == null) {
            val bytes = app.engine.thumbnail(f.info.handle)
            value = bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
                ?.also { thumbCache.put(f.id, it) }
        }
    }
    return bmp
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Tile(app: App, f: CamFile, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val bmp = rememberThumb(app, f)
    Column(
        Modifier
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(4.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.5f).background(Color.Black), contentAlignment = Alignment.Center) {
            bmp?.let {
                Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } ?: Text(f.kind?.label ?: "?", color = Color.Gray)
            Badges(f, Modifier.align(Alignment.TopEnd))
            if (selected) {
                Text(
                    "✓", Modifier.align(Alignment.TopStart).background(MaterialTheme.colorScheme.primary).padding(horizontal = 6.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            }
        }
        Text(f.info.fileName, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            "%.1f MB".format(f.size / 1048576.0),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** ✓ original saved, ↓ queued, ! failed; a resized copy shows as "2MP✓" / "2MP↓". */
@Composable
private fun Badges(f: CamFile, modifier: Modifier) {
    val parts = buildList {
        when (f.status) {
            FileStatus.DONE -> add("✓" to Color(0xFF8BE28B))
            FileStatus.QUEUED -> add("↓" to Color(0xFFFFD400))
            FileStatus.FAILED -> add("!" to Color(0xFFFF8A80))
            else -> Unit
        }
        val small = f.small
        when (f.smallStatus) {
            FileStatus.DONE -> add("${small?.label}✓" to Color(0xFF8BE28B))
            FileStatus.QUEUED -> add("${small?.label}↓" to Color(0xFFFFD400))
            FileStatus.FAILED -> add("${small?.label}!" to Color(0xFFFF8A80))
            else -> Unit
        }
    }
    if (parts.isEmpty()) return
    Row(modifier.background(Color(0xAA000000)).padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        parts.forEach { (t, c) -> Text(t, color = c, style = MaterialTheme.typography.labelMedium) }
    }
}

@Composable
private fun Preview(app: App, files: List<CamFile>, start: Int, onClose: () -> Unit, onDownload: (CamFile, Pick) -> Unit) {
    val pager = rememberPagerState(initialPage = start) { files.size }
    var zoomed by remember { mutableStateOf(false) }
    val cfg = LocalConfiguration.current
    val longEdge = with(LocalDensity.current) { maxOf(cfg.screenWidthDp, cfg.screenHeightDp).dp.roundToPx() }.coerceIn(1280, 2560)
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(state = pager, userScrollEnabled = !zoomed, modifier = Modifier.fillMaxSize(), key = { files[it].id }) { i ->
                PreviewPage(app, files[i], longEdge, active = i == pager.currentPage) { zoomed = it }
            }
            val f = files.getOrNull(pager.currentPage) ?: return@Box
            Row(Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.Default.Close, "关闭", tint = Color.White) }
                Text("${pager.currentPage + 1} / ${files.size}", color = Color.White)
            }
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0x99000000)).safeDrawingPadding().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(f.info.fileName, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "%.1f MB  %s".format(f.size / 1048576.0, f.info.captureDate.take(15).let(::prettyDate)),
                        color = Color(0xFFBBBBBB), style = MaterialTheme.typography.bodySmall,
                    )
                }
                DownloadButton(app, enabled = true, label = "下载", handles = { listOf(f.info.handle) }) { onDownload(f, it) }
            }
        }
    }
}

@Composable
private fun PreviewPage(app: App, f: CamFile, longEdge: Int, active: Boolean, onZoom: (Boolean) -> Unit) {
    val thumb = rememberThumb(app, f)
    // (finished, bitmap): a RAW-only shot or a video finishes without a large picture.
    val loaded by produceState(previewCache.get(f.id)?.let { true to it } ?: (false to null), f.id) {
        if (!value.first) {
            val b = if (f.kind == FileKind.VIDEO) null
            else runCatching { app.engine.preview(f.info.handle, longEdge) }.getOrNull()?.also { previewCache.put(f.id, it) }
            value = true to b
        }
    }
    val big = loaded.second
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    if (!active && scale != 1f) { scale = 1f; offset = Offset.Zero }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = {
                    scale = if (scale > 1f) 1f else 2.5f
                    offset = Offset.Zero
                    onZoom(scale > 1f)
                })
            }
            .pointerInput(Unit) {
                // Pinch always zooms; one finger pans only while zoomed, otherwise the pager swipes.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val ev = awaitPointerEvent()
                        if (ev.changes.size > 1 || scale > 1f) {
                            scale = (scale * ev.calculateZoom()).coerceIn(1f, 6f)
                            offset = if (scale == 1f) Offset.Zero else offset + ev.calculatePan()
                            onZoom(scale > 1f)
                            ev.changes.forEach { it.consume() }
                        }
                    } while (ev.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val img = big ?: thumb
        if (img != null) {
            Image(
                img.asImageBitmap(), f.info.fileName,
                Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                },
                contentScale = ContentScale.Fit,
            )
        }
        if (big == null) {
            if (!loaded.first) {
                CircularProgressIndicator(Modifier.size(36.dp), color = Color.White)
            } else {
                val note = when {
                    f.kind == FileKind.VIDEO -> "视频只显示缩略图"
                    f.kind == FileKind.RAW -> "只有 RAW，显示缩略图"
                    app.engine.state.value.connections == 0 -> "相机未连接"
                    else -> "无法读取大图"
                }
                Text(note, Modifier.align(Alignment.BottomCenter).padding(bottom = 120.dp), color = Color(0xFFBBBBBB))
            }
        }
    }
}

private fun prettyDate(d: String): String =
    if (d.length >= 15) "${d.substring(0, 4)}-${d.substring(4, 6)}-${d.substring(6, 8)} ${d.substring(9, 11)}:${d.substring(11, 13)}:${d.substring(13, 15)}" else d

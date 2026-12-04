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
import com.z63.sync.sync.FileStatus

private val thumbCache = object : LruCache<Int, Bitmap>(24 shl 20) {
    override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
}
private val previewCache = object : LruCache<Int, Bitmap>(64 shl 20) {
    override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
}

private val DOWNLOAD_PICKS = listOf(Pick.MP2, Pick.MP8, Pick.ORIGINAL, Pick.RAW)

/**
 * Browse what is on the card. Tap opens the large preview, long press starts multi-select;
 * downloads ignore the "new only" rule and take one size for everything picked.
 */
@Composable
fun CameraScreen(app: App) {
    val files by app.engine.files.collectAsState()
    val st by app.engine.state.collectAsState()
    var kind by remember { mutableStateOf<FileKind?>(null) }
    val selected = remember { emptyList<Int>().toMutableStateList() }
    var selecting by remember { mutableStateOf(false) }
    var previewAt by remember { mutableStateOf<Int?>(null) }
    val shown = files.filter { kind == null || it.kind == kind }
    val ctx = LocalContext.current
    val request = { handles: List<Int>, pick: Pick ->
        val missing = app.engine.requestFiles(handles, pick)
        val msg = when {
            missing < 0 -> "相机未连接"
            missing == handles.size -> "所选照片没有${pick.label}"
            missing > 0 -> "已加入下载，$missing 张没有${pick.label}"
            else -> "已加入下载（${pick.label}）"
        }
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        missing >= 0
    }

    Column(Modifier.fillMaxSize()) {
        if (selecting) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("已选 ${selected.size}", Modifier.weight(1f))
                TextButton(onClick = {
                    selected.clear()
                    selected.addAll(shown.filter { it.status != FileStatus.DONE }.map { it.info.handle })
                }) { Text("全选未传") }
                TextButton(onClick = { selected.clear(); selecting = false }) { Text("取消") }
                DownloadButton(enabled = selected.isNotEmpty(), label = "下载") { pick ->
                    if (request(selected.toList(), pick)) { selected.clear(); selecting = false }
                }
            }
        } else {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(selected = kind == null, onClick = { kind = null }, label = { Text("全部 ${files.size}") })
                FileKind.entries.forEach { k ->
                    val n = files.count { it.kind == k }
                    if (n > 0) FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text("${k.label} $n") })
                }
            }
        }
        if (files.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (st.running) "正在读取相机内容…" else "开始同步后，这里显示相机存储卡上的文件",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }
        if (!selecting) {
            Text(
                "点按看大图，长按多选",
                Modifier.padding(horizontal = 12.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(108.dp),
            contentPadding = PaddingValues(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(shown, key = { it.info.handle }) { f ->
                val h = f.info.handle
                val isSel = h in selected
                Tile(
                    app, f, isSel,
                    onClick = {
                        if (selecting) {
                            if (isSel) selected.remove(h) else selected.add(h)
                            if (selected.isEmpty()) selecting = false
                        } else {
                            previewAt = shown.indexOf(f)
                        }
                    },
                    onLongClick = {
                        selecting = true
                        if (!isSel) selected.add(h)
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

@Composable
private fun DownloadButton(enabled: Boolean, label: String, onPick: (Pick) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Button(enabled = enabled, onClick = { open = true }) {
            Icon(Icons.Default.Download, null, Modifier.size(18.dp))
            Text(label, Modifier.padding(start = 4.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DOWNLOAD_PICKS.forEach { p ->
                DropdownMenuItem(
                    text = { Text(pickLabel(p)) },
                    onClick = { open = false; onPick(p) },
                )
            }
        }
    }
}

private fun pickLabel(p: Pick) = when (p) {
    Pick.MP2 -> "2MP 小图（1920 像素）"
    Pick.MP8 -> "8MP（3840 像素）"
    Pick.ORIGINAL -> "原片 JPEG/HEIF"
    Pick.RAW -> "RAW"
    Pick.VIDEO -> "视频"
}

@Composable
private fun rememberThumb(app: App, f: CamFile): Bitmap? {
    val bmp by produceState<Bitmap?>(thumbCache.get(f.info.handle), f.info.handle) {
        if (value == null) {
            val bytes = app.engine.thumbnail(f.info.handle)
            value = bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
                ?.also { thumbCache.put(f.info.handle, it) }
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
            HorizontalPager(state = pager, userScrollEnabled = !zoomed, modifier = Modifier.fillMaxSize(), key = { files[it].info.handle }) { i ->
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
                if (f.kind == FileKind.VIDEO) {
                    FilledTonalButton(onClick = { onDownload(f, Pick.ORIGINAL) }) { Text("下载") }
                } else {
                    DownloadButton(enabled = true, label = "下载") { onDownload(f, it) }
                }
            }
        }
    }
}

@Composable
private fun PreviewPage(app: App, f: CamFile, longEdge: Int, active: Boolean, onZoom: (Boolean) -> Unit) {
    val thumb = rememberThumb(app, f)
    // (finished, bitmap): a RAW-only shot or a video finishes without a large picture.
    val loaded by produceState(previewCache.get(f.info.handle)?.let { true to it } ?: (false to null), f.info.handle) {
        if (!value.first) {
            val b = if (f.kind == FileKind.VIDEO) null
            else runCatching { app.engine.preview(f.info.handle, longEdge) }.getOrNull()?.also { previewCache.put(f.info.handle, it) }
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

package com.z63.sync.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.z63.sync.App
import com.z63.sync.data.FileKind
import com.z63.sync.sync.CamFile
import com.z63.sync.sync.FileStatus

private val thumbCache = object : LruCache<Int, Bitmap>(24 shl 20) {
    override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
}

/** Browse what is on the card and pick files to download, regardless of the "new only" rule. */
@Composable
fun CameraScreen(app: App) {
    val files by app.engine.files.collectAsState()
    val st by app.engine.state.collectAsState()
    var kind by remember { mutableStateOf<FileKind?>(null) }
    val selected = remember { emptyList<Int>().toMutableStateList() }
    val shown = files.filter { kind == null || it.kind == kind }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = kind == null, onClick = { kind = null }, label = { Text("全部 ${files.size}") })
            FileKind.entries.forEach { k ->
                val n = files.count { it.kind == k }
                if (n > 0) FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text("${k.label} $n") })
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
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("已选 ${selected.size}", Modifier.weight(1f))
            TextButton(onClick = {
                selected.clear()
                selected.addAll(shown.filter { it.status != FileStatus.DONE }.map { it.info.handle })
            }) { Text("全选未传") }
            TextButton(onClick = { selected.clear() }) { Text("清除") }
            Button(
                enabled = selected.isNotEmpty(),
                onClick = { app.engine.requestFiles(selected.toList()); selected.clear() },
            ) { Text("下载所选") }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(108.dp),
            contentPadding = PaddingValues(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(shown, key = { it.info.handle }) { f ->
                val isSel = f.info.handle in selected
                Tile(app, f, isSel) {
                    if (isSel) selected.remove(f.info.handle) else selected.add(f.info.handle)
                }
            }
        }
    }
}

@Composable
private fun Tile(app: App, f: CamFile, selected: Boolean, onClick: () -> Unit) {
    val bmp by produceState<Bitmap?>(thumbCache.get(f.info.handle), f.info.handle) {
        if (value == null && f.kind != FileKind.VIDEO) {
            val bytes = app.engine.thumbnail(f.info.handle)
            value = bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
                ?.also { thumbCache.put(f.info.handle, it) }
        }
    }
    Column(
        Modifier
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(4.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.5f).background(Color.Black), contentAlignment = Alignment.Center) {
            bmp?.let {
                Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } ?: Text(f.kind?.label ?: "?", color = Color.Gray)
            val badge = when (f.status) {
                FileStatus.DONE -> "✓"
                FileStatus.QUEUED -> "↓"
                FileStatus.FAILED -> "!"
                else -> null
            }
            if (badge != null) {
                Text(
                    badge, Modifier.align(Alignment.TopEnd).background(Color(0xAA000000)).padding(horizontal = 5.dp),
                    color = if (f.status == FileStatus.DONE) Color(0xFF8BE28B) else Color(0xFFFFD400),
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

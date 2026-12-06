package com.z63.sync.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.z63.sync.App
import com.z63.sync.sync.LogBook
import com.z63.sync.sync.LogUploader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogScreen(act: MainActivity, onBack: () -> Unit) {
    val lines by LogBook.lines.collectAsState()
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    act.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                        val id = App.instance.identityName
                        out.write("Z Sync log, client \"$id\"\n".toByteArray())
                        LogBook.files().forEach { f -> f.inputStream().use { it.copyTo(out) } }
                    }
                }.isSuccess
            }
            Toast.makeText(act, if (ok) "日志已导出" else "导出失败", Toast.LENGTH_SHORT).show()
        }
    }
    LaunchedEffect(lines.size) { if (lines.isNotEmpty()) list.scrollToItem(lines.size - 1) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(start = 4.dp, end = 12.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回设置") }
            Text("日志", style = MaterialTheme.typography.titleMedium)
        }
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            OutlinedButton(onClick = {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                export.launch("zsync-log-$stamp.txt")
            }) { Text("导出完整日志") }
            if (LogUploader.configured) {
                TextButton(onClick = {
                    scope.launch {
                        val r = LogUploader.upload("manual")
                        Toast.makeText(
                            act,
                            r.fold({ "日志已上传" }, { "上传失败：${it.message}" }),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }) { Text("上传日志") }
            }
            TextButton(onClick = { LogBook.clearUi() }) { Text("清屏") }
        }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 10.dp), state = list) {
            items(lines) { l ->
                Text(
                    LogBook.format(l),
                    fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp,
                    color = when (l.level) {
                        'E' -> MaterialTheme.colorScheme.error
                        'W' -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
            }
        }
    }
}

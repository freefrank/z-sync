package com.z63.sync.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.z63.sync.BuildConfig
import com.z63.sync.update.Updater
import kotlinx.coroutines.launch

/** Prompt shown when the startup (or a manual) check finds a newer release. */
@Composable
fun UpdateDialog(act: MainActivity) {
    val st by Updater.state.collectAsState()
    val rel = st.available ?: return
    if (st.dismissed == rel.code && st.progress == null) return
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (st.progress == null) Updater.dismiss() },
        title = { Text("新版本 ${rel.name}") },
        text = {
            Column {
                Text(
                    "当前 ${BuildConfig.VERSION_NAME}，安装包 %.1f MB".format(rel.size / 1048576.0),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (rel.notes.isNotBlank()) {
                    Text(
                        rel.notes.trim().replace(Regex("(?m)^#+ *"), ""),
                        Modifier.padding(top = 8.dp).heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                st.progress?.let {
                    LinearProgressIndicator(progress = { it }, Modifier.fillMaxWidth().padding(top = 12.dp))
                    Text("正在下载 ${(it * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                }
                st.error?.let { Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = st.progress == null, onClick = { scope.launch { Updater.install(act) } }) { Text("更新") }
        },
        dismissButton = {
            TextButton(enabled = st.progress == null, onClick = { Updater.dismiss() }) { Text("稍后") }
        },
    )
}

/** Version line with a manual check, for the settings page. */
@Composable
fun VersionRow() {
    val st by Updater.state.collectAsState()
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Z Sync ${BuildConfig.VERSION_NAME}（构建 ${BuildConfig.VERSION_CODE}）")
            val line = when {
                st.available != null -> "可更新到 ${st.available!!.name}"
                else -> st.note
            }
            if (line != null) Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (Updater.configured) {
            OutlinedButton(enabled = !st.checking, onClick = { scope.launch { Updater.check(manual = true) } }) {
                Text(if (st.available != null) "更新" else "检查更新")
            }
        }
    }
}

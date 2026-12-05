package com.z63.sync.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridOff
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.TimerOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.z63.sync.App
import com.z63.sync.data.AppSettings
import com.z63.sync.data.GridStyle
import com.z63.sync.ptp.Control
import com.z63.sync.sync.Remote
import kotlinx.coroutines.launch

private val TIMERS = listOf(0, 2, 3, 5, 10)
private val TILES = listOf(Control.SHUTTER, Control.APERTURE, Control.ISO, Control.EV, Control.WB, Control.FOCUS)
private val Dim = Color(0xFFBBBBBB)

/** Live view with tap-to-focus, shooting settings and a shutter button. Live view runs only while this tab is shown. */
@Composable
fun RemoteScreen(app: App) {
    val remote = app.remote
    val st by remote.state.collectAsState()
    val prefs by app.settings.flow.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    fun upd(f: (AppSettings) -> AppSettings) = scope.launch { app.settings.update(f) }
    var open by remember { mutableStateOf<Control?>(null) }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> remote.start()
                Lifecycle.Event.ON_STOP -> remote.stop()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(obs)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) remote.start()
        onDispose {
            owner.lifecycle.removeObserver(obs)
            remote.stop()
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        TopBar(st.status, prefs.remoteGrid) { g -> upd { it.copy(remoteGrid = g) } }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val frame = st.frame
            if (frame != null) {
                val aspect = frame.width.toFloat() / frame.height
                Box(
                    Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = maxWidth / maxHeight > aspect)
                        .pointerInput(Unit) {
                            detectTapGestures { p ->
                                open = null
                                remote.focus(p.x / size.width, p.y / size.height)
                            }
                        },
                ) {
                    Image(frame.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    if (prefs.remoteGrid != GridStyle.NONE) {
                        Canvas(Modifier.fillMaxSize()) { grid(prefs.remoteGrid) }
                    }
                    st.afBox?.let { box ->
                        val color = when (st.focus) {
                            Remote.Focus.OK -> Color(0xFF4CAF50)
                            Remote.Focus.FAILED -> Color(0xFFF44336)
                            else -> Color.White
                        }
                        Canvas(Modifier.fillMaxSize()) {
                            drawRect(
                                color,
                                topLeft = Offset(box.left * size.width, box.top * size.height),
                                size = Size((box.right - box.left) * size.width, (box.bottom - box.top) * size.height),
                                style = Stroke(2.dp.toPx()),
                            )
                        }
                    }
                }
            } else if (st.connecting) {
                CircularProgressIndicator()
            }
            st.countdown?.let {
                Text(
                    it.toString(),
                    style = TextStyle(
                        color = Color.White, fontSize = 120.sp, fontWeight = FontWeight.Bold,
                        shadow = Shadow(Color.Black, Offset(0f, 4f), 12f),
                    ),
                )
            }
            st.message?.let {
                Text(
                    it, Modifier.align(Alignment.BottomCenter).padding(12.dp)
                        .background(Color(0x99000000), MaterialTheme.shapes.small).padding(horizontal = 10.dp, vertical = 6.dp),
                    color = Color.White, style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        val shown = open?.takeIf { it in st.controls }
        if (shown != null) {
            ValueStrip(shown, st.controls[shown]!!, st.controls[Control.AUTO_ISO].takeIf { shown == Control.ISO }, remote)
        }
        ControlRow(st, shown) { c ->
            val s = st.controls[c]
            if (s != null && !s.enabled) {
                open = null
                remote.set(c, s.desc.current) // explains why it is locked
            } else {
                open = if (open == c) null else c
            }
        }
        Row(
            Modifier.fillMaxWidth().height(112.dp).padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(st.lastShot ?: "", Modifier.weight(1f), color = Dim, style = MaterialTheme.typography.bodySmall)
            ShutterButton(
                enabled = st.countdown != null || (st.live && !st.shooting),
                busy = st.shooting,
                countdown = st.countdown,
            ) { remote.shoot(prefs.remoteTimer) }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                TimerPicker(prefs.remoteTimer) { t -> upd { it.copy(remoteTimer = t) } }
            }
        }
    }
}

private fun DrawScope.grid(style: GridStyle) {
    val cuts = if (style == GridStyle.GOLDEN) listOf(0.382f, 0.618f) else listOf(1f / 3, 2f / 3)
    val c = Color.White.copy(alpha = 0.55f)
    val w = 1.dp.toPx()
    cuts.forEach { f ->
        drawLine(c, Offset(size.width * f, 0f), Offset(size.width * f, size.height), w)
        drawLine(c, Offset(0f, size.height * f), Offset(size.width, size.height * f), w)
    }
}

@Composable
private fun TopBar(status: List<String>, grid: GridStyle, onGrid: (GridStyle) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().height(44.dp).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            status.forEach {
                Text(it, color = Color.White, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Box {
            TextButton(onClick = { menu = true }) {
                Icon(if (grid == GridStyle.NONE) Icons.Default.GridOff else Icons.Default.GridOn, null, tint = Color.White)
                Text(" " + if (grid == GridStyle.NONE) "网格" else grid.label, color = Color.White)
            }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                GridStyle.entries.forEach { g ->
                    DropdownMenuItem(
                        text = { Text((if (g == grid) "✓ " else "    ") + g.label) },
                        onClick = { menu = false; onGrid(g) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ControlRow(st: Remote.State, open: Control?, onTap: (Control) -> Unit) {
    val tiles = TILES.filter { it in st.controls }
    if (tiles.isEmpty()) return
    val autoIso = st.controls[Control.AUTO_ISO]?.desc?.current?.let { it != 0L } == true
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        tiles.forEach { c ->
            val s = st.controls.getValue(c)
            var value = c.format(s.code, s.desc.current)
            if (c == Control.ISO && autoIso) value += " A"
            Column(
                Modifier.width(76.dp).clip(RoundedCornerShape(8.dp))
                    .then(if (c == open) Modifier.border(1.dp, Color.White, RoundedCornerShape(8.dp)) else Modifier)
                    .background(Color(0xFF1E1E1E))
                    .clickable { onTap(c) }
                    .alpha(if (s.enabled) 1f else 0.4f)
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(c.label, color = Dim, style = MaterialTheme.typography.labelSmall)
                Text(value, color = Color.White, style = MaterialTheme.typography.titleSmall, maxLines = 1)
            }
        }
    }
}

@Composable
private fun ValueStrip(c: Control, s: Remote.Setting, autoIso: Remote.Setting?, remote: Remote) {
    val values = c.offered(s.code, s.desc.values)
    val list = rememberLazyListState()
    LaunchedEffect(c, values) {
        val i = values.indexOf(s.desc.current)
        if (i >= 0) list.scrollToItem((i - 2).coerceAtLeast(0))
    }
    Row(
        Modifier.fillMaxWidth().background(Color(0xFF141414)).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (autoIso != null) {
            val on = autoIso.desc.current != 0L
            Chip("自动", on, autoIso.enabled) { remote.set(Control.AUTO_ISO, if (on) 0 else 1) }
            Spacer(Modifier.width(4.dp))
        }
        if (values.isEmpty()) {
            Text("相机没有给出可选值", Modifier.padding(horizontal = 12.dp), color = Dim, style = MaterialTheme.typography.bodySmall)
        } else {
            LazyRow(state = list, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(values) { _, v ->
                    Chip(c.format(s.code, v), v == s.desc.current, true) { remote.set(c, v) }
                }
            }
        }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Text(
        text,
        Modifier.padding(start = 4.dp).clip(RoundedCornerShape(16.dp))
            .background(if (selected) Color.White else Color(0xFF2A2A2A))
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.4f)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        color = if (selected) Color.Black else Color.White,
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 1,
    )
}

@Composable
private fun TimerPicker(seconds: Int, onPick: (Int) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { menu = true }) {
            Icon(if (seconds == 0) Icons.Default.TimerOff else Icons.Default.Timer, null, tint = Color.White)
            Text(if (seconds == 0) " 定时" else " ${seconds}s", color = Color.White)
        }
        DropdownMenu(menu, onDismissRequest = { menu = false }) {
            TIMERS.forEach { t ->
                DropdownMenuItem(
                    text = { Text((if (t == seconds) "✓ " else "    ") + if (t == 0) "关" else "$t 秒") },
                    onClick = { menu = false; onPick(t) },
                )
            }
        }
    }
}

@Composable
private fun ShutterButton(enabled: Boolean, busy: Boolean, countdown: Int?, onClick: () -> Unit) {
    Box(
        Modifier.size(76.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape)
            .padding(8.dp).clip(CircleShape)
            .background(
                when {
                    countdown != null -> Color(0xFFF44336)
                    enabled -> Color.White
                    else -> Color(0xFF555555)
                },
            )
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        when {
            busy -> CircularProgressIndicator(Modifier.size(28.dp), color = Color.Black, strokeWidth = 3.dp)
            countdown != null -> Text("✕", color = Color.White, fontSize = 24.sp)
        }
    }
}

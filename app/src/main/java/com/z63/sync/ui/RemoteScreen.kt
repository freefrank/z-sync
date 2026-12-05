package com.z63.sync.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.GridOff
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.TimerOff
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.z63.sync.App
import com.z63.sync.data.AppSettings
import com.z63.sync.data.GridStyle
import com.z63.sync.ptp.Control
import com.z63.sync.sync.Guides
import com.z63.sync.sync.Remote
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val TIMERS = listOf(0, 2, 3, 5, 10)
/** Ordered for someone new to cameras: brightness first, the technical ones after. */
private val TILES = listOf(Control.EV, Control.ISO, Control.APERTURE, Control.SHUTTER, Control.WB)
private val Accent = Color(0xFFFFD400)
private val Dim = Color(0xFFB0B0B0)
private val Panel = Color(0xFF161616)
private val PanelHi = Color(0xFF2A2A2A)
private val MenuBg = Color(0xFF222222)

/** Live view with tap-to-focus, shooting settings and a shutter button. Live view runs only while this tab is shown. */
@Composable
fun RemoteScreen(app: App, onConnect: () -> Unit) {
    val remote = app.remote
    val st by remote.state.collectAsState()
    val prefs by app.settings.flow.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    fun upd(f: (AppSettings) -> AppSettings) = scope.launch { app.settings.update(f) }
    var open by remember { mutableStateOf<Control?>(null) }
    val haptic = LocalHapticFeedback.current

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
    // Notices fade out by themselves.
    LaunchedEffect(st.notice?.id) {
        val id = st.notice?.id ?: return@LaunchedEffect
        delay(3200)
        remote.dismiss(id)
    }
    // A flash over the picture and a tap on the hand when the shutter goes.
    val blink = remember { Animatable(0f) }
    LaunchedEffect(st.shooting) {
        if (st.shooting) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            blink.snapTo(0.75f)
        }
        // Also runs when shooting ends first, so the flash never stays half-drawn.
        blink.animateTo(0f, tween(220))
    }
    val shown = open?.takeIf { it in st.controls }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        TopBar(
            st, prefs,
            onGrid = { g -> upd { it.copy(remoteGrid = g) } },
            onCorner = { upd { it.copy(remoteSpiral = (it.remoteSpiral + 1) % 4) } },
            onRotate = { remote.rotate() },
        )
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val boxAspect = maxWidth / maxHeight
            when {
                st.offline -> Offline(onConnect)
                st.problem != null && !st.live -> Problem(st.problem!!)
                else -> Picture(remote, prefs, boxAspect, blink.value) { open = null }
            }
            if (st.connecting && !st.live) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Accent)
                    Spacer(Modifier.height(12.dp))
                    Text("正在打开相机画面…", color = Dim)
                }
            }
            if (st.live && st.problem != null) {
                Pill(st.problem!!, Modifier.align(Alignment.TopCenter).padding(top = 12.dp))
            }
            CountdownNumber(st.countdown)
            var lastNotice by remember { mutableStateOf("") }
            st.notice?.text?.let { lastNotice = it }
            // The value list floats over the bottom of the picture, so the picture never jumps.
            var lastShown by remember { mutableStateOf(Control.EV) }
            shown?.let { lastShown = it }
            androidx.compose.animation.AnimatedVisibility(
                visible = shown != null,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = slideInVertically(spring(stiffness = Spring.StiffnessMediumLow)) { it } + fadeIn(),
                exit = slideOutVertically(spring(stiffness = Spring.StiffnessMediumLow)) { it } + fadeOut(),
            ) {
                AnimatedContent(
                    targetState = lastShown,
                    transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) },
                    label = "strip",
                ) { c -> ValueStrip(c, st, remote) }
            }
            val noticeLift by animateDpAsState(if (shown != null) 120.dp else 12.dp, tween(220), label = "noticeLift")
            androidx.compose.animation.AnimatedVisibility(
                visible = st.notice != null,
                modifier = Modifier.align(Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp, bottom = noticeLift),
                enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { it / 2 },
                exit = fadeOut(tween(250)),
            ) { Pill(lastNotice) }
        }
        ControlRow(
            st, shown,
            onTap = { c ->
                if (remote.lockedReason(c) != null) {
                    open = null
                    remote.set(c, st.controls.getValue(c).desc.current) // shows why
                } else {
                    open = if (open == c) null else c
                }
            },
            onLongPress = { c ->
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                remote.reset(c)
            },
        )
        Row(
            Modifier.fillMaxWidth().height(116.dp).padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                if (!st.offline) st.shotsLeft?.let {
                    Text("还能拍 $it 张", color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                }
                AnimatedContent(st.lastShot, label = "shot", transitionSpec = { fadeIn() togetherWith fadeOut() }) {
                    Text(it ?: "", color = Dim, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
            }
            Shutter(
                enabled = st.countdown != null || (st.live && !st.shooting),
                busy = st.shooting,
                countdown = st.countdown,
                total = st.countdownTotal,
            ) { remote.shoot(prefs.remoteTimer) }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                TimerPicker(prefs.remoteTimer) { t -> upd { it.copy(remoteTimer = t) } }
            }
        }
    }
}

// ---------------------------------------------------------------------- picture

/** The live picture. Reads [Remote.view] itself, so new frames redraw only this. */
@Composable
private fun Picture(remote: Remote, prefs: AppSettings, boxAspect: Float, blink: Float, onTap: () -> Unit) {
    val v by remote.view.collectAsState()
    val frame = v.frame ?: return
    val aspect = frame.width.toFloat() / frame.height
    Box(
        Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = boxAspect > aspect)
            .pointerInput(Unit) {
                detectTapGestures { p ->
                    onTap()
                    remote.focus(p.x / size.width, p.y / size.height)
                }
            },
    ) {
        Image(frame.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        Crossfade(Triple(prefs.remoteGrid, prefs.remoteSpiral, aspect < 1f), animationSpec = tween(300), label = "grid") { (g, corner, portrait) ->
            if (g != GridStyle.NONE) Canvas(Modifier.fillMaxSize()) { guides(g, corner, portrait) }
        }
        FocusBox(v)
        if (blink > 0f) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = blink)))
    }
}

private fun DrawScope.guides(style: GridStyle, corner: Int, portrait: Boolean) {
    val line = Color.White.copy(alpha = 0.55f)
    val w = 1.dp.toPx()
    when (style) {
        GridStyle.THIRDS -> listOf(1f / 3, 2f / 3).forEach { f ->
            drawLine(line, Offset(size.width * f, 0f), Offset(size.width * f, size.height), w)
            drawLine(line, Offset(0f, size.height * f), Offset(size.width, size.height * f), w)
        }
        GridStyle.SPIRAL -> {
            val s = Guides.spiral(corner, portrait)
            s.squares.take(6).forEach { b ->
                drawRect(
                    Color.White.copy(alpha = 0.22f),
                    topLeft = Offset(b.left * size.width, b.top * size.height),
                    size = Size((b.right - b.left) * size.width, (b.bottom - b.top) * size.height),
                    style = Stroke(w),
                )
            }
            val path = Path()
            s.path.forEachIndexed { i, (x, y) ->
                if (i == 0) path.moveTo(x * size.width, y * size.height) else path.lineTo(x * size.width, y * size.height)
            }
            drawPath(path, Color.White.copy(alpha = 0.75f), style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round))
            val (ex, ey) = s.eye
            drawCircle(Accent.copy(alpha = 0.9f), 3.dp.toPx(), Offset(ex * size.width, ey * size.height))
        }
        GridStyle.NONE -> Unit
    }
}

@Composable
private fun FocusBox(v: Remote.View) {
    val box = v.afBox ?: return
    val color by animateColorAsState(
        when (v.focus) {
            Remote.Focus.OK -> Color(0xFF4CD964)
            Remote.Focus.FAILED -> Color(0xFFFF453A)
            Remote.Focus.BUSY -> Accent
            Remote.Focus.NONE -> Color.White
        },
        tween(200), label = "afColor",
    )
    // Pops in on a tap, then settles; fades back once the result has been seen.
    val pop = remember { Animatable(1f) }
    LaunchedEffect(v.focusTap) {
        if (v.focusTap > 0) {
            pop.snapTo(1.6f)
            pop.animateTo(1f, spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow))
        }
    }
    var bright by remember { mutableStateOf(false) }
    LaunchedEffect(v.focus, v.focusTap) {
        bright = v.focus != Remote.Focus.NONE
        if (v.focus == Remote.Focus.OK || v.focus == Remote.Focus.FAILED) {
            delay(2000)
            bright = false
        }
    }
    val alpha by animateFloatAsState(if (bright) 1f else 0.4f, tween(400), label = "afAlpha")
    Canvas(Modifier.fillMaxSize().alpha(alpha)) {
        val cx = (box.left + box.right) / 2 * size.width
        val cy = (box.top + box.bottom) / 2 * size.height
        val hw = (box.right - box.left) / 2 * size.width * pop.value
        val hh = (box.bottom - box.top) / 2 * size.height * pop.value
        val stroke = 2.dp.toPx()
        val arm = minOf(hw, hh) * 0.45f
        // Corner brackets, as on the camera's own screen.
        listOf(-1f to -1f, 1f to -1f, -1f to 1f, 1f to 1f).forEach { (sx, sy) ->
            val x = cx + sx * hw
            val y = cy + sy * hh
            drawLine(color, Offset(x, y), Offset(x - sx * arm, y), stroke, StrokeCap.Round)
            drawLine(color, Offset(x, y), Offset(x, y - sy * arm), stroke, StrokeCap.Round)
        }
    }
}

@Composable
private fun CountdownNumber(n: Int?) {
    AnimatedContent(
        targetState = n,
        transitionSpec = {
            (scaleIn(initialScale = 1.8f, animationSpec = tween(260)) + fadeIn(tween(200))) togetherWith
                (scaleOut(targetScale = 0.6f, animationSpec = tween(200)) + fadeOut(tween(160)))
        },
        label = "countdown",
    ) { left ->
        if (left != null) {
            Text(
                left.toString(),
                style = TextStyle(
                    color = Color.White, fontSize = 128.sp, fontWeight = FontWeight.Bold,
                    shadow = Shadow(Color.Black.copy(alpha = 0.6f), Offset(0f, 4f), 16f),
                ),
            )
        }
    }
}

@Composable
private fun Offline(onConnect: () -> Unit) {
    Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Default.WifiOff, null, Modifier.size(56.dp), tint = Dim)
        Spacer(Modifier.height(16.dp))
        Text("还没连上相机", color = Color.White, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(
            "先在“同步”页通过 Wi-Fi 连上相机，这里就会出现相机看到的画面。",
            color = Dim, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onConnect, colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color.Black)) {
            Text("去连接相机")
        }
    }
}

@Composable
private fun Problem(text: String) {
    Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = Dim, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
        Spacer(Modifier.height(16.dp))
        Text(text, color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun Pill(text: String, modifier: Modifier = Modifier) {
    Text(
        text, modifier.background(Color(0xCC1C1C1C), RoundedCornerShape(20.dp)).padding(horizontal = 14.dp, vertical = 8.dp),
        color = Color.White, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
    )
}

// ---------------------------------------------------------------------- bars

@Composable
private fun TopBar(st: Remote.State, prefs: AppSettings, onGrid: (GridStyle) -> Unit, onCorner: () -> Unit, onRotate: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().height(48.dp).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            // Readings from a camera that is gone would only mislead.
            if (st.offline) return@Row
            st.mode?.let {
                Text(
                    Control.modeName(it),
                    Modifier.border(1.dp, Color.White, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
                    color = Color.White, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                )
            }
            st.battery?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.BatteryFull, null, Modifier.size(18.dp), tint = if (it <= 20) Color(0xFFFF453A) else Color.White)
                    Text("$it%", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        if (st.live) BarButton(Icons.Default.ScreenRotation, "旋转", onRotate)
        AnimatedVisibility(prefs.remoteGrid == GridStyle.SPIRAL, enter = fadeIn() + expandHorizontally(), exit = fadeOut() + shrinkHorizontally()) {
            BarButton(Icons.Default.Autorenew, "螺旋" + Guides.CORNERS[prefs.remoteSpiral % 4], onCorner)
        }
        Box {
            BarButton(
                if (prefs.remoteGrid == GridStyle.NONE) Icons.Default.GridOff else Icons.Default.GridOn,
                "构图线",
            ) { menu = true }
            DropdownMenu(menu, onDismissRequest = { menu = false }, containerColor = MenuBg) {
                GridStyle.entries.forEach { g ->
                    DropdownMenuItem(
                        text = { MenuText(g.label, g == prefs.remoteGrid) },
                        onClick = { menu = false; onGrid(g) },
                    )
                }
            }
        }
    }
}

@Composable
private fun MenuText(text: String, selected: Boolean) {
    Text(
        (if (selected) "✓  " else "     ") + text,
        color = if (selected) Accent else Color.White,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
    )
}

@Composable
private fun BarButton(icon: ImageVector, label: String?, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(18.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = Color.White)
        if (label != null) {
            Spacer(Modifier.width(4.dp))
            Text(label, color = Color.White, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ControlRow(st: Remote.State, open: Control?, onTap: (Control) -> Unit, onLongPress: (Control) -> Unit) {
    val tiles = TILES.filter { it in st.controls }
    if (tiles.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        tiles.forEach { c ->
            val s = st.controls.getValue(c)
            val value = if (c == Control.ISO && st.autoIso) "自动" else c.format(s.code, s.desc.current)
            val selected = c == open
            val bg by animateColorAsState(if (selected) PanelHi else Panel, tween(180), label = "tileBg")
            val edge by animateColorAsState(if (selected) Accent else Color.Transparent, tween(180), label = "tileEdge")
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(bg)
                    .border(1.5.dp, edge, RoundedCornerShape(12.dp))
                    .combinedClickable(onClick = { onTap(c) }, onLongClick = { onLongPress(c) })
                    .alpha(if (s.enabled) 1f else 0.45f)
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!s.enabled) Icon(Icons.Default.Lock, null, Modifier.size(10.dp), tint = Dim)
                    Text(c.label, color = if (selected) Accent else Dim, style = MaterialTheme.typography.labelSmall)
                }
                AnimatedContent(
                    value,
                    transitionSpec = { (fadeIn(tween(160)) + slideInVertically { it / 3 }) togetherWith fadeOut(tween(100)) },
                    label = "tileValue",
                ) {
                    Text(it, color = Color.White, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }
}

/** One entry of the value list; [value] null stands for auto ISO. */
private class Option(val value: Long?, val label: String)

@Composable
private fun ValueStrip(c: Control, st: Remote.State, remote: Remote) {
    val s = st.controls[c] ?: return
    val haptic = LocalHapticFeedback.current
    val options = buildList {
        if (c == Control.ISO && st.controls[Control.AUTO_ISO] != null) add(Option(null, "自动"))
        c.offered(s.code, s.desc.values).forEach { add(Option(it, c.format(s.code, it))) }
    }
    val selected = when {
        c == Control.ISO && st.autoIso -> options.indexOfFirst { it.value == null }
        else -> options.indexOfFirst { it.value == s.desc.current }
    }
    // Offered only while there is something to go back to.
    val canReset = when (c) {
        Control.ISO -> st.controls[Control.AUTO_ISO] != null && !st.autoIso
        Control.EV, Control.WB -> c.resetValue(s.desc.values)?.let { it != s.desc.current } ?: false
        else -> false
    }
    Column(Modifier.fillMaxWidth().background(Panel.copy(alpha = 0.9f)).padding(top = 8.dp, bottom = 6.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(c.hint, Modifier.weight(1f), color = Dim, style = MaterialTheme.typography.bodySmall)
            if (canReset) {
                Text(
                    if (c == Control.EV) "恢复 ±0" else "恢复自动",
                    Modifier.padding(start = 8.dp).clip(RoundedCornerShape(14.dp))
                        .border(1.dp, Accent, RoundedCornerShape(14.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            remote.reset(c)
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    color = Accent, style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        if (options.isEmpty()) {
            Text("相机没有给出可选值", Modifier.padding(horizontal = 14.dp), color = Dim, style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        val list = rememberLazyListState(initialFirstVisibleItemIndex = (selected - 2).coerceAtLeast(0))
        val density = LocalDensity.current
        // Keep the chosen value in the middle.
        LaunchedEffect(selected) {
            if (selected < 0) return@LaunchedEffect
            val info = list.layoutInfo
            val itemW = info.visibleItemsInfo.firstOrNull { it.index == selected }?.size ?: with(density) { 64.dp.roundToPx() }
            val viewW = info.viewportEndOffset - info.viewportStartOffset
            list.animateScrollToItem(selected, -(viewW / 2 - itemW / 2))
        }
        LazyRow(
            state = list,
            flingBehavior = rememberSnapFlingBehavior(list),
            contentPadding = PaddingValues(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(options) { i, o ->
                Chip(o.label, i == selected) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (c == Control.ISO) remote.pickIso(o.value) else o.value?.let { remote.set(c, it) }
                }
            }
        }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (selected) Accent else PanelHi, tween(160), label = "chipBg")
    val fg by animateColorAsState(if (selected) Color.Black else Color.White, tween(160), label = "chipFg")
    Text(
        text,
        Modifier.clip(RoundedCornerShape(18.dp)).background(bg).clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp),
        color = fg, style = MaterialTheme.typography.bodyLarge, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        maxLines = 1,
    )
}

@Composable
private fun TimerPicker(seconds: Int, onPick: (Int) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val bg by animateColorAsState(if (seconds > 0) Accent else Panel, tween(180), label = "timerBg")
    val fg = if (seconds > 0) Color.Black else Color.White
    Box {
        Row(
            Modifier.clip(RoundedCornerShape(20.dp)).background(bg)
                .clickable { menu = true }.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (seconds == 0) Icons.Default.TimerOff else Icons.Default.Timer, null, Modifier.size(20.dp), tint = fg)
            Spacer(Modifier.width(4.dp))
            Text(if (seconds == 0) "定时" else "$seconds 秒", color = fg, style = MaterialTheme.typography.bodyMedium)
        }
        DropdownMenu(menu, onDismissRequest = { menu = false }, containerColor = MenuBg) {
            TIMERS.forEach { t ->
                DropdownMenuItem(
                    text = { MenuText(if (t == 0) "不定时" else "$t 秒后拍", t == seconds) },
                    onClick = { menu = false; onPick(t) },
                )
            }
        }
    }
}

@Composable
private fun Shutter(enabled: Boolean, busy: Boolean, countdown: Int?, total: Int, onClick: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed) 0.86f else 1f,
        spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium), label = "press",
    )
    val fill by animateColorAsState(
        when {
            countdown != null -> Color(0xFFFF453A)
            enabled -> Color.White
            else -> Color(0xFF4A4A4A)
        },
        tween(200), label = "shutterFill",
    )
    // Fills once over the whole countdown.
    val progress = remember { Animatable(0f) }
    LaunchedEffect(countdown != null, total) {
        if (countdown != null && total > 0) {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(total * 1000, easing = LinearEasing))
        } else {
            progress.snapTo(0f)
        }
    }
    Box(Modifier.size(84.dp).scale(scale), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val sw = 4.dp.toPx()
            drawCircle(Color.White, radius = size.minDimension / 2 - sw / 2, style = Stroke(sw))
            if (progress.value > 0f) {
                drawArc(
                    Accent, -90f, 360f * progress.value, false,
                    topLeft = Offset(sw / 2, sw / 2), size = Size(size.width - sw, size.height - sw),
                    style = Stroke(sw, cap = StrokeCap.Round),
                )
            }
        }
        Box(
            Modifier.size(66.dp).clip(CircleShape).background(fill)
                .clickable(interactionSource = press, indication = null, enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            when {
                busy -> CircularProgressIndicator(Modifier.size(28.dp), color = Color.Black, strokeWidth = 3.dp)
                countdown != null -> Text("取消", color = Color.White, fontWeight = FontWeight.Bold)
            }
        }
    }
}

package com.z63.sync.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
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
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import com.z63.sync.sync.Fit
import com.z63.sync.sync.Guides
import com.z63.sync.sync.Remote
import com.z63.sync.sync.SyncState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
    val sync by app.engine.state.collectAsState()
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
    // A flash over the picture and a tap on the hand once the camera has taken the release;
    // a refused press gets neither, only the reason by the shutter.
    val blink = remember { Animatable(0f) }
    var seenShot by remember { mutableStateOf(st.shotId) }
    LaunchedEffect(st.shotId) {
        if (st.shotId != seenShot) {
            seenShot = st.shotId
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            blink.snapTo(0.75f)
            blink.animateTo(0f, tween(220))
        }
    }
    val shown = open?.takeIf { it in st.controls }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val boxAspect = maxWidth / maxHeight
            val density = LocalDensity.current
            var panelHeight by remember { mutableIntStateOf(0) }
            val panelDp = with(density) { panelHeight.toDp() }
            val aspect by remember(remote) {
                remote.view.map { v -> v.frame?.let { it.width.toFloat() / it.height } }.distinctUntilChanged()
            }.collectAsState(initial = null)
            // Centred; an open value panel pushes a landscape picture up just enough to stay clear.
            val lift by animateDpAsState(
                if (shown != null && aspect != null) {
                    Fit.lift(maxWidth.value, maxHeight.value, aspect!!, panelDp.value).dp
                } else 0.dp,
                spring(stiffness = Spring.StiffnessMediumLow), label = "lift",
            )
            when {
                st.offline -> Offline(sync, onConnect)
                st.problem != null && !st.live -> Problem(st.problem!!, waiting = !st.unsupported)
                else -> Picture(remote, prefs, boxAspect, blink.value, Modifier.offset(y = -lift)) { open = null }
            }
            if (st.connecting && !st.live) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Accent)
                    Spacer(Modifier.height(12.dp))
                    Text("正在打开相机画面…", color = Dim)
                }
            }
            // Readings from a camera that is gone would only mislead.
            if (!st.offline) Readings(st, Modifier.align(Alignment.TopStart), onRotate = { remote.rotate() })
            if (st.live && st.problem != null) {
                Pill(st.problem!!, Modifier.align(Alignment.TopCenter).padding(top = 48.dp))
            } else if (st.live && sync.queued > 0) {
                // Downloads wait while this tab holds the link; say so instead of looking stuck.
                Pill("还有 ${sync.queued} 个文件待传，离开遥控页后继续", Modifier.align(Alignment.TopCenter).padding(top = 48.dp))
            }
            CountdownNumber(st.countdown)
            var lastNotice by remember { mutableStateOf("") }
            // A refused shot stays until the next press; short notices take the slot meanwhile.
            val bottomText = st.notice?.text ?: st.shotProblem
            bottomText?.let { lastNotice = it }
            // The value panel floats over the bottom, so the picture never jumps.
            var lastShown by remember { mutableStateOf(Control.EV) }
            shown?.let { lastShown = it }
            androidx.compose.animation.AnimatedVisibility(
                visible = shown != null,
                modifier = Modifier.align(Alignment.BottomCenter).onSizeChanged { panelHeight = it.height },
                enter = slideInVertically(spring(stiffness = Spring.StiffnessMediumLow)) { it } + fadeIn(),
                exit = slideOutVertically(spring(stiffness = Spring.StiffnessMediumLow)) { it } + fadeOut(),
            ) {
                AnimatedContent(
                    targetState = lastShown,
                    transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(120)) },
                    label = "panel",
                ) { c -> ValuePanel(c, st, remote) }
            }
            val noticeLift by animateDpAsState(
                if (shown != null) with(density) { panelHeight.toDp() } + 12.dp else 12.dp,
                tween(220), label = "noticeLift",
            )
            androidx.compose.animation.AnimatedVisibility(
                visible = bottomText != null,
                modifier = Modifier.align(Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp, bottom = noticeLift),
                enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { it / 2 },
                exit = fadeOut(tween(250)),
            ) { Pill(lastNotice, warn = st.notice == null && st.shotProblem != null) }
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
        ActionRow(
            st, prefs,
            onGuides = { g, corner -> upd { it.copy(remoteGrid = g, remoteSpiral = corner ?: it.remoteSpiral) } },
            onTimer = { t -> upd { it.copy(remoteTimer = t) } },
            onShoot = { remote.shoot(prefs.remoteTimer) },
        )
    }
}

// ---------------------------------------------------------------------- picture

/** The live picture. Reads [Remote.view] itself, so new frames redraw only this. */
@Composable
private fun Picture(remote: Remote, prefs: AppSettings, boxAspect: Float, blink: Float, modifier: Modifier, onTap: () -> Unit) {
    val v by remote.view.collectAsState()
    val frame = v.frame ?: return
    val aspect = frame.width.toFloat() / frame.height
    Box(
        modifier.aspectRatio(aspect, matchHeightConstraintsFirst = boxAspect > aspect)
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
private fun Offline(sync: SyncState, onConnect: () -> Unit) {
    Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (sync.running) {
            // Already trying: show how it goes rather than a button that does nothing new.
            CircularProgressIndicator(color = Accent)
            Spacer(Modifier.height(16.dp))
            Text("正在连接相机…", color = Color.White, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(8.dp))
            Text(sync.problem ?: sync.message, color = Dim, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
            return@Column
        }
        Icon(Icons.Default.WifiOff, null, Modifier.size(56.dp), tint = Dim)
        Spacer(Modifier.height(16.dp))
        Text("还没连上相机", color = Color.White, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(
            "连上相机的 Wi-Fi 后，这里会出现相机看到的画面。",
            color = Dim, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onConnect, colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color.Black)) {
            Text("开始同步并连接相机")
        }
    }
}

@Composable
private fun Problem(text: String, waiting: Boolean) {
    Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (waiting) CircularProgressIndicator(color = Dim, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
        else Icon(Icons.Default.WifiOff, null, Modifier.size(40.dp), tint = Dim)
        Spacer(Modifier.height(16.dp))
        Text(text, color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun Pill(text: String, modifier: Modifier = Modifier, warn: Boolean = false) {
    Text(
        text, modifier.background(if (warn) Color(0xE6B3261E) else Color(0xCC1C1C1C), RoundedCornerShape(20.dp)).padding(horizontal = 14.dp, vertical = 8.dp),
        color = Color.White, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
    )
}

// ---------------------------------------------------------------------- bars

/** Mode, battery, shots left and the last shot, over the top edge of the picture. */
@Composable
private fun Readings(st: Remote.State, modifier: Modifier, onRotate: () -> Unit) {
    val shade = TextStyle(color = Color.White, shadow = Shadow(Color.Black.copy(alpha = 0.8f), Offset(0f, 1f), 6f))
    Row(
        modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.45f), Color.Transparent)))
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        st.mode?.let {
            Text(
                Control.modeName(it),
                Modifier.border(1.dp, Color.White, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
                style = shade, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            )
        }
        st.battery?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.BatteryFull, null, Modifier.size(16.dp), tint = if (it <= 20) Color(0xFFFF453A) else Color.White)
                Text("$it%", style = shade, fontSize = 13.sp)
            }
        }
        st.shotsLeft?.let { Text("还能拍 $it 张", style = shade, fontSize = 13.sp, maxLines = 1) }
        Spacer(Modifier.weight(1f))
        AnimatedContent(st.lastShot, label = "shot", transitionSpec = { fadeIn() togetherWith fadeOut() }) {
            Text(it ?: "", style = shade.copy(color = Color(0xFFD8D8D8)), fontSize = 12.sp, maxLines = 1)
        }
        if (st.live) {
            Icon(
                Icons.Default.ScreenRotation, "旋转",
                Modifier.size(32.dp).clip(CircleShape).clickable(onClick = onRotate).padding(6.dp),
                tint = Color.White,
            )
        }
    }
}

/** Everything the thumb needs, at the bottom: guides, shutter, timer. */
@Composable
private fun ActionRow(
    st: Remote.State,
    prefs: AppSettings,
    onGuides: (GridStyle, Int?) -> Unit,
    onTimer: (Int) -> Unit,
    onShoot: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(76.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { GuidesButton(prefs, onGuides) }
        Shutter(
            enabled = st.countdown != null || (st.live && !st.shooting),
            busy = st.shooting,
            countdown = st.countdown,
            total = st.countdownTotal,
            onClick = onShoot,
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { TimerButton(prefs.remoteTimer, onTimer) }
    }
}

@Composable
private fun GuidesButton(prefs: AppSettings, onPick: (GridStyle, Int?) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val g = prefs.remoteGrid
    val corner = prefs.remoteSpiral % 4
    Box {
        ActionButton(
            if (g == GridStyle.NONE) Icons.Default.GridOff else Icons.Default.GridOn,
            when (g) {
                GridStyle.NONE -> "构图线"
                GridStyle.SPIRAL -> "螺旋" + Guides.CORNERS[corner]
                else -> g.label
            },
            active = g != GridStyle.NONE,
        ) { menu = true }
        DropdownMenu(menu, onDismissRequest = { menu = false }, containerColor = MenuBg) {
            DropdownMenuItem(text = { MenuText("关", g == GridStyle.NONE) }, onClick = { menu = false; onPick(GridStyle.NONE, null) })
            DropdownMenuItem(text = { MenuText("三分线", g == GridStyle.THIRDS) }, onClick = { menu = false; onPick(GridStyle.THIRDS, null) })
            Guides.CORNERS.forEachIndexed { i, name ->
                DropdownMenuItem(
                    text = { MenuText("黄金螺旋 · $name", g == GridStyle.SPIRAL && i == corner) },
                    onClick = { menu = false; onPick(GridStyle.SPIRAL, i) },
                )
            }
        }
    }
}

@Composable
private fun ActionButton(icon: ImageVector, label: String, active: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val fg by animateColorAsState(if (active) Accent else Color.White, tween(180), label = "actionFg")
    Column(
        Modifier.width(72.dp).clip(RoundedCornerShape(14.dp)).clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.35f).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(PanelHi), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(22.dp), tint = fg)
        }
        Spacer(Modifier.height(3.dp))
        Text(label, color = if (active) Accent else Dim, fontSize = 11.sp, maxLines = 1)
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ControlRow(st: Remote.State, open: Control?, onTap: (Control) -> Unit, onLongPress: (Control) -> Unit) {
    val tiles = TILES.filter { it in st.controls }
    if (tiles.isEmpty()) return
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 6.dp),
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
                    .padding(vertical = 5.dp),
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
                    Text(it, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }
}

/** One entry of the value list; [value] null stands for auto ISO. [major] marks a whole stop. */
private class Option(val value: Long?, val label: String, val major: Boolean)

/** Distance between neighbouring values on the dial. */
private val STEP = 26.dp

@Composable
private fun ValuePanel(c: Control, st: Remote.State, remote: Remote) {
    val s = st.controls[c] ?: return
    val haptic = LocalHapticFeedback.current
    val options = buildList {
        if (c == Control.ISO && st.controls[Control.AUTO_ISO] != null) add(Option(null, "自动", true))
        c.offered(s.code, s.desc.values).forEach { add(Option(it, c.format(s.code, it), c.major(s.code, it))) }
    }
    val selected = when {
        c == Control.ISO && st.autoIso -> options.indexOfFirst { it.value == null }
        else -> options.indexOfFirst { it.value == s.desc.current }
    }
    fun pick(o: Option) {
        if (c == Control.ISO) remote.pickIso(o.value) else o.value?.let { remote.set(c, it) }
    }
    // Offered only while there is something to go back to.
    val canReset = when (c) {
        Control.ISO -> st.controls[Control.AUTO_ISO] != null && !st.autoIso
        Control.EV, Control.WB -> c.resetValue(s.desc.values)?.let { it != s.desc.current } ?: false
        else -> false
    }
    // Where the dial points while it turns; the camera's value otherwise.
    var pointed by remember(c) { mutableIntStateOf(selected) }
    val readout = options.getOrNull(if (c == Control.WB) selected else pointed)?.label
        ?: c.format(s.code, s.desc.current)
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
            .background(Panel.copy(alpha = 0.92f))
            // Taps on the panel must not reach the picture under it (that would refocus).
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(top = 10.dp, bottom = 8.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(c.label, color = Dim, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.width(10.dp))
            Text(readout, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Spacer(Modifier.weight(1f))
            if (canReset) {
                Text(
                    if (c == Control.EV) "恢复 ±0" else "恢复自动",
                    Modifier.padding(start = 8.dp).clip(RoundedCornerShape(14.dp))
                        .border(1.dp, Accent, RoundedCornerShape(14.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            remote.reset(c)
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    color = Accent, style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        when {
            options.isEmpty() ->
                Text("相机没有给出可选值", Modifier.padding(horizontal = 16.dp), color = Dim, style = MaterialTheme.typography.bodySmall)
            c == Control.WB -> Chips(options, selected, ::pick)
            else -> Dial(options, selected, onPoint = { pointed = it }) { pick(options[it]) }
        }
    }
}

/** White balance: a few named choices, as chips. */
@Composable
private fun Chips(options: List<Option>, selected: Int, onPick: (Option) -> Unit) {
    val haptic = LocalHapticFeedback.current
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
                onPick(o)
            }
        }
    }
}

/**
 * A ruler under a fixed needle: drag or fling it, or tap a tick. Each value passed gives a light
 * tick on the hand, whole stops a firmer one. The camera is asked only once the dial comes to
 * rest; if it refuses, the dial turns back to the camera's value.
 */
@Composable
private fun Dial(options: List<Option>, selected: Int, onPoint: (Int) -> Unit, onPick: (Int) -> Unit) {
    val view = LocalView.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val measurer = rememberTextMeasurer()
    val step = with(density) { STEP.toPx() }
    val last = options.lastIndex
    val pos = remember { Animatable(selected.coerceAtLeast(0).toFloat()) }
    var touching by remember { mutableStateOf(false) }
    var releasedAt by remember { mutableLongStateOf(0L) }
    val current by rememberUpdatedState(selected)
    val point by rememberUpdatedState(onPoint)
    val pickNow by rememberUpdatedState(onPick)

    // Follow the camera while the hand is off the dial. Right after a release, give the camera a
    // moment: if nothing comes back (the value was not taken), turn back to what it has.
    LaunchedEffect(selected) {
        snapshotFlow { touching }.collect { t ->
            if (t || selected < 0) return@collect
            val wait = 900 - (System.currentTimeMillis() - releasedAt)
            if (pos.value.roundToInt() != selected && wait > 0) delay(wait)
            // A touch stops this animation; keep following afterwards.
            if (!touching) try {
                pos.animateTo(selected.toFloat(), spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow))
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
            }
        }
    }
    val opts by rememberUpdatedState(options)
    LaunchedEffect(last) {
        var prev = -1
        snapshotFlow { pos.value.roundToInt().coerceIn(0, last.coerceAtLeast(0)) }.collect { i ->
            point(i)
            if (prev >= 0 && i != prev && touching) {
                view.performHapticFeedback(
                    if (opts.getOrNull(i)?.major == true) HapticFeedbackConstants.VIRTUAL_KEY else HapticFeedbackConstants.CLOCK_TICK,
                )
            }
            prev = i
        }
    }

    suspend fun settle(target: Int, velocity: Float) {
        pos.animateTo(target.toFloat(), spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessLow), initialVelocity = velocity)
        releasedAt = System.currentTimeMillis()
        touching = false
        if (target != current) pickNow(target)
    }

    val labels = remember(options.map { it.label }) {
        val style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium)
        options.map { if (it.major) measurer.measure(it.label, style) else null }
    }
    Canvas(
        Modifier.fillMaxWidth().height(60.dp)
            .pointerInput(last) {
                val tracker = VelocityTracker()
                detectHorizontalDragGestures(
                    onDragStart = {
                        touching = true
                        tracker.resetTracking()
                        scope.launch { pos.stop() }
                    },
                    onDragEnd = {
                        val v = -tracker.calculateVelocity().x / step // values per second
                        val target = (pos.value + v * 0.2f).roundToInt().coerceIn(0, last)
                        scope.launch { settle(target, v) }
                    },
                    onDragCancel = { scope.launch { settle(pos.value.roundToInt().coerceIn(0, last), 0f) } },
                ) { change, dx ->
                    change.consume()
                    tracker.addPosition(change.uptimeMillis, change.position)
                    scope.launch { pos.snapTo((pos.value - dx / step).coerceIn(-0.4f, last + 0.4f)) }
                }
            }
            .pointerInput(last) {
                detectTapGestures { p ->
                    touching = true
                    val target = (pos.value + (p.x - size.width / 2f) / step).roundToInt().coerceIn(0, last)
                    scope.launch { settle(target, 0f) }
                }
            },
    ) {
        val cx = size.width / 2
        val base = size.height - 4.dp.toPx()
        val from = floor(pos.value - cx / step).toInt().coerceAtLeast(0)
        val to = ceil(pos.value + cx / step).toInt().coerceAtMost(last)
        val numbered = ArrayList<Pair<Float, Int>>()
        for (i in from..to) {
            val o = options[i]
            val x = cx + (i - pos.value) * step
            val d = abs(x - cx) / cx
            val fade = (1f - d * d * 0.85f).coerceIn(0.12f, 1f)
            val h = if (o.major) 18.dp.toPx() else 9.dp.toPx()
            drawLine(
                Color.White.copy(alpha = fade * if (o.major) 0.95f else 0.6f),
                Offset(x, base - h), Offset(x, base),
                strokeWidth = if (o.major) 2.dp.toPx() else 1.5.dp.toPx(), cap = StrokeCap.Round,
            )
            if (o.major) numbered += x to i
        }
        // Numbers nearest the needle first; one that would run into a drawn one is left out.
        val gap = 6.dp.toPx()
        val drawn = ArrayList<ClosedFloatingPointRange<Float>>()
        numbered.sortedBy { abs(it.first - cx) }.forEach { (x, i) ->
            val t = labels.getOrNull(i) ?: return@forEach
            val left = x - t.size.width / 2f
            val span = left - gap..left + t.size.width + gap
            if (drawn.any { it.start < span.endInclusive && span.start < it.endInclusive }) return@forEach
            drawn += span
            val fade = (1f - (abs(x - cx) / cx).let { it * it } * 0.85f).coerceIn(0.12f, 1f)
            val near = abs(x - cx) < step / 2
            drawText(t, color = if (near) Accent else Color.White, topLeft = Offset(left, 0f), alpha = fade)
        }
        drawLine(Accent, Offset(cx, 20.dp.toPx()), Offset(cx, size.height), strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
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
private fun TimerButton(seconds: Int, onPick: (Int) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        ActionButton(
            if (seconds == 0) Icons.Default.TimerOff else Icons.Default.Timer,
            if (seconds == 0) "定时" else "$seconds 秒",
            active = seconds > 0,
        ) { menu = true }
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
    Box(Modifier.size(68.dp).scale(scale), contentAlignment = Alignment.Center) {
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
            Modifier.size(54.dp).clip(CircleShape).background(fill)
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

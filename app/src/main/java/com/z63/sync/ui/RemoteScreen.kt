package com.z63.sync.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.z63.sync.App
import com.z63.sync.sync.Remote

/** Live view with tap-to-focus and a shutter button. Live view runs only while this tab is shown. */
@Composable
fun RemoteScreen(app: App) {
    val remote = app.remote
    val st by remote.state.collectAsState()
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
        ExposureBar(st.exposure)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val frame = st.frame
            if (frame != null) {
                val aspect = frame.width.toFloat() / frame.height
                Box(
                    Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = maxWidth / maxHeight > aspect)
                        .pointerInput(Unit) {
                            detectTapGestures { p -> remote.focus(p.x / size.width, p.y / size.height) }
                        },
                ) {
                    Image(frame.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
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
            st.message?.let {
                Text(
                    it, Modifier.align(Alignment.BottomCenter).padding(12.dp)
                        .background(Color(0x99000000), MaterialTheme.shapes.small).padding(horizontal = 10.dp, vertical = 6.dp),
                    color = Color.White, style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().height(112.dp).padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                st.lastShot ?: "", Modifier.weight(1f),
                color = Color(0xFFBBBBBB), style = MaterialTheme.typography.bodySmall,
            )
            ShutterButton(enabled = st.live && !st.shooting, busy = st.shooting) { remote.shoot() }
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun ShutterButton(enabled: Boolean, busy: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(76.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape)
            .padding(8.dp).clip(CircleShape)
            .background(if (enabled) Color.White else Color(0xFF555555))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(28.dp), color = Color.Black, strokeWidth = 3.dp)
    }
}

@Composable
private fun ExposureBar(items: List<String>) {
    Row(
        Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        items.forEach {
            Text(it, color = Color.White, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
        }
    }
}

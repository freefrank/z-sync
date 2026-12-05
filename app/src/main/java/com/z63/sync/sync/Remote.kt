package com.z63.sync.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import com.z63.sync.ptp.LiveView
import com.z63.sync.ptp.Ptp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Remote shooting over the sync engine's Wi-Fi session: live view, tap-to-focus and release.
 * Runs only while the remote tab is visible; new downloads wait meanwhile so frames keep coming.
 */
class Remote(private val engine: SyncEngine) {
    enum class Focus { NONE, BUSY, OK, FAILED }

    data class State(
        val connecting: Boolean = false,
        val live: Boolean = false,
        val frame: Bitmap? = null,
        /** AF area in frame fractions (0..1). */
        val afBox: RectF? = null,
        val focus: Focus = Focus.NONE,
        val shooting: Boolean = false,
        val exposure: List<String> = emptyList(),
        val message: String? = null,
        val lastShot: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    /** Orders start and stop, so a quick return to the tab waits for the old teardown. */
    private val ctl = Mutex()
    @Volatile private var lv: LiveView? = null
    @Volatile private var last: LiveView.Frame? = null
    @Volatile private var exposureDirty = true
    /** Set during a release: the frame loop leaves the link to capture() until it returns. */
    @Volatile private var capturing = false
    private var loggedReply = false
    private var unreadable = 0

    fun start() {
        scope.launch {
            ctl.withLock {
                if (job?.isActive == true) return@withLock
                engine.holdTransfers = true
                engine.eventTap = ::onEvent
                loggedReply = false
                unreadable = 0
                job = scope.launch { run() }
            }
        }
    }

    fun stop() {
        scope.launch {
            ctl.withLock {
                val j = job ?: return@withLock
                job = null
                j.cancelAndJoin()
                val v = lv
                lv = null
                withContext(NonCancellable) { v?.let { runCatching { it.stop() } } }
                engine.eventTap = null
                engine.holdTransfers = false
                _state.update { it.copy(live = false, connecting = false, frame = null, afBox = null, shooting = false) }
            }
        }
    }

    private suspend fun run() {
        while (currentCoroutineContextActive()) {
            val s = engine.liveSession
            if (s == null) {
                lv = null
                _state.update { it.copy(live = false, connecting = false, frame = null, message = "未连接相机：先在“同步”页通过 Wi-Fi 连上相机") }
                delay(1000)
                continue
            }
            val v = LiveView(s.client, s.info.operations.toSet())
            if (!v.supported) {
                _state.update { it.copy(live = false, connecting = false, message = "相机在当前连接方式下不支持实时取景") }
                delay(3000)
                continue
            }
            _state.update { it.copy(connecting = true, message = null) }
            try {
                v.start()
                lv = v
                LogBook.i("remote", "实时取景已开启")
                _state.update { it.copy(connecting = false, live = true) }
                v.frame() // the first picture can be corrupt (libgphoto2)
                loop(v)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lv = null
                val gone = s.client.isClosed
                if (!gone) LogBook.w("remote", "实时取景中断", e)
                _state.update {
                    it.copy(live = false, connecting = false, frame = null, afBox = null,
                        message = if (gone) "相机连接已断开，等待重连…" else (e.message ?: "实时取景失败"))
                }
                delay(if (gone) 1000 else 3000)
            }
        }
    }

    private suspend fun currentCoroutineContextActive() = kotlin.coroutines.coroutineContext.isActive

    private suspend fun loop(v: LiveView) {
        var lastExposure = 0L
        while (currentCoroutineContextActive()) {
            val now = System.currentTimeMillis()
            if (exposureDirty || now - lastExposure > 3000) {
                exposureDirty = false
                lastExposure = now
                val e = runCatching { v.exposure() }.getOrNull()
                if (e != null) _state.update { it.copy(exposure = e) }
            }
            if (capturing) { delay(100); continue }
            val f = try {
                v.frame()
            } catch (e: LiveView.Refused) {
                if (e.code == LiveView.RC_NOT_LIVE_VIEW) {
                    // A shot ends live view on many bodies; turn it back on.
                    delay(300)
                    v.start()
                    continue
                }
                throw e
            }
            if (f == null) { delay(60); continue }
            if (!loggedReply) {
                loggedReply = true
                val head = f.data.copyOfRange(0, minOf(f.data.size, if (f.jpegOffset > 0) minOf(f.jpegOffset, 96) else 96))
                    .joinToString("") { "%02X".format(it) }
                LogBook.i("remote", "取景回复 ${f.data.size} B，JPEG 偏移 ${f.jpegOffset}，全幅 ${f.wholeW}x${f.wholeH}，AF ${f.af?.joinToString()}，开头 $head")
            }
            if (f.jpegOffset < 0 || !show(f)) {
                if (++unreadable == 10) {
                    LogBook.w("remote", "连续 10 帧无法解码，取景格式未识别")
                    _state.update { it.copy(message = "无法识别相机的取景画面（已记入日志，请上传日志）") }
                }
                delay(200)
                continue
            }
            unreadable = 0
            delay(25) // leave room for focus, release and the sync helpers on the same link
        }
    }

    /** Shows a decodable frame; false when the JPEG does not decode. */
    private fun show(f: LiveView.Frame): Boolean {
        val bmp = BitmapFactory.decodeByteArray(f.data, f.jpegOffset, f.data.size - f.jpegOffset) ?: return false
        last = f
        val box = f.af?.let { (cx, cy, w, h) ->
            RectF((cx - w / 2f) / f.wholeW, (cy - h / 2f) / f.wholeH, (cx + w / 2f) / f.wholeW, (cy + h / 2f) / f.wholeH)
        }
        _state.update { st ->
            st.copy(
                frame = bmp,
                afBox = box ?: st.afBox,
                focus = if (st.focus == Focus.BUSY) Focus.BUSY else when (f.focus) {
                    2 -> Focus.OK; 1 -> if (st.focus == Focus.NONE) Focus.NONE else Focus.FAILED; else -> st.focus
                },
            )
        }
        return true
    }

    /** Tap at ([nx], [ny]) as fractions of the picture. */
    fun focus(nx: Float, ny: Float) {
        val v = lv ?: return
        if (_state.value.focus == Focus.BUSY || _state.value.shooting) return
        val f = last
        // Without a readable header, assume the sensor's 3:2 (Z6III: 6048 x 4032).
        val w = f?.wholeW?.takeIf { it > 0 } ?: 6048
        val h = f?.wholeH?.takeIf { it > 0 } ?: (w * 2 / 3)
        val x = (nx.coerceIn(0f, 1f) * w).toInt()
        val y = (ny.coerceIn(0f, 1f) * h).toInt()
        val half = 0.06f
        _state.update { it.copy(focus = Focus.BUSY, afBox = RectF(nx - half, ny - half * w / h, nx + half, ny + half * w / h), message = null) }
        scope.launch {
            val r = runCatching { v.focusAt(x, y) }
            r.exceptionOrNull()?.let { LogBook.w("remote", "点击对焦失败", it) }
            _state.update {
                it.copy(
                    focus = if (r.getOrNull() == true) Focus.OK else Focus.FAILED,
                    message = r.exceptionOrNull()?.message,
                )
            }
        }
    }

    fun shoot() {
        val v = lv ?: return
        if (_state.value.shooting) return
        _state.update { it.copy(shooting = true, message = null) }
        capturing = true
        scope.launch {
            val r = runCatching { v.capture() }
            capturing = false
            r.exceptionOrNull()?.let { LogBook.w("remote", "遥控拍摄失败", it) }
            if (r.isSuccess) LogBook.i("remote", "已遥控拍摄")
            _state.update {
                it.copy(
                    shooting = false,
                    message = r.exceptionOrNull()?.message,
                    lastShot = if (r.isSuccess) "已拍摄 " + SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) else it.lastShot,
                )
            }
            exposureDirty = true
        }
    }

    private fun onEvent(code: Int, param: Int?) {
        when (code) {
            0x4006 -> if (param in WATCHED) exposureDirty = true
            Ptp.EC_CAPTURE_COMPLETE, EC_CAPTURE_COMPLETE_SDRAM -> exposureDirty = true
        }
    }

    private companion object {
        const val EC_CAPTURE_COMPLETE_SDRAM = 0xC102
        val WATCHED = setOf(0x500E, 0xD100, 0x500D, 0x5007, 0x500F, 0x5010, 0x5001, 0xD1F1)
    }
}

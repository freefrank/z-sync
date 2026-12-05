package com.z63.sync.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import com.z63.sync.ptp.Control
import com.z63.sync.ptp.LiveView
import com.z63.sync.ptp.PropDesc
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
import java.util.concurrent.ConcurrentHashMap

/**
 * Remote shooting over the sync engine's Wi-Fi session: live view, tap-to-focus, shooting
 * settings, a self-timer and release.
 * Runs only while the remote tab is visible; new downloads wait meanwhile so frames keep coming.
 */
class Remote(private val engine: SyncEngine) {
    enum class Focus { NONE, BUSY, OK, FAILED }

    /** One shooting setting: the property behind it and whether it can be changed now. */
    data class Setting(val desc: PropDesc, val enabled: Boolean) {
        val code get() = desc.code
    }

    data class State(
        val connecting: Boolean = false,
        val live: Boolean = false,
        val frame: Bitmap? = null,
        /** AF area in frame fractions (0..1). */
        val afBox: RectF? = null,
        val focus: Focus = Focus.NONE,
        val shooting: Boolean = false,
        /** Mode, battery and shots left. */
        val status: List<String> = emptyList(),
        /** Exposure program (0x500E), null when the camera does not say. */
        val mode: Int? = null,
        val controls: Map<Control, Setting> = emptyMap(),
        /** Seconds left on the self-timer, null when it is not running. */
        val countdown: Int? = null,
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
    @Volatile private var statusDirty = true
    /** Re-describe every control on the next frame-loop pass. */
    @Volatile private var reloadControls = true
    /** Property codes the camera reported as changed. */
    private val changed = ConcurrentHashMap.newKeySet<Int>()
    /** Property code chosen per control for this live view session. */
    private val chosen = ConcurrentHashMap<Control, Int>()
    @Volatile private var probed = false
    private val latest = ConcurrentHashMap<Control, Long>()
    private val setLock = Mutex()
    private var timerJob: Job? = null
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
                statusDirty = true
                reloadControls = true
                job = scope.launch { run() }
            }
        }
    }

    fun stop() {
        scope.launch {
            ctl.withLock {
                val j = job ?: return@withLock
                job = null
                timerJob?.cancel()
                timerJob = null
                j.cancelAndJoin()
                capturing = false
                val v = lv
                lv = null
                withContext(NonCancellable) { v?.let { runCatching { it.stop() } } }
                engine.eventTap = null
                engine.holdTransfers = false
                _state.update {
                    it.copy(live = false, connecting = false, frame = null, afBox = null, shooting = false, countdown = null, controls = emptyMap())
                }
            }
        }
    }

    private suspend fun run() {
        while (currentCoroutineContextActive()) {
            val s = engine.liveSession
            if (s == null) {
                lv = null
                _state.update {
                    it.copy(live = false, connecting = false, frame = null, controls = emptyMap(), message = "未连接相机：先在“同步”页通过 Wi-Fi 连上相机")
                }
                delay(1000)
                continue
            }
            val v = LiveView(s.client, s.info.operations.toSet())
            chosen.clear()
            probed = false
            reloadControls = true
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
                    it.copy(live = false, connecting = false, frame = null, afBox = null, controls = emptyMap(),
                        message = if (gone) "相机连接已断开，等待重连…" else (e.message ?: "实时取景失败"))
                }
                delay(if (gone) 1000 else 3000)
            }
        }
    }

    private suspend fun currentCoroutineContextActive() = kotlin.coroutines.coroutineContext.isActive

    private suspend fun loop(v: LiveView) {
        var lastStatus = 0L
        var lastControls = 0L
        while (currentCoroutineContextActive()) {
            val now = System.currentTimeMillis()
            if (statusDirty || now - lastStatus > 3000) {
                statusDirty = false
                lastStatus = now
                runCatching { readStatus(v) }
            }
            if (reloadControls || now - lastControls > 10_000) {
                reloadControls = false
                lastControls = now
                changed.clear()
                runCatching { loadControls(v) }
            } else if (changed.isNotEmpty()) {
                val codes = changed.toList()
                changed.removeAll(codes.toSet())
                codes.forEach { code -> chosen.entries.firstOrNull { it.value == code }?.key?.let { c -> runCatching { describe(v, c) } } }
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

    // ------------------------------------------------------------------ settings

    private fun readStatus(v: LiveView) {
        val mode = v.prop(Control.DPC_MODE, 2)?.toInt()
        val items = buildList {
            mode?.let { add(Control.modeName(it)) }
            v.prop(0x5001, 1)?.let { add("电量 $it%") }
            v.prop(0xD1F1, 4)?.let { add("剩 $it 张") }
        }
        val old = _state.value.mode
        _state.update { st ->
            st.copy(
                status = items,
                mode = mode,
                controls = st.controls.mapValues { (c, s) -> s.copy(enabled = s.desc.writable && c.allowedIn(mode)) },
            )
        }
        if (old != null && mode != old) reloadControls = true
    }

    /** Picks a property per control (once per session) and describes each. */
    private fun loadControls(v: LiveView) {
        if (!probed) {
            probed = true
            val listed = engine.liveSession?.info?.props.orEmpty()
            LogBook.d("remote", "相机列出 ${listed.size} 个属性：" + listed.sorted().joinToString(" ") { "%04X".format(it) })
            for (c in Control.entries) {
                for (code in c.codes) {
                    if (listed.isNotEmpty() && code !in listed) continue
                    val d = v.desc(code) ?: continue
                    // Two codes are guessed for auto ISO; take only an on/off value.
                    if (c == Control.AUTO_ISO && (d.type !in 1..2 || !(d.values + d.current).all { it in 0..1 })) continue
                    chosen[c] = code
                    LogBook.i(
                        "remote",
                        "属性 ${c.label} 0x%04X：类型 %d，%s，形式 %d，%d 个值，当前 %d".format(
                            code, d.type, if (d.writable) "可写" else "只读", d.form, d.values.size, d.current,
                        ),
                    )
                    break
                }
            }
            if (chosen.isEmpty()) LogBook.w("remote", "相机未提供可读的拍摄参数（列出 ${listed.size} 个属性）")
        }
        Control.entries.forEach { describe(v, it) }
    }

    private fun describe(v: LiveView, c: Control) {
        val code = chosen[c] ?: return
        val d = v.desc(code) ?: return
        if (latest.containsKey(c)) return // a newer value is on its way to the camera
        _state.update { st ->
            st.copy(controls = st.controls + (c to Setting(d, d.writable && c.allowedIn(st.mode))))
        }
    }

    /** Sets [c] to [value]; quick successive taps collapse into the last one. */
    fun set(c: Control, value: Long) {
        val v = lv ?: return
        val s = _state.value.controls[c] ?: return
        if (!s.enabled) {
            val mode = _state.value.mode
            _state.update {
                it.copy(
                    message = if (!s.desc.writable) "相机不允许遥控修改${c.label}"
                    else "${mode?.let { m -> Control.modeName(m) } ?: "当前"} 档不能修改${c.label}，请转动相机的模式拨盘",
                )
            }
            return
        }
        if (value == s.desc.current) return
        latest[c] = value
        _state.update {
            it.copy(controls = it.controls + (c to s.copy(desc = s.desc.copy(current = value))), message = null)
        }
        scope.launch {
            setLock.withLock {
                val x = latest[c] ?: return@withLock
                val r = runCatching { v.set(s.desc, x) }
                latest.remove(c, x)
                val e = r.exceptionOrNull()
                if (e == null) LogBook.i("remote", "${c.label} 0x%04X = %d".format(s.code, x))
                else LogBook.w("remote", "${c.label} 0x%04X = %d 失败：${e.message}".format(s.code, x))
                if (e != null) _state.update { it.copy(message = "${c.label}：${e.message}") }
                runCatching {
                    describe(v, c)
                    // Auto ISO can change the ISO list; read it again too.
                    if (c == Control.AUTO_ISO) describe(v, Control.ISO)
                }
            }
        }
    }

    // ------------------------------------------------------------------ release

    /**
     * Shutter button: releases after [seconds] (0 = at once). Pressed again during the
     * countdown, it cancels the timer.
     */
    fun shoot(seconds: Int = 0) {
        val st = _state.value
        if (st.countdown != null) {
            timerJob?.cancel()
            timerJob = null
            _state.update { it.copy(countdown = null, message = "已取消定时") }
            return
        }
        if (lv == null || st.shooting) return
        // Mark the state now, so a quick second tap cancels instead of starting another job.
        _state.update { if (seconds > 0) it.copy(countdown = seconds, message = null) else it.copy(shooting = true, message = null) }
        timerJob = scope.launch {
            try {
                for (left in seconds downTo 1) {
                    _state.update { it.copy(countdown = left, message = null) }
                    delay(1000)
                }
            } finally {
                _state.update { it.copy(countdown = null) }
            }
            release()
        }
    }

    private fun release() {
        val v = lv ?: run {
            _state.update { it.copy(shooting = false) }
            return
        }
        _state.update { it.copy(shooting = true, message = null) }
        capturing = true
        val r = try {
            runCatching { v.capture() }
        } finally {
            capturing = false
        }
        r.exceptionOrNull()?.let { LogBook.w("remote", "遥控拍摄失败", it) }
        if (r.isSuccess) LogBook.i("remote", "已遥控拍摄")
        _state.update {
            it.copy(
                shooting = false,
                message = r.exceptionOrNull()?.message,
                lastShot = if (r.isSuccess) "已拍摄 " + SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) else it.lastShot,
            )
        }
        statusDirty = true
    }

    private fun onEvent(code: Int, param: Int?) {
        when (code) {
            Ptp.EC_DEVICE_PROP_CHANGED -> when (param) {
                Control.DPC_MODE -> { statusDirty = true; reloadControls = true }
                in STATUS -> statusDirty = true
                null -> reloadControls = true
                else -> changed += param!!
            }
            Ptp.EC_CAPTURE_COMPLETE, EC_CAPTURE_COMPLETE_SDRAM -> statusDirty = true
        }
    }

    private companion object {
        const val EC_CAPTURE_COMPLETE_SDRAM = 0xC102
        val STATUS = setOf(0x5001, 0xD1F1)
    }
}

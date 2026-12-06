package com.z63.sync.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.z63.sync.ptp.Control
import com.z63.sync.ptp.LiveView
import com.z63.sync.ptp.PropDesc
import com.z63.sync.ptp.Ptp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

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

    /** The picture. It changes with every frame, so the screen reads it apart from [state]. */
    data class View(
        val frame: Bitmap? = null,
        /** AF area in fractions of the shown (turned) picture. */
        val afBox: Box? = null,
        val focus: Focus = Focus.NONE,
        /** Counts taps to focus, so the box can animate in again on each. */
        val focusTap: Int = 0,
    )

    /** A short message that fades out by itself. */
    data class Notice(val text: String, val id: Long)

    data class State(
        val connecting: Boolean = false,
        val live: Boolean = false,
        /** No Wi-Fi connection to the camera. */
        val offline: Boolean = false,
        /** Something that keeps live view from working; stays until it changes. */
        val problem: String? = null,
        val shooting: Boolean = false,
        /** Exposure program (0x500E), null when the camera does not say. */
        val mode: Int? = null,
        val battery: Int? = null,
        val shotsLeft: Long? = null,
        val controls: Map<Control, Setting> = emptyMap(),
        /** Seconds left on the self-timer, null when it is not running. */
        val countdown: Int? = null,
        val countdownTotal: Int = 0,
        val notice: Notice? = null,
        val lastShot: String? = null,
        /** Clockwise turn of the shown picture, in degrees. */
        val turn: Int = 0,
        /** Live view cannot work over this link at all; nothing to wait for. */
        val unsupported: Boolean = false,
        /** Counts releases the camera accepted, for the flash and the tap on the hand. */
        val shotId: Long = 0,
        /** Why the last press took no picture; stays until the next press or a change of mode. */
        val shotProblem: String? = null,
    ) {
        val autoIso: Boolean get() = controls[Control.AUTO_ISO]?.desc?.current?.let { it != 0L } == true
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val _view = MutableStateFlow(View())
    val view: StateFlow<View> = _view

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
    private val noticeIds = AtomicLong()

    /** Turn from the camera's orientation sensor, null when it does not report one. */
    @Volatile private var autoTurn: Int? = 0
    @Volatile private var orientationRaw: Int? = null
    @Volatile private var orientationSupported = true
    /** Quarter turns the user added with the rotate button; cleared when the camera turns. */
    @Volatile private var manualTurns = 0

    fun start() {
        scope.launch {
            ctl.withLock {
                if (job?.isActive == true) return@withLock
                LogBook.i("remote", "遥控页打开")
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
                LogBook.i("remote", "遥控页关闭")
                timerJob?.cancel()
                timerJob = null
                j.cancelAndJoin()
                capturing = false
                val v = lv
                lv = null
                withContext(NonCancellable) { v?.let { runCatching { it.stop() } } }
                engine.eventTap = null
                engine.holdTransfers = false
                _view.value = View()
                _state.update {
                    it.copy(live = false, connecting = false, shooting = false, countdown = null, controls = emptyMap(), shotProblem = null)
                }
            }
        }
    }

    private fun notify(text: String?) {
        _state.update { it.copy(notice = text?.let { t -> Notice(t, noticeIds.incrementAndGet()) }) }
    }

    /** Clears notice [id] if it is still the one shown. */
    fun dismiss(id: Long) {
        _state.update { if (it.notice?.id == id) it.copy(notice = null) else it }
    }

    private suspend fun run() {
        while (currentCoroutineContextActive()) {
            val s = engine.liveSession
            if (s == null) {
                lv = null
                _view.value = View()
                _state.update { it.copy(live = false, connecting = false, offline = true, problem = null, unsupported = false, controls = emptyMap()) }
                delay(1000)
                continue
            }
            val v = LiveView(s.client, s.info.operations.toSet())
            chosen.clear()
            probed = false
            reloadControls = true
            orientationSupported = true
            orientationRaw = null
            if (!v.supported) {
                _state.update {
                    it.copy(live = false, connecting = false, offline = false, unsupported = true, problem = "相机在这种连接方式下不提供实时画面。照片同步不受影响；要遥控拍摄，请换用相机热点或同一局域网连接。")
                }
                delay(3000)
                continue
            }
            _state.update { it.copy(connecting = true, offline = false, problem = null, unsupported = false) }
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
                _view.value = View()
                _state.update {
                    it.copy(
                        live = false, connecting = false, controls = emptyMap(),
                        problem = if (gone) "相机连接断开了，正在重新连接…" else (e.message ?: "实时取景失败"),
                    )
                }
                delay(if (gone) 1000 else 3000)
            }
        }
    }

    private suspend fun currentCoroutineContextActive() = kotlin.coroutines.coroutineContext.isActive

    private suspend fun loop(v: LiveView) {
        var lastStatus = 0L
        var lastControls = 0L
        var lastOrientation = 0L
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
                codes.forEach { code ->
                    if (code == DPC_ORIENTATION) lastOrientation = 0L
                    chosen.entries.firstOrNull { it.value == code }?.key?.let { c -> runCatching { describe(v, c) } }
                }
            }
            if (orientationSupported && now - lastOrientation > 700) {
                lastOrientation = now
                runCatching { readOrientation(v) }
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
            if (f.wholeW > 0 && (f.wholeW != frameW || f.wholeH != frameH)) {
                // Photo/video switch changes the frame: an old refusal no longer applies.
                if (frameW > 0) _state.update { it.copy(shotProblem = null) }
                frameW = f.wholeW; frameH = f.wholeH
            }
            if (!loggedReply) {
                loggedReply = true
                val head = f.data.copyOfRange(0, minOf(f.data.size, if (f.jpegOffset > 0) minOf(f.jpegOffset, 96) else 96))
                    .joinToString("") { "%02X".format(it) }
                LogBook.i("remote", "取景回复 ${f.data.size} B，JPEG 偏移 ${f.jpegOffset}，全幅 ${f.wholeW}x${f.wholeH}，AF ${f.af?.joinToString()}，开头 $head")
            }
            if (f.jpegOffset < 0 || !show(f)) {
                if (++unreadable == 10) {
                    LogBook.w("remote", "连续 10 帧无法解码，取景格式未识别")
                    _state.update { it.copy(problem = "看不懂相机发来的取景画面（已记入日志，请在“设置 → 日志与记录”上传）") }
                }
                delay(200)
                continue
            }
            if (unreadable >= 10) _state.update { it.copy(problem = null) }
            unreadable = 0
            delay(25) // leave room for focus, release and the sync helpers on the same link
        }
    }

    private fun turn(): Int = Turn.normalize((autoTurn ?: 0) + 90 * manualTurns)

    /** Shows a decodable frame; false when the JPEG does not decode. */
    private fun show(f: LiveView.Frame): Boolean {
        val raw = BitmapFactory.decodeByteArray(f.data, f.jpegOffset, f.data.size - f.jpegOffset) ?: return false
        last = f
        val t = turn()
        val bmp = if (t == 0) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(t.toFloat()) }, true)
        val box = f.af?.let { (cx, cy, w, h) ->
            Turn.box(t, Box((cx - w / 2f) / f.wholeW, (cy - h / 2f) / f.wholeH, (cx + w / 2f) / f.wholeW, (cy + h / 2f) / f.wholeH))
        }
        _view.update { st ->
            st.copy(
                frame = bmp,
                afBox = box ?: st.afBox,
                focus = if (st.focus == Focus.BUSY) Focus.BUSY else when (f.focus) {
                    2 -> Focus.OK; 1 -> if (st.focus == Focus.NONE) Focus.NONE else Focus.FAILED; else -> st.focus
                },
            )
        }
        if (_state.value.turn != t) _state.update { it.copy(turn = t) }
        return true
    }

    private fun readOrientation(v: LiveView) {
        val raw = v.prop(DPC_ORIENTATION, 1)?.toInt()
        if (raw == null) {
            if (orientationRaw == null) {
                orientationSupported = false
                autoTurn = null
                LogBook.i("remote", "相机不报告机身方向（0xD10E），竖拍时请用旋转按钮")
            }
            return
        }
        if (raw != orientationRaw) {
            LogBook.i("remote", "机身方向 0xD10E = $raw")
            orientationRaw = raw
            autoTurn = Turn.fromNikon(raw)
            manualTurns = 0
        }
    }

    /** Turns the shown picture a quarter turn clockwise (when the automatic turn is wrong). */
    fun rotate() {
        manualTurns = (manualTurns + 1) % 4
        LogBook.i("remote", "手动旋转取景，方向值 $orientationRaw，现在 ${turn()}°")
        _view.update { it.copy(afBox = null) }
        _state.update { it.copy(turn = turn()) }
    }

    /** Tap at ([nx], [ny]) as fractions of the shown picture. */
    fun focus(nx: Float, ny: Float) {
        val v = lv ?: return
        if (_view.value.focus == Focus.BUSY || _state.value.shooting) return
        val f = last
        // Without a readable header, assume the sensor's 3:2 (Z6III: 6048 x 4032).
        val w = f?.wholeW?.takeIf { it > 0 } ?: 6048
        val h = f?.wholeH?.takeIf { it > 0 } ?: (w * 2 / 3)
        val t = turn()
        val (cx, cy) = Turn.toCamera(t, nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f))
        val x = (cx * w).toInt()
        val y = (cy * h).toInt()
        // A box of 12 % of the picture's long side, square on screen.
        val (vw, vh) = if (t == 90 || t == 270) h to w else w to h
        val hx = 0.06f * maxOf(vw, vh) / vw
        val hy = 0.06f * maxOf(vw, vh) / vh
        _view.update { it.copy(focus = Focus.BUSY, afBox = Box(nx - hx, ny - hy, nx + hx, ny + hy), focusTap = it.focusTap + 1) }
        scope.launch {
            val r = runCatching { v.focusAt(x, y) }
            r.exceptionOrNull()?.let { LogBook.w("remote", "点击对焦失败", it) }
            _view.update { it.copy(focus = if (r.getOrNull() == true) Focus.OK else Focus.FAILED) }
            when {
                r.exceptionOrNull() != null -> notify(r.exceptionOrNull()?.message)
                r.getOrNull() == false -> notify("没对上焦，换个有明暗细节的地方再点一下")
            }
        }
    }

    // ------------------------------------------------------------------ settings

    private fun readStatus(v: LiveView) {
        val mode = v.prop(Control.DPC_MODE, 2)?.toInt()
        val battery = v.prop(0x5001, 1)?.toInt()
        val left = v.prop(0xD1F1, 4)
        val old = _state.value.mode
        _state.update { st ->
            st.copy(
                mode = mode,
                battery = battery,
                shotsLeft = left,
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
            val vendor = runCatching { v.vendorCodes() }.getOrDefault(emptyList())
            LogBook.d("remote", "DeviceInfo 列出 ${listed.size} 个属性：" + listed.sorted().joinToString(" ") { "%04X".format(it) })
            LogBook.d("remote", "GetVendorCodes 列出 ${vendor.size} 个属性：" + vendor.sorted().joinToString(" ") { "%04X".format(it) })
            // The lists are for the log only: the Z6III lists its 0xDxxx properties in neither.
            for (c in Control.entries) {
                for (code in c.codes) {
                    val d = v.desc(code)
                    if (d == null) {
                        LogBook.d("remote", "属性 ${c.label} 0x%04X：相机不描述（${v.lastDescResult}）".format(code))
                        continue
                    }
                    // Two codes are guessed for auto ISO; take only an on/off value.
                    if (c == Control.AUTO_ISO && (d.type !in 1..2 || !(d.values + d.current).all { it in 0..1 })) {
                        LogBook.d("remote", "属性 ${c.label} 0x%04X：不是开关值（类型 %d，当前 %d，%s）".format(code, d.type, d.current, d.values))
                        continue
                    }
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
            if (chosen.isEmpty()) LogBook.w("remote", "相机未提供可读的拍摄参数")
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

    /** Explains why [c] cannot be changed; null when it can. */
    fun lockedReason(c: Control): String? {
        val st = _state.value
        val s = st.controls[c] ?: return null
        if (s.enabled) return null
        return if (!s.desc.writable) "这台相机不允许遥控修改${c.label}" else c.lockedReason(st.mode) ?: "相机现在不允许修改${c.label}"
    }

    /** Sets [c] to [value]; quick successive taps collapse into the last one. */
    fun set(c: Control, value: Long) {
        lockedReason(c)?.let { notify(it); return }
        val s = _state.value.controls[c] ?: return
        if (value == s.desc.current) return
        apply(listOf(c to value))
    }

    /** Picks an ISO value, or auto ISO when [value] is null. */
    fun pickIso(value: Long?) {
        lockedReason(Control.ISO)?.let { notify(it); return }
        val st = _state.value
        val iso = st.controls[Control.ISO] ?: return
        val auto = st.controls[Control.AUTO_ISO]
        val changes = ArrayList<Pair<Control, Long>>()
        if (value == null) {
            if (auto == null) { notify("这台相机不支持遥控打开自动 ISO"); return }
            if (!st.autoIso) changes += Control.AUTO_ISO to 1L
        } else {
            if (auto != null && st.autoIso) changes += Control.AUTO_ISO to 0L
            if (iso.desc.current != value) changes += Control.ISO to value
        }
        if (changes.isNotEmpty()) apply(changes)
    }

    /** Long press: brightness back to ±0, white balance to auto, ISO to auto. */
    fun reset(c: Control) {
        val st = _state.value
        when (c) {
            Control.ISO -> {
                if (st.controls[Control.AUTO_ISO] == null) { notify("这台相机不支持遥控打开自动 ISO"); return }
                if (st.autoIso) { notify("ISO 已经是自动"); return }
                lockedReason(c)?.let { notify(it); return }
                apply(listOf(Control.AUTO_ISO to 1L), done = "ISO 已恢复自动")
            }
            Control.EV, Control.WB -> {
                val s = st.controls[c] ?: return
                lockedReason(c)?.let { notify(it); return }
                val target = c.resetValue(s.desc.values) ?: run { notify("相机没有自动白平衡可选"); return }
                val name = c.format(s.code, target)
                if (target == s.desc.current) { notify("${c.label}已经是 $name"); return }
                apply(listOf(c to target), done = "${c.label}已恢复 $name")
            }
            else -> Unit
        }
    }

    private fun apply(changes: List<Pair<Control, Long>>, done: String? = null) {
        val v = lv ?: return
        changes.forEach { (c, x) -> latest[c] = x }
        _state.update { st ->
            st.copy(
                notice = null,
                controls = st.controls + changes.mapNotNull { (c, x) ->
                    st.controls[c]?.let { s -> c to s.copy(desc = s.desc.copy(current = x)) }
                },
            )
        }
        scope.launch {
            setLock.withLock {
                var failed = false
                for ((c, _) in changes) {
                    val x = latest[c] ?: continue
                    val d = _state.value.controls[c]?.desc ?: continue
                    val r = runCatching { v.set(d, x) }
                    latest.remove(c, x)
                    val e = r.exceptionOrNull()
                    if (e == null) {
                        LogBook.i("remote", "${c.label} 0x%04X = %d".format(d.code, x))
                    } else {
                        LogBook.w("remote", "${c.label} 0x%04X = %d 失败：${e.message}".format(d.code, x))
                        notify("${c.label}没改成：${e.message}")
                        failed = true
                    }
                    runCatching { describe(v, c) }
                    if (failed) break
                }
                // Auto ISO can change the ISO list; read it again too.
                if (changes.any { it.first == Control.AUTO_ISO }) runCatching { describe(v, Control.ISO) }
                // After a refusal, show the camera's values again for what was not sent.
                if (failed) changes.forEach { (c, x) -> if (latest.remove(c, x)) runCatching { describe(v, c) } }
                // The read-back can fail too (live view restarting); the frame loop reads again.
                if (failed) reloadControls = true
                if (!failed && done != null) notify(done)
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
            _state.update { it.copy(countdown = null) }
            notify("已取消定时")
            return
        }
        if (lv == null || st.shooting) return
        // Mark the state now, so a quick second tap cancels instead of starting another job.
        _state.update {
            if (seconds > 0) it.copy(countdown = seconds, countdownTotal = seconds, notice = null, shotProblem = null)
            else it.copy(shooting = true, notice = null, shotProblem = null)
        }
        timerJob = scope.launch {
            try {
                for (left in seconds downTo 1) {
                    _state.update { it.copy(countdown = left) }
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
        _state.update { it.copy(shooting = true) }
        capturing = true
        val r = try {
            runCatching { v.capture { _state.update { it.copy(shotId = it.shotId + 1) } } }
        } finally {
            capturing = false
        }
        r.exceptionOrNull()?.let { LogBook.w("remote", "遥控拍摄失败", it) }
        if (r.isSuccess) LogBook.i("remote", "已遥控拍摄")
        _state.update {
            it.copy(
                shooting = false,
                lastShot = if (r.isSuccess) "已拍摄 " + SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) else it.lastShot,
            )
        }
        r.exceptionOrNull()?.let { e -> _state.update { it.copy(shotProblem = "没拍到。" + refusalHint(e, frameW, frameH)) } }
        statusDirty = true
    }

    /** Whole-frame size of the latest live view reply; 16:9 while the camera is set to video. */
    @Volatile private var frameW = 0
    @Volatile private var frameH = 0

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
        const val DPC_ORIENTATION = 0xD10E
        val STATUS = setOf(0x5001, 0xD1F1)
    }
}

/**
 * A Z6III in video mode refuses the shutter with AccessDenied, and its live view turns 16:9
 * (3984x2240 instead of 6048x4032). Say so instead of a bare refusal.
 */
internal fun refusalHint(e: Throwable, frameW: Int, frameH: Int): String? {
    val wide = frameW > 0 && frameH > 0 && frameW * 100 / frameH in 170..185
    return if (e is LiveView.Refused && e.code == Ptp.RC_ACCESS_DENIED && wide) {
        "相机可能在视频档（画面是 16:9），请拨到拍照档后再按"
    } else e.message
}

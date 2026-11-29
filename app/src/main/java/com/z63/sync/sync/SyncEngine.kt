package com.z63.sync.sync

import android.content.Context
import com.z63.sync.ble.NikonBle
import com.z63.sync.data.AppSettings
import com.z63.sync.data.DestinationWriter
import com.z63.sync.data.FileKind
import com.z63.sync.data.HistoryDb
import com.z63.sync.data.Identity
import com.z63.sync.data.LinkMode
import com.z63.sync.data.OutputTarget
import com.z63.sync.data.SettingsRepo
import com.z63.sync.data.SyncScope
import com.z63.sync.net.CameraEndpoint
import com.z63.sync.net.CameraLink
import com.z63.sync.ptp.InitFailException
import com.z63.sync.ptp.ObjectInfo
import com.z63.sync.ptp.Ptp
import com.z63.sync.ptp.PtpIpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

enum class Phase { IDLE, CONNECTING, PAIRING, SCANNING, TRANSFERRING, WATCHING, RETRY_WAIT, ERROR }

data class Active(val name: String, val size: Long, val done: Long)

data class SyncState(
    val running: Boolean = false,
    val watch: Boolean = false,
    val phase: Phase = Phase.IDLE,
    val message: String = "未连接",
    val camera: String? = null,
    val via: String? = null,
    val queued: Int = 0,
    val done: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val bytesDone: Long = 0,
    val bytesQueued: Long = 0,
    val speed: Long = 0,
    val connections: Int = 0,
    val active: List<Active> = emptyList(),
    val pairingCode: String? = null,
    val recent: List<String> = emptyList(),
)

enum class FileStatus { DONE, QUEUED, OLD, FILTERED, FAILED }

data class CamFile(val info: ObjectInfo, val size: Long, val kind: FileKind?, val status: FileStatus)

/**
 * Owns the whole sync lifecycle and outlives the UI: connect, pair if needed, scan, transfer,
 * watch for new shots, reconnect with backoff. The activity only observes [state].
 */
class SyncEngine(
    private val ctx: Context,
    private val settingsRepo: SettingsRepo,
    private val history: HistoryDb,
    private val writer: DestinationWriter,
    private val identity: Identity,
    private val ble: NikonBle,
) {
    private val link = CameraLink(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null

    private val _state = MutableStateFlow(SyncState())
    val state: StateFlow<SyncState> = _state
    private val _files = MutableStateFlow<List<CamFile>>(emptyList())
    val files: StateFlow<List<CamFile>> = _files

    @Volatile private var session: CameraSession? = null
    private val sessionLost = CompletableDeferredHolder()
    private val hints = Channel<Unit>(Channel.CONFLATED)
    private var pairingAnswer: CompletableDeferred<Boolean>? = null

    /**
     * ObjectInfo for the connected camera. Backed by [HistoryDb] across sessions: a reconnect
     * checks a sample of handles against the camera and then only reads handles it has not seen.
     */
    private val infoCache = ConcurrentHashMap<Int, ObjectInfo>()
    private val sizeCache = ConcurrentHashMap<Int, Long>()
    /** Camera whose stored metadata was loaded in this session; null until the first scan. */
    @Volatile private var cacheLoadedFor: String? = null
    private var listedOnce = false
    private var refusedScans = 0
    /** Partially written files keyed by history key, so a dropped link resumes mid-file. */
    private val partials = ConcurrentHashMap<String, OutputTarget>()
    private val manual = ConcurrentHashMap.newKeySet<String>()
    /** Non-connection failures per file; after [MAX_FAILURES] the file is skipped until picked manually. */
    private val failures = ConcurrentHashMap<String, Int>()
    private val busyRetries = ConcurrentHashMap<String, Int>()

    private class StaleHandle : java.io.IOException("句柄已失效")
    private class CameraBusy : java.io.IOException("相机忙，稍后重试")
    private class NoSpace : java.io.IOException("手机存储空间不足，已暂停传输")
    private fun isNoSpace(t: Throwable): Boolean {
        var c: Throwable? = t
        while (c != null) {
            val m = c.message.orEmpty()
            if ("ENOSPC" in m || "No space" in m) return true
            c = c.cause
        }
        return false
    }

    companion object {
        private const val MAX_FAILURES = 3
        private const val RESERVE_BYTES = 64L shl 20
        private val CHANGE_EVENTS = setOf(
            Ptp.EC_OBJECT_ADDED, Ptp.EC_NIKON_OBJECT_ADDED_IN_SDRAM, Ptp.EC_STORE_ADDED, Ptp.EC_STORE_REMOVED,
            Ptp.EC_STORAGE_INFO_CHANGED, Ptp.EC_OBJECT_REMOVED,
        )
    }

    private val queueLock = Mutex()
    private val queue = ArrayDeque<Job2>()
    private val inFlight = ConcurrentHashMap<String, Active>()
    private val bytesWindow = ArrayDeque<Pair<Long, Long>>()
    private val totalBytes = AtomicLong()

    private data class Job2(val info: ObjectInfo, val size: Long, val key: String, val sub: String, val kind: FileKind?)

    // ------------------------------------------------------------------ public API

    fun start(watch: Boolean) {
        _state.update { it.copy(watch = it.watch || watch) }
        if (loopJob?.isActive == true) {
            eager = true
            hints.trySend(Unit)
            return
        }
        _state.update { it.copy(running = true, watch = watch, done = 0, skipped = 0, failed = 0, message = "启动中") }
        cameraSeen = false
        eager = true
        bleAwayWait = 60_000L
        loopJob = scope.launch { runLoop() }
    }

    fun stop() {
        pairingAnswer?.complete(false)
        loopJob?.cancel()
        loopJob = null
        scope.launch(Dispatchers.IO) {
            session?.close()
            session = null
            link.release()
        }
        partials.values.forEach { it.discardWrite() }
        partials.clear()
        _state.update { SyncState(recent = it.recent) }
    }

    val isRunning get() = loopJob?.isActive == true

    /** A file saved outside the Wi-Fi session (Bluetooth), shown with the others. */
    fun recordExternal(name: String) {
        _state.update { it.copy(done = it.done + 1, recent = (listOf(name) + it.recent).take(30)) }
    }

    fun resetParallel() = identity.resetParallel()

    fun answerPairing(ok: Boolean) { pairingAnswer?.complete(ok) }

    fun rescan() {
        forceDiscovery = true
        eager = true
        hints.trySend(Unit)
    }

    /** Subnet sweep is only done when no camera address is known or the user asks for it. */
    @Volatile private var forceDiscovery = false

    /** Queue files picked in the browser regardless of the "new only" rule. */
    fun requestFiles(handles: Collection<Int>) {
        val cam = session?.cameraId ?: return
        handles.mapNotNull { infoCache[it] }.forEach { oi ->
            val k = HistoryDb.key(cam, oi.fileName, sizeCache[oi.handle] ?: oi.compressedSize, oi.captureDate)
            manual += k
            failures.remove(k)
        }
        hints.trySend(Unit)
    }

    suspend fun thumbnail(handle: Int): ByteArray? = withContext(Dispatchers.IO) {
        session?.let { s -> runCatching { s.client.thumb(handle) }.getOrNull() }
    }

    // ------------------------------------------------------------------ main loop

    private suspend fun runLoop() {
        var backoff = 2000L
        try {
            while (scope.isActive) {
                val settings = settingsRepo.current()
                val outcome = runCatching { connectAndSync(settings) }
                val err = outcome.exceptionOrNull()
                if (err is CancellationException) throw err
                closeSession()
                val watch = _state.value.watch
                if (err == null) {
                    backoff = 2000L
                    if (!watch) {
                        status(Phase.IDLE, "同步完成")
                        break
                    }
                } else if (err is ReconnectSignal) {
                    backoff = 1000L
                } else {
                    if (err is NotFound) {
                        LogBook.i("engine", err.message ?: "未发现相机")
                    } else {
                        LogBook.w("engine", "连接中断", err)
                        if (err !is LinkLost) LogUploader.auto(if (err is InitFailException) "initfail" else "error")
                    }
                    if (err is InitFailException || err is NoSpace) {
                        status(Phase.ERROR, err.message ?: "相机拒绝连接")
                        backoff = if (err is NoSpace) 300_000L else 30_000L
                    } else if (watch && (cameraSeen || (err is NotFound && settings.mode == LinkMode.BLE))) {
                        // The camera was here and went away. Switching it off always ends Wi-Fi
                        // (Nikon's "upload while off" runs over Bluetooth), so this is the normal case.
                        away = true
                        status(
                            Phase.RETRY_WAIT,
                            (if (cameraSeen) "相机已关机或离开网络，开机后自动继续" else err.message ?: "等待相机") +
                                if (partials.isNotEmpty()) "（未传完的文件会续传）" else "",
                        )
                    } else {
                        status(Phase.RETRY_WAIT, "连接中断：${err.message ?: err.javaClass.simpleName}，${backoff / 1000} 秒后重连")
                    }
                    if (!watch && _state.value.queued == 0 && err !is InitFailException && attemptsWithoutProgress++ >= 4) {
                        status(Phase.ERROR, "多次连接失败：${err.message}")
                        break
                    }
                }
                // Wait for backoff, a manual retry, or the camera coming back.
                if (away) waitForCamera(settings) else withTimeoutOrNull(backoff) { hints.receive() }
                away = false
                backoff = if (backoff >= 30_000L) backoff else min(backoff * 2, 30_000L)
                forceDiscovery = false
            }
        } finally {
            closeSession()
            link.release()
            _state.update { it.copy(running = false, connections = 0, active = emptyList()) }
        }
    }

    private var attemptsWithoutProgress = 0
    /** Next BLE-mode attempt follows a user action: scan at full power. */
    @Volatile private var eager = true
    private var bleYields = 0
    /** BLE-mode wait between attempts while the camera is away; grows to 15 minutes. */
    private var bleAwayWait = 60_000L
    /** A session was opened since the user started syncing; later losses mean the camera left. */
    @Volatile private var cameraSeen = false
    private var away = false

    /**
     * While the camera is off, poll cheaply every 3 s for its return (PTP/IP port on the saved
     * address in STA, camera hotspot in AP/BLE) and fall through to a full attempt every minute,
     * which also covers a changed address.
     */
    private suspend fun waitForCamera(settings: AppSettings) {
        val host = endpoint?.host ?: settings.staHost
        val until = System.currentTimeMillis() + 60_000
        if (settings.mode == LinkMode.BLE) {
            // The hotspot only comes up when asked over BLE, so polling it is pointless. Each
            // attempt may wake the camera, so the wait grows; a user action cuts it short.
            if (withTimeoutOrNull(bleAwayWait) { hints.receive() } != null) {
                bleAwayWait = 60_000L
            } else {
                bleAwayWait = minOf(bleAwayWait * 2, 15 * 60_000L)
            }
            return
        }
        while (System.currentTimeMillis() < until) {
            if (withTimeoutOrNull(3000) { hints.receive() } != null) return
            val back = runCatching {
                when (settings.mode) {
                    LinkMode.STA -> link.reachable(host)
                    else -> link.cameraHotspotUp()
                }
            }.getOrDefault(false)
            if (back) {
                LogBook.i("engine", "相机已重新出现，正在连接")
                return
            }
        }
    }

    /** Hotspot mode uses SnapBridge's fixed smart-device identity; STA uses our paired one. */
    private fun idFor(mode: LinkMode): Pair<ByteArray, String> = when (mode) {
        LinkMode.STA -> identity.guidBytes to identity.name
        else -> Identity.AP_GUID to Identity.AP_NAME
    }

    private suspend fun acquire(settings: AppSettings): CameraEndpoint? = when (settings.mode) {
        LinkMode.AP -> link.acquireAp(settings.apSsid, settings.apPassword)
        LinkMode.STA -> link.findSta(settings.staHost, sweep = settings.staHost.isBlank() || forceDiscovery)
        LinkMode.BLE -> {
            // Over BLE the camera turns its Wi-Fi access point on and hands us the credentials
            // (encrypted with the LSS session key); originals then go over that hotspot.
            link.findWifiOrNull()?.let { return it }
            if (ble.saved() == null) throw java.io.IOException("请先在设置里完成蓝牙配对")
            // Right after the user starts or retries, look hard; unattended retries scan at low power.
            val lowPower = !eager
            eager = false
            val ad = ble.findSaved(20_000, lowPower) ?: throw NotFound("蓝牙未发现相机（相机关机或不在附近）")
            LogBook.i("engine", "相机广播标志 0x%02X".format(ad.flags))
            if (settings.btBackground && (ad.autoTransfer || ad.btcCoopWait) && bleYields < 3) {
                // Probably switched off with pictures pending: Bluetooth receive handles that. The
                // flag's meaning is unconfirmed (skipped items may keep it set), so after a few
                // rounds Wi-Fi is asked for anyway.
                bleYields++
                throw NotFound("相机可能已关机，照片经蓝牙接收")
            }
            bleYields = 0
            status(Phase.CONNECTING, "正在通过蓝牙请求相机开启 Wi-Fi…")
            val wifi = ble.openWifi(ad)
            status(Phase.CONNECTING, "相机 Wi-Fi 已开启，正在连接 ${wifi.ssid}…")
            link.acquireAp(wifi.ssid, wifi.passphrase, security = wifi.security)
        }
    }

    private suspend fun connectAndSync(settings: AppSettings) = coroutineScope {
        status(Phase.CONNECTING, when (settings.mode) {
            LinkMode.AP -> "正在连接相机热点…"
            LinkMode.STA -> "正在局域网中查找相机…"
            LinkMode.BLE -> "正在连接相机…"
        })
        val ep = acquire(settings) ?: throw NotFound(
            when (settings.mode) {
                LinkMode.STA -> "局域网中未找到相机（确认相机已连上同一路由器，或在设置里填写相机 IP）"
                else -> "未连上相机 Wi-Fi（确认相机已开启 Wi-Fi 热点，或在设置里填写 SSID）"
            }
        )
        LogBook.i("engine", "相机地址 ${ep.host}（${ep.via}）")
        endpoint = ep
        val lost = CompletableDeferred<Throwable?>()
        sessionLost.set(lost)
        val (guid, name) = idFor(settings.mode)
        val s = CameraSession.open(
            ep.host, ep.socketFactory, guid, name,
            onEvent = ::onCameraEvent,
            onClosed = { lost.complete(it) },
        )
        s.allowAppMode = settings.mode == LinkMode.STA
        session = s
        cameraSeen = true
        refusedScans = 0; bleYields = 0; bleAwayWait = 60_000L
        infoCache.clear(); sizeCache.clear(); cacheLoadedFor = null; listedOnce = false
        LogBook.i("engine", "已连接 ${s.info.manufacturer} ${s.info.model} 固件 ${s.info.deviceVersion}，支持 ${s.info.operations.size} 个命令")
        LogBook.d("engine", "ops: " + s.info.operations.sorted().joinToString { "%04X".format(it) })
        _state.update { it.copy(camera = s.info.model, via = ep.via, connections = 1) }
        if (settings.mode == LinkMode.STA && settings.staHost != ep.host) {
            settingsRepo.update { it.copy(staHost = ep.host) }
        }

        if (s.restricted) pair(s)
        attemptsWithoutProgress = 0

        // Background helpers: Nikon event polling + keep-alive.
        val helpers = launch { helperLoop(s) }
        val watcher = launch {
            val t = lost.await()
            throw LinkLost("相机连接已断开" + (t?.message?.let { "：$it" } ?: ""))
        }
        try {
            workLoop(s)
        } finally {
            helpers.cancel()
            watcher.cancel()
        }
    }

    private suspend fun pair(s: CameraSession) {
        val code = s.startPairing()
        LogBook.i("engine", "相机请求配对，验证码 $code")
        val answer = CompletableDeferred<Boolean>()
        pairingAnswer = answer
        _state.update { it.copy(phase = Phase.PAIRING, pairingCode = code, message = "请核对相机屏幕上的验证码：$code") }
        Notifier.pairing(ctx, code)
        val ok = withTimeoutOrNull(5 * 60_000L) { answer.await() } ?: false
        pairingAnswer = null
        _state.update { it.copy(pairingCode = null) }
        Notifier.cancelAlert(ctx)
        if (!ok) throw CancellationException("用户取消配对").also { stop() }
        s.confirmPairing()
        LogBook.i("engine", "已提交配对确认，请在相机上完成向导")
        status(Phase.CONNECTING, "已确认配对，请在相机上点“确定”完成向导，稍后自动重连")
        delay(4000)
        throw ReconnectSignal()
    }

    /** Not an error: the camera needs a fresh connection (e.g. right after pairing). */
    private class ReconnectSignal : java.io.IOException("重新连接")

    /** No camera to connect to (off, away, other network): expected, so no log upload. */
    private class NotFound(msg: String) : java.io.IOException(msg)

    /** The camera dropped the link (usually switched off); expected, so no log upload. */
    private class LinkLost(msg: String) : java.io.IOException(msg)

    private fun onCameraEvent(e: PtpIpClient.Event) {
        logEvent("事件通道", e.code, e.params.toList())
        when (e.code) {
            Ptp.EC_OBJECT_ADDED, Ptp.EC_NIKON_OBJECT_ADDED_IN_SDRAM, Ptp.EC_STORE_ADDED, Ptp.EC_STORE_REMOVED,
            Ptp.EC_STORAGE_INFO_CHANGED, Ptp.EC_CAPTURE_COMPLETE, Ptp.EC_OBJECT_REMOVED -> {
                onChangeEvent(e.code, e.params.firstOrNull())
            }
        }
    }

    /**
     * Every camera event goes to the log (property changes only at debug level): field logs are
     * how unknown behaviour, such as what the camera sends when it is switched off, gets found.
     */
    private fun logEvent(via: String, code: Int, params: List<Int>) {
        val text = "$via 事件 ${Ptp.opName(code)} ${params.joinToString(" ") { "%08X".format(it) }}"
        if (code == 0x4006) LogBook.d("event", text) else LogBook.i("event", text)
    }

    /** Card swaps and formats reuse handles, so any store-level change drops cached metadata. */
    private fun onChangeEvent(code: Int, param: Int?) {
        when (code) {
            Ptp.EC_OBJECT_REMOVED -> if (param != null) {
                infoCache.remove(param); sizeCache.remove(param)
                session?.cameraId?.let { history.deleteObjects(it, listOf(param)) }
            } else {
                dropCache()
            }
            Ptp.EC_STORE_REMOVED, Ptp.EC_STORE_ADDED -> dropCache()
        }
        hints.trySend(Unit)
    }

    /** Forget all metadata of the connected camera, in memory and on disk. */
    private fun dropCache() {
        LogBook.i("engine", "清除文件信息缓存")
        infoCache.clear(); sizeCache.clear()
        session?.cameraId?.let { history.clearObjects(it) }
    }

    /** Polls Nikon GetEvent every 2 s and, while idle, rescans every 15 s (also the keep-alive). */
    private suspend fun helperLoop(s: CameraSession) {
        var lastScan = System.currentTimeMillis()
        while (true) {
            delay(1000)
            if (s.pollEvents) {
                val evs = runCatching { s.pollNikonEvents() }.getOrDefault(emptyList())
                evs.forEach { logEvent("轮询", it.first, listOf(it.second)) }
                evs.filter { it.first in CHANGE_EVENTS }.distinct().forEach { onChangeEvent(it.first, it.second) }
            }
            val idle = _state.value.phase == Phase.WATCHING
            if (idle && System.currentTimeMillis() - lastScan > 15_000) {
                lastScan = System.currentTimeMillis()
                hints.trySend(Unit) // periodic diff doubles as keep-alive
            } else if (!idle) {
                lastScan = System.currentTimeMillis()
            }
        }
    }

    private suspend fun workLoop(s: CameraSession) {
        var first = true
        while (true) {
            val settings = settingsRepo.current()
            // Later rescans are a cheap diff; keep showing "waiting" unless new files turn up.
            if (first) status(Phase.SCANNING, "正在读取相机文件列表…")
            // A scan the camera refuses (busy after a burst, powering down) is not a lost link:
            // keep the session and try again on the next hint. A dead socket still ends the session.
            val err = runCatching { scan(s, settings) }.exceptionOrNull()
            if (err != null) {
                if (err is CancellationException || s.client.isClosed || err !is com.z63.sync.ptp.PtpException) throw err
                refusedScans++
                LogBook.w("engine", "相机拒绝读取文件列表（第 $refusedScans 次）：${err.message}")
                if (refusedScans >= 20) throw java.io.IOException("相机持续拒绝读取文件列表", err)
                status(Phase.WATCHING, "相机暂不响应，保持连接…")
                hints.receive()
                continue
            }
            refusedScans = 0
            first = false
            if (queueSize() > 0) transferAll(s, settings)
            if (!_state.value.watch) return
            status(Phase.WATCHING, "已同步，等待新照片…")
            hints.receive()
            delay(700) // let the camera finish writing the new file
        }
    }

    // ------------------------------------------------------------------ scanning

    private suspend fun scan(s: CameraSession, settings: AppSettings) {
        val t0 = System.currentTimeMillis()
        val cam = s.cameraId
        val handles = s.listHandles()
        if (cacheLoadedFor != cam) {
            cacheLoadedFor = cam
            loadStoredInfo(s, cam)
        }
        val cachedBefore = infoCache.size
        val fresh = ArrayList<Int>()
        val listing = s.expandFolders(handles) { h ->
            val cached = infoCache[h]
            if (cached != null) return@expandFolders CameraSession.Lookup.Found(cached)
            val r = s.lookup(h)
            if (r is CameraSession.Lookup.Found) {
                infoCache[h] = r.info
                fresh += h
                if (fresh.size == 1 && _state.value.phase == Phase.WATCHING) status(Phase.SCANNING, "发现新文件，正在读取…")
                if (fresh.size % 50 == 0) status(Phase.SCANNING, "正在读取文件信息… ${fresh.size}")
                // Save as we go, so a link that drops during a long first read keeps what it got.
                if (fresh.size % 100 == 0) {
                    history.putObjects(cam, fresh.takeLast(100).mapNotNull { k -> infoCache[k]?.let { o -> o to o.compressedSize } })
                }
            }
            r
        }
        val files = listing.files
        // Anything cached that this listing (top level plus walked folders) no longer contains.
        // A partial listing (busy camera, unreadable folder) proves nothing, so nothing is pruned.
        val gone = if (listing.complete) infoCache.keys.filter { it !in listing.seen } else emptyList()
        if (gone.isNotEmpty()) {
            gone.forEach { infoCache.remove(it); sizeCache.remove(it) }
            history.deleteObjects(cam, gone)
        }
        if (!listing.complete) LogBook.i("engine", "相机忙，本次文件列表不完整，稍后再比对")
        val since = history.since(cam) ?: run {
            // The first-connection cut-off must see the whole card, or old photos would count as new.
            if (!listing.complete) {
                persist(cam, fresh)
                throw com.z63.sync.ptp.PtpException(Ptp.RC_DEVICE_BUSY, "相机忙，文件列表不完整")
            }
            val newest = files.maxOfOrNull { norm(it.captureDate) } ?: "00000000T000000"
            history.setSince(cam, newest)
            LogBook.i("engine", "首次连接此相机：$newest 之前的照片视为旧照片（可在设置中改为同步全部）")
            newest
        }
        val list = ArrayList<CamFile>(files.size)
        val toQueue = ArrayList<Job2>()
        val queuedKeys = HashSet<String>()
        var skippedNow = 0
        for (oi in files) {
            val kind = FileKind.of(oi.fileName)
            val size = sizeCache[oi.handle] ?: s.size64(oi).also { sizeCache[oi.handle] = it }
            val key = HistoryDb.key(cam, oi.fileName, size, oi.captureDate)
            val status = when {
                history.isDone(key) -> FileStatus.DONE
                key in manual -> FileStatus.QUEUED
                kind == null || kind !in settings.kinds -> FileStatus.FILTERED
                (failures[key] ?: 0) >= MAX_FAILURES -> FileStatus.FAILED
                settings.scope == SyncScope.NEW_ONLY && norm(oi.captureDate) <= since -> FileStatus.OLD
                else -> FileStatus.QUEUED
            }
            var st = status
            // Backup-mode dual slots hold identical copies: same key, transfer once.
            if (st == FileStatus.QUEUED && !queuedKeys.add(key)) st = FileStatus.DONE
            if (st == FileStatus.QUEUED) {
                val sub = writer.subPath(settings, kind, oi.captureDate)
                val existing = if (partials.containsKey(key)) null else runCatching { writer.findExisting(settings.destination, sub, oi.fileName) }.getOrNull()
                if (existing != null && existing.size == size) {
                    history.markDone(key, cam, oi.fileName, size, oi.captureDate, existing.uri.toString())
                    st = FileStatus.DONE
                    skippedNow++
                } else {
                    toQueue += Job2(oi, size, key, sub, kind)
                }
            }
            list += CamFile(oi, size, kind, st)
        }
        list.sortByDescending { norm(it.info.captureDate) }
        _files.value = list
        persist(cam, fresh)
        if (fresh.isNotEmpty() || gone.isNotEmpty() || !listedOnce) {
            listedOnce = true
            LogBook.i(
                "engine",
                "文件列表：顶层 ${handles.size} 个句柄，" + (if (listing.walked) "遍历 ${listing.folders} 个文件夹，" else "平铺，") +
                    "${files.size} 个文件；缓存 $cachedBefore，新读取 ${fresh.size}，移除 ${gone.size}，用时 ${System.currentTimeMillis() - t0} ms" +
                    if (listing.complete) "" else "（不完整）",
            )
        }
        // Oldest first, so a long session lands in shooting order.
        toQueue.sortBy { norm(it.info.captureDate) }
        queueLock.withLock {
            queue.clear()
            toQueue.filter { it.key !in inFlight.keys }.forEach { queue += it }
        }
        if (skippedNow > 0) LogBook.i("engine", "目标位置已有 $skippedNow 个相同文件，已跳过")
        _state.update {
            it.copy(queued = queueSize(), skipped = it.skipped + skippedNow, bytesQueued = toQueue.sumOf { j -> j.size })
        }
    }

    private fun norm(d: String) = d.take(15)

    private fun persist(cam: String, fresh: List<Int>) {
        if (fresh.isEmpty()) return
        history.putObjects(cam, fresh.mapNotNull { h -> infoCache[h]?.let { it to (sizeCache[h] ?: it.compressedSize) } })
    }

    /**
     * Loads metadata saved in earlier sessions. Handles are only guaranteed stable within one
     * session, so a few of them (newest, oldest, random) are read back from the camera. A positive
     * difference, such as after a card swap or renumbering, discards the stored copy; deleted files
     * and busy answers prove nothing either way. Entries the listing no longer has are pruned by
     * [scan] after it has walked the folders.
     */
    private suspend fun loadStoredInfo(s: CameraSession, cam: String) {
        val stored = runCatching { history.loadObjects(cam) }.getOrElse {
            LogBook.w("engine", "读取文件信息缓存失败", it); emptyMap()
        }
        if (stored.isEmpty()) return
        val files = stored.filterValues { !it.first.isFolder }.keys.sortedBy { it.toLong() and 0xFFFFFFFFL }
        val pool = files.ifEmpty { stored.keys.toList() }
        val candidates = (listOf(pool.last(), pool.first()) + pool.shuffled().take(6)).distinct()
        var confirmed = 0
        var checked = 0
        var unknown = 0
        for (h in candidates) {
            if (confirmed >= 3) break
            checked++
            val cached = stored.getValue(h).first
            when (val r = s.lookup(h)) {
                is CameraSession.Lookup.Found -> {
                    val now = r.info
                    if (now.fileName != cached.fileName || now.captureDate != cached.captureDate ||
                        now.compressedSize != cached.compressedSize || now.storageId != cached.storageId
                    ) {
                        LogBook.i("engine", "相机文件与缓存不一致（${cached.fileName} → ${now.fileName}），重新读取全部文件信息")
                        history.clearObjects(cam)
                        return
                    }
                    confirmed++
                }
                CameraSession.Lookup.Gone -> Unit // deleted on the camera; pruned after listing
                CameraSession.Lookup.Unknown -> unknown++
                is CameraSession.Lookup.Failed -> Unit // cannot confirm; with no match the copy is dropped
            }
        }
        if (confirmed == 0 && unknown > 0 && unknown == checked) {
            // A busy camera proves nothing: keep the stored copy and check again on the next scan.
            cacheLoadedFor = null
            throw com.z63.sync.ptp.PtpException(Ptp.RC_DEVICE_BUSY, "相机忙，暂时无法核对已保存的文件信息")
        }
        if (confirmed == 0) {
            LogBook.i("engine", "抽查的 $checked 个已保存文件都无法确认，重新读取全部文件信息")
            history.clearObjects(cam)
            return
        }
        stored.forEach { (h, v) ->
            infoCache[h] = v.first
            // An entry saved mid-scan may still hold the 32-bit placeholder for a >4 GiB file.
            if (!(v.first.sizeUnknown && v.second == v.first.compressedSize)) sizeCache[h] = v.second
        }
        LogBook.i("engine", "使用已保存的 ${stored.size} 个文件信息（抽查 $checked 个，$confirmed 个一致）")
    }

    private suspend fun queueSize() = queueLock.withLock { queue.size }

    private suspend fun nextJob(): Job2? = queueLock.withLock {
        queue.removeFirstOrNull()?.also { inFlight[it.key] = Active(it.info.fileName, it.size, 0) }
    }

    // ------------------------------------------------------------------ transfer

    private suspend fun transferAll(primary: CameraSession, settings: AppSettings) = coroutineScope {
        status(Phase.TRANSFERRING, "正在传输…")
        val extras = ArrayList<CameraSession>()
        val cam = primary.cameraId
        val wanted = minOf(settings.threads.coerceIn(1, 4), identity.parallelMax(cam) ?: 4)
        if (wanted > 1 && queueSize() > 1) {
            // Opportunistic: extra links may be refused; a refusal never touches the primary.
            for (i in 2..wanted) {
                val extra = runCatching {
                    val (guid, name) = idFor(settings.mode)
                    CameraSession.open(
                        primary.host, sessionFactory(), guid, name,
                        onEvent = {}, onClosed = {}, withEvents = true, attempts = 1,
                    )
                }
                val es = extra.getOrNull()
                if (es == null) {
                    LogBook.i("engine", "相机不接受第 $i 条并行连接（${extra.exceptionOrNull()?.message}），记住上限 ${i - 1}")
                    identity.setParallelMax(cam, i - 1)
                    break
                }
                extras += es
            }
            if (primary.client.isClosed) {
                LogBook.w("engine", "开启并行连接导致主连接断开，此相机以后只用单连接")
                identity.setParallelMax(cam, 1)
                extras.forEach { it.close() }
                throw java.io.IOException("并行连接被相机拒绝")
            }
            if (extras.size + 1 == wanted && identity.parallelMax(cam) == null) {
                LogBook.i("engine", "相机接受 $wanted 条并行连接")
            }
        }
        _state.update { it.copy(connections = 1 + extras.size) }
        val workers = (listOf(primary) + extras).map { sess ->
            launch {
                while (true) {
                    val job = nextJob() ?: break
                    val ok = runCatching { transferOne(sess, job, settings) }
                    val err = ok.exceptionOrNull()
                    inFlight.remove(job.key)
                    if (err != null) {
                        if (err is CancellationException) throw err
                        if (err is StaleHandle) { hints.trySend(Unit); continue }
                        if (err is CameraBusy && (busyRetries.merge(job.key, 1, Int::plus) ?: 0) <= 10) {
                            // Not the file's fault: put it back and give the camera a moment.
                            queueLock.withLock { queue.addLast(job) }
                            delay(1500)
                            continue
                        }
                        if (err is NoSpace || isNoSpace(err)) {
                            LogBook.e("engine", "手机存储空间不足，暂停传输")
                            queueLock.withLock { queue.clear() }
                            throw NoSpace()
                        }
                        if (sess !== primary && sess.client.isClosed) {
                            // Extra link died: hand the job back and retire this worker.
                            queueLock.withLock { queue.addFirst(job) }
                            break
                        }
                        if (sess.client.isClosed) {
                            queueLock.withLock { queue.addFirst(job) }
                            throw err
                        }
                        val n = (failures[job.key] ?: 0) + 1
                        failures[job.key] = n
                        LogBook.e("engine", "传输失败 ${job.info.fileName}（第 $n 次）", err)
                        _state.update { it.copy(failed = it.failed + 1) }
                        partials.remove(job.key)?.discardWrite()
                        if (n >= MAX_FAILURES) {
                            _files.update { l -> l.map { if (it.info.handle == job.info.handle) it.copy(status = FileStatus.FAILED) else it } }
                        }
                    }
                    publishProgress()
                }
            }
        }
        try {
            workers.forEach { it.join() }
        } finally {
            extras.forEach { e -> launch(Dispatchers.IO) { e.close() } }
            _state.update { it.copy(connections = 1) }
        }
    }

    @Volatile private var endpoint: CameraEndpoint? = null
    private fun sessionFactory() = endpoint?.socketFactory ?: javax.net.SocketFactory.getDefault()

    private suspend fun transferOne(s: CameraSession, job: Job2, settings: AppSettings) {
        val dest = settings.destination
        // Handles can be reused after a card swap: confirm the object is still the same file.
        when (val r = s.lookup(job.info.handle)) {
            is CameraSession.Lookup.Found -> if (r.info.fileName != job.info.fileName || r.info.captureDate != job.info.captureDate) {
                LogBook.w("engine", "${job.info.fileName} 的句柄已指向 ${r.info.fileName}，清除缓存并重新读取列表")
                dropCache()
                throw StaleHandle()
            }
            CameraSession.Lookup.Gone -> {
                LogBook.i("engine", "${job.info.fileName} 已不在相机上")
                infoCache.remove(job.info.handle); sizeCache.remove(job.info.handle)
                history.deleteObjects(s.cameraId, listOf(job.info.handle))
                throw StaleHandle()
            }
            CameraSession.Lookup.Unknown -> throw CameraBusy()
            is CameraSession.Lookup.Failed -> throw java.io.IOException("相机拒绝读取文件信息（${Ptp.opName(r.code)}）")
        }
        val free = writer.freeBytes(dest)
        if (free >= 0 && free < job.size - (partials[job.key]?.written ?: 0) + RESERVE_BYTES) throw NoSpace()
        var target = partials[job.key]
        var append = false
        if (target != null) {
            val onDisk = writer.sizeOf(target.uri)
            if (onDisk == target.written && onDisk > 0) append = true else target.written = 0
        } else {
            target = writer.create(dest, job.sub, job.info.fileName, captureMillis(job.info.captureDate))
            partials[job.key] = target
        }
        val start = target.written
        if (start > 0) LogBook.i("engine", "续传 ${job.info.fileName}，从 ${start / 1024} KB 开始")
        val t0 = System.currentTimeMillis()
        writer.open(target, append).use { out ->
            Downloader(s.client, useEx = s.useEx).download(job.info.handle, start, job.size, out) { off ->
                val delta = off - target.written
                target.written = off
                inFlight[job.key] = Active(job.info.fileName, job.size, off)
                countBytes(delta)
            }
        }
        val onDisk = writer.sizeOf(target.uri)
        if (onDisk >= 0 && onDisk != job.size) {
            throw java.io.IOException("大小不符：期望 ${job.size}，写入 $onDisk")
        }
        target.finishWrite()
        partials.remove(job.key)
        history.markDone(job.key, s.cameraId, job.info.fileName, job.size, job.info.captureDate, target.uri.toString())
        manual.remove(job.key)
        val secs = (System.currentTimeMillis() - t0).coerceAtLeast(1) / 1000.0
        LogBook.i("engine", "完成 ${target.finalName} (${job.size / 1024} KB, %.1f MB/s)".format(job.size / 1048576.0 / secs))
        _state.update {
            it.copy(
                done = it.done + 1,
                recent = (listOf(target.finalName) + it.recent).take(30),
            )
        }
        _files.update { l -> l.map { if (it.info.handle == job.info.handle) it.copy(status = FileStatus.DONE) else it } }
    }

    private fun captureMillis(d: String): Long? = runCatching {
        SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).apply { timeZone = TimeZone.getDefault() }.parse(d.take(15))?.time
    }.getOrNull()

    private fun countBytes(delta: Long) {
        val now = System.currentTimeMillis()
        totalBytes.addAndGet(delta)
        synchronized(bytesWindow) {
            bytesWindow.addLast(now to delta)
            while (bytesWindow.isNotEmpty() && now - bytesWindow.first().first > 3000) bytesWindow.removeFirst()
        }
        publishProgressThrottled(now)
    }

    @Volatile private var lastPublish = 0L
    private fun publishProgressThrottled(now: Long) {
        if (now - lastPublish < 400) return
        lastPublish = now
        publishProgress()
    }

    private fun publishProgress() {
        val now = System.currentTimeMillis()
        val speed = synchronized(bytesWindow) {
            val span = (now - (bytesWindow.firstOrNull()?.first ?: now)).coerceAtLeast(500)
            bytesWindow.sumOf { it.second } * 1000 / span
        }
        val q = queue.size
        _state.update {
            it.copy(
                speed = speed,
                bytesDone = totalBytes.get(),
                queued = q,
                active = inFlight.values.toList(),
                message = if (inFlight.isEmpty()) it.message else "正在传输 ${inFlight.size} 个文件，剩余 $q 个",
            )
        }
    }

    private fun status(p: Phase, msg: String) {
        _state.update { it.copy(phase = p, message = msg) }
    }

    private fun closeSession() {
        val s = session ?: return
        session = null
        runCatching { s.close() }
        _state.update { it.copy(connections = 0, active = emptyList()) }
        inFlight.clear()
    }

    private class CompletableDeferredHolder {
        @Volatile var value: CompletableDeferred<Throwable?>? = null
        fun set(d: CompletableDeferred<Throwable?>) { value = d }
    }
}

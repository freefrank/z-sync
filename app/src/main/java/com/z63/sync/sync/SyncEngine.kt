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
import com.z63.sync.data.PICK_PENDING
import com.z63.sync.data.Pick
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
import kotlinx.coroutines.cancelAndJoin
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
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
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
    /** Why the last connection attempt failed, in plain words; null once a session opens. */
    val problem: String? = null,
    /** Failed attempts in a row. */
    val problemCount: Int = 0,
    /** When the next attempt starts (wall clock), 0 when unknown or waiting for the camera. */
    val retryAt: Long = 0,
    /** Files that were tried and are not saved, newest failure first. */
    val failedFiles: List<FailedFile> = emptyList(),
)

/** [paused]: failed [SyncEngine] MAX_FAILURES times, retried only when asked. */
data class FailedFile(val key: String, val name: String, val reason: String, val paused: Boolean)

/** What a set of picked files can give, per download choice (see [SyncEngine.plan]). */
data class DownloadPlan(val perPick: Map<Pick, Int>, val videos: Int)

/** Outcome of [SyncEngine.requestFiles]: how many were queued and how many had nothing of the asked kind. */
data class RequestResult(val queued: Int, val missing: Int, val videosLeftOut: Int)

enum class FileStatus { DONE, QUEUED, OLD, FILTERED, FAILED }

/** [small] is the shot's resized copy (2MP/8MP) the app has made or queued, with its status. */
data class CamFile(
    val info: ObjectInfo,
    val size: Long,
    val kind: FileKind?,
    val status: FileStatus,
    val small: Pick? = null,
    val smallStatus: FileStatus? = null,
)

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

    /** The open Wi-Fi session, for remote shooting; null when not connected or still pairing. */
    val liveSession: CameraSession? get() = session?.takeUnless { it.restricted || it.client.isClosed }

    /** While set (remote screen open), workers start no new downloads, so live view gets the link. */
    @Volatile var holdTransfers = false

    /** Every camera event, for the remote screen (capture results). */
    @Volatile var eventTap: ((code: Int, param: Int?) -> Unit)? = null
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
    /** Name and last error of each file in [failures]. */
    private val failReasons = ConcurrentHashMap<String, Pair<String, String>>()
    /** Set by [restart]: the old loop's teardown keeps the service running. */
    @Volatile private var restarting = false
    /** A session was opened in the current connection attempt. */
    @Volatile private var openedThisAttempt = false
    private val busyRetries = ConcurrentHashMap<String, Int>()

    private class StaleHandle : java.io.IOException("句柄已失效")
    private class CameraBusy : java.io.IOException("相机忙，稍后重试")
    private class NoSpace : java.io.IOException("手机存储空间不足，已暂停传输")
    /** Cannot be made at all (RAW-only shot without camera resize, undecodable file): no retries. */
    private class Unavailable(msg: String) : java.io.IOException(msg)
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
        private val RESIZED = listOf(Pick.MP2, Pick.MP8)
        val DOWNLOAD_PICKS = listOf(Pick.MP2, Pick.MP8, Pick.ORIGINAL, Pick.RAW, Pick.VIDEO)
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

    /**
     * One file to save. For a resized copy [info] is the object asked of the camera (JPEG, else
     * HEIF, else RAW), [resize] the size and [source] the JPEG/HEIF the phone shrinks when the
     * camera cannot.
     */
    private data class Job2(
        val info: ObjectInfo,
        val size: Long,
        val key: String,
        val sub: String,
        val kind: FileKind?,
        val name: String = info.fileName,
        val resize: Pick? = null,
        val source: ObjectInfo? = null,
    )

    /** GetLssImage size codes the camera refused in this session. */
    private val lssRefused = ConcurrentHashMap.newKeySet<Int>()

    // ------------------------------------------------------------------ public API

    fun start(watch: Boolean) {
        _state.update { it.copy(watch = it.watch || watch) }
        if (loopJob?.isActive == true) {
            eager = true
            hints.trySend(Unit)
            return
        }
        _state.update { it.copy(running = true, watch = watch, done = 0, skipped = 0, message = "启动中", problem = null, problemCount = 0, retryAt = 0) }
        publishFailed()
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

    /**
     * Starts the connection over with the current settings (say, after the link mode changed),
     * keeping the service and the counters. Does nothing when not running.
     */
    fun restart() {
        val old = loopJob?.takeIf { it.isActive } ?: return
        restarting = true
        loopJob = scope.launch {
            old.cancelAndJoin()
            restarting = false
            _state.update { it.copy(running = true, message = "正在用新的连接方式连接…", problem = null, problemCount = 0, retryAt = 0) }
            cameraSeen = false
            eager = true
            bleAwayWait = 60_000L
            runLoop()
        }
    }

    /** Lets every failed file be tried again; returns how many. Starts nothing by itself. */
    fun retryFailed(): Int {
        val keys = failures.keys.toList()
        keys.forEach { failures.remove(it); failReasons.remove(it) }
        publishFailed()
        hints.trySend(Unit)
        return keys.size
    }

    /**
     * Makes "new photos" on the connected camera start after its newest shot now. Returns that
     * capture date, or null when no camera is connected (only this camera's cut-off changes).
     */
    fun resetNewSinceNow(): String? {
        val s = session ?: return null
        val newest = newestCapture() ?: return null
        history.setSince(s.cameraId, newest)
        LogBook.i("engine", "“新照片”起点重设为 $newest（${s.info.model}）")
        hints.trySend(Unit)
        return newest
    }

    /** Subnet sweep is only done when no camera address is known or the user asks for it. */
    @Volatile private var forceDiscovery = false

    /**
     * Queue files picked in the camera tab regardless of the "new only" rule. Per selected file:
     * 2MP/8MP is one resized copy of its shot, 原片 the shot's JPEG/HEIF, RAW the shot's RAW and
     * 视频 the video itself; videos are left out of the photo choices. Returns null when no
     * camera is connected.
     */
    fun requestFiles(handles: Collection<Int>, pick: Pick): RequestResult? {
        val s = session ?: return null
        val cam = s.cameraId
        var queued = 0
        var missing = 0
        var videos = 0
        for (src in sourcesFor(handles, pick, Ptp.OC_NIKON_GET_LSS_IMAGE in s.info.operations)) {
            when (src) {
                Src.Missing -> missing++
                Src.VideoLeftOut -> videos++
                is Src.File -> {
                    val k = if (pick.resized) HistoryDb.resizedKey(cam, src.oi.fileName, pick, src.oi.captureDate) else originalKey(cam, src.oi)
                    manual += k
                    failures.remove(k); failReasons.remove(k)
                    queued++
                }
            }
        }
        if (queued > 0) { publishFailed(); hints.trySend(Unit) }
        return RequestResult(queued, missing, videos)
    }

    /** How many of [handles] each download choice covers; null when no camera is connected. */
    fun plan(handles: Collection<Int>): DownloadPlan? {
        val s = session ?: return null
        val camResize = Ptp.OC_NIKON_GET_LSS_IMAGE in s.info.operations
        val per = DOWNLOAD_PICKS.associateWith { p -> sourcesFor(handles, p, camResize).count { it is Src.File } }
        val videos = handles.count { h -> infoCache[h]?.let { FileKind.of(it.fileName) } == FileKind.VIDEO }
        return DownloadPlan(per.filterValues { it > 0 }, videos)
    }

    private sealed interface Src {
        data class File(val oi: ObjectInfo) : Src
        data object Missing : Src
        data object VideoLeftOut : Src
    }

    /**
     * The file [pick] takes for each handle (for 2MP/8MP the one the copy is made from). Shots
     * are indexed once, so picking a whole card stays linear.
     */
    private fun sourcesFor(handles: Collection<Int>, pick: Pick, camResize: Boolean): List<Src> {
        val byShot = infoCache.values.filter { !it.isFolder }.groupBy(::shotKey)
        return handles.mapNotNull { h -> infoCache[h] }.map { oi ->
            val kind = FileKind.of(oi.fileName)
            if (kind == FileKind.VIDEO) return@map if (pick == Pick.VIDEO) Src.File(oi) else Src.VideoLeftOut
            if (pick == Pick.VIDEO) return@map Src.Missing
            val shot = byShot[shotKey(oi)] ?: listOf(oi)
            val photo = shot.firstOrNull { isPhoto(FileKind.of(it.fileName)) }
            val f = when {
                pick.resized -> resizeSource(shot)?.takeIf { camResize || photo != null }
                pick == Pick.RAW -> shot.firstOrNull { FileKind.of(it.fileName) == FileKind.RAW }
                else -> photo ?: oi.takeIf { kind != FileKind.RAW }
            }
            f?.let { Src.File(it) } ?: Src.Missing
        }
    }

    /** Newest capture date on the connected camera's card (camera clock), or null when not connected. */
    fun newestCapture(): String? =
        if (session == null) null else _files.value.maxOfOrNull { norm(it.info.captureDate) }

    suspend fun thumbnail(handle: Int): ByteArray? = withContext(Dispatchers.IO) {
        session?.let { s -> runCatching { s.client.thumb(handle) }.getOrNull() }
    }

    /**
     * A screen-sized picture for the preview: the camera's large thumbnail or 2MP image when it
     * offers one, otherwise the JPEG/HEIF original (for a RAW, its shot's) decoded at [longEdge].
     */
    suspend fun preview(handle: Int, longEdge: Int): Bitmap? = withContext(Dispatchers.IO) {
        val s = session ?: return@withContext null
        val oi = infoCache[handle] ?: return@withContext null
        val kind = FileKind.of(oi.fileName)
        if (kind == null || kind == FileKind.VIDEO) return@withContext null
        val src = if (isPhoto(kind)) oi else shotFiles(oi).firstOrNull { isPhoto(FileKind.of(it.fileName)) }
        val asks = buildList {
            if (Ptp.OC_NIKON_GET_LARGE_THUMB in s.info.operations) add(Ptp.OC_NIKON_GET_LARGE_THUMB to intArrayOf(oi.handle))
            if (Ptp.OC_NIKON_GET_LSS_IMAGE in s.info.operations && Pick.MP2.lssCode !in lssRefused) {
                add(Ptp.OC_NIKON_GET_LSS_IMAGE to intArrayOf(oi.handle, Pick.MP2.lssCode, 0))
            }
        }
        for ((op, params) in asks) {
            val d = runCatching { s.client.transact(op, params) }.getOrNull()?.takeIf { it.first.ok() }?.second
            if (d != null && d.isNotEmpty()) runCatching { Resizer.decode(d, longEdge) }.getOrNull()?.let { return@withContext it }
        }
        src ?: return@withContext null
        val size = sizeCache[src.handle] ?: s.size64(src)
        if (size <= 0 || size > (80L shl 20)) return@withContext null
        val buf = ByteArrayOutputStream(size.toInt())
        Downloader(s.client, useEx = s.useEx).download(src.handle, 0, size, buf) {}
        runCatching { Resizer.decode(buf.toByteArray(), longEdge) }
            .onFailure { LogBook.w("engine", "无法解码 ${src.fileName}", it) }.getOrNull()
    }

    private fun originalKey(cam: String, oi: ObjectInfo) =
        HistoryDb.key(cam, oi.fileName, sizeCache[oi.handle] ?: oi.compressedSize, oi.captureDate)

    /** Files of one shot share folder and base name (DSC_0001.JPG + DSC_0001.NEF). */
    private fun shotKey(oi: ObjectInfo) = "${oi.parent}|${oi.fileName.substringBeforeLast('.').uppercase()}"

    private fun shotFiles(oi: ObjectInfo): List<ObjectInfo> {
        val k = shotKey(oi)
        return infoCache.values.filter { !it.isFolder && shotKey(it) == k }.ifEmpty { listOf(oi) }
    }

    private fun isPhoto(k: FileKind?) = k == FileKind.JPEG || k == FileKind.HEIF

    /** What the camera is asked to resize: the JPEG, else the HEIF, else the RAW. */
    private fun resizeSource(shot: List<ObjectInfo>): ObjectInfo? =
        listOf(FileKind.JPEG, FileKind.HEIF, FileKind.RAW).firstNotNullOfOrNull { k -> shot.firstOrNull { FileKind.of(it.fileName) == k } }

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
                        status(Phase.IDLE, doneText("同步完成"))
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
                    if (isRefusedByPhone(err)) {
                        // Asking the camera for Wi-Fi again only wakes it; wait for the user.
                        val vpn = link.vpnApplies()
                        LogBook.w("engine", "手机拒绝使用相机网络（VPN ${if (vpn) "作用于本应用" else "未作用于本应用"}）")
                        status(Phase.ERROR, if (vpn) "VPN 挡住了相机 Wi-Fi" else "手机不让 Z Sync 使用相机 Wi-Fi")
                        backoff = 300_000L
                        problem(describeFailure(err, openedThisAttempt, settings.mode, vpn), backoff)
                    } else if (err is InitFailException || err is NoSpace) {
                        status(Phase.ERROR, err.message ?: "相机拒绝连接")
                        backoff = if (err is NoSpace) 300_000L else 30_000L
                        problem(describeFailure(err, openedThisAttempt, settings.mode), backoff)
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
                        problem(describeFailure(err, openedThisAttempt, settings.mode), backoff)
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
            _state.update { it.copy(running = restarting, connections = 0, active = emptyList()) }
        }
    }

    private fun problem(text: String, retryIn: Long) {
        _state.update { it.copy(problem = text, problemCount = it.problemCount + 1, retryAt = System.currentTimeMillis() + retryIn) }
    }

    private var attemptsWithoutProgress = 0
    /** Next BLE-mode attempt follows a user action: scan at full power. */
    @Volatile private var eager = true
    private var bleYields = 0
    /** BLE mode: Wi-Fi was asked for and the session is not open yet. Bluetooth receive keeps out. */
    @Volatile var claimingWifi = false
        private set
    /** Called when an off camera with pictures is left to Bluetooth receive. */
    var onYieldToBluetooth: () -> Unit = {}
    /**
     * BLE mode: the phone was still on the camera's hotspot (say, from an earlier hotspot-mode
     * session) and the camera kept closing the PTP/IP connection, as it does until it is asked
     * for Wi-Fi over Bluetooth. Until a session opens, go the Bluetooth way instead.
     */
    private var skipBleShortcut = false
    private var viaBleShortcut = false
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
            viaBleShortcut = false
            if (!skipBleShortcut) link.findWifiOrNull()?.let {
                LogBook.i("engine", "蓝牙模式：手机已连着相机热点，直接用 Wi-Fi")
                viaBleShortcut = true
                return it
            }
            if (ble.saved() == null) throw java.io.IOException("请先在设置里完成蓝牙配对")
            // Right after the user starts or retries, look hard; unattended retries scan at low power.
            val lowPower = !eager
            eager = false
            val ad = ble.findSaved(20_000, lowPower) ?: throw NotFound("蓝牙未发现相机（相机关机或不在附近）")
            LogBook.i("engine", "相机广播标志 0x%02X".format(ad.flags))
            if (settings.btBackground && ad.offWithPictures && bleYields < 3) {
                // Asleep with pictures pending: Bluetooth receive handles that. Skipped items may
                // keep the flag set, so after a few rounds Wi-Fi is asked for anyway. An awake
                // camera always gets the Wi-Fi request.
                bleYields++
                throw NotFound("相机可能已关机，照片经蓝牙接收")
            }
            bleYields = 0
            status(Phase.CONNECTING, "正在通过蓝牙请求相机开启 Wi-Fi…")
            claimingWifi = true
            val wifi = try {
                ble.openWifi(ad, yieldIfOff = settings.btBackground && bleYields < 3)
            } catch (e: NikonBle.OffWithPictures) {
                bleYields++
                claimingWifi = false
                onYieldToBluetooth()
                throw NotFound(e.message ?: "相机已关机，照片经蓝牙接收")
            } catch (e: NikonBle.NotAwake) {
                throw NotFound(e.message ?: "相机没有醒来")
            }
            status(Phase.CONNECTING, "相机 Wi-Fi 已开启，正在连接 ${wifi.ssid}…")
            link.acquireAp(wifi.ssid, wifi.passphrase, security = wifi.security)
        }
    }

    private suspend fun connectAndSync(settings: AppSettings) = coroutineScope {
        openedThisAttempt = false
        status(Phase.CONNECTING, when (settings.mode) {
            LinkMode.AP -> "正在连接相机热点…"
            LinkMode.STA -> "正在局域网中查找相机…"
            LinkMode.BLE -> "正在连接相机…"
        })
        try {
            connectAndSyncClaimed(settings)
        } finally {
            claimingWifi = false
        }
    }

    private suspend fun connectAndSyncClaimed(settings: AppSettings) = coroutineScope {
        val ep = acquire(settings) ?: throw NotFound(
            when (settings.mode) {
                LinkMode.STA -> if (settings.staHost.isNotBlank()) "${settings.staHost} 上没有找到相机。确认相机开着、连在同一个 Wi-Fi，IP 没变。"
                    else "局域网里没有找到相机。确认相机连在和手机相同的 Wi-Fi 上，或在设置里填相机 IP。"
                LinkMode.AP -> if (settings.apSsid.isNotBlank()) "没连上相机 Wi-Fi ${settings.apSsid}。确认相机的 Wi-Fi 开着。"
                    else "没连上相机 Wi-Fi。请在手机 Wi-Fi 里连上相机，或在设置里填相机 Wi-Fi 名称。"
                LinkMode.BLE -> "没连上相机 Wi-Fi。确认相机开着、在手机附近。"
            }
        )
        LogBook.i("engine", "相机地址 ${ep.host}（${ep.via}）")
        endpoint = ep
        val lost = CompletableDeferred<Throwable?>()
        sessionLost.set(lost)
        val (guid, name) = idFor(settings.mode)
        val s = try {
            CameraSession.open(
                ep.host, ep.socketFactory, guid, name,
                onEvent = ::onCameraEvent,
                onClosed = { lost.complete(it) },
            )
        } catch (e: Exception) {
            if (e !is CancellationException && settings.mode == LinkMode.BLE && viaBleShortcut) {
                skipBleShortcut = true
                LogBook.i("engine", "相机不接受直连热点，下次先通过蓝牙请求相机开启 Wi-Fi")
            }
            if (e !is CancellationException && settings.mode == LinkMode.BLE) {
                // Don't keep the phone on a hotspot it could not use.
                link.release()
            }
            throw e
        }
        skipBleShortcut = false
        claimingWifi = false
        openedThisAttempt = true
        _state.update { it.copy(problem = null, problemCount = 0, retryAt = 0) }
        s.allowAppMode = settings.mode == LinkMode.STA
        session = s
        cameraSeen = true
        refusedScans = 0; bleYields = 0; bleAwayWait = 60_000L
        infoCache.clear(); sizeCache.clear(); cacheLoadedFor = null; listedOnce = false
        LogBook.i("engine", "已连接 ${s.info.manufacturer} ${s.info.model} 固件 ${s.info.deviceVersion}，支持 ${s.info.operations.size} 个命令")
        LogBook.i("engine", "ops: " + s.info.operations.sorted().joinToString { "%04X".format(it) })
        lssRefused.clear()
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
        eventTap?.invoke(e.code, e.params.firstOrNull())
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
                evs.forEach { logEvent("轮询", it.first, listOf(it.second)); eventTap?.invoke(it.first, it.second) }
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
            status(Phase.WATCHING, doneText("已同步") + "，等待新照片…")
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
        val done = history.doneKeys(cam)
        // A pick switched on later only covers shots taken after that ("new only" mode).
        var pickSince = settings.pickSince
        if (listing.complete && PICK_PENDING in pickSince.values) {
            // A pick switched on while no listing was at hand: its cut-off is the card as it is now.
            val newest = files.maxOfOrNull { norm(it.captureDate) } ?: "00000000T000000"
            fun fill(m: Map<Pick, String>) = m.mapValues { (_, v) -> if (v == PICK_PENDING) newest else v }
            pickSince = fill(pickSince)
            settingsRepo.update { it.copy(pickSince = fill(it.pickSince)) }
            LogBook.i("engine", "新勾选的同步项从 $newest 之后的照片开始")
        }
        // A pending cut-off sorts after every date, so nothing is queued for it until it is set.
        fun isOld(oi: ObjectInfo, pick: Pick) =
            settings.scope == SyncScope.NEW_ONLY && norm(oi.captureDate) <= maxOf(since, pickSince[pick].orEmpty())

        // Resized copies, one per shot (a RAW+JPEG pair gives one).
        val smallOf = HashMap<String, Pair<Pick, FileStatus>>()
        val camResize = Ptp.OC_NIKON_GET_LSS_IMAGE in s.info.operations
        val shots = files.filter { val k = FileKind.of(it.fileName); k != null && k != FileKind.VIDEO }.groupBy(::shotKey)
        for ((sk, shot) in shots) {
            val src = resizeSource(shot) ?: continue
            val photo = shot.firstOrNull { isPhoto(FileKind.of(it.fileName)) }
            for (r in RESIZED) {
                val key = HistoryDb.resizedKey(cam, src.fileName, r, src.captureDate)
                // A RAW-only shot has nothing to shrink unless the camera makes the copy itself.
                if (photo == null && !camResize && key !in done) continue
                var st = when {
                    key in done -> FileStatus.DONE
                    key in manual -> FileStatus.QUEUED
                    r !in settings.picks -> null
                    (failures[key] ?: 0) >= MAX_FAILURES -> FileStatus.FAILED
                    isOld(src, r) -> FileStatus.OLD
                    else -> FileStatus.QUEUED
                } ?: continue
                if (st == FileStatus.QUEUED && !queuedKeys.add(key)) st = FileStatus.DONE
                if (st == FileStatus.QUEUED) {
                    val name = HistoryDb.resizedName(src.fileName, r)
                    val sub = writer.subPath(settings, FileKind.JPEG, src.captureDate)
                    // Also catches copies Bluetooth saved before it kept a record.
                    val existing = runCatching { writer.findExisting(settings.destination, sub, name) }.getOrNull()
                    if (existing != null && existing.size > 0) {
                        history.markDone(key, cam, name, existing.size, src.captureDate, existing.uri.toString())
                        st = FileStatus.DONE
                        skippedNow++
                    } else {
                        toQueue += Job2(src, if (r == Pick.MP2) 1_500_000L else 5_000_000L, key, sub, FileKind.JPEG, name, r, photo)
                    }
                }
                val prev = smallOf[sk]
                if (prev == null || st == FileStatus.QUEUED || (st == FileStatus.DONE && prev.second != FileStatus.QUEUED)) smallOf[sk] = r to st
            }
        }

        for (oi in files) {
            val kind = FileKind.of(oi.fileName)
            val pick = Pick.of(kind)
            val size = sizeCache[oi.handle] ?: s.size64(oi).also { sizeCache[oi.handle] = it }
            val key = HistoryDb.key(cam, oi.fileName, size, oi.captureDate)
            val status = when {
                key in done -> FileStatus.DONE
                key in manual -> FileStatus.QUEUED
                pick == null || pick !in settings.picks -> FileStatus.FILTERED
                (failures[key] ?: 0) >= MAX_FAILURES -> FileStatus.FAILED
                isOld(oi, pick) -> FileStatus.OLD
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
            val small = if (kind == FileKind.VIDEO) null else smallOf[shotKey(oi)]
            list += CamFile(oi, size, kind, st, small?.first, small?.second)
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
        queue.removeFirstOrNull()?.also { inFlight[it.key] = Active(it.name, it.size, 0) }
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
                    while (holdTransfers) delay(300)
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
                        val n = if (err is Unavailable) MAX_FAILURES else (failures[job.key] ?: 0) + 1
                        failures[job.key] = n
                        failReasons[job.key] = job.name to (err.message ?: err.javaClass.simpleName)
                        if (err is Unavailable) LogBook.w("engine", "跳过 ${job.name}：${err.message}")
                        else LogBook.e("engine", "传输失败 ${job.name}（第 $n 次）", err)
                        // A manual pick that keeps failing waits for the user, like any other file.
                        if (n >= MAX_FAILURES) manual.remove(job.key)
                        publishFailed()
                        partials.remove(job.key)?.discardWrite()
                        if (n >= MAX_FAILURES) markFile(job, FileStatus.FAILED)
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

    /** Handles can be reused after a card swap: confirm the object is still the same file. */
    private suspend fun verify(s: CameraSession, info: ObjectInfo) {
        when (val r = s.lookup(info.handle)) {
            is CameraSession.Lookup.Found -> if (r.info.fileName != info.fileName || r.info.captureDate != info.captureDate) {
                LogBook.w("engine", "${info.fileName} 的句柄已指向 ${r.info.fileName}，清除缓存并重新读取列表")
                dropCache()
                throw StaleHandle()
            }
            CameraSession.Lookup.Gone -> {
                LogBook.i("engine", "${info.fileName} 已不在相机上")
                infoCache.remove(info.handle); sizeCache.remove(info.handle)
                history.deleteObjects(s.cameraId, listOf(info.handle))
                throw StaleHandle()
            }
            CameraSession.Lookup.Unknown -> throw CameraBusy()
            is CameraSession.Lookup.Failed -> throw java.io.IOException("相机拒绝读取文件信息（${Ptp.opName(r.code)}）")
        }
    }

    /** Shows a finished or failed job on its tiles: the file itself, or every file of the shot for a resized copy. */
    private fun markFile(job: Job2, st: FileStatus) {
        val pick = job.resize
        if (pick == null) {
            _files.update { l -> l.map { if (it.info.handle == job.info.handle) it.copy(status = st) else it } }
        } else {
            val k = shotKey(job.info)
            _files.update { l -> l.map { if (it.kind != FileKind.VIDEO && shotKey(it.info) == k) it.copy(small = pick, smallStatus = st) else it } }
        }
    }

    private suspend fun transferOne(s: CameraSession, job: Job2, settings: AppSettings) {
        val dest = settings.destination
        verify(s, job.info)
        if (job.resize != null) return transferResized(s, job, settings)
        val free = writer.freeBytes(dest)
        if (free >= 0 && free < job.size - (partials[job.key]?.written ?: 0) + RESERVE_BYTES) throw NoSpace()
        var target = partials[job.key]
        var append = false
        if (target != null) {
            val onDisk = writer.sizeOf(target.uri)
            if (onDisk == target.written && onDisk > 0) append = true else target.written = 0
        } else {
            target = writer.create(dest, job.sub, job.name, captureMillis(job.info.captureDate))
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
        clearFailure(job.key)
        val secs = (System.currentTimeMillis() - t0).coerceAtLeast(1) / 1000.0
        LogBook.i("engine", "完成 ${target.finalName} (${job.size / 1024} KB, %.1f MB/s)".format(job.size / 1048576.0 / secs))
        _state.update {
            it.copy(
                done = it.done + 1,
                recent = (listOf(target.finalName) + it.recent).take(30),
            )
        }
        markFile(job, FileStatus.DONE)
    }

    /** A resized copy: made by the camera when it offers GetLssImage, else shrunk here from the JPEG/HEIF. */
    private suspend fun transferResized(s: CameraSession, job: Job2, settings: AppSettings) {
        val pick = job.resize!!
        val t0 = System.currentTimeMillis()
        val data = cameraResize(s, job.info, pick) ?: run {
            val src = job.source ?: throw Unavailable("只有 RAW，相机不提供 ${pick.label} 缩图")
            if (src.handle != job.info.handle) verify(s, src)
            val size = sizeCache[src.handle] ?: s.size64(src)
            val buf = ByteArrayOutputStream(size.coerceAtMost(1L shl 28).toInt())
            var last = 0L
            Downloader(s.client, useEx = s.useEx).download(src.handle, 0, size, buf) { off ->
                countBytes(off - last); last = off
                inFlight[job.key] = Active(job.name, size, off)
            }
            withContext(Dispatchers.Default) {
                try {
                    Resizer.shrink(buf.toByteArray(), pick.longEdge, ctx.cacheDir)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    throw Unavailable("无法解码 ${src.fileName}（${e.message ?: e.javaClass.simpleName}）")
                }
            }
        }
        val target = writer.create(settings.destination, job.sub, job.name, captureMillis(job.info.captureDate))
        try {
            writer.open(target, false).use { it.write(data) }
            target.finishWrite()
        } catch (t: Throwable) {
            target.discardWrite()
            throw t
        }
        history.markDone(job.key, s.cameraId, job.name, data.size.toLong(), job.info.captureDate, target.uri.toString())
        manual.remove(job.key)
        clearFailure(job.key)
        LogBook.i("engine", "完成 ${target.finalName}（${data.size / 1024} KB，用时 ${System.currentTimeMillis() - t0} ms）")
        _state.update { it.copy(done = it.done + 1, recent = (listOf(target.finalName) + it.recent).take(30)) }
        markFile(job, FileStatus.DONE)
    }

    /** GetLssImage, only when the camera lists it: an unlisted vendor op may never be answered. */
    private fun cameraResize(s: CameraSession, info: ObjectInfo, pick: Pick): ByteArray? {
        if (Ptp.OC_NIKON_GET_LSS_IMAGE !in s.info.operations || pick.lssCode in lssRefused) return null
        val (r, d) = s.client.transact(Ptp.OC_NIKON_GET_LSS_IMAGE, intArrayOf(info.handle, pick.lssCode, 0))
        if (r.code == Ptp.RC_DEVICE_BUSY) throw CameraBusy()
        if (r.ok() && d != null && d.isNotEmpty()) {
            countBytes(d.size.toLong())
            return d
        }
        LogBook.i("engine", "相机不提供 ${pick.label} 缩图（${Ptp.opName(r.code)}），本次连接改由手机缩小原片")
        lssRefused += pick.lssCode
        return null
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

    private fun clearFailure(key: String) {
        if (failures.remove(key) != null) {
            failReasons.remove(key)
            publishFailed()
        }
    }

    private fun publishFailed() {
        val list = failures.entries.map { (k, n) ->
            val (name, why) = failReasons[k] ?: (k to "")
            FailedFile(k, name, why, n >= MAX_FAILURES)
        }.sortedBy { it.name }
        _state.update { it.copy(failedFiles = list, failed = list.size) }
    }

    /** "同步完成" and friends, with what did not make it. */
    private fun doneText(base: String): String {
        val n = failures.size
        return if (n == 0) base else "$base，$n 个文件没保存"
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

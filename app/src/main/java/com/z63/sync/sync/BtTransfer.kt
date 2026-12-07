package com.z63.sync.sync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.z63.sync.ble.LsSec
import com.z63.sync.ble.NikonBle
import com.z63.sync.data.AppSettings
import com.z63.sync.data.BtImageSize
import com.z63.sync.data.DestinationWriter
import com.z63.sync.data.FileKind
import com.z63.sync.data.HistoryDb
import com.z63.sync.data.Pick
import com.z63.sync.data.SettingsRepo
import com.z63.sync.ptp.BtcClient
import com.z63.sync.ptp.DeviceInfo
import com.z63.sync.ptp.ObjectInfo
import com.z63.sync.ptp.Ptp
import com.z63.sync.ptp.PtpException
import com.z63.sync.ptp.PtpReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * "Upload while off" over Bluetooth, as SnapBridge does it: the switched-off camera advertises
 * that it has pictures to send (or raises a connection request over BLE); the phone authenticates
 * over BLE, asks for the Classic link (CONNECTION_ESTABLISHMENT 0x02), and the camera either dials
 * in to our RFCOMM server or accepts our connection, depending on its LSS_FEATURE bit 13. Over the
 * RFCOMM link: LSS challenge again, PTP session, StartAutoTransfer 0x9520, and the camera's own
 * list 0x9521, item by item, each with GetObjectInfo and GetLssImage 0x9522 (2 MP) or the original
 * in GetPartialObject chunks. The camera drops an item from its list once it has been delivered.
 */
@SuppressLint("MissingPermission")
class BtTransfer(
    private val ctx: Context,
    private val settingsRepo: SettingsRepo,
    private val history: HistoryDb,
    private val writer: DestinationWriter,
    private val ble: NikonBle,
    /** True while a Wi-Fi session is open: the camera is on, so Bluetooth stays out of the way. */
    private val wifiBusy: () -> Boolean,
    private val onSaved: (String) -> Unit,
) {
    data class Status(val running: Boolean = false, val message: String = "未开启", val received: Int = 0)

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Cuts a back-off short: the camera was just seen off with pictures. */
    private val kicks = Channel<Unit>(Channel.CONFLATED)

    fun nudge() { kicks.trySend(Unit) }
    private var job: Job? = null
    private val session get() = ble.radioLock
    private val adapter: BluetoothAdapter? get() = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    @Volatile private var server: BluetoothServerSocket? = null

    fun start() {
        if (job?.isActive == true) return
        _status.value = Status(true, "等待相机（关机后由蓝牙传图）")
        LogBook.i("bt", "蓝牙后台接收已开启")
        job = scope.launch {
            launch { serverLoop() }
            advertLoop()
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        runCatching { server?.close() }
        server = null
        _status.value = Status()
    }

    private fun msg(m: String) { _status.value = _status.value.copy(message = m) }

    // ------------------------------------------------------------------ triggers

    /**
     * Watches the camera's adverts from one long low-power scan (restarted every 15 minutes, as
     * SnapBridge does) until the auto-transfer flag says it has pictures for us. The transfer runs
     * after the scan has ended, so the scan window never cuts it short. A failed session, or one
     * that got nothing (for example only videos left on the camera's list), backs off up to
     * 15 minutes instead of waking the camera again every few seconds.
     */
    private suspend fun advertLoop() {
        var lastFlags = -1
        var idleRuns = 0
        while (scope.isActive) {
            if (ble.saved() == null || adapter?.isEnabled != true) { delay(30_000); continue }
            val scan = runCatching {
                withTimeoutOrNull(15 * 60_000L) {
                    ble.savedAdverts().first { ad ->
                        if (ad.flags != lastFlags) {
                            lastFlags = ad.flags
                            LogBook.i("bt", "相机广播标志 0x%02X（深睡 ${ad.deepSleep}，待传 ${ad.autoTransfer}，协同等待 ${ad.btcCoopWait}）".format(ad.flags))
                        }
                        ad.autoTransfer && !wifiBusy()
                    }
                }
            }
            val scanError = scan.exceptionOrNull()
            if (scanError != null) {
                if (scanError is CancellationException) throw scanError
                LogBook.w("bt", "蓝牙扫描中断", scanError)
                delay(30_000) // never spin: scan starts are rate-limited
                continue
            }
            val ad = scan.getOrNull() ?: continue
            LogBook.i("bt", "相机有待传照片，开始蓝牙接收")
            val run = runCatching { viaBle(ad) }
            run.exceptionOrNull()?.let {
                if (it is CancellationException) throw it
                LogBook.w("bt", "蓝牙传图失败", it)
                LogUploader.auto("bt")
                msg("蓝牙传图失败：${it.message}")
            }
            idleRuns = if ((run.getOrNull() ?: 0) > 0) 0 else idleRuns + 1
            val wait = if (idleRuns == 0) 20_000L else minOf(20_000L shl minOf(idleRuns, 6), 15 * 60_000L)
            if (idleRuns > 0) LogBook.i("bt", "${wait / 1000} 秒后再看相机广播")
            withTimeoutOrNull(wait) { kicks.receive() }
        }
    }

    /**
     * BLE step, then the RFCOMM link in the role the camera expects. The BLE link stays up until
     * the Classic session ends, as SnapBridge's does. Returns the number of pictures written.
     */
    private suspend fun viaBle(adv: NikonBle.Advert): Int = session.withLock {
        val saved = ble.saved() ?: return@withLock 0
        // The engine may have taken the same advert and asked for Wi-Fi meanwhile.
        if (wifiBusy()) {
            LogBook.i("bt", "Wi-Fi 正在连接相机，这次不用蓝牙接收")
            return@withLock 0
        }
        msg("正在通过蓝牙连接相机…")
        val ad = ble.wakeIfNeeded(adv)
        val dev = ble.classicDevice() ?: throw IOException("相机未与手机经典蓝牙绑定，请重新蓝牙配对")
        var listener: BluetoothServerSocket? = null
        try {
            // BLE part. SnapBridge disconnects BLE after the establishment write for bodies outside
            // its built-in model list (the Z6III appears to be one), then opens RFCOMM.
            val (sec, coop) = ble.open(ad.device).use { link ->
                runCatching { link.write(NikonBle.CLIENT_DEVICE_NAME, NikonBle.padded("Android_${ble.clientName}", 32)) }
                link.serviceRequests()
                link.clearRequest(8)
                val power = runCatching { link.read(NikonBle.POWER_CONTROL).firstOrNull()?.toInt() }.getOrNull()
                LogBook.i("bt", "相机电源状态 $power")
                val cfg = link.connectionConfig()
                // Read the feature bits live: a failed read at pairing would fix the wrong RFCOMM role.
                val features = runCatching { NikonBle.le32(link.read(NikonBle.FEATURE)) }.getOrDefault(saved.features)
                val coop = features and (1 shl 13) != 0
                LogBook.i("bt", "SPP 最大包 ${cfg.sppMax}，功能 0x%08X，相机连入模式 $coop".format(features))
                if (coop) {
                    // The camera dials in after the establishment write: listen before writing.
                    stopServer()
                    listener = withContext(Dispatchers.IO) { adapter!!.listenUsingRfcommWithServiceRecord("SnapBridge", NikonBle.SPP) }
                }
                link.establish(0x02)
                link.sec to coop
            }
            val socket = withContext(Dispatchers.IO) {
                listener?.let { acceptFrom(it, dev, saved.name, 30_000) } ?: connectTo(dev)
            }
            if (coop) LogBook.i("bt", "相机已通过经典蓝牙连入")
            return@withLock runSession(socket, sec)
        } finally {
            runCatching { listener?.close() }
        }
    }

    /** The camera may also dial in on its own; keep our SPP record listening when idle. */
    private suspend fun serverLoop() {
        while (scope.isActive) {
            if (ble.saved() == null || adapter?.isEnabled != true || session.isLocked) { delay(10_000); continue }
            val s = runCatching { adapter!!.listenUsingRfcommWithServiceRecord("SnapBridge", NikonBle.SPP) }.getOrNull()
            if (s == null) { delay(10_000); continue }
            server = s
            val sock = runCatching { withContext(Dispatchers.IO) { s.accept() } }.getOrNull()
            runCatching { s.close() }
            server = null
            if (sock == null) { delay(2_000); continue }
            val name = runCatching { sock.remoteDevice.name }.getOrNull()
            if (name != ble.saved()?.name || wifiBusy()) {
                LogBook.i("bt", "忽略蓝牙连入：$name")
                runCatching { sock.close() }
                continue
            }
            LogBook.i("bt", "相机通过经典蓝牙连入")
            runCatching {
                session.withLock {
                    runSession(sock, LsSec())
                }
            }.onFailure { LogBook.w("bt", "蓝牙传图失败", it); LogUploader.auto("bt") }
        }
    }

    private fun stopServer() {
        runCatching { server?.close() }
        server = null
    }

    private fun acceptFrom(ss: BluetoothServerSocket, dev: BluetoothDevice, name: String, timeoutMs: Long): BluetoothSocket {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = (until - System.currentTimeMillis()).toInt()
            if (left <= 0) throw IOException("相机没有通过经典蓝牙连入（30 秒）")
            val s = ss.accept(left)
            val rd = s.remoteDevice
            if (rd.address == dev.address || runCatching { rd.name }.getOrNull() == name) return s
            runCatching { s.close() }
        }
    }

    /** Phone-initiated RFCOMM: hidden channel-1 insecure socket first, then the SPP record. */
    private fun connectTo(dev: BluetoothDevice): BluetoothSocket {
        adapter?.cancelDiscovery()
        val s = runCatching {
            dev.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType).invoke(dev, 1) as BluetoothSocket
        }.getOrElse { dev.createInsecureRfcommSocketToServiceRecord(NikonBle.SPP) }
        s.connect()
        return s
    }

    // ------------------------------------------------------------------ PTP session

    private data class Entry(val handle: Int, val size: Long, val fileType: Int)

    /** The PTP session over the RFCOMM socket; returns the number of pictures written. */
    private suspend fun runSession(socket: BluetoothSocket, sec: LsSec): Int = withContext(Dispatchers.IO) {
        val c = BtcClient(socket.inputStream, socket.outputStream) { socket.close() }
        var started = false
        var got = 0
        try {
            msg("正在认证经典蓝牙连接…")
            c.authenticate(sec, ble.deviceId)
            c.onEvent = { e -> LogBook.i("event", "蓝牙 事件 ${Ptp.opName(e.code)} ${e.params.joinToString(" ") { "%08X".format(it) }}") }
            val info = DeviceInfo.parse(c.checked(Ptp.OC_GET_DEVICE_INFO) ?: ByteArray(0))
            val open = c.transact(Ptp.OC_OPEN_SESSION, intArrayOf(1))
            if (!open.ok() && open.code != Ptp.RC_SESSION_ALREADY_OPEN) throw IOException("OpenSession 失败 ${Ptp.opName(open.code)}")
            if (Ptp.OC_NIKON_GET_VENDOR_CODES in info.operations) runCatching { c.transact(Ptp.OC_NIKON_GET_VENDOR_CODES, intArrayOf(0)) }
            val cam = info.serial.ifBlank { info.model }
            LogBook.i("bt", "经典蓝牙会话：${info.model} 固件 ${info.deviceVersion}，支持 0x9521=${OC_GET_AUTO_LIST in info.operations}")
            val st = c.transact(OC_AUTO_TRANSFER, intArrayOf(0x11))
            started = st.ok()
            LogBook.i("bt", "StartAutoTransfer：${Ptp.opName(st.code)}")
            val settings = settingsRepo.current()
            val tried = HashSet<Int>()
            while (true) {
                val list = autoList(c)
                val next = list.firstOrNull { it.handle !in tried } ?: break
                tried += next.handle
                msg("正在经蓝牙接收（剩余 ${list.size}）…")
                // One picture the camera refuses must not block the rest of the list.
                val ok = try {
                    receive(c, cam, next, settings)
                } catch (e: PtpException) {
                    LogBook.w("bt", "跳过 %08X：${e.message}".format(next.handle))
                    false
                }
                if (ok) {
                    got++
                    _status.value = _status.value.copy(received = _status.value.received + 1)
                }
            }
            LogBook.i("bt", "蓝牙自动传输结束，本次收到 $got 张")
            msg("等待相机（关机后由蓝牙传图）")
            got
        } finally {
            if (started && !c.isClosed) runCatching { c.transact(OC_AUTO_TRANSFER, intArrayOf(0x22), timeoutMs = 5000) }
            c.closeGracefully()
        }
    }

    /** [BtcClient.transact] that waits out Device Busy, as the camera answers while writing a file. */
    private fun transactBusy(c: BtcClient, op: Int, params: IntArray, timeoutMs: Long): BtcClient.Response {
        repeat(20) {
            val r = c.transact(op, params, timeoutMs)
            if (r.code != Ptp.RC_DEVICE_BUSY) return r
            Thread.sleep(300)
        }
        return c.transact(op, params, timeoutMs)
    }

    /** GetAutoTransferList 0x9521 [0]; entries are (handle u32, size u16 × 64000, skip u8, type u8). */
    private fun autoList(c: BtcClient): List<Entry> {
        val d = c.checked(OC_GET_AUTO_LIST, 0) ?: return emptyList()
        if (d.size < 48) {
            LogBook.w("bt", "待传列表过短 ${d.size} B：${d.joinToString("") { "%02x".format(it) }}")
            return emptyList()
        }
        val r = PtpReader(d)
        r.skip(8); r.u32(); r.skip(4); r.u32(); r.u32(); r.skip(16)
        val n = r.u32()
        r.u32()
        if (n < 0 || n > (r.remaining / 8)) {
            LogBook.w("bt", "待传列表格式不符（条目 $n，${d.size} B）：${d.copyOf(64).joinToString("") { "%02x".format(it) }}")
            return emptyList()
        }
        if (n == 0) LogBook.i("bt", "待传列表为空（${d.size} B）")
        return List(n) {
            val h = r.u32()
            val sz = r.u16() * 64000L
            r.u8()
            Entry(h, sz, r.u8())
        }
    }

    /** One list item; true when a file was written. Already-synced originals are only acknowledged. */
    private suspend fun receive(c: BtcClient, cam: String, e: Entry, settings: AppSettings): Boolean {
        val oi = runCatching { ObjectInfo.parse(e.handle, c.checked(Ptp.OC_GET_OBJECT_INFO, e.handle) ?: ByteArray(0)) }
            .getOrElse { LogBook.w("bt", "读取文件信息失败 %08X".format(e.handle), it); return false }
        val kind = FileKind.of(oi.fileName)
        if (e.fileType == 8 || kind == FileKind.VIDEO) {
            LogBook.i("bt", "跳过视频 ${oi.fileName}（蓝牙不传视频）")
            return false
        }
        val key = HistoryDb.key(cam, oi.fileName, oi.compressedSize, oi.captureDate)
        val original = settings.btSize == BtImageSize.ORIGINAL
        // Same record as a Wi-Fi resized copy, so neither path saves the picture twice.
        val smallKey = HistoryDb.resizedKey(cam, oi.fileName, Pick.MP2, oi.captureDate)
        val smallDone = !original && (history.isDone(smallKey) || history.isDone(HistoryDb.resizedKey(cam, oi.fileName, Pick.MP8, oi.captureDate)))
        if (history.isDone(key) || smallDone) {
            // Already here from Wi-Fi: let the camera clear it with the smallest image it has.
            // A timeout here closes the link (BtcClient), so nothing runs on a desynced stream.
            LogBook.i("bt", "${oi.fileName} 已同步过，只让相机清除待传标记")
            val small = transactBusy(c, OC_GET_LSS_IMAGE, intArrayOf(e.handle, 1, 0), 60_000)
            if (!small.ok()) {
                LogBook.i("bt", "VGA 小图不可用（${Ptp.opName(small.code)}），改取 2MP 后丢弃")
                transactBusy(c, OC_GET_LSS_IMAGE, intArrayOf(e.handle, 3, 0), 60_000)
            }
            return false
        }
        val t0 = System.currentTimeMillis()
        val data: ByteArray? = if (original) null else {
            val r = transactBusy(c, OC_GET_LSS_IMAGE, intArrayOf(e.handle, 3, 0), 60_000)
            when {
                r.ok() && r.complete && r.data != null -> r.data
                r.ok() -> throw IOException("${oi.fileName} 小图数据不完整")
                // The user chose 2 MP: never fall back to a slow original over Bluetooth.
                else -> throw PtpException(r.code, "${oi.fileName} 无 2MP 图（${Ptp.opName(r.code)}）")
            }
        }
        val name = if (data != null) HistoryDb.resizedName(oi.fileName, Pick.MP2) else oi.fileName
        val sub = writer.subPath(settings, kind ?: FileKind.JPEG, oi.captureDate)
        // A re-listed picture (or the JPEG of a RAW+JPEG pair) would otherwise land twice.
        val existing = runCatching { writer.findExisting(settings.destination, sub, name) }.getOrNull()
        if (existing != null && existing.size == (data?.size?.toLong() ?: oi.compressedSize)) {
            LogBook.i("bt", "目标位置已有 $name，不重复保存")
            if (data == null) history.markDone(key, cam, oi.fileName, oi.compressedSize, oi.captureDate, existing.uri.toString())
            else history.markDone(smallKey, cam, name, existing.size, oi.captureDate, existing.uri.toString())
            return false
        }
        val target = writer.create(settings.destination, sub, name, captureMillis(oi.captureDate))
        try {
            writer.open(target, false).use { out ->
                if (data != null) {
                    out.write(data)
                } else {
                    var off = 0L
                    var busy = 0
                    val size = oi.compressedSize
                    while (off < size) {
                        val n = minOf(1L shl 20, size - off).toInt()
                        var wrote = 0
                        val r = c.transact(Ptp.OC_GET_PARTIAL_OBJECT, intArrayOf(e.handle, off.toInt(), n), timeoutMs = 60_000) { b, o, len ->
                            out.write(b, o, len); wrote += len
                        }
                        if (r.code == Ptp.RC_DEVICE_BUSY && wrote == 0 && busy++ < 20) { Thread.sleep(300); continue }
                        if (!r.ok()) throw PtpException(r.code, "读取原图失败 ${Ptp.opName(r.code)}")
                        if (wrote == 0) throw IOException("原图读取无数据")
                        off += wrote
                        msg("正在经蓝牙接收原图 ${oi.fileName} ${off * 100 / size}%")
                    }
                }
            }
            target.finishWrite()
        } catch (t: Throwable) {
            target.discardWrite()
            throw t
        }
        if (data == null) history.markDone(key, cam, oi.fileName, oi.compressedSize, oi.captureDate, target.uri.toString())
        else history.markDone(smallKey, cam, name, data.size.toLong(), oi.captureDate, target.uri.toString())
        val bytes = data?.size?.toLong() ?: oi.compressedSize
        val secs = (System.currentTimeMillis() - t0).coerceAtLeast(1) / 1000.0
        LogBook.i("bt", "经蓝牙收到 ${target.finalName}（${bytes / 1024} KB，%.0f KB/s）".format(bytes / 1024.0 / secs))
        onSaved(target.finalName)
        return true
    }

    private fun captureMillis(d: String): Long? = runCatching {
        SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).apply { timeZone = TimeZone.getDefault() }.parse(d.take(15))?.time
    }.getOrNull()

    companion object {
        const val OC_AUTO_TRANSFER = 0x9520
        const val OC_GET_AUTO_LIST = 0x9521
        const val OC_GET_LSS_IMAGE = 0x9522
    }
}

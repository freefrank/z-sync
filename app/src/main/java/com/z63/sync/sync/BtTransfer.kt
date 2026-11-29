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
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.channels.BufferOverflow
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
    private var job: Job? = null
    private val session get() = ble.radioLock
    private val adapter: BluetoothAdapter? get() = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    @Volatile private var server: BluetoothServerSocket? = null
    @Volatile private var lastAttempt = 0L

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
     * SnapBridge does); the auto-transfer flag means it has pictures for us.
     */
    private suspend fun advertLoop() {
        var lastFlags = -1
        while (scope.isActive) {
            if (ble.saved() == null || adapter?.isEnabled != true) { delay(30_000); continue }
            val r = runCatching {
                withTimeoutOrNull(15 * 60_000L) {
                    ble.savedAdverts().buffer(1, BufferOverflow.DROP_OLDEST).collect { ad ->
                        if (ad.flags != lastFlags) {
                            lastFlags = ad.flags
                            LogBook.i("bt", "相机广播标志 0x%02X（深睡 ${ad.deepSleep}，待传 ${ad.autoTransfer}，协同等待 ${ad.btcCoopWait}）".format(ad.flags))
                        }
                        if (!(ad.autoTransfer || ad.btcCoopWait) || wifiBusy()) return@collect
                        if (System.currentTimeMillis() - lastAttempt < 20_000) return@collect
                        lastAttempt = System.currentTimeMillis()
                        LogBook.i("bt", "相机有待传照片，开始蓝牙接收")
                        runCatching { viaBle(ad) }.onFailure {
                            LogBook.w("bt", "蓝牙传图失败", it)
                            LogUploader.auto("bt")
                            msg("蓝牙传图失败：${it.message}")
                        }
                    }
                }
            }
            if (r.isFailure) {
                LogBook.w("bt", "蓝牙扫描中断", r.exceptionOrNull())
                delay(30_000) // never spin: scan starts are rate-limited
            }
        }
    }

    /**
     * BLE step, then the RFCOMM link in the role the camera expects. The BLE link stays up until
     * the Classic session ends, as SnapBridge's does.
     */
    private suspend fun viaBle(adv: NikonBle.Advert) = session.withLock {
        val saved = ble.saved() ?: return@withLock
        msg("正在通过蓝牙连接相机…")
        val ad = ble.wakeIfNeeded(adv)
        ble.open(ad.device).use { link ->
            link.serviceRequests()
            link.clearRequest(8)
            runCatching { link.read(NikonBle.POWER_CONTROL) }
            val cfg = link.connectionConfig()
            // Read the feature bits live: a failed read at pairing would fix the wrong RFCOMM role.
            val features = runCatching { NikonBle.le32(link.read(NikonBle.FEATURE)) }.getOrDefault(saved.features)
            val coop = features and (1 shl 13) != 0
            LogBook.i("bt", "SPP 最大包 ${cfg.sppMax}，功能 0x%08X，相机连入模式 $coop".format(features))
            val dev = ble.classicDevice() ?: throw IOException("相机未与手机经典蓝牙绑定，请重新蓝牙配对")
            val socket = if (coop) {
                // The camera dials in after the establishment write; listen before writing.
                withContext(Dispatchers.IO) {
                    stopServer()
                    val ss = adapter!!.listenUsingRfcommWithServiceRecord("SnapBridge", NikonBle.SPP)
                    try {
                        link.establish(0x02)
                        acceptFrom(ss, dev, saved.name, 30_000)
                    } finally {
                        runCatching { ss.close() }
                    }
                }
            } else {
                link.establish(0x02)
                withContext(Dispatchers.IO) { connectTo(dev) }
            }
            runSession(socket, link.sec)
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
                    val sec = LsSec.load() ?: throw IOException("缺少 libLsSec")
                    runSession(sock, sec)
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

    private suspend fun runSession(socket: BluetoothSocket, sec: LsSec) =
        runSession(socket.inputStream, socket.outputStream, { socket.close() }, sec)

    /** The PTP part over any byte stream; the debug build drives it against a simulated camera. */
    suspend fun runSession(input: java.io.InputStream, output: java.io.OutputStream, closer: () -> Unit, sec: LsSec) = withContext(Dispatchers.IO) {
        val c = BtcClient(input, output, closer)
        var started = false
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
            var got = 0
            while (true) {
                val list = autoList(c)
                val next = list.firstOrNull { it.handle !in tried } ?: break
                tried += next.handle
                msg("正在经蓝牙接收（剩余 ${list.size}）…")
                if (receive(c, cam, next, settings)) {
                    got++
                    _status.value = _status.value.copy(received = _status.value.received + 1)
                }
            }
            LogBook.i("bt", "蓝牙自动传输结束，本次收到 $got 张")
            msg("等待相机（关机后由蓝牙传图）")
        } finally {
            if (started && !c.isClosed) runCatching { c.transact(OC_AUTO_TRANSFER, intArrayOf(0x22), timeoutMs = 5000) }
            c.closeGracefully()
        }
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
        if (history.isDone(key)) {
            // Already here from Wi-Fi: let the camera clear it with the smallest image it has.
            LogBook.i("bt", "${oi.fileName} 已同步过，只让相机清除待传标记")
            val small = runCatching { c.transact(OC_GET_LSS_IMAGE, intArrayOf(e.handle, 1, 0), timeoutMs = 60_000) }.getOrNull()
            if (small?.ok() != true) {
                LogBook.i("bt", "VGA 小图不可用（${small?.code?.let { Ptp.opName(it) }}），改取 2MP 后丢弃")
                runCatching { c.transact(OC_GET_LSS_IMAGE, intArrayOf(e.handle, 3, 0), timeoutMs = 60_000) }
            }
            return false
        }
        val t0 = System.currentTimeMillis()
        val data: ByteArray? = if (original) null else {
            val r = c.transact(OC_GET_LSS_IMAGE, intArrayOf(e.handle, 3, 0), timeoutMs = 60_000)
            when {
                r.ok() && r.complete && r.data != null -> r.data
                r.ok() -> throw IOException("${oi.fileName} 小图数据不完整")
                else -> { LogBook.i("bt", "${oi.fileName} 无 2MP 图（${Ptp.opName(r.code)}），改传原图"); null }
            }
        }
        val name = if (data != null) previewName(oi.fileName) else oi.fileName
        val sub = writer.subPath(settings, kind ?: FileKind.JPEG, oi.captureDate)
        val target = writer.create(settings.destination, sub, name, captureMillis(oi.captureDate))
        try {
            writer.open(target, false).use { out ->
                if (data != null) {
                    out.write(data)
                } else {
                    var off = 0L
                    val size = oi.compressedSize
                    while (off < size) {
                        val n = minOf(1L shl 20, size - off).toInt()
                        var wrote = 0
                        val r = c.transact(Ptp.OC_GET_PARTIAL_OBJECT, intArrayOf(e.handle, off.toInt(), n), timeoutMs = 60_000) { b, o, len ->
                            out.write(b, o, len); wrote += len
                        }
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
        val bytes = data?.size?.toLong() ?: oi.compressedSize
        val secs = (System.currentTimeMillis() - t0).coerceAtLeast(1) / 1000.0
        LogBook.i("bt", "经蓝牙收到 ${target.finalName}（${bytes / 1024} KB，%.0f KB/s）".format(bytes / 1024.0 / secs))
        onSaved(target.finalName)
        return true
    }

    private fun previewName(n: String): String {
        val base = n.substringBeforeLast('.')
        return "${base}_2MP.JPG"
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

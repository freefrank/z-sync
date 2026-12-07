package com.z63.sync.sync

import com.z63.sync.ptp.DeviceInfo
import com.z63.sync.ptp.InitFailException
import com.z63.sync.ptp.ObjectInfo
import com.z63.sync.ptp.Ptp
import com.z63.sync.ptp.PtpException
import com.z63.sync.ptp.PtpIpClient
import com.z63.sync.ptp.PtpReader
import kotlinx.coroutines.delay
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/**
 * An open PTP session with a camera, plus the Nikon-specific tolerances found in the field:
 * restricted "connect to computer" profile (pairing), application mode, listing fallbacks,
 * busy retries and the 64-bit partial read.
 */
class CameraSession private constructor(
    val client: PtpIpClient,
    val info: DeviceInfo,
    val host: String,
) {
    /** Nikon profile that only exposes pairing ops until the user confirms a code. */
    val restricted: Boolean
        get() = Ptp.OC_NIKON_PAIRING_START in info.operations &&
            Ptp.OC_NIKON_PAIRING_SUBMIT in info.operations &&
            Ptp.OC_NIKON_LIVE_VIEW_START !in info.operations &&
            Ptp.OC_NIKON_GET_LIVE_VIEW_IMAGE !in info.operations

    val cameraId: String get() = info.serial.ifBlank { info.model }

    val useEx = AtomicBoolean(false)
    var pollEvents = Ptp.OC_NIKON_CHECK_EVENT in info.operations
    private var appModeTried = false
    private var appModeOn = false
    /** 0x9435 application mode is only tried for STA "connect to computer" sessions. */
    var allowAppMode = false

    val supportsSize64 get() = Ptp.OC_NIKON_GET_OBJECT_SIZE in info.operations

    // ------------------------------------------------------------------ pairing

    /** Starts pairing; returns the 4-digit code the camera also shows. */
    fun startPairing(): String {
        val data = client.checked(Ptp.OC_NIKON_PAIRING_START) ?: throw IOException("配对回复为空")
        if (data.size < 4) throw IOException("配对回复缺少验证码")
        val digits = data.takeLast(4).map { it.toInt() and 0xFF }
        if (digits.any { it !in 0..9 }) throw IOException("配对验证码格式不符")
        return digits.joinToString("")
    }

    fun confirmPairing() {
        client.checked(Ptp.OC_NIKON_PAIRING_SUBMIT, Ptp.RC_OK)
    }

    // ------------------------------------------------------------------ listing

    /**
     * All object handles on all cards, with the fallbacks different firmware needs. Empty only when
     * the camera answered that it has nothing; a refusal throws [PtpException], so callers never
     * mistake a busy camera for an empty card.
     */
    suspend fun listHandles(): IntArray {
        var refused: PtpException? = null
        suspend fun attempt(block: () -> IntArray): IntArray? =
            try { retryBusy { block() } } catch (e: PtpException) { refused = e; null }

        attempt { client.objectHandles(Ptp.ALL_STORAGE, 0, Ptp.ROOT_ALL) }?.let { if (it.isNotEmpty()) return it }
        // Some firmware only answers per storage, or with parent 0.
        val out = LinkedHashSet<Int>()
        // Low 16 bits 0 = slot without a card.
        for (sid in (attempt { client.storageIds() } ?: IntArray(0)).filter { it and 0xFFFF != 0 }) {
            val root = attempt { client.objectHandles(sid, 0, Ptp.ROOT_ALL) }
            if (root != null && root.isNotEmpty()) { out += root.asList(); continue }
            val all = attempt { client.objectHandles(sid, 0, 0) }
            if (all != null) { out += all.asList(); continue }
            // One card refused both forms: a list of the other card alone would look complete.
            if (root == null) throw refused!!
        }
        if (out.isEmpty() && !appModeTried && allowAppMode) {
            appModeTried = true
            if (enterApplicationMode()) return listHandles()
        }
        if (out.isEmpty()) refused?.let { throw it }
        return out.toIntArray()
    }

    /**
     * Files found by [expandFolders], plus every handle that was listed (files and folders).
     * [complete] is false when a folder could not be listed or an object did not answer: then
     * [seen] is not the whole card and must not be used to prune anything.
     */
    class Listing(val files: List<ObjectInfo>, val seen: Set<Int>, val folders: Int, val walked: Boolean, val complete: Boolean)

    /**
     * Walks folders when the top-level listing only returned folders (Nikon lists the card root:
     * DCIM, then 100NIKON...). [infoOf] lets the caller serve ObjectInfo from its cache; folder
     * contents are always listed again, which is one cheap call per folder.
     */
    suspend fun expandFolders(handles: IntArray, infoOf: suspend (Int) -> Lookup): Listing {
        val files = ArrayList<ObjectInfo>()
        val folders = ArrayDeque<ObjectInfo>()
        val seen = LinkedHashSet<Int>()
        var folderCount = 0
        var complete = true
        suspend fun add(h: Int) {
            when (val r = infoOf(h)) {
                is Lookup.Found -> if (r.info.isFolder) { folders += r.info; folderCount++ } else files += r.info
                Lookup.Gone -> seen -= h // deleted between listing and reading
                Lookup.Unknown -> complete = false // busy: ask again later
                is Lookup.Failed -> LogBook.w("session", "相机拒绝读取 %08X 的信息（%s），跳过".format(h, Ptp.opName(r.code)))
            }
        }
        for (h in handles) {
            seen += h
            add(h)
        }
        // Only walk if the top-level listing gave us nothing but folders.
        val walk = files.isEmpty() && folders.isNotEmpty()
        if (walk) {
            while (folders.isNotEmpty()) {
                val f = folders.removeFirst()
                val kids = try {
                    retryBusy { client.objectHandles(f.storageId, 0, f.handle) }
                } catch (e: PtpException) {
                    LogBook.w("session", "无法列出文件夹 ${f.fileName}：${e.message}")
                    complete = false
                    continue
                }
                for (k in kids) if (seen.add(k)) add(k)
            }
        }
        return Listing(files, seen, folderCount, walk, complete)
    }

    /**
     * Result of reading one ObjectInfo: the object, a handle the camera no longer knows, a camera
     * still busy after several tries (worth asking again), or any other refusal (not worth it).
     */
    sealed interface Lookup {
        class Found(val info: ObjectInfo) : Lookup
        data object Gone : Lookup
        data object Unknown : Lookup
        class Failed(val code: Int) : Lookup
    }

    suspend fun lookup(handle: Int): Lookup {
        repeat(6) {
            try {
                return Lookup.Found(client.objectInfo(handle))
            } catch (e: PtpException) {
                when (e.code) {
                    Ptp.RC_DEVICE_BUSY -> delay(350)
                    Ptp.RC_INVALID_OBJECT_HANDLE -> return Lookup.Gone
                    else -> return Lookup.Failed(e.code)
                }
            }
        }
        LogBook.w("session", "相机持续忙碌，暂时跳过句柄 ${"%08X".format(handle)}")
        return Lookup.Unknown
    }

    suspend fun objectInfo(handle: Int): ObjectInfo? = (lookup(handle) as? Lookup.Found)?.info

    suspend fun size64(oi: ObjectInfo): Long {
        if (!oi.sizeUnknown) return oi.compressedSize
        return retryBusy { client.objectSize64(oi.handle) } ?: oi.compressedSize
    }

    /** Nikon events since the last call via the vendor GetEvent op (fallback for event channel). */
    fun pollNikonEvents(): List<Pair<Int, Int>> {
        if (!pollEvents) return emptyList()
        val (resp, data) = client.transact(Ptp.OC_NIKON_CHECK_EVENT)
        if (!resp.ok()) {
            if (resp.code != Ptp.RC_DEVICE_BUSY) {
                pollEvents = false
                LogBook.i("session", "相机不支持事件轮询 (${Ptp.opName(resp.code)})，改用事件通道和定时比对")
            }
            return emptyList()
        }
        if (data == null || data.size < 2) return emptyList()
        val r = PtpReader(data)
        val n = r.u16()
        if (n > (data.size - 2) / 6) return emptyList()
        return List(n) { r.u16() to r.u32() }
    }

    /** Cheap transaction that keeps the session alive (a bare probe is not enough for Nikon). */
    fun keepAlive() {
        client.transact(Ptp.OC_GET_STORAGE_IDS)
    }

    private fun enterApplicationMode(): Boolean {
        if (Ptp.OC_NIKON_CHANGE_APPLICATION_MODE in info.operations) {
            val (r, _) = client.transact(Ptp.OC_NIKON_CHANGE_APPLICATION_MODE, intArrayOf(1))
            LogBook.i("session", "卡上无对象，尝试 0x9435(1)：${Ptp.opName(r.code)}")
            if (r.ok()) { appModeOn = true; Thread.sleep(600); return true }
        }
        val data = byteArrayOf(1)
        val (r2, _) = client.transact(Ptp.OC_SET_DEVICE_PROP_VALUE, intArrayOf(Ptp.DPC_NIKON_APPLICATION_MODE), dataOut = data)
        LogBook.i("session", "尝试设置 0xD1F0=1：${Ptp.opName(r2.code)}")
        if (r2.ok()) { Thread.sleep(600); return true }
        return false
    }

    fun close() {
        if (appModeOn && !client.isClosed) runCatching { client.transact(Ptp.OC_NIKON_CHANGE_APPLICATION_MODE, intArrayOf(0)) }
        // SnapBridge ends with 0x9407(0) before CloseSession; harmless if unsupported.
        if (!client.isClosed && Ptp.OC_NIKON_END_TRANSFER in info.operations) {
            runCatching { client.transact(Ptp.OC_NIKON_END_TRANSFER, intArrayOf(0)) }
        }
        client.closeGracefully()
    }

    companion object {
        suspend fun <T> retryBusy(block: suspend () -> T): T {
            var n = 0
            while (true) {
                try {
                    return block()
                } catch (e: PtpException) {
                    if (e.code != Ptp.RC_DEVICE_BUSY || n++ >= 20) throw e
                    delay(300)
                }
            }
        }

        /**
         * Full handshake: command + event channel, OpenSession, GetDeviceInfo. Retries a few times
         * because cameras often refuse the first attempt right after Wi-Fi comes up.
         */
        suspend fun open(
            host: String,
            factory: SocketFactory,
            guid: ByteArray,
            name: String,
            onEvent: (PtpIpClient.Event) -> Unit,
            onClosed: (Throwable?) -> Unit,
            withEvents: Boolean = true,
            attempts: Int = 3,
            port: Int = Ptp.PTPIP_PORT,
        ): CameraSession {
            var last: Throwable? = null
            for (i in 0 until attempts) {
                if (i > 0) delay(600L * i)
                val c = PtpIpClient(host, port, guid = guid, friendlyName = name, socketFactory = factory)
                c.onEvent = onEvent
                val t0 = System.currentTimeMillis()
                try {
                    c.connect(withEvents)
                    if (withEvents) runCatching { c.probe() }
                    delay(300)
                    // SnapBridge order: GetDeviceInfo (allowed before a session), then OpenSession.
                    val pre = runCatching { c.checked(Ptp.OC_GET_DEVICE_INFO) }.getOrNull()
                    c.openSession(1)
                    val raw = pre ?: c.checked(Ptp.OC_GET_DEVICE_INFO) ?: ByteArray(0)
                    val info = DeviceInfo.parse(raw)
                    if (Ptp.OC_NIKON_GET_VENDOR_CODES in info.operations) {
                        runCatching { c.transact(Ptp.OC_NIKON_GET_VENDOR_CODES) }
                    }
                    c.onClosed = onClosed
                    return CameraSession(c, info, host)
                } catch (e: InitFailException) {
                    c.close()
                    LogBook.w("engine", "握手第 ${i + 1} 次：相机拒绝（${c.stage}，${System.currentTimeMillis() - t0} ms）")
                    throw e // identity not trusted; retrying does not help
                } catch (e: Throwable) {
                    c.close()
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    LogBook.w(
                        "engine",
                        "握手第 ${i + 1} 次失败：${c.stage}，${System.currentTimeMillis() - t0} ms，" +
                            "${e.javaClass.simpleName} ${e.message.orEmpty()}",
                    )
                    last = e
                    // The phone refused the socket; trying again changes nothing.
                    if (isRefusedByPhone(e)) break
                }
            }
            throw last ?: IOException("连接失败")
        }
    }
}

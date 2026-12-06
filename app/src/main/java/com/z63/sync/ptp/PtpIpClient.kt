package com.z63.sync.ptp

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * One PTP/IP connection: a command TCP channel and an event TCP channel (CIPA DC-005).
 *
 * Transactions are serialized on the command channel. The event channel is read on its own
 * thread; ObjectAdded and friends are delivered to [onEvent], and Probe Requests are answered so
 * the camera does not drop an idle link.
 */
class PtpIpClient(
    private val host: String,
    private val port: Int = Ptp.PTPIP_PORT,
    private val guid: ByteArray,
    private val friendlyName: String,
    private val socketFactory: SocketFactory = SocketFactory.getDefault(),
    private val connectTimeoutMs: Int = 8000,
    private val readTimeoutMs: Int = 30000,
) : Closeable {

    data class Event(val code: Int, val params: IntArray)

    var onEvent: ((Event) -> Unit)? = null
    var onClosed: ((Throwable?) -> Unit)? = null

    private lateinit var cmd: Socket
    private lateinit var cmdIn: InputStream
    private lateinit var cmdOut: OutputStream
    private var evt: Socket? = null
    private var evtOut: OutputStream? = null
    private val lock = ReentrantLock()
    private val evtLock = Any()
    private val closed = AtomicBoolean(false)
    private var tid = 0
    var connectionNumber = 0; private set
    var cameraName = ""; private set
    var cameraGuid: ByteArray = ByteArray(16); private set
    var sessionOpen = false; private set
    /** The handshake step in progress, for the log when a connection attempt fails. */
    @Volatile var stage = "未开始"; private set

    /** Reusable receive buffer for packet headers and small payloads. */
    private val hdr = ByteArray(8)

    fun connect(withEvents: Boolean = true) {
        stage = "建立 TCP 连接"
        cmd = openSocket()
        cmdIn = BufferedInputStream(cmd.getInputStream(), 1 shl 18)
        cmdOut = BufferedOutputStream(cmd.getOutputStream(), 1 shl 16)

        val req = PtpWriter().bytes(guid).utf16z(friendlyName).u32(Ptp.PTPIP_VERSION).toByteArray()
        stage = "等待相机回应连接请求"
        sendPacket(cmdOut, Ptp.PKT_INIT_CMD_REQ, req)
        val (type, payload) = readPacket(cmdIn)
        when (type) {
            Ptp.PKT_INIT_CMD_ACK -> {
                val r = PtpReader(payload)
                connectionNumber = r.u32()
                cameraGuid = r.bytes(16)
                cameraName = readUtf16z(r)
            }
            Ptp.PKT_INIT_FAIL -> {
                val reason = if (payload.size >= 4) PtpReader(payload).u32() else -1
                throw InitFailException(reason)
            }
            else -> throw IOException("意外的 PTP/IP 包类型 $type")
        }

        if (withEvents) {
            stage = "打开事件通道"
            val s = openSocket()
            val ein = BufferedInputStream(s.getInputStream())
            val eout = BufferedOutputStream(s.getOutputStream())
            sendPacket(eout, Ptp.PKT_INIT_EVT_REQ, PtpWriter().u32(connectionNumber).toByteArray())
            val (et, ep) = readPacket(ein)
            if (et != Ptp.PKT_INIT_EVT_ACK) {
                runCatching { s.close() }
                throw IOException("事件通道初始化失败 (type=$et, ${ep.size} bytes)")
            }
            s.soTimeout = 0
            evt = s
            evtOut = eout
            thread(name = "ptpip-evt-$connectionNumber", isDaemon = true) { eventLoop(ein) }
        }
        stage = "读取相机信息"
    }

    private fun openSocket(): Socket {
        val s = socketFactory.createSocket()
        s.tcpNoDelay = true
        s.keepAlive = true
        s.receiveBufferSize = 4 shl 20
        s.sendBufferSize = 1 shl 18
        s.connect(InetSocketAddress(host, port), connectTimeoutMs)
        s.soTimeout = readTimeoutMs
        return s
    }

    private fun readUtf16z(r: PtpReader): String {
        val sb = StringBuilder()
        while (r.remaining >= 2) {
            val c = r.u16()
            if (c == 0) break
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun eventLoop(input: InputStream) {
        var err: Throwable? = null
        try {
            while (!closed.get()) {
                val (type, payload) = readPacket(input)
                when (type) {
                    Ptp.PKT_EVENT -> {
                        val r = PtpReader(payload)
                        val code = r.u16()
                        r.u32() // transaction id
                        val params = IntArray(r.remaining / 4) { r.u32() }
                        runCatching { onEvent?.invoke(Event(code, params)) }
                            .onFailure { Log.w(TAG, "event handler", it) }
                    }
                    Ptp.PKT_PROBE_REQ -> synchronized(evtLock) {
                        evtOut?.let { sendPacket(it, Ptp.PKT_PROBE_RESP, EMPTY) }
                    }
                    Ptp.PKT_PROBE_RESP -> Unit
                    else -> Log.d(TAG, "event channel: ignoring packet type $type")
                }
            }
        } catch (t: Throwable) {
            err = t
        }
        if (!closed.get()) {
            Log.w(TAG, "event channel closed", err)
            close()
            onClosed?.invoke(err)
        }
    }

    /** Liveness check on the event channel; the camera replies with a Probe Response. */
    fun probe() {
        synchronized(evtLock) { evtOut?.let { sendPacket(it, Ptp.PKT_PROBE_REQ, EMPTY) } }
    }

    // ------------------------------------------------------------------ transactions

    class Response(val code: Int, val params: IntArray) {
        fun ok() = code == Ptp.RC_OK
        fun param(i: Int) = params.getOrElse(i) { 0 }
    }

    /** Receives the data phase in chunks without buffering the whole object. */
    fun interface DataSink {
        /** [total] is the announced data length (may be -1 when unknown). */
        fun onData(buf: ByteArray, off: Int, len: Int, total: Long)
    }

    /**
     * Run one transaction. [dataOut] is sent as the data-out phase if non-null; a data-in phase is
     * streamed to [sink] (or collected and returned if [sink] is null and [collect] is true).
     */
    fun transact(
        op: Int,
        params: IntArray = IntArray(0),
        dataOut: ByteArray? = null,
        sink: DataSink? = null,
        collect: Boolean = true,
    ): Pair<Response, ByteArray?> = lock.withLock {
        check(!closed.get()) { "连接已关闭" }
        val t = ++tid
        val w = PtpWriter()
            .u32(if (dataOut != null) Ptp.DATA_OUT else Ptp.DATA_NONE_OR_IN)
            .u16(op).u32(t)
        params.forEach { w.u32(it) }
        try {
            sendPacket(cmdOut, Ptp.PKT_OP_REQ, w.toByteArray(), flush = dataOut == null)
            if (dataOut != null) {
                sendPacket(cmdOut, Ptp.PKT_START_DATA, PtpWriter().u32(t).u64(dataOut.size.toLong()).toByteArray(), flush = false)
                sendPacket(cmdOut, Ptp.PKT_END_DATA, PtpWriter().u32(t).bytes(dataOut).toByteArray())
            }

            var collected: java.io.ByteArrayOutputStream? = null
            var total = -1L
            while (true) {
                val type = readHeader(cmdIn)
                val len = payloadLen
                when (type) {
                    Ptp.PKT_START_DATA -> {
                        val p = readFully(cmdIn, len)
                        val r = PtpReader(p)
                        r.u32()
                        total = r.u64()
                        if (sink == null && collect) {
                            collected = java.io.ByteArrayOutputStream(total.coerceIn(0, 1L shl 24).toInt())
                        }
                    }
                    Ptp.PKT_DATA, Ptp.PKT_END_DATA -> {
                        readFully(cmdIn, 4, scratch4) // transaction id
                        streamPayload(len - 4, total, sink, collected)
                    }
                    Ptp.PKT_OP_RESP -> {
                        val r = PtpReader(readFully(cmdIn, len))
                        val code = r.u16()
                        r.u32()
                        val rp = IntArray(r.remaining / 4) { r.u32() }
                        return@withLock Response(code, rp) to collected?.toByteArray()
                    }
                    Ptp.PKT_PROBE_REQ -> {
                        skipFully(cmdIn, len)
                        sendPacket(cmdOut, Ptp.PKT_PROBE_RESP, EMPTY)
                    }
                    else -> {
                        skipFully(cmdIn, len)
                        Log.d(TAG, "command channel: ignoring packet type $type")
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        } catch (e: IOException) {
            close()
            onClosed?.invoke(e)
            throw e
        }
    }

    private val scratch4 = ByteArray(4)
    private val chunk = ByteArray(1 shl 18)
    private var payloadLen = 0

    private fun streamPayload(n: Int, total: Long, sink: DataSink?, collected: java.io.ByteArrayOutputStream?) {
        var left = n
        while (left > 0) {
            val r = cmdIn.read(chunk, 0, minOf(left, chunk.size))
            if (r < 0) throw EOFException("数据传输中断")
            sink?.onData(chunk, 0, r, total)
            collected?.write(chunk, 0, r)
            left -= r
        }
    }

    fun checked(op: Int, vararg params: Int): ByteArray? {
        val (resp, data) = transact(op, params)
        if (!resp.ok()) throw PtpException(resp.code, "${Ptp.opName(op)} 失败: ${Ptp.opName(resp.code)}")
        return data
    }

    // ------------------------------------------------------------------ PTP helpers

    fun getDeviceInfo(): DeviceInfo = DeviceInfo.parse(checked(Ptp.OC_GET_DEVICE_INFO) ?: EMPTY)

    fun openSession(sessionId: Int = 1) {
        stage = "OpenSession"
        // OpenSession must be sent with transaction id 0.
        lock.withLock { tid = -1 }
        val (resp, _) = transact(Ptp.OC_OPEN_SESSION, intArrayOf(sessionId))
        if (!resp.ok() && resp.code != Ptp.RC_SESSION_ALREADY_OPEN) {
            throw PtpException(resp.code, "OpenSession 失败: ${Ptp.opName(resp.code)}")
        }
        sessionOpen = true
    }

    fun storageIds(): IntArray = PtpReader(checked(Ptp.OC_GET_STORAGE_IDS) ?: EMPTY).u32Array()

    fun objectHandles(storage: Int = Ptp.ALL_STORAGE, format: Int = 0, parent: Int = Ptp.ROOT_ALL): IntArray =
        PtpReader(checked(Ptp.OC_GET_OBJECT_HANDLES, storage, format, parent) ?: EMPTY).u32Array()

    fun objectInfo(handle: Int): ObjectInfo = ObjectInfo.parse(handle, checked(Ptp.OC_GET_OBJECT_INFO, handle) ?: EMPTY)

    fun thumb(handle: Int): ByteArray? = runCatching { checked(Ptp.OC_GET_THUMB, handle) }.getOrNull()

    /** 64-bit object size via Nikon GetObjectSize (needed for files >= 4 GiB). */
    fun objectSize64(handle: Int): Long? {
        val (resp, data) = transact(Ptp.OC_NIKON_GET_OBJECT_SIZE, intArrayOf(handle))
        if (!resp.ok() || data == null || data.size < 8) return null
        return PtpReader(data).u64()
    }

    /**
     * Read [length] bytes from [offset]. Uses Nikon GetPartialObjectEx (64-bit offset) when
     * [useEx] is set, otherwise standard GetPartialObject. Returns the bytes actually received.
     */
    fun readPartial(handle: Int, offset: Long, length: Int, useEx: Boolean, sink: DataSink): Long {
        var got = 0L
        val counting = DataSink { b, o, l, t -> got += l; sink.onData(b, o, l, t) }
        val (resp, _) = if (useEx) {
            transact(
                Ptp.OC_NIKON_GET_PARTIAL_OBJECT_EX,
                intArrayOf(handle, offset.toInt(), (offset ushr 32).toInt(), length, 0),
                sink = counting, collect = false,
            )
        } else {
            require(offset <= 0xFFFFFFFFL) { "offset 超出 32 位，需 GetPartialObjectEx" }
            transact(Ptp.OC_GET_PARTIAL_OBJECT, intArrayOf(handle, offset.toInt(), length), sink = counting, collect = false)
        }
        if (!resp.ok()) throw PtpException(resp.code, "读取分块失败: ${Ptp.opName(resp.code)}")
        return got
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { if (::cmd.isInitialized) cmd.close() }
        runCatching { evt?.close() }
    }

    val isClosed get() = closed.get()

    /** Graceful close: CloseSession first so the camera frees the slot immediately. */
    fun closeGracefully() {
        if (sessionOpen && !closed.get()) {
            runCatching {
                cmd.soTimeout = 2000
                transact(Ptp.OC_CLOSE_SESSION)
            }
        }
        close()
    }

    // ------------------------------------------------------------------ framing

    private fun sendPacket(out: OutputStream, type: Int, payload: ByteArray, flush: Boolean = true) {
        val len = 8 + payload.size
        val h = byteArrayOf(
            len.toByte(), (len ushr 8).toByte(), (len ushr 16).toByte(), (len ushr 24).toByte(),
            type.toByte(), (type ushr 8).toByte(), (type ushr 16).toByte(), (type ushr 24).toByte(),
        )
        out.write(h)
        out.write(payload)
        if (flush) out.flush()
    }

    /** Reads a packet header from the command channel, leaving the payload length in [payloadLen]. */
    private fun readHeader(input: InputStream): Int {
        readFully(input, 8, hdr)
        val r = PtpReader(hdr)
        val len = r.u32()
        val type = r.u32()
        if (len < 8) throw IOException("非法 PTP/IP 包长度 $len")
        payloadLen = len - 8
        return type
    }

    private fun readPacket(input: InputStream): Pair<Int, ByteArray> {
        val h = ByteArray(8)
        readFully(input, 8, h)
        val r = PtpReader(h)
        val len = r.u32()
        val type = r.u32()
        if (len < 8 || len > (64 shl 20)) throw IOException("非法 PTP/IP 包长度 $len")
        return type to readFully(input, len - 8)
    }

    private fun readFully(input: InputStream, n: Int, into: ByteArray = ByteArray(n)): ByteArray {
        var off = 0
        while (off < n) {
            val r = input.read(into, off, n - off)
            if (r < 0) throw EOFException("连接被相机关闭")
            off += r
        }
        return into
    }

    private fun skipFully(input: InputStream, n: Int) {
        var left = n.toLong()
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) {
                if (input.read() < 0) throw EOFException()
                left--
            } else left -= s
        }
    }

    companion object {
        private const val TAG = "PtpIp"
        private val EMPTY = ByteArray(0)

        fun guidFrom(uuid: UUID): ByteArray {
            val b = java.nio.ByteBuffer.allocate(16)
            b.putLong(uuid.mostSignificantBits)
            b.putLong(uuid.leastSignificantBits)
            return b.array()
        }
    }
}

package com.z63.sync.ptp

import com.z63.sync.ble.LsSec
import com.z63.sync.sync.LogBook
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * PTP over Nikon's Bluetooth Classic (RFCOMM) link, as SnapBridge uses it for "upload while off".
 *
 * Every packet: u16 id (A1A1 auth from phone, A2A2 auth from camera, A5A5 PTP), u8 channel
 * (1 command/data, 2 event/cancel), u8 flag (1 last, 0 more, 3 cancel), u32 body length, all
 * little-endian. PTP bodies are USB-style containers (length, type 1–4, code, transaction id);
 * a long data phase continues as raw bodies until flag 1. Events arrive in-band. Before PTP the
 * phone and camera run the LSS challenge with [LsSec].
 */
class BtcClient(private val input: InputStream, private val output: OutputStream, private val closer: () -> Unit) {

    class Packet(val id: Int, val b: Int, val c: Int, val body: ByteArray)
    data class Event(val code: Int, val params: IntArray)

    var onEvent: ((Event) -> Unit)? = null
    private val closed = AtomicBoolean(false)
    val isClosed get() = closed.get()
    private val lock = ReentrantLock()
    private val incoming = ArrayBlockingQueue<Any>(64)
    private var tid = 0
    private var sessionOpen = false

    init {
        thread(isDaemon = true, name = "btc-reader") { readLoop() }
    }

    // ------------------------------------------------------------------ framing

    private fun readFully(n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw IOException("蓝牙连接已关闭")
            off += r
        }
        return b
    }

    private fun readLoop() {
        try {
            while (!closed.get()) {
                var head = readFully(2)
                while (true) {
                    val id = u16(head, 0)
                    if (id == 0xA1A1 || id == 0xA2A2 || id == 0xA5A5) break
                    head = byteArrayOf(head[1]) + readFully(1) // resync byte by byte
                }
                val rest = readFully(6)
                val len = u32(rest, 2).toInt()
                if (len < 0 || len > (64 shl 20)) throw IOException("蓝牙包长度异常 $len")
                val p = Packet(u16(head, 0), rest[0].toInt() and 0xFF, rest[1].toInt() and 0xFF, readFully(len))
                // In-band event containers are delivered right away; everything else goes to the transaction.
                // Only the event channel (b = 2) can carry them: a raw data continuation may look alike.
                if (p.id == 0xA5A5 && p.b == 2 && p.c != 3 && p.body.size >= 12 && u16(p.body, 4) == 4) {
                    val r = PtpReader(p.body)
                    r.u32(); r.u16()
                    val code = r.u16(); r.u32()
                    val params = IntArray(minOf(3, r.remaining / 4)) { r.u32() }
                    runCatching { onEvent?.invoke(Event(code, params)) }
                    continue
                }
                incoming.put(p)
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                LogBook.i("btc", "读取结束：${t.message}")
                incoming.offer(t)
            }
        }
    }

    /**
     * Next packet. A timeout closes the link: late packets of the abandoned transaction would
     * otherwise be read as the answer to the next one.
     */
    private fun next(timeoutMs: Long): Packet {
        val x = incoming.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: run {
            close()
            throw IOException("蓝牙等待超时")
        }
        if (x is Throwable) throw IOException("蓝牙连接断开", x)
        return x as Packet
    }

    private fun send(id: Int, b: Int, c: Int, body: ByteArray) {
        val h = PtpWriter().u16(id).u8(b).u8(c).u32(body.size).toByteArray()
        synchronized(output) {
            output.write(h + body)
            output.flush()
        }
    }

    // ------------------------------------------------------------------ LSS authentication

    /**
     * Four-stage challenge on A1A1/A2A2 with the same 8-byte [deviceId] as BLE. Unlike BLE, the
     * stage-3 frame carries zeros in the nonce field. Returns the post-auth cipher snapshot.
     */
    fun authenticate(sec: LsSec, deviceId: ByteArray): LsSec.Snapshot? {
        require(deviceId.size == 8)
        sec.init(java.util.Random().nextInt())
        val ourNonce = sec.stage1()
        send(0xA1A1, 1, 0, ourNonce + deviceId)
        val s2 = next(10_000)
        val stage2 = if (s2.id == 0xA2A2) u16(byteArrayOf(s2.b.toByte(), s2.c.toByte()), 0) else -1
        if (stage2 != 2 || s2.body.size < 16) throw IOException("蓝牙认证：第 2 步数据异常 (id=%04X stage=%d)".format(s2.id, stage2))
        val camNonce = s2.body.copyOfRange(0, 8)
        val camDev = s2.body.copyOfRange(8, 16)
        val mac = sec.stage3(camNonce, ourNonce, camDev)
            ?: throw IOException("蓝牙认证：相机校验码不符 (0x%X)".format(sec.lastError))
        send(0xA1A1, 3, 0, ByteArray(8) + mac)
        val s4 = next(10_000)
        val stage4 = if (s4.id == 0xA2A2) u16(byteArrayOf(s4.b.toByte(), s4.c.toByte()), 0) else -1
        if (stage4 != 4 || s4.body.size < 16) throw IOException("蓝牙认证：第 4 步数据异常 (stage=$stage4)")
        val ok = sec.generateKey(s4.body.copyOfRange(8, 16), deviceId)
        if (!ok) LogBook.w("btc", "GenerateKey 返回 0x%X（不影响传图）".format(sec.lastError))
        LogBook.i("btc", "蓝牙认证完成")
        return if (ok) sec.snapshot() else null
    }

    // ------------------------------------------------------------------ PTP

    class Response(val code: Int, val params: IntArray, val data: ByteArray?, val complete: Boolean = true) {
        fun ok() = code == Ptp.RC_OK
    }

    /** One transaction; the data-in phase is buffered (BT images are small) or streamed to [sink]. */
    fun transact(
        op: Int,
        params: IntArray = IntArray(0),
        timeoutMs: Long = 30_000,
        sink: ((ByteArray, Int, Int) -> Unit)? = null,
    ): Response = lock.withLock {
        check(!closed.get()) { "蓝牙连接已关闭" }
        val t = if (!sessionOpen) 0 else nextTid()
        val w = PtpWriter().u32(12 + 4 * params.size).u16(1).u16(op).u32(t)
        params.forEach { w.u32(it) }
        send(0xA5A5, 1, 1, w.toByteArray())
        var collected: ByteArrayOutputStream? = null
        var expected = 0L
        var received = 0L
        var inData = false
        while (true) {
            val p = next(timeoutMs)
            if (p.id != 0xA5A5) continue
            if (inData && !(p.b == 2 && p.c == 1)) {
                // Raw continuation of the data phase.
                if (p.c == 3) { close(); throw IOException("相机取消了传输") }
                deliver(p.body, 0, p.body.size, sink) { collected!!.write(p.body) }
                received += p.body.size
                if (p.c == 1) inData = false
                continue
            }
            if (p.body.size < 12) continue
            val type = u16(p.body, 4)
            when (type) {
                2 -> {
                    expected = u32(p.body, 0) - 12
                    if (sink == null) collected = ByteArrayOutputStream(expected.coerceIn(0, 1L shl 24).toInt())
                    val n = p.body.size - 12
                    if (n > 0) deliver(p.body, 12, n, sink) { collected!!.write(p.body, 12, n) }
                    received = n.toLong()
                    inData = p.c != 1 && p.c != 3
                }
                3 -> {
                    val r = PtpReader(p.body)
                    r.u32(); r.u16()
                    val code = r.u16(); r.u32()
                    val rp = IntArray(minOf(5, r.remaining / 4)) { r.u32() }
                    val complete = expected <= 0 || received == expected
                    if (!complete) LogBook.w("btc", "数据长度不符：期望 $expected，收到 $received")
                    if (op == Ptp.OC_OPEN_SESSION && (code == Ptp.RC_OK || code == Ptp.RC_SESSION_ALREADY_OPEN)) sessionOpen = true
                    return@withLock Response(code, rp, collected?.toByteArray(), complete)
                }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    private inline fun deliver(b: ByteArray, off: Int, n: Int, noinline sink: ((ByteArray, Int, Int) -> Unit)?, buffer: () -> Unit) {
        if (sink != null) sink(b, off, n) else buffer()
    }

    private fun nextTid(): Int {
        tid++
        if (tid == 0 || tid == -1) tid = 1
        return tid
    }

    /** Busy-tolerant call that throws on any other failure. */
    fun checked(op: Int, vararg params: Int): ByteArray? {
        repeat(40) {
            val r = transact(op, params)
            if (r.code == Ptp.RC_DEVICE_BUSY) { Thread.sleep(50); return@repeat }
            if (!r.ok()) throw PtpException(r.code, "${Ptp.opName(op)} 失败: ${Ptp.opName(r.code)}")
            return r.data
        }
        throw PtpException(Ptp.RC_DEVICE_BUSY, "${Ptp.opName(op)} 相机持续忙碌")
    }

    fun close() {
        if (closed.getAndSet(true)) return
        runCatching { closer() }
    }

    /** CloseSession, then the socket. Errors are irrelevant at this point. */
    fun closeGracefully() {
        if (!closed.get() && sessionOpen) runCatching { transact(Ptp.OC_CLOSE_SESSION, timeoutMs = 3000) }
        close()
    }

    companion object {
        fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        fun u32(b: ByteArray, o: Int): Long =
            ((b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
                ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24))
    }
}

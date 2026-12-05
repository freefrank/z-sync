package com.z63.sync

import com.z63.sync.ptp.Ptp
import com.z63.sync.ptp.PtpReader
import com.z63.sync.ptp.PtpWriter
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Minimal PTP/IP camera for JVM tests, with fault injection. Speaks the CIPA DC-005 framing the
 * app uses; Nikon specifics (restricted pairing profile, 0x9431, GetEvent) are modelled on the
 * behaviour described by the open-source projects the app is based on.
 */
class FakeCamera(
    val objects: MutableMap<Int, Obj> = linkedMapOf(),
    var restricted: Boolean = false,
    var initFailReason: Int? = null,
    var deny101B: Boolean = false,
    var busyInfoCount: Int = 0,
    /** Close the command socket after sending this many object bytes in total (once). */
    var dropAfterBytes: Long = -1,
    var maxCommandConnections: Int = 1,
    /** Offer live view, tap-to-focus and release (Z6III after pairing). */
    var remote: Boolean = false,
    listenPort: Int = 0,
) : AutoCloseable {
    /** Picture served after the 384-byte live view header; replace for a decodable image. */
    var lvJpeg: () -> ByteArray = { byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0, 0xFF.toByte(), 0xD9.toByte()) }
    @Volatile var liveOn = false
    @Volatile var afX = 3024
    @Volatile var afY = 2016
    /** Focus result AfDrive reports: true = in focus, false = 0xA002. */
    @Volatile var focusOk = true
    @Volatile private var afPending = false
    @Volatile private var readyBusy = 0
    @Volatile private var focusState = 0
    val captureParams = CopyOnWriteArrayList<IntArray>()
    var props = mutableMapOf(
        0x500E to PtpWriter().u16(1).toByteArray(),
        0xD100 to PtpWriter().u32((1 shl 16) or 250).toByteArray(),
        0x5007 to PtpWriter().u16(280).toByteArray(),
        0x500F to PtpWriter().u16(400).toByteArray(),
        0x5010 to PtpWriter().u16(-300).toByteArray(),
        0x5001 to byteArrayOf(80),
        0xD1F1 to PtpWriter().u32(1234).toByteArray(),
    )

    /** A property GetDevicePropDesc describes: PTP [type], enumeration [values], current value [cur]. */
    class Prop(val type: Int, val values: List<Long>, @Volatile var cur: Long, val writable: Boolean = true)

    /** Shooting settings with enumerations; served by 0x1014, 0x1015 and 0x1016. */
    val descs = java.util.concurrent.ConcurrentHashMap(mapOf(
        0xD100 to Prop(6, listOf(0x10FA0L, 0x101F4L, 0x100FAL, 0x1007DL, 0x1003CL, 0x10001L), 0x100FAL),
        0x5007 to Prop(4, listOf(180L, 280L, 400L, 560L, 800L, 1100L, 1600L), 280),
        0x500F to Prop(4, listOf(100L, 200L, 400L, 800L, 1600L, 3200L, 6400L), 400),
        0xD054 to Prop(2, listOf(0L, 1L), 0),
        0x5010 to Prop(3, listOf(-1000L, -667L, -333L, 0L, 333L, 667L, 1000L), -333),
        0x5005 to Prop(4, listOf(2L, 4L, 0x8010L, 0x8011L, 6L, 5L, 7L), 2),
        0x500A to Prop(4, listOf(0x8010L, 0x8011L, 1L), 0x8010, writable = false),
    ))
    /** Exposure program (0x500E): shutter speed is refused outside S and M. */
    @Volatile var mode = 1
    /** Nikon CameraOrientation (0xD10E, UINT8): 0 level, 1 and 2 portrait, 3 upside down. */
    @Volatile var orientation = 0
    val sets = CopyOnWriteArrayList<Pair<Int, Long>>()

    private fun encode(type: Int, v: Long): ByteArray = when (type) {
        1, 2 -> byteArrayOf(v.toByte())
        3, 4 -> PtpWriter().u16(v.toInt()).toByteArray()
        else -> PtpWriter().u32(v.toInt()).toByteArray()
    }

    private fun decode(type: Int, d: ByteArray): Long {
        val r = PtpReader(d)
        return when (type) {
            1 -> r.u8().toByte().toLong(); 2 -> r.u8().toLong()
            3 -> r.u16().toShort().toLong(); 4 -> r.u16().toLong()
            else -> r.u32L()
        }
    }

    private fun descBytes(code: Int, p: Prop): ByteArray {
        val w = PtpWriter().u16(code).u16(p.type).u8(if (p.writable) 1 else 0)
            .bytes(encode(p.type, p.values.first())).bytes(encode(p.type, p.cur)).u8(2).u16(p.values.size)
        p.values.forEach { w.bytes(encode(p.type, it)) }
        return w.toByteArray()
    }

    fun emitEvent(code: Int, param: Int) {
        val p = PtpWriter().u16(code).u32(0).u32(param).toByteArray()
        eventOuts.forEach { o -> runCatching { synchronized(o) { send(o, Ptp.PKT_EVENT, p) } } }
    }

    class Obj(val name: String, val data: ByteArray, val captured: String = "20261128T101500", val format: Int = 0x3000, val parent: Int = 0)

    private val server = ServerSocket(listenPort)
    val port get() = server.localPort
    private val sockets = CopyOnWriteArrayList<Socket>()
    val opLog = CopyOnWriteArrayList<Int>()
    private val connIds = AtomicInteger(0)
    private val activeCommand = AtomicInteger(0)
    private var bytesSent = 0L
    private val eventOuts = CopyOnWriteArrayList<OutputStream>()
    @Volatile var paired = false

    init {
        thread(isDaemon = true, name = "fakecam-accept") {
            try {
                while (true) {
                    val s = server.accept()
                    sockets += s
                    thread(isDaemon = true) { runCatching { serve(s) } }
                }
            } catch (_: Exception) {
            }
        }
    }

    fun emitObjectAdded(handle: Int) {
        val p = PtpWriter().u16(Ptp.EC_OBJECT_ADDED).u32(0).u32(handle).toByteArray()
        eventOuts.forEach { o -> runCatching { synchronized(o) { send(o, Ptp.PKT_EVENT, p) } } }
    }

    private fun serve(s: Socket) {
        val inp = DataInputStream(s.getInputStream().buffered())
        val out = s.getOutputStream().buffered()
        val (type, payload) = read(inp)
        when (type) {
            Ptp.PKT_INIT_CMD_REQ -> {
                initFailReason?.let { send(out, Ptp.PKT_INIT_FAIL, PtpWriter().u32(it).toByteArray()); s.close(); return }
                if (activeCommand.get() >= maxCommandConnections) {
                    send(out, Ptp.PKT_INIT_FAIL, PtpWriter().u32(2).toByteArray()); s.close(); return
                }
                activeCommand.incrementAndGet()
                val id = connIds.incrementAndGet()
                send(out, Ptp.PKT_INIT_CMD_ACK, PtpWriter().u32(id).bytes(ByteArray(16) { 7 }).utf16z("Z 6_3").u32(Ptp.PTPIP_VERSION).toByteArray())
                try {
                    commandLoop(s, inp, out)
                } finally {
                    activeCommand.decrementAndGet()
                }
            }
            Ptp.PKT_INIT_EVT_REQ -> {
                send(out, Ptp.PKT_INIT_EVT_ACK, ByteArray(0))
                eventOuts += out
                try {
                    while (true) {
                        val (t, _) = read(inp)
                        if (t == Ptp.PKT_PROBE_REQ) synchronized(out) { send(out, Ptp.PKT_PROBE_RESP, ByteArray(0)) }
                    }
                } finally {
                    eventOuts -= out
                }
            }
        }
    }

    private fun commandLoop(s: Socket, inp: DataInputStream, out: OutputStream) {
        while (true) {
            val (type, payload) = read(inp)
            if (type == Ptp.PKT_PROBE_REQ) { send(out, Ptp.PKT_PROBE_RESP, ByteArray(0)); continue }
            if (type != Ptp.PKT_OP_REQ) continue
            val r = PtpReader(payload)
            val phase = r.u32()
            val op = r.u16()
            val tid = r.u32()
            val params = IntArray(r.remaining / 4) { r.u32() }
            var dataOut: ByteArray? = null
            if (phase == Ptp.DATA_OUT) {
                read(inp) // start data
                val (_, end) = read(inp)
                dataOut = end.copyOfRange(4, end.size)
            }
            opLog += op
            handle(s, out, op, tid, params, dataOut)
        }
    }

    private fun respond(out: OutputStream, tid: Int, code: Int, vararg params: Int) {
        val w = PtpWriter().u16(code).u32(tid)
        params.forEach { w.u32(it) }
        send(out, Ptp.PKT_OP_RESP, w.toByteArray())
    }

    private fun data(s: Socket, out: OutputStream, tid: Int, d: ByteArray, countable: Boolean = false) {
        send(out, Ptp.PKT_START_DATA, PtpWriter().u32(tid).u64(d.size.toLong()).toByteArray(), flush = false)
        if (countable && dropAfterBytes >= 0 && bytesSent + d.size > dropAfterBytes) {
            val n = (dropAfterBytes - bytesSent).toInt().coerceAtLeast(0)
            send(out, Ptp.PKT_DATA, PtpWriter().u32(tid).bytes(d.copyOf(n)).toByteArray())
            dropAfterBytes = -1
            out.flush()
            s.close()
            throw EOFException("injected drop")
        }
        if (countable) bytesSent += d.size
        send(out, Ptp.PKT_END_DATA, PtpWriter().u32(tid).bytes(d).toByteArray())
    }

    private fun handle(s: Socket, out: OutputStream, op: Int, tid: Int, p: IntArray, dataOut: ByteArray?) {
        val ok = Ptp.RC_OK
        when (op) {
            Ptp.OC_OPEN_SESSION -> respond(out, tid, ok)
            Ptp.OC_CLOSE_SESSION -> respond(out, tid, ok)
            Ptp.OC_GET_DEVICE_INFO -> { data(s, out, tid, deviceInfo()); respond(out, tid, ok) }
            Ptp.OC_GET_STORAGE_IDS -> { data(s, out, tid, PtpWriter().u32(1).u32(0x00010001).toByteArray()); respond(out, tid, ok) }
            Ptp.OC_GET_OBJECT_HANDLES -> {
                if (restricted && !paired) { respond(out, tid, Ptp.RC_ACCESS_DENIED); return }
                // PTP: parent 0xFFFFFFFF = root only, 0 = every object, else children of that folder.
                val parent = p.getOrElse(2) { 0 }
                val list = objects.filter { (_, o) ->
                    when (parent) { -1 -> o.parent == 0; 0 -> true; else -> o.parent == parent }
                }.keys
                val w = PtpWriter().u32(list.size)
                list.forEach { w.u32(it) }
                data(s, out, tid, w.toByteArray()); respond(out, tid, ok)
            }
            Ptp.OC_GET_OBJECT_INFO -> {
                if (busyInfoCount > 0) { busyInfoCount--; respond(out, tid, Ptp.RC_DEVICE_BUSY); return }
                val o = objects[p[0]] ?: run { respond(out, tid, Ptp.RC_INVALID_OBJECT_HANDLE); return }
                data(s, out, tid, objectInfo(o)); respond(out, tid, ok)
            }
            Ptp.OC_GET_PARTIAL_OBJECT -> {
                if (deny101B) { respond(out, tid, Ptp.RC_ACCESS_DENIED); return }
                val o = objects[p[0]]!!
                val off = p[1].toLong() and 0xFFFFFFFFL
                val n = minOf(p[2].toLong() and 0xFFFFFFFFL, o.data.size - off).toInt()
                data(s, out, tid, o.data.copyOfRange(off.toInt(), off.toInt() + n), countable = true)
                respond(out, tid, ok, n)
            }
            Ptp.OC_NIKON_GET_PARTIAL_OBJECT_EX -> {
                val o = objects[p[0]]!!
                val off = (p[1].toLong() and 0xFFFFFFFFL) or (p[2].toLong() shl 32)
                val n = minOf(p[3].toLong() and 0xFFFFFFFFL, o.data.size - off).toInt()
                data(s, out, tid, o.data.copyOfRange(off.toInt(), off.toInt() + n), countable = true)
                respond(out, tid, ok, n)
            }
            Ptp.OC_GET_THUMB -> { data(s, out, tid, byteArrayOf(1, 2, 3)); respond(out, tid, ok) }
            Ptp.OC_NIKON_CHECK_EVENT -> { data(s, out, tid, PtpWriter().u16(0).toByteArray()); respond(out, tid, ok) }
            Ptp.OC_NIKON_PAIRING_START -> { data(s, out, tid, byteArrayOf(0, 0, 4, 7, 1, 9)); respond(out, tid, ok) }
            0x9201 -> if (!remote) respond(out, tid, Ptp.RC_OPERATION_NOT_SUPPORTED) else { liveOn = true; readyBusy = 2; respond(out, tid, ok) }
            0x9202 -> { liveOn = false; respond(out, tid, ok) }
            0x9203 -> if (!liveOn) respond(out, tid, 0xA00B) else { data(s, out, tid, lvFrame()); respond(out, tid, ok) }
            0x9205 -> if (!liveOn) respond(out, tid, 0xA00B) else { afX = p[0]; afY = p[1]; focusState = 0; respond(out, tid, ok) }
            0x90C1 -> { afPending = true; readyBusy = 2; respond(out, tid, ok) }
            0x9206 -> { afPending = false; respond(out, tid, ok) }
            0x90C8 -> when {
                readyBusy > 0 -> { readyBusy--; respond(out, tid, Ptp.RC_DEVICE_BUSY) }
                afPending -> { afPending = false; focusState = if (focusOk) 2 else 1; respond(out, tid, if (focusOk) ok else 0xA002) }
                else -> respond(out, tid, ok)
            }
            0x9207 -> {
                captureParams += p
                val h = 0x20000 + captureParams.size
                objects[h] = Obj("DSC_%04d.JPG".format(captureParams.size), lvJpeg())
                liveOn = false // the Z6III-style end of live view after a shot
                readyBusy = 1
                respond(out, tid, ok)
                emitObjectAdded(h)
            }
            Ptp.OC_GET_DEVICE_PROP_VALUE -> {
                val v = descs[p[0]]?.let { encode(it.type, it.cur) }
                    ?: when (p[0]) {
                        0x500E -> PtpWriter().u16(mode).toByteArray()
                        0xD10E -> byteArrayOf(orientation.toByte())
                        else -> props[p[0]]
                    }
                    ?: run { respond(out, tid, 0x200A); return }
                data(s, out, tid, v); respond(out, tid, ok)
            }
            Ptp.OC_GET_DEVICE_PROP_DESC -> {
                val d = descs[p[0]] ?: run { respond(out, tid, 0x200A); return }
                data(s, out, tid, descBytes(p[0], d)); respond(out, tid, ok)
            }
            Ptp.OC_SET_DEVICE_PROP_VALUE -> {
                val d = descs[p[0]] ?: run { respond(out, tid, 0x200A); return }
                val v = decode(d.type, dataOut ?: ByteArray(0))
                when {
                    !d.writable -> respond(out, tid, Ptp.RC_ACCESS_DENIED)
                    p[0] == 0xD100 && mode != 1 && mode != 4 -> respond(out, tid, 0xA004)
                    v !in d.values -> respond(out, tid, 0x201C)
                    else -> {
                        d.cur = v
                        sets += p[0] to v
                        respond(out, tid, ok)
                        emitEvent(0x4006, p[0])
                    }
                }
            }
            0x9439 -> {
                // GetVendorCodes(0xD): the vendor properties, which DeviceInfo leaves out.
                val codes = (descs.keys + props.keys + 0xD10E).filter { it >= 0xD000 }.distinct()
                val w = PtpWriter().u32(codes.size)
                codes.forEach { w.u32(it) }
                data(s, out, tid, w.toByteArray()); respond(out, tid, ok)
            }
            Ptp.OC_NIKON_PAIRING_SUBMIT -> {
                if (p.firstOrNull() == Ptp.RC_OK) paired = true
                respond(out, tid, ok)
            }
            else -> respond(out, tid, Ptp.RC_OPERATION_NOT_SUPPORTED)
        }
    }

    /** mtplvcap's 0x9203 layout: 384-byte big-endian header, then the JPEG. */
    private fun lvFrame(): ByteArray {
        val h = java.nio.ByteBuffer.allocate(384)
        h.putShort(8, 640); h.putShort(10, 424)
        h.putShort(12, 6048); h.putShort(14, 4032)
        h.putShort(24, 600); h.putShort(26, 400)
        h.putShort(28, afX.toShort()); h.putShort(30, afY.toShort())
        h.put(48, focusState.toByte())
        return h.array() + lvJpeg()
    }

    private fun deviceInfo(): ByteArray {
        val ops = if (restricted && !paired) {
            listOf(0x1001, 0x1002, 0x1003, Ptp.OC_NIKON_PAIRING_START, Ptp.OC_NIKON_PAIRING_SUBMIT)
        } else {
            listOf(0x1001, 0x1002, 0x1003, 0x1004, 0x1007, 0x1008, 0x100A, 0x101B, 0x90C7, 0x9201, 0x9203, 0x9431) +
                (if (remote) listOf(0x1014, 0x1015, 0x1016, 0x90C1, 0x90C8, 0x9202, 0x9205, 0x9206, 0x9207, 0x9439) else emptyList())
        }
        val w = PtpWriter().u16(100).u32(0x0A).u16(100).str("microsoft.com: 1.0").u16(0)
        w.u32(ops.size); ops.forEach { w.u16(it) }
        w.u32(1).u16(Ptp.EC_OBJECT_ADDED)
        // Like the Z6III: only standard properties here; vendor ones come from 0x9439.
        val listed = if (remote) (descs.keys + props.keys + 0x500E).filter { it < 0xD000 }.distinct() else emptyList()
        w.u32(listed.size); listed.forEach { w.u16(it) }
        w.u32(0); w.u32(0)
        w.str("Nikon Corporation").str("Z 6_3").str("V1.10").str("3000123")
        return w.toByteArray()
    }

    private fun objectInfo(o: Obj): ByteArray = PtpWriter()
        .u32(0x00010001).u16(o.format).u16(0).u32(o.data.size).u16(0x3801).u32(3).u32(160).u32(120)
        .u32(6048).u32(4032).u32(24).u32(o.parent).u16(if (o.format == Ptp.OFC_ASSOCIATION) 1 else 0).u32(0).u32(0)
        .str(o.name).str(o.captured).str(o.captured).str("")
        .toByteArray()

    private fun read(inp: DataInputStream): Pair<Int, ByteArray> {
        val h = ByteArray(8)
        inp.readFully(h)
        val r = PtpReader(h)
        val len = r.u32()
        val type = r.u32()
        val p = ByteArray(len - 8)
        inp.readFully(p)
        return type to p
    }

    private fun send(out: OutputStream, type: Int, payload: ByteArray, flush: Boolean = true) {
        out.write(PtpWriter().u32(8 + payload.size).u32(type).toByteArray())
        out.write(payload)
        if (flush) out.flush()
    }

    override fun close() {
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
    }
}

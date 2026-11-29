package com.z63.sync.debug

import com.nikon.LsSec.jniLsSec
import com.z63.sync.ptp.Ptp
import com.z63.sync.ptp.PtpReader
import com.z63.sync.ptp.PtpWriter
import com.z63.sync.sync.LogBook
import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Simulated camera for the Bluetooth Classic auto-transfer path, over a TCP socket: Nikon's 8-byte
 * packet header, the LSS challenge with the camera side of libLsSec, and a PTP responder with an
 * auto-transfer list of three JPEGs and one movie. Data phases are split into several packets
 * like a real RFCOMM link. Items leave the list once delivered by 0x9522 or the last 0x101B chunk.
 */
class FakeBtcCamera(private val server: ServerSocket, private val phoneDeviceId: ByteArray) {
    private class Item(val handle: Int, val name: String, val data: ByteArray, val preview: ByteArray, val type: Int, val format: Int)

    private val rnd = java.util.Random(5)
    private val items = CopyOnWriteArrayList(
        listOf(
            Item(0x3001, "DSC_0201.JPG", rnd.bytes(900_000), rnd.bytes(240_000), 0, 0x3801),
            Item(0x3002, "DSC_0202.JPG", rnd.bytes(700_000), rnd.bytes(210_000), 0, 0x3801),
            Item(0x3003, "DSC_0203.MOV", rnd.bytes(500_000), ByteArray(0), 8, 0x300D),
            Item(0x3004, "DSC_0204.JPG", rnd.bytes(650_000), rnd.bytes(200_000), 0, 0x3801),
        ),
    )
    val ops = CopyOnWriteArrayList<String>()
    fun remaining() = items.size

    private fun java.util.Random.bytes(n: Int) = ByteArray(n).also { nextBytes(it) }

    fun run() {
        server.accept().use { s ->
            val inp = DataInputStream(s.getInputStream().buffered())
            val out = s.getOutputStream().buffered()
            try {
                auth(inp, out)
                while (true) {
                    val (id, _, body) = read(inp)
                    if (id != 0xA5A5) continue
                    val r = PtpReader(body)
                    r.u32(); r.u16()
                    val code = r.u16()
                    val tid = r.u32()
                    val p = IntArray(r.remaining / 4) { r.u32() }
                    ops += "%04X".format(code)
                    handle(out, code, tid, p)
                    if (code == Ptp.OC_CLOSE_SESSION) break
                }
            } catch (t: Throwable) {
                LogBook.i("fakebtc", "结束：${t.message}")
            }
        }
    }

    private fun auth(inp: DataInputStream, out: OutputStream) {
        val n = jniLsSec()
        n.init(4242, true)
        val (id1, st1, b1) = read(inp)
        check(id1 == 0xA1A1 && st1 == 1) { "stage1 %04X/%d".format(id1, st1) }
        check(b1.copyOfRange(8, 16).contentEquals(phoneDeviceId)) { "deviceId 不符" }
        val phoneNonce = b1.copyOfRange(0, 8)
        val camNonce = ByteArray(8); val mac2 = ByteArray(8)
        n.Stage2nd(phoneNonce, camNonce, mac2)
        send(out, 0xA2A2, 2, 0, camNonce + mac2)
        val (id3, st3, b3) = read(inp)
        check(id3 == 0xA1A1 && st3 == 3) { "stage3 %04X/%d".format(id3, st3) }
        check(b3.copyOfRange(0, 8).all { it == 0.toByte() }) { "stage3 nonce 应为 0" }
        val rc = n.Stage4th(camNonce, phoneNonce, b3.copyOfRange(8, 16))
        check(rc == 0) { "相机端校验 MAC 失败 0x%X".format(rc) }
        send(out, 0xA2A2, 4, 0, ByteArray(8) + "CAMDEV01".toByteArray())
        LogBook.i("fakebtc", "模拟相机：认证通过")
    }

    private fun handle(out: OutputStream, code: Int, tid: Int, p: IntArray) {
        when (code) {
            Ptp.OC_GET_DEVICE_INFO -> { data(out, code, tid, deviceInfo()); ok(out, tid) }
            Ptp.OC_OPEN_SESSION -> {
                ok(out, tid)
                // The camera announces the transfer in-band, as with "upload while off".
                event(out, 0xC700, intArrayOf(1, 0x11))
            }
            0x9521 -> {
                val w = PtpWriter().bytes(ByteArray(8)).u32(0x00010000).u8(0).bytes(ByteArray(3))
                    .u32(0x20261129).u32(0x10000000).bytes("Z 6_3".toByteArray().copyOf(16))
                    .u32(items.size).u32(0)
                items.forEach { w.u32(it.handle).u16((it.data.size / 64000 + 1)).u8(0).u8(it.type) }
                w.bytes(ByteArray(8))
                data(out, code, tid, w.toByteArray()); ok(out, tid)
            }
            Ptp.OC_GET_OBJECT_INFO -> {
                val it = items.firstOrNull { i -> i.handle == p[0] } ?: return respond(out, tid, Ptp.RC_INVALID_OBJECT_HANDLE)
                val oi = PtpWriter().u32(0x00010001).u16(it.format).u16(0).u32(it.data.size).u16(0x3801).u32(0)
                    .u32(0).u32(0).u32(6048).u32(4032).u32(24).u32(0).u16(0).u32(0).u32(0)
                    .str(it.name).str("20261129T09%04d".format(it.handle and 0xFFF)).str("").str("").toByteArray()
                data(out, code, tid, oi); ok(out, tid)
            }
            0x9522 -> {
                val it = items.firstOrNull { i -> i.handle == p[0] } ?: return respond(out, tid, Ptp.RC_INVALID_OBJECT_HANDLE)
                if (it.preview.isEmpty()) return respond(out, tid, 0x2010)
                data(out, code, tid, if (p[1] == 1) it.preview.copyOf(4000) else it.preview)
                ok(out, tid)
                items.remove(it)
            }
            Ptp.OC_GET_PARTIAL_OBJECT -> {
                val it = items.firstOrNull { i -> i.handle == p[0] } ?: return respond(out, tid, Ptp.RC_INVALID_OBJECT_HANDLE)
                val off = p[1]
                val n = minOf(p[2], it.data.size - off)
                data(out, code, tid, it.data.copyOfRange(off, off + n))
                respond(out, tid, Ptp.RC_OK, n)
                if (off + n >= it.data.size) items.remove(it)
            }
            else -> ok(out, tid)
        }
    }

    private fun deviceInfo(): ByteArray {
        val ops = listOf(0x1001, 0x1002, 0x1003, 0x1008, 0x101B, 0x90C7, 0x9439, 0x9520, 0x9521, 0x9522)
        val w = PtpWriter().u16(100).u32(0x0A).u16(100).str("microsoft.com: 1.0").u16(0)
        w.u32(ops.size); ops.forEach { w.u16(it) }
        w.u32(0); w.u32(0); w.u32(0); w.u32(0)
        w.str("Nikon Corporation").str("Z 6_3").str("V1.10").str("3000123")
        return w.toByteArray()
    }

    private fun ok(out: OutputStream, tid: Int) = respond(out, tid, Ptp.RC_OK)

    private fun respond(out: OutputStream, tid: Int, rc: Int, vararg params: Int) {
        val w = PtpWriter().u32(12 + 4 * params.size).u16(3).u16(rc).u32(tid)
        params.forEach { w.u32(it) }
        send(out, 0xA5A5, 1, 1, w.toByteArray())
    }

    private fun event(out: OutputStream, code: Int, params: IntArray) {
        val w = PtpWriter().u32(12 + 4 * params.size).u16(4).u16(code).u32(0)
        params.forEach { w.u32(it) }
        send(out, 0xA5A5, 2, 1, w.toByteArray())
    }

    /** Data container split into SPP-sized packets: header + first part, then raw continuation. */
    private fun data(out: OutputStream, code: Int, tid: Int, d: ByteArray) {
        val head = PtpWriter().u32(12 + d.size).u16(2).u16(code).u32(tid).toByteArray()
        val chunk = 990
        val first = minOf(chunk - 12, d.size)
        send(out, 0xA5A5, 1, if (first == d.size) 1 else 0, head + d.copyOfRange(0, first))
        var off = first
        while (off < d.size) {
            val n = minOf(chunk, d.size - off)
            send(out, 0xA5A5, 1, if (off + n == d.size) 1 else 0, d.copyOfRange(off, off + n))
            off += n
        }
    }

    private fun send(out: OutputStream, id: Int, b: Int, c: Int, body: ByteArray) {
        out.write(PtpWriter().u16(id).u8(b).u8(c).u32(body.size).toByteArray())
        out.write(body)
        out.flush()
    }

    /** (packet id, stage or b|c<<8, body). */
    private fun read(inp: DataInputStream): Triple<Int, Int, ByteArray> {
        val h = ByteArray(8)
        inp.readFully(h)
        val id = (h[0].toInt() and 0xFF) or ((h[1].toInt() and 0xFF) shl 8)
        val st = (h[2].toInt() and 0xFF) or ((h[3].toInt() and 0xFF) shl 8)
        val len = (h[4].toInt() and 0xFF) or ((h[5].toInt() and 0xFF) shl 8) or ((h[6].toInt() and 0xFF) shl 16) or ((h[7].toInt() and 0xFF) shl 24)
        val b = ByteArray(len)
        inp.readFully(b)
        return Triple(id, st, b)
    }
}

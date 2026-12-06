package com.z63.sync.ptp

import java.io.IOException

/**
 * Nikon live view, tap-to-focus and release over an open PTP session.
 *
 * Sources: libgphoto2 (camlibs/ptp2: capture_preview, nikon_wait_busy, AfDrive, capture2),
 * mtplvcap (0x9203 header, Z6III confirmed over USB) and OpenZCine (0x9428 header, Z-series over
 * PTP/IP). Neither header layout is confirmed for the Z6III over Wi-Fi, so the JPEG is located by
 * its SOI marker and header fields are only trusted when they look sane.
 */
class LiveView(private val client: PtpIpClient, private val ops: Set<Int>) {

    /**
     * One live view reply plus what its header says about focus. Coordinates are in [wholeW] x [wholeH].
     * [jpegOffset] is -1 when no JPEG was found in the reply.
     */
    class Frame(
        val data: ByteArray,
        val jpegOffset: Int,
        val wholeW: Int,
        val wholeH: Int,
        /** AF area centre and size, or null when the header could not be read. */
        val af: IntArray?,
        /** 0 = no result, 1 = not in focus, 2 = in focus. */
        val focus: Int,
    )

    class Refused(val code: Int, msg: String) : IOException(msg)

    val supported get() = OC_START in ops && (OC_IMAGE in ops || OC_IMAGE_EX in ops)

    private var imageOp = if (OC_IMAGE in ops) OC_IMAGE else OC_IMAGE_EX
    private var appModeTried = false
    private var appModeOn = false

    /** Starts live view and waits until the camera is ready. */
    fun start() {
        var r = client.transact(OC_START).first
        if (r.code != Ptp.RC_OK && r.code != Ptp.RC_DEVICE_BUSY && r.code != RC_INVALID_STATUS &&
            !appModeTried && OC_APP_MODE in ops
        ) {
            // Gen-3 Z bodies over PTP/IP may want application mode first (OpenZCine).
            appModeTried = true
            appModeOn = client.transact(OC_APP_MODE, intArrayOf(1)).first.ok()
            Thread.sleep(400)
            r = client.transact(OC_START).first
        }
        if (r.code != Ptp.RC_OK && r.code != Ptp.RC_DEVICE_BUSY) throw Refused(r.code, startError(r.code))
        val ready = waitReady(50, 3000)
        if (ready != Ptp.RC_OK) throw Refused(ready, startError(ready))
    }

    fun stop() {
        if (OC_END in ops) client.transact(OC_END)
        if (appModeOn) {
            appModeOn = false
            client.transact(OC_APP_MODE, intArrayOf(0))
        }
    }

    private fun startError(code: Int): String {
        val why = if (code == RC_INVALID_STATUS) prohibitReason() else null
        return "相机拒绝开启实时取景（${Ptp.opName(code)}）" + (why?.let { "：$it" } ?: "")
    }

    /** Human reason from 0xD1A4 LiveViewProhibitCondition (bit meanings from libgphoto2). */
    fun prohibitReason(): String? {
        val v = prop(DPC_PROHIBIT, 4) ?: return null
        if (v == 0L) return null
        val bits = mapOf(
            2 to "操作顺序错误", 4 to "快门正被按下", 5 to "最小光圈警告", 8 to "电量耗尽", 9 to "TTL 错误",
            12 to "有未取回的图像", 14 to "未插卡或卡被锁定", 15 to "正在拍摄", 17 to "温度过高",
            18 to "存储卡锁定", 19 to "存储卡错误", 20 to "存储卡未格式化", 21 to "B 门警告",
            22 to "反光镜预升中", 31 to "曝光模式不是 P/A/S/M",
        )
        val hit = bits.filterKeys { v and (1L shl it) != 0L }.values
        return if (hit.isEmpty()) "条件 0x%08X".format(v) else hit.joinToString("、")
    }

    /**
     * Next picture. Throws [Refused] with [RC_NOT_LIVE_VIEW] when live view ended (after a shot,
     * or on the camera); null when the camera is momentarily busy.
     */
    fun frame(): Frame? {
        val (r, d) = client.transact(imageOp)
        if (r.code == Ptp.RC_OPERATION_NOT_SUPPORTED && imageOp == OC_IMAGE && OC_IMAGE_EX in ops) {
            imageOp = OC_IMAGE_EX
            return null
        }
        if (r.code == Ptp.RC_DEVICE_BUSY) return null
        if (!r.ok()) throw Refused(r.code, "读取实时取景失败（${Ptp.opName(r.code)}）")
        return parse(d ?: ByteArray(0))
    }

    /**
     * Moves the AF area to ([x], [y]) in whole-frame coordinates and focuses there.
     * Returns true when the camera reports focus, false for "out of focus".
     */
    fun focusAt(x: Int, y: Int): Boolean {
        var r = client.transact(OC_AF_AREA, intArrayOf(x, y)).first
        val until = System.currentTimeMillis() + 1200
        while ((r.code == Ptp.RC_DEVICE_BUSY || r.code == Ptp.RC_ACCESS_DENIED) && System.currentTimeMillis() < until) {
            Thread.sleep(80)
            r = client.transact(OC_AF_AREA, intArrayOf(x, y)).first
        }
        if (!r.ok()) throw Refused(r.code, "相机拒绝移动对焦点（${Ptp.opName(r.code)}）")
        if (OC_AF_DRIVE !in ops) return true
        val d = client.transact(OC_AF_DRIVE).first
        if (d.code == RC_OUT_OF_FOCUS) return false
        if (!d.ok() && d.code != Ptp.RC_DEVICE_BUSY) throw Refused(d.code, "相机拒绝对焦（${Ptp.opName(d.code)}）")
        return when (val w = waitReady(60, 5000)) {
            Ptp.RC_OK -> true
            RC_OUT_OF_FOCUS -> false
            Ptp.RC_DEVICE_BUSY -> {
                if (OC_AF_CANCEL in ops) client.transact(OC_AF_CANCEL)
                false
            }
            else -> throw Refused(w, "对焦失败（${Ptp.opName(w)}）")
        }
    }

    /**
     * Releases the shutter to the card without autofocus (focus first with [focusAt]).
     * [onReleased] runs once the camera has accepted the release, before a long exposure ends.
     */
    fun capture(onReleased: () -> Unit = {}) {
        fun release(): PtpIpClient.Response = when {
            OC_CAPTURE_MEDIA in ops -> {
                val r = client.transact(OC_CAPTURE_MEDIA, intArrayOf(NO_AF, 0)).first
                if (r.code == RC_PARAMETER_NOT_SUPPORTED) client.transact(OC_CAPTURE_MEDIA, intArrayOf(NO_AF)).first else r
            }
            OC_INITIATE_CAPTURE in ops -> client.transact(OC_INITIATE_CAPTURE, intArrayOf(0, 0)).first
            else -> throw Refused(Ptp.RC_OPERATION_NOT_SUPPORTED, "相机不支持遥控拍摄")
        }
        var r = release()
        var n = 0
        while (r.code in RETRY_RELEASE && n++ < 50) {
            Thread.sleep(40)
            r = release()
        }
        if (!r.ok()) {
            val why = if (r.code == RC_INVALID_STATUS) prohibitReason() else null
            throw Refused(r.code, "相机拒绝拍摄（${Ptp.opName(r.code)}）" + (why?.let { "：$it" } ?: ""))
        }
        onReleased()
        // Long exposures keep the camera busy; the picture itself arrives as an ObjectAdded event.
        val w = waitReady(100, 60_000)
        if (w != Ptp.RC_OK) throw Refused(w, "拍摄后相机未就绪（${Ptp.opName(w)}）")
    }

    /** Polls DeviceReady until it is not busy; returns the last response code. */
    fun waitReady(stepMs: Long, timeoutMs: Long): Int {
        if (OC_DEVICE_READY !in ops) return Ptp.RC_OK
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val c = client.transact(OC_DEVICE_READY).first.code
            if (c == RC_SILENT_RELEASE_BUSY) return Ptp.RC_OK
            if (c != Ptp.RC_DEVICE_BUSY && c != RC_BULB_BUSY) return c
            if (System.currentTimeMillis() >= until) return c
            Thread.sleep(stepMs)
        }
    }

    // ------------------------------------------------------------------ properties

    /** Raw unsigned value of a device property of [size] bytes, or null when refused. */
    fun prop(code: Int, size: Int): Long? {
        val (r, d) = client.transact(Ptp.OC_GET_DEVICE_PROP_VALUE, intArrayOf(code))
        if (!r.ok() || d == null || d.size < size) return null
        var v = 0L
        for (i in size - 1 downTo 0) v = (v shl 8) or (d[i].toLong() and 0xFF)
        return v
    }

    /**
     * Nikon vendor property codes from GetVendorCodes (0x9439, 0xD). Newer bodies list their
     * 0xDxxx properties only here, not in DeviceInfo; empty when the camera does not answer.
     */
    fun vendorCodes(): List<Int> {
        if (OC_VENDOR_CODES !in ops) return emptyList()
        val (r, d) = client.transact(OC_VENDOR_CODES, intArrayOf(0xD))
        if (!r.ok() || d == null || d.size < 4) return emptyList()
        return runCatching { PtpReader(d).u32Array().toList() }.getOrDefault(emptyList())
    }

    /** GetDevicePropDesc, or null when the camera refuses it or the property is not a number. */
    fun desc(code: Int): PropDesc? {
        val (r, d) = client.transact(Ptp.OC_GET_DEVICE_PROP_DESC, intArrayOf(code))
        lastDescResult = if (!r.ok()) "响应 0x%04X".format(r.code) else if (d == null) "无数据" else "无法解析"
        if (!r.ok() || d == null) return null
        return runCatching { PropDesc.parse(d) }.getOrNull()?.takeIf { it.code == code }
    }

    /** Why the last [desc] returned null, for the log. */
    @Volatile var lastDescResult = ""
        private set

    /** SetDevicePropValue with the size [d] declares; retries briefly while the camera is busy. */
    fun set(d: PropDesc, value: Long) {
        val data = PropDesc.encode(d.type, value)
        var r = client.transact(Ptp.OC_SET_DEVICE_PROP_VALUE, intArrayOf(d.code), dataOut = data).first
        var n = 0
        while (r.code == Ptp.RC_DEVICE_BUSY && n++ < 25) {
            Thread.sleep(40)
            r = client.transact(Ptp.OC_SET_DEVICE_PROP_VALUE, intArrayOf(d.code), dataOut = data).first
        }
        if (!r.ok()) throw Refused(r.code, setError(r.code))
    }

    private fun setError(code: Int): String = when (code) {
        Ptp.RC_DEVICE_BUSY -> "相机正忙"
        RC_INVALID_PROP_VALUE -> "相机不接受这个值"
        Ptp.RC_ACCESS_DENIED, RC_INVALID_STATUS -> "相机当前状态不允许修改"
        RC_PROP_NOT_SUPPORTED -> "相机不支持修改此项"
        else -> "相机拒绝修改"
    } + "（${Ptp.opName(code)}）"

    /** Short exposure summary: mode, shutter, aperture, ISO, compensation, battery, shots left. */
    fun exposure(): List<String> = buildList {
        prop(0x500E, 2)?.let { add(MODES[it.toInt()] ?: "") }
        (prop(0xD100, 4)?.let { shutterNikon(it) } ?: prop(0x500D, 4)?.let { shutterStd(it) })?.let { add(it) }
        prop(0x5007, 2)?.takeIf { it > 0 }?.let { add("F" + trim(it / 100.0)) }
        prop(0x500F, 2)?.takeIf { it in 1..0xFFFE }?.let { add("ISO $it") }
        prop(0x5010, 2)?.let { val ev = it.toShort() / 1000.0; add((if (ev > 0) "+" else "") + "%.1f".format(ev)) }
        prop(0x5001, 1)?.let { add("电量 $it%") }
        prop(0xD1F1, 4)?.let { add("剩 $it") }
    }.filter { it.isNotEmpty() }

    companion object {
        const val OC_INITIATE_CAPTURE = 0x100E
        const val OC_AF_DRIVE = 0x90C1
        const val OC_DEVICE_READY = 0x90C8
        const val OC_START = 0x9201
        const val OC_END = 0x9202
        const val OC_IMAGE = 0x9203
        const val OC_AF_AREA = 0x9205
        const val OC_AF_CANCEL = 0x9206
        const val OC_CAPTURE_MEDIA = 0x9207
        const val OC_IMAGE_EX = 0x9428
        const val OC_APP_MODE = 0x9435
        const val OC_VENDOR_CODES = 0x9439
        const val DPC_PROHIBIT = 0xD1A4

        const val RC_PARAMETER_NOT_SUPPORTED = 0x2006
        const val RC_PROP_NOT_SUPPORTED = 0x200A
        const val RC_INVALID_PROP_VALUE = 0x201C
        const val RC_OUT_OF_FOCUS = 0xA002
        const val RC_INVALID_STATUS = 0xA004
        const val RC_NOT_LIVE_VIEW = 0xA00B
        const val RC_BULB_BUSY = 0xA200
        const val RC_SILENT_RELEASE_BUSY = 0xA201
        private const val RC_WAIT_SECOND_RELEASE = 0xA207
        private val RETRY_RELEASE = setOf(Ptp.RC_DEVICE_BUSY, RC_INVALID_STATUS, RC_WAIT_SECOND_RELEASE)
        private const val NO_AF = 0xFFFFFFFF.toInt()

        private val MODES = mapOf(1 to "M", 2 to "P", 3 to "A", 4 to "S")

        private fun trim(v: Double) = if (v == Math.floor(v)) v.toInt().toString() else "%.1f".format(v)

        fun shutterNikon(v: Long): String? {
            if (v == 0xFFFFFFFFL) return "B"
            if (v == 0xFFFFFFFDL) return "T"
            if (v == 0xFFFFFFFEL) return "X" // flash sync speed
            val num = (v ushr 16).toInt()
            val den = (v and 0xFFFF).toInt()
            if (num == 0 || den == 0) return null
            return when {
                den == 1 -> "${num}\""
                num == 1 -> "1/$den"
                else -> trim(num.toDouble() / den) + "\""
            }
        }

        fun shutterStd(v: Long): String? {
            if (v == 0xFFFFFFFFL) return "B"
            if (v <= 0) return null
            val s = v / 10000.0
            return if (s >= 0.3) trim(s) + "\"" else "1/" + Math.round(1 / s)
        }

        private fun be16(d: ByteArray, o: Int) = ((d[o].toInt() and 0xFF) shl 8) or (d[o + 1].toInt() and 0xFF)

        private fun soi(d: ByteArray, o: Int) =
            o >= 0 && o + 2 < d.size && d[o] == 0xFF.toByte() && d[o + 1] == 0xD8.toByte() && d[o + 2] == 0xFF.toByte()

        /** Splits a 0x9203 / 0x9428 reply into header fields and the JPEG. */
        fun parse(d: ByteArray): Frame {
            val at = intArrayOf(384, 1024, 128, 512, 0).firstOrNull { soi(d, it) }
                ?: (0 until minOf(d.size - 2, 4096)).firstOrNull { soi(d, it) }
                ?: return Frame(d, -1, 0, 0, null, 0)
            var wholeW = 0
            var wholeH = 0
            var af: IntArray? = null
            var focus = 0
            when (at) {
                384 -> { // mtplvcap layout, big-endian
                    wholeW = be16(d, 12); wholeH = be16(d, 14)
                    af = intArrayOf(be16(d, 28), be16(d, 30), be16(d, 24), be16(d, 26))
                    focus = d[48].toInt()
                }
                1024 -> { // OpenZCine 0x9428 layout, big-endian
                    wholeW = be16(d, 16); wholeH = be16(d, 18)
                    if (d[44].toInt() > 0) af = intArrayOf(be16(d, 52), be16(d, 54), be16(d, 48), be16(d, 50))
                    focus = d[42].toInt()
                }
            }
            val sane = wholeW in 320..20000 && wholeH in 240..20000
            if (!sane) { wholeW = 0; wholeH = 0 }
            if (!sane || af == null || af[0] !in 0..wholeW || af[1] !in 0..wholeH || af[2] !in 1..wholeW || af[3] !in 1..wholeH) af = null
            return Frame(d, at, wholeW, wholeH, af, if (focus in 0..2) focus else 0)
        }
    }
}

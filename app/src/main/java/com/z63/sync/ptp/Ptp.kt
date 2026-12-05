package com.z63.sync.ptp

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** PTP (ISO 15740) and PTP/IP (CIPA DC-005) constants used by the app. */
object Ptp {
    // PTP/IP packet types
    const val PKT_INIT_CMD_REQ = 1
    const val PKT_INIT_CMD_ACK = 2
    const val PKT_INIT_EVT_REQ = 3
    const val PKT_INIT_EVT_ACK = 4
    const val PKT_INIT_FAIL = 5
    const val PKT_OP_REQ = 6
    const val PKT_OP_RESP = 7
    const val PKT_EVENT = 8
    const val PKT_START_DATA = 9
    const val PKT_DATA = 10
    const val PKT_CANCEL = 11
    const val PKT_END_DATA = 12
    const val PKT_PROBE_REQ = 13
    const val PKT_PROBE_RESP = 14

    const val PTPIP_PORT = 15740
    const val PTPIP_VERSION = 0x00010000

    // Data phase info in an Operation Request
    const val DATA_NONE_OR_IN = 1
    const val DATA_OUT = 2

    // Standard operations
    const val OC_GET_DEVICE_INFO = 0x1001
    const val OC_OPEN_SESSION = 0x1002
    const val OC_CLOSE_SESSION = 0x1003
    const val OC_GET_STORAGE_IDS = 0x1004
    const val OC_GET_STORAGE_INFO = 0x1005
    const val OC_GET_NUM_OBJECTS = 0x1006
    const val OC_GET_OBJECT_HANDLES = 0x1007
    const val OC_GET_OBJECT_INFO = 0x1008
    const val OC_GET_OBJECT = 0x1009
    const val OC_GET_THUMB = 0x100A
    const val OC_GET_DEVICE_PROP_DESC = 0x1014
    const val OC_GET_DEVICE_PROP_VALUE = 0x1015
    const val OC_GET_PARTIAL_OBJECT = 0x101B

    // Nikon vendor operations (libgphoto2 ptp.h naming)
    const val OC_NIKON_GET_VENDOR_PROP_CODES = 0x90CA
    const val OC_NIKON_CHECK_EVENT = 0x90C7
    const val OC_NIKON_GET_LARGE_THUMB = 0x90C4
    /** GetLssImage [handle, size code, 0]: a camera-made JPEG (3 = 2MP, 4 = 8MP). */
    const val OC_NIKON_GET_LSS_IMAGE = 0x9522
    const val OC_NIKON_DEVICE_READY = 0x90C8
    const val OC_NIKON_GET_OBJECT_SIZE = 0x9421
    const val OC_NIKON_GET_PARTIAL_OBJECT_EX = 0x9431
    const val OC_NIKON_CHANGE_APPLICATION_MODE = 0x9435
    const val OC_NIKON_GET_VENDOR_CODES = 0x9439
    const val OC_NIKON_END_TRANSFER = 0x9407
    const val OC_NIKON_PAIRING_START = 0x952B
    const val OC_NIKON_PAIRING_SUBMIT = 0x935A
    const val OC_NIKON_LIVE_VIEW_START = 0x9201
    const val OC_NIKON_LIVE_VIEW_END = 0x9202
    const val OC_NIKON_GET_LIVE_VIEW_IMAGE = 0x9203
    const val OC_SET_DEVICE_PROP_VALUE = 0x1016
    const val DPC_NIKON_APPLICATION_MODE = 0xD1F0

    // Responses
    const val RC_OK = 0x2001
    const val RC_GENERAL_ERROR = 0x2002
    const val RC_SESSION_NOT_OPEN = 0x2003
    const val RC_OPERATION_NOT_SUPPORTED = 0x2005
    const val RC_ACCESS_DENIED = 0x200F
    const val RC_INVALID_OBJECT_HANDLE = 0x2009
    const val RC_DEVICE_BUSY = 0x2019
    const val RC_INVALID_PARAMETER = 0x201D
    const val RC_SESSION_ALREADY_OPEN = 0x201E

    // Events
    const val EC_OBJECT_ADDED = 0x4002
    const val EC_OBJECT_REMOVED = 0x4003
    const val EC_STORE_ADDED = 0x4004
    const val EC_STORE_REMOVED = 0x4005
    const val EC_DEVICE_PROP_CHANGED = 0x4006
    const val EC_DEVICE_INFO_CHANGED = 0x4008
    const val EC_STORAGE_INFO_CHANGED = 0x400C
    const val EC_CAPTURE_COMPLETE = 0x400D
    const val EC_NIKON_OBJECT_ADDED_IN_SDRAM = 0xC101

    // Object formats
    const val OFC_ASSOCIATION = 0x3001
    const val OFC_EXIF_JPEG = 0x3801

    const val ALL_STORAGE = 0xFFFFFFFF.toInt()
    const val ROOT_ALL = 0xFFFFFFFF.toInt()

    fun opName(code: Int): String = "0x%04X".format(code)
}

class PtpException(val code: Int, msg: String) : Exception(msg)

/** Camera refused the PTP/IP identity (reason 1 = this GUID/name is not paired with the profile). */
class InitFailException(val reason: Int) : java.io.IOException(
    if (reason == 1) "相机拒绝本机身份 (InitFail 1)：此连接配置已绑定其他设备，请在相机上新建连接配置并重新配对"
    else "相机拒绝连接 (InitFail 0x%X)，请检查相机连接状态".format(reason)
)

/** Little-endian reader over a PTP dataset. */
class PtpReader(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
    private val b: ByteBuffer = ByteBuffer.wrap(bytes, offset, length).order(ByteOrder.LITTLE_ENDIAN)
    val remaining get() = b.remaining()
    fun u8(): Int = b.get().toInt() and 0xFF
    fun u16(): Int = b.short.toInt() and 0xFFFF
    fun u32(): Int = b.int
    fun u32L(): Long = b.int.toLong() and 0xFFFFFFFFL
    fun u64(): Long = b.long
    fun bytes(n: Int): ByteArray = ByteArray(n).also { b.get(it) }
    fun skip(n: Int) { b.position(b.position() + n) }

    /** PTP string: u8 char count (including the terminating NUL) then UTF-16LE. */
    fun str(): String {
        if (!b.hasRemaining()) return ""
        val n = u8()
        if (n == 0) return ""
        val chars = CharArray(n) { b.short.toInt().toChar() }
        return String(chars, 0, (n - 1).coerceAtLeast(0)).trimEnd('\u0000')
    }

    fun u16Array(): IntArray = IntArray(u32()) { u16() }
    fun u32Array(): IntArray = IntArray(u32()) { u32() }
}

/** Little-endian writer. */
class PtpWriter {
    private val out = ByteArrayOutputStream()
    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun u16(v: Int) = apply { u8(v); u8(v ushr 8) }
    fun u32(v: Int) = apply { u16(v); u16(v ushr 16) }
    fun u64(v: Long) = apply { u32(v.toInt()); u32((v ushr 32).toInt()) }
    fun bytes(v: ByteArray) = apply { out.write(v) }

    /** NUL-terminated UTF-16LE, as used in PTP/IP init packets. */
    fun utf16z(s: String) = apply { s.forEach { u16(it.code) }; u16(0) }

    fun str(s: String) = apply {
        if (s.isEmpty()) { u8(0) } else { u8(s.length + 1); s.forEach { u16(it.code) }; u16(0) }
    }

    fun toByteArray(): ByteArray = out.toByteArray()
    val size get() = out.size()
}

data class DeviceInfo(
    val standardVersion: Int,
    val vendorExtensionId: Int,
    val vendorExtensionDesc: String,
    val operations: Set<Int>,
    val events: Set<Int>,
    val manufacturer: String,
    val model: String,
    val deviceVersion: String,
    val serial: String,
    /** Device properties the camera lists (Nikon includes its vendor properties here). */
    val props: Set<Int> = emptySet(),
) {
    companion object {
        fun parse(d: ByteArray): DeviceInfo {
            val r = PtpReader(d)
            val std = r.u16()
            val vid = r.u32()
            r.u16() // vendor extension version
            val vdesc = r.str()
            r.u16() // functional mode
            val ops = r.u16Array().toSet()
            val evs = r.u16Array().toSet()
            val props = r.u16Array().toSet()
            r.u16Array() // capture formats
            r.u16Array() // image formats
            val manu = r.str()
            val model = r.str()
            val ver = r.str()
            val serial = r.str()
            return DeviceInfo(std, vid, vdesc, ops, evs, manu, model, ver, serial, props)
        }
    }
}

data class ObjectInfo(
    val handle: Int,
    val storageId: Int,
    val format: Int,
    val compressedSize: Long,
    val thumbFormat: Int,
    val thumbSize: Long,
    val width: Int,
    val height: Int,
    val parent: Int,
    val associationType: Int,
    val fileName: String,
    val captureDate: String,
    val modificationDate: String,
) {
    val isFolder get() = format == Ptp.OFC_ASSOCIATION

    /** Size field saturates at 0xFFFFFFFF for files >= 4 GiB; caller must query the 64-bit size. */
    val sizeUnknown get() = compressedSize == 0xFFFFFFFFL

    companion object {
        fun parse(handle: Int, d: ByteArray): ObjectInfo {
            val r = PtpReader(d)
            val storage = r.u32()
            val fmt = r.u16()
            r.u16() // protection
            val size = r.u32L()
            val tfmt = r.u16()
            val tsize = r.u32L()
            r.u32(); r.u32() // thumb w/h
            val w = r.u32()
            val h = r.u32()
            r.u32() // bit depth
            val parent = r.u32()
            val assocType = r.u16()
            r.u32() // association desc
            r.u32() // sequence number
            val name = r.str()
            val cap = r.str()
            val mod = r.str()
            return ObjectInfo(handle, storage, fmt, size, tfmt, tsize, w, h, parent, assocType, name, cap, mod)
        }
    }
}

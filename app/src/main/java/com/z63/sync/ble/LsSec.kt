package com.z63.sync.ble

import com.nikon.LsSec.jniLsSec
import com.z63.sync.sync.LogBook

/**
 * Nikon's LSS crypto (libLsSec-jni.so from SnapBridge): the 4-stage challenge used on BLE and on
 * the Bluetooth Classic link, the session key, and the cipher for CONNECTION_CONFIGURATION.
 *
 * Byte arrays go to the library exactly as they appear in the frames (SnapBridge puts them in with
 * ByteBuffer.put). The native state is global, so calls are serialized and each link keeps a
 * [Snapshot] of its post-authentication state to restore before decrypting.
 */
class LsSec private constructor(private val n: jniLsSec) {

    /** Last non-zero native return code, for the log. */
    @Volatile var lastError = 0

    fun init(seed: Int = System.currentTimeMillis().toInt()): Int = synchronized(LOCK) { n.init(seed, false) }

    /** Our 8-byte nonce for stage 1. */
    fun stage1(): ByteArray = synchronized(LOCK) {
        val out = ByteArray(8)
        val rc = n.Stage1st(out)
        if (rc != 0) throw java.io.IOException("LsSec Stage1st 失败 0x%X".format(rc))
        out
    }

    /** Stage-3 MAC from the camera's stage 2; null when the camera's own MAC does not verify. */
    fun stage3(camNonce: ByteArray, ourNonce: ByteArray, camDeviceId: ByteArray): ByteArray? = synchronized(LOCK) {
        val out = ByteArray(8)
        val rc = n.Stage3rd(camNonce, ourNonce, camDeviceId, out)
        if (rc != 0) { lastError = rc; null } else out
    }

    /** Session key from the stage-4 device id and ours; true on success. */
    fun generateKey(camDeviceId: ByteArray, ourDeviceId: ByteArray): Boolean = synchronized(LOCK) {
        val rc = n.GenerateKey(camDeviceId, ourDeviceId, false)
        if (rc != 0) lastError = rc
        rc == 0
    }

    fun decipher(data: ByteArray): ByteArray = synchronized(LOCK) {
        val out = ByteArray(data.size)
        n.Decipher(data, out, data.size.toChar(), false) // SnapBridge ignores the return code too
        out
    }

    /** Post-authentication cipher state (Blowfish P-array and S-boxes plus chaining bytes). */
    class Snapshot internal constructor(
        val a: ByteArray, val b: ByteArray, val c: ByteArray, val d: ByteArray,
        val e: LongArray, val f: LongArray, val g: IntArray,
    )

    fun snapshot(): Snapshot = synchronized(LOCK) {
        val s = Snapshot(ByteArray(8), ByteArray(8), ByteArray(8), ByteArray(40), LongArray(18), LongArray(1024), IntArray(1))
        n.GetContextData(s.a, s.b, s.c, s.d, s.e, s.f, s.g, false)
        s
    }

    fun restore(s: Snapshot) {
        synchronized(LOCK) { n.SetContextData(s.a, s.b, s.c, s.d, s.e, s.f, s.g[0], false) }
    }

    companion object {
        private val LOCK = Any()

        /** Loads the native library; null (and a log line) if this build or ABI lacks it. */
        fun load(): LsSec? = runCatching { LsSec(jniLsSec()) }
            .onFailure { LogBook.w("lssec", "无法加载 libLsSec", it) }
            .getOrNull()

        /** Startup check that the library loads and runs on this phone. */
        fun probe(): String {
            val s = load() ?: return "未加载"
            return runCatching { s.init(); s.stage1(); "可用" }.getOrElse { "异常：${it.message}" }
        }

        fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }
}

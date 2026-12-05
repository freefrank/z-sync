package com.z63.sync.ble

import java.io.IOException
import java.security.SecureRandom

/**
 * Nikon's LSS crypto, phone side: the 4-stage challenge used on BLE and on the Bluetooth Classic
 * link, the session key, and the cipher for CONNECTION_CONFIGURATION.
 *
 * A pure-Kotlin rewrite of SnapBridge's libLsSec-jni.so, written from its disassembly and checked
 * against golden vectors captured from that library (see LsSecTest). The challenge MAC (Blowfish
 * key FF FF AA 55 11 22 33 00, chaining value 01..08, eight 8-byte salts) was first published by
 * furble (github.com/gkoh/furble, NikonSmart.cpp) and nsg (github.com/hurui200320/nsg,
 * NikonPairingEngine.kt); the session key and the credential cipher are from the disassembly.
 *
 *  - mac(x): Blowfish-CBC over x with that fixed key and chaining value, last block is the result.
 *  - Stage 1: our 8-byte nonce (two 31-bit big-endian words, like the library's two rand() calls).
 *  - Stage 2 check: the camera's MAC must equal mac(salt[i] + camNonce + ourNonce) for some i < 8.
 *  - Stage 3: our MAC is mac(salt[i] + ourNonce + camNonce).
 *  - Session key: mac(camId + ourId + ctx), ctx = i, camNonce[1..3], ourNonce[0..3].
 *  - Decipher: Blowfish-CBC decryption with the session key and a zero IV; each call starts over.
 *
 * Byte arrays are used exactly as they appear in the frames. Each instance holds its own state;
 * the methods are synchronized so one instance can be shared between coroutines.
 */
class LsSec(private val random: java.util.Random = SecureRandom()) {

    /** Last non-zero return code, in the library's numbering, for the log. */
    @Volatile var lastError = 0

    private var state = 0
    private val ctx = ByteArray(8)
    private var cipher: Blowfish? = null

    @Synchronized fun init(): Int {
        state = STATE_READY
        ctx.fill(0)
        cipher = null
        sessionKey = null
        lastError = 0
        return 0
    }

    /** Our 8-byte nonce for stage 1. */
    @Synchronized fun stage1(): ByteArray {
        if (state != STATE_READY) throw IOException("LsSec Stage1st 失败 0x%X".format(fail(ERR_STATE)))
        val out = ByteArray(8)
        putBe(out, 0, random.nextInt() ushr 1)
        putBe(out, 4, random.nextInt() ushr 1)
        state = STATE_SENT
        return out
    }

    /** Stage-3 MAC from the camera's stage 2; null when the camera's own MAC does not verify. */
    @Synchronized fun stage3(camNonce: ByteArray, ourNonce: ByteArray, camMac: ByteArray): ByteArray? {
        require(camNonce.size == 8 && ourNonce.size == 8 && camMac.size == 8)
        if (state != STATE_SENT) { fail(ERR_STATE); return null }
        val salt = SALTS.indexOfFirst { mac(it, camNonce, ourNonce).contentEquals(camMac) }
        if (salt < 0) { fail(ERR_MAC); return null } // state stays: another stage 2 may still verify
        camNonce.copyInto(ctx, 0, 0, 4)
        ourNonce.copyInto(ctx, 4, 0, 4)
        ctx[0] = salt.toByte()
        state = STATE_VERIFIED
        return mac(SALTS[salt], ourNonce, camNonce)
    }

    /** Session key from the stage-4 camera id and ours; true on success. */
    @Synchronized fun generateKey(camDeviceId: ByteArray, ourDeviceId: ByteArray): Boolean {
        require(camDeviceId.size == 8 && ourDeviceId.size == 8)
        if (state != STATE_VERIFIED) { fail(ERR_STATE); return false }
        val key = mac(camDeviceId, ourDeviceId, ctx)
        sessionKey = key
        cipher = Blowfish(key)
        state = STATE_KEYED
        return true
    }

    /** For tests: the session key from [generateKey], and the 8-byte context it was derived from. */
    internal var sessionKey: ByteArray? = null
        private set
    internal val context: ByteArray get() = ctx.copyOf()

    /**
     * CBC-decrypts [data] with the session key. Like the library, a wrong state or a length that is
     * not a multiple of 8 leaves the output all zeros (and sets [lastError]).
     */
    @Synchronized fun decipher(data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        val bf = cipher
        if (state != STATE_KEYED || bf == null) { fail(ERR_STATE); return out }
        if (data.size % 8 != 0) { fail(ERR_LENGTH); return out }
        val lr = IntArray(2)
        var prevL = 0
        var prevR = 0
        for (off in data.indices step 8) {
            val cl = getBe(data, off)
            val cr = getBe(data, off + 4)
            lr[0] = cl; lr[1] = cr
            bf.decrypt(lr)
            putBe(out, off, lr[0] xor prevL)
            putBe(out, off + 4, lr[1] xor prevR)
            prevL = cl; prevR = cr
        }
        return out
    }

    /** Post-authentication state, to put back before decrypting if the instance was reused. */
    class Snapshot internal constructor(internal val state: Int, internal val ctx: ByteArray, internal val cipher: Blowfish?)

    @Synchronized fun snapshot(): Snapshot = Snapshot(state, ctx.copyOf(), cipher)

    @Synchronized fun restore(s: Snapshot) {
        state = s.state
        s.ctx.copyInto(ctx)
        cipher = s.cipher
    }

    private fun fail(code: Int): Int { lastError = code; return code }

    companion object {
        // State and return codes as in libLsSec, so log lines keep their meaning.
        private const val STATE_READY = 1
        private const val STATE_SENT = 3
        private const val STATE_VERIFIED = 5
        private const val STATE_KEYED = 6
        const val ERR_STATE = -103 // 0xFFFFFF99: call out of order
        const val ERR_MAC = -102 // 0xFFFFFF9A: the camera's MAC matches no salt
        const val ERR_LENGTH = -100 // 0xFFFFFF9C: cipher length not a multiple of 8

        private val MAC_KEY = Blowfish(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xAA.toByte(), 0x55, 0x11, 0x22, 0x33, 0x00))
        private const val MAC_IV_L = 0x01020304
        private const val MAC_IV_R = 0x05060708

        private val SALTS = listOf(
            "704066e40433d552", "ed4b8fac15f7e47b", "24471f118b5ea1fc", "05960c312b8c7f41",
            "fda588c1eba8b1f3", "991660561bd3d550", "cd32687fa9e28a30", "2a8fe834dec7ebf4",
        ).map { h -> ByteArray(8) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() } }

        /** Blowfish-CBC MAC of the concatenated 8-byte blocks. */
        internal fun mac(vararg blocks: ByteArray): ByteArray {
            val lr = intArrayOf(MAC_IV_L, MAC_IV_R)
            for (b in blocks) {
                require(b.size == 8)
                lr[0] = lr[0] xor getBe(b, 0)
                lr[1] = lr[1] xor getBe(b, 4)
                MAC_KEY.encrypt(lr)
            }
            return ByteArray(8).also { putBe(it, 0, lr[0]); putBe(it, 4, lr[1]) }
        }

        private fun getBe(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF shl 24) or (b[off + 1].toInt() and 0xFF shl 16) or
                (b[off + 2].toInt() and 0xFF shl 8) or (b[off + 3].toInt() and 0xFF)

        private fun putBe(b: ByteArray, off: Int, v: Int) {
            b[off] = (v ushr 24).toByte()
            b[off + 1] = (v ushr 16).toByte()
            b[off + 2] = (v ushr 8).toByte()
            b[off + 3] = v.toByte()
        }

        fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }
}

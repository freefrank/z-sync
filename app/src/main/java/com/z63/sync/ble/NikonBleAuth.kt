package com.z63.sync.ble

import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Nikon "connect to smart device" BLE pairing handshake (4 stages on characteristic 0x2000).
 *
 * Reimplemented from the open-source furble (gkoh/furble, NikonSmart.cpp) and nsg
 * (hurui200320/nsg, doc/nikon-z-gps.md), verified there on Z50II / Z8 / Z6III:
 * standard Blowfish with a fixed key, a CBC-MAC-like chain over 32-bit words, and 8 fixed salts.
 *
 * Message layout (17 bytes): stage u8 | timestamp u64 LE | device u32 LE | nonce u32 LE.
 * The hash works on big-endian views of the same bytes.
 */
class NikonBleAuth(private val ourTimestamp: Long, private val device: Int, private val nonce: Int) {

    data class Msg(val stage: Int, val timestamp: Long, val device: Int, val nonce: Int, val raw: ByteArray) {
        /** Stage 4 carries the camera serial as ASCII in the last 8 bytes. */
        val serial: String get() = String(raw, 9, 8, Charsets.US_ASCII).trimEnd('\u0000', ' ')

        fun bytes(): ByteArray = ByteBuffer.allocate(17).order(ByteOrder.LITTLE_ENDIAN)
            .put(stage.toByte()).putLong(timestamp).putInt(device).putInt(nonce).array()

        companion object {
            fun parse(b: ByteArray): Msg {
                require(b.size >= 17) { "配对消息长度 ${b.size}" }
                val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
                return Msg(bb.get().toInt() and 0xFF, bb.long, bb.int, bb.int, b.copyOf(17))
            }
        }
    }

    private val cipher: Cipher = Cipher.getInstance("Blowfish/ECB/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(KEY, "Blowfish"))
    }

    private var stage2Timestamp = 0L
    var serial: String? = null; private set

    fun stage1(): ByteArray = Msg(1, ourTimestamp, device, nonce, ByteArray(17)).bytes()

    /** Validates the camera's stage 2 and returns our stage 3, or null if no salt matches. */
    fun onStage2(raw: ByteArray): ByteArray? {
        val m = Msg.parse(raw)
        if (m.stage != 2) return null
        val camH = be(raw, 5)
        val camL = be(raw, 1)
        val ours = Msg(1, ourTimestamp, 0, 0, ByteArray(17)).bytes()
        val ourH = be(ours, 5)
        val ourL = be(ours, 1)
        val wantDev = be(raw, 9)
        val wantNonce = be(raw, 13)
        val salt = SALT.indexOfFirst { s ->
            val h = hash(intArrayOf(s[0], s[1], camH, camL, ourH, ourL))
            h[0] == wantDev && h[1] == wantNonce
        }
        if (salt < 0) return null
        stage2Timestamp = m.timestamp
        val r = hash(intArrayOf(SALT[salt][0], SALT[salt][1], ourH, ourL, camH, camL))
        val out = ByteBuffer.allocate(17).order(ByteOrder.LITTLE_ENDIAN).put(3).putLong(ourTimestamp).array()
        putBe(out, 9, r[0])
        putBe(out, 13, r[1])
        return out
    }

    /** Stage 4 must echo the stage-2 timestamp; carries the camera serial. */
    fun onStage4(raw: ByteArray): Boolean {
        val m = Msg.parse(raw)
        if (m.stage != 4 || m.timestamp != stage2Timestamp) return false
        serial = m.serial
        return true
    }

    /** CBC-MAC style chain: IV (0x01020304, 0x05060708), one Blowfish block per word pair. */
    fun hash(words: IntArray): IntArray {
        var left = 0x01020304
        var right = 0x05060708
        val block = ByteArray(8)
        var i = 0
        while (i < words.size) {
            putBe(block, 0, words[i] xor left)
            putBe(block, 4, words[i + 1] xor right)
            val enc = cipher.doFinal(block)
            left = be(enc, 0)
            right = be(enc, 4)
            i += 2
        }
        return intArrayOf(left, right)
    }

    companion object {
        val KEY = byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xaa.toByte(), 0x55, 0x11, 0x22, 0x33, 0x00)
        val SALT = arrayOf(
            intArrayOf(0x704066e4, 0x0433d552),
            intArrayOf(0xed4b8fac.toInt(), 0x15f7e47b),
            intArrayOf(0x24471f11, 0x8b5ea1fc.toInt()),
            intArrayOf(0x05960c31, 0x2b8c7f41),
            intArrayOf(0xfda588c1.toInt(), 0xeba8b1f3.toInt()),
            intArrayOf(0x99166056.toInt(), 0x1bd3d550),
            intArrayOf(0xcd32687f.toInt(), 0xa9e28a30.toInt()),
            intArrayOf(0x2a8fe834, 0xdec7ebf4.toInt()),
        )

        fun be(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

        fun putBe(b: ByteArray, off: Int, v: Int) {
            b[off] = (v ushr 24).toByte(); b[off + 1] = (v ushr 16).toByte()
            b[off + 2] = (v ushr 8).toByte(); b[off + 3] = v.toByte()
        }

        /** New identity: device id's low byte must be 0x01. */
        fun newIdentity(rnd: java.util.Random = java.security.SecureRandom()): Triple<Long, Int, Int> {
            val device = (rnd.nextInt() and 0xFFFFFF00.toInt()) or 0x01
            return Triple(rnd.nextLong(), device, rnd.nextInt())
        }
    }
}

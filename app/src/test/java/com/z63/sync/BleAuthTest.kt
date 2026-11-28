package com.z63.sync

import com.z63.sync.ble.NikonBleAuth
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class BleAuthTest {
    /** Standard Blowfish known-answer vector (Schneier): key 0x00..00, pt 0x00..00. */
    @Test fun blowfishKnownAnswer() {
        val c = Cipher.getInstance("Blowfish/ECB/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ByteArray(8), "Blowfish"))
        val ct = c.doFinal(ByteArray(8))
        assertEquals("4ef997456198dd78", ct.joinToString("") { "%02x".format(it) })
    }

    /** Plays the camera side with a chosen salt and checks both directions of the handshake. */
    @Test fun handshakeRoundTrip() {
        val (ts, dev, nonce) = NikonBleAuth.newIdentity(java.util.Random(42))
        assertEquals(1, dev and 0xFF)
        val app = NikonBleAuth(ts, dev, nonce)
        val s1 = app.stage1()
        assertEquals(17, s1.size)
        assertEquals(1, s1[0].toInt())

        val camTs = 0x1122334455667788L
        val camTsBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(camTs).array()
        val be = { b: ByteArray, o: Int -> NikonBleAuth.be(b, o) }
        val camH = be(camTsBytes, 4); val camL = be(camTsBytes, 0)
        val ourH = be(s1, 5); val ourL = be(s1, 1)
        val salt = NikonBleAuth.SALT[5]
        val h = app.hash(intArrayOf(salt[0], salt[1], camH, camL, ourH, ourL))
        val s2 = ByteBuffer.allocate(17).order(ByteOrder.LITTLE_ENDIAN).put(2).putLong(camTs).array()
        NikonBleAuth.putBe(s2, 9, h[0]); NikonBleAuth.putBe(s2, 13, h[1])

        val s3 = app.onStage2(s2)
        assertNotNull(s3)
        s3!!
        assertEquals(3, s3[0].toInt())
        assertArrayEquals(s1.copyOfRange(1, 9), s3.copyOfRange(1, 9))
        // What the camera expects back: hash(salt, ours, cam).
        val expect = app.hash(intArrayOf(salt[0], salt[1], ourH, ourL, camH, camL))
        assertEquals(expect[0], be(s3, 9))
        assertEquals(expect[1], be(s3, 13))

        val s4 = ByteBuffer.allocate(17).order(ByteOrder.LITTLE_ENDIAN).put(4).putLong(camTs)
            .put("3000123\u0000".toByteArray()).array()
        assertTrue(app.onStage4(s4))
        assertEquals("3000123", app.serial)
    }

    @Test fun rejectsForgedStage2() {
        val app = NikonBleAuth(1L, 0x01, 2)
        val s2 = ByteArray(17).also { it[0] = 2; it[9] = 5 }
        assertNull(app.onStage2(s2))
    }
}

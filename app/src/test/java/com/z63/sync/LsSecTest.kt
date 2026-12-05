package com.z63.sync

import com.z63.sync.ble.Blowfish
import com.z63.sync.ble.LsSec
import com.z63.sync.ble.LsSec.Companion.hex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** LsSec against golden vectors captured from Nikon's libLsSec-jni.so (src/test/resources). */
class LsSecTest {

    private val golden: Map<String, Map<String, String>> by lazy {
        val text = javaClass.classLoader!!.getResourceAsStream("lssec-golden.txt")!!.bufferedReader().readText()
        text.lines().filter { it.isNotBlank() && !it.startsWith("#") }.associate { line ->
            val parts = line.trim().split(" ")
            parts[0] to parts.drop(1).associate { it.substringBefore('=') to it.substringAfter('=') }
        }
    }

    private fun g(tag: String) = golden[tag] ?: error("no golden line $tag")
    private fun String.unhex() = ByteArray(length / 2) { substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun Map<String, String>.b(key: String) = getValue(key).unhex()

    /** A fresh instance past stage 1, as the app has it when stage 2 arrives. */
    private fun afterStage1(): LsSec = LsSec(java.util.Random(1)).apply { init(); stage1() }

    @Test fun blowfishKnownAnswers() {
        // Schneier's published vectors.
        fun enc(key: String, pt: String): String {
            val lr = intArrayOf(pt.substring(0, 8).toLong(16).toInt(), pt.substring(8).toLong(16).toInt())
            Blowfish(key.unhex()).encrypt(lr)
            return "%08x%08x".format(lr[0], lr[1])
        }
        assertEquals("4ef997456198dd78", enc("0000000000000000", "0000000000000000"))
        assertEquals("51866fd5b85ecb8a", enc("ffffffffffffffff", "ffffffffffffffff"))
        assertEquals("7d856f9a613063f2", enc("3000000000000000", "1000000000000001"))
        // And the JDK's Blowfish for odd key lengths, both directions.
        val rnd = java.util.Random(7)
        for (len in listOf(1, 5, 8, 16, 33, 56)) {
            val key = ByteArray(len).also(rnd::nextBytes)
            val block = ByteArray(8).also(rnd::nextBytes)
            val jdk = Cipher.getInstance("Blowfish/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "Blowfish")) }.doFinal(block)
            val bf = Blowfish(key)
            val lr = intArrayOf(java.nio.ByteBuffer.wrap(block).int, java.nio.ByteBuffer.wrap(block, 4, 4).int)
            bf.encrypt(lr)
            assertEquals(jdk.hex(), "%08x%08x".format(lr[0], lr[1]))
            bf.decrypt(lr)
            assertEquals(block.hex(), "%08x%08x".format(lr[0], lr[1]))
        }
    }

    @Test fun challengeKeyAndCipherMatchLibrary() {
        val cases = golden.keys.filter { it.matches(Regex("case\\d+\\.stage2")) }.map { it.substringBefore('.') }
        assertTrue(cases.size >= 12)
        val salts = mutableSetOf<String>()
        for (c in cases) {
            val s1 = g("$c.stage1")
            val s2 = g("$c.stage2")
            salts += s2.getValue("salt")
            val sec = afterStage1()
            val mac3 = sec.stage3(s2.b("camNonce"), s1.b("ourNonce"), s2.b("camMac"))
            assertEquals(c, g("$c.stage3").getValue("mac3"), mac3?.hex())
            assertEquals(c, g("$c.afterStage3.ctx").getValue("a"), sec.context.hex())
            val k = g("$c.genkey")
            assertTrue(c, sec.generateKey(k.b("serial"), k.b("devId")))
            val ctx = g("$c.afterKey.ctx")
            assertEquals(c, ctx.getValue("b"), sec.sessionKey?.hex())
            assertEquals(c, ctx.getValue("a"), sec.context.hex())
            val ci = g("$c.cipher")
            assertEquals(c, ci.getValue("ssidPt"), sec.decipher(ci.b("ssidCt")).hex())
            assertEquals(c, ci.getValue("ssid"), ci.getValue("ssidPt"))
            assertEquals(c, ci.getValue("passPt"), sec.decipher(ci.b("passCt")).hex())
            val blob = g("$c.decblob")
            assertEquals(c, blob.getValue("pt"), sec.decipher(blob.b("ct")).hex())
            assertEquals(0, sec.lastError)
        }
        assertEquals("all eight salts covered", (0..7).map { "$it" }.toSet(), salts)
    }

    @Test fun highBitNoncesMatchLibrary() {
        for (i in 0..7) {
            val v = g("hibit$i")
            val sec = afterStage1()
            assertEquals(v.getValue("mac3"), sec.stage3(v.b("camNonce"), v.b("ourNonce"), v.b("camMac"))?.hex())
            assertTrue(sec.generateKey(v.b("serial"), v.b("devId")))
            val ctx = g("hibit$i.ctx")
            assertEquals(ctx.getValue("a"), sec.context.hex())
            assertEquals(ctx.getValue("b"), sec.sessionKey?.hex())
            assertEquals(v.getValue("pt"), sec.decipher(v.b("ct")).hex())
        }
    }

    @Test fun errorsMatchLibrary() {
        val bad = g("neg.badmac")
        val sec = afterStage1()
        assertNull(sec.stage3(bad.b("camNonce"), bad.b("ourNonce"), bad.b("camMac")))
        assertEquals(bad.getValue("rc").toInt(), sec.lastError)
        assertFalse(sec.generateKey(ByteArray(8), ByteArray(8)))
        assertEquals(g("neg.genkeyAfterBadMac").getValue("rc").toInt(), sec.lastError)

        val fresh = LsSec().apply { init() }
        assertNull(fresh.stage3(bad.b("camNonce"), bad.b("ourNonce"), bad.b("camMac")))
        assertEquals(g("neg.stage3WithoutStage1").getValue("rc").toInt(), fresh.lastError)
        val noKey = g("neg.decipherNoKey")
        assertEquals(noKey.getValue("out"), fresh.decipher(ByteArray(16) { (it + 1).toByte() }).hex())
        assertEquals(noKey.getValue("rc").toInt(), fresh.lastError)
        assertFalse(fresh.generateKey(ByteArray(8), ByteArray(8)))
        assertEquals(g("neg.genkeyNoAuth").getValue("rc").toInt(), fresh.lastError)

        val twice = afterStage1()
        try {
            twice.stage1()
            fail("second stage1 must fail")
        } catch (_: IOException) {
        }
        assertEquals(g("neg.stage1Twice").getValue("rc").toInt(), twice.lastError)
    }

    @Test fun cipherEdgesAndSnapshotMatchLibrary() {
        val f = g("flow")
        val sec = afterStage1()
        assertEquals(f.getValue("mac3"), sec.stage3(f.b("camNonce"), f.b("ourNonce"), f.b("camMac"))?.hex())
        assertTrue(sec.generateKey(f.b("serial"), f.b("devId")))
        assertEquals(g("flow.afterKey.ctx").getValue("b"), sec.sessionKey?.hex())

        val odd = g("flow.decipherOdd")
        assertEquals(odd.getValue("out"), sec.decipher(ByteArray(12) { (it + 1).toByte() }).hex())
        assertEquals(odd.getValue("rc").toInt(), sec.lastError)
        sec.lastError = 0
        assertEquals(0, sec.decipher(ByteArray(0)).size)
        assertEquals(0, sec.lastError)

        val twice = g("flow.decipherTwice")
        assertEquals(twice.getValue("p1"), sec.decipher(twice.b("ct")).hex())
        assertEquals(twice.getValue("p2"), sec.decipher(twice.b("ct")).hex()) // IV is not chained across calls

        val snap = sec.snapshot()
        assertFalse(sec.generateKey(f.b("serial"), f.b("devId")))
        assertEquals(g("flow.genkeyAgain").getValue("rc").toInt(), sec.lastError)
        sec.init()
        sec.restore(snap)
        assertEquals(g("flow.restore").getValue("p3"), sec.decipher(twice.b("ct")).hex())
    }

    @Test fun stage1LooksLikeTheLibrarys() {
        // The library's nonce is two rand() words (0..2^31-1, big-endian); ours keeps that shape.
        val all = (1..200).map { afterStage1Random(it) }
        assertTrue(all.all { it.size == 8 && it[0] >= 0 && it[4] >= 0 })
        assertEquals(200, all.map { it.hex() }.toSet().size)
        for ((tag, v) in golden) if (tag.endsWith(".stage1")) {
            val n = v.b("ourNonce")
            assertTrue(tag, n[0] >= 0 && n[4] >= 0)
        }
    }

    private fun afterStage1Random(seed: Int) = LsSec(java.util.Random(seed.toLong())).run { init(); stage1() }
}

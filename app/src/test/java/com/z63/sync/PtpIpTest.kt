package com.z63.sync

import com.z63.sync.ptp.InitFailException
import com.z63.sync.ptp.Ptp
import com.z63.sync.ptp.PtpIpClient
import com.z63.sync.sync.CameraSession
import com.z63.sync.sync.Downloader
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.random.Random

class PtpIpTest {
    private val guid = ByteArray(16) { it.toByte() }
    private var cam: FakeCamera? = null

    @After fun tearDown() { cam?.close() }

    private fun camera(vararg objs: Pair<Int, FakeCamera.Obj>, cfg: FakeCamera.() -> Unit = {}): FakeCamera =
        FakeCamera(linkedMapOf(*objs)).apply(cfg).also { cam = it }

    /** Open a session against the fake camera's port. */
    private fun session(c: FakeCamera, onEvent: (PtpIpClient.Event) -> Unit = {}, onClosed: (Throwable?) -> Unit = {}): CameraSession =
        runBlocking {
            CameraSession.open(
                "127.0.0.1", SocketFactory.getDefault(), guid, "test",
                onEvent = onEvent, onClosed = onClosed, attempts = 1, port = c.port,
            )
        }

    @Test fun handshakeListAndDownload() {
        val data = Random(1).nextBytes(3_500_000)
        val c = camera(0x10001 to FakeCamera.Obj("DSC_0001.JPG", data))
        val s = session(c)
        assertEquals("Z 6_3", s.info.model)
        assertEquals("3000123", s.cameraId)
        assertFalse(s.restricted)
        val handles = runBlocking { s.listHandles() }
        assertArrayEquals(intArrayOf(0x10001), handles)
        val oi = runBlocking { s.objectInfo(0x10001) }!!
        assertEquals("DSC_0001.JPG", oi.fileName)
        assertEquals(data.size.toLong(), oi.compressedSize)
        val out = ByteArrayOutputStream()
        var last = 0L
        runBlocking { Downloader(s.client).download(oi.handle, 0, oi.compressedSize, out) { last = it } }
        assertEquals(data.size.toLong(), last)
        assertArrayEquals(data, out.toByteArray())
        // GetDeviceInfo is sent before OpenSession, like SnapBridge.
        assertEquals(Ptp.OC_GET_DEVICE_INFO, c.opLog[0])
        assertEquals(Ptp.OC_OPEN_SESSION, c.opLog[1])
        s.close()
    }

    @Test fun fallsBackToPartialObjectEx() {
        val data = Random(2).nextBytes(1_200_000)
        val c = camera(1 to FakeCamera.Obj("DSC_0002.NEF", data)) { deny101B = true }
        val s = session(c)
        val out = ByteArrayOutputStream()
        runBlocking { Downloader(s.client, useEx = s.useEx).download(1, 0, data.size.toLong(), out) {} }
        assertArrayEquals(data, out.toByteArray())
        assertTrue(Ptp.OC_NIKON_GET_PARTIAL_OBJECT_EX in c.opLog)
        assertTrue(s.useEx.get())
    }

    @Test fun resumesAfterMidFileDrop() {
        val data = Random(3).nextBytes(3_000_000)
        val c = camera(1 to FakeCamera.Obj("DSC_0003.JPG", data)) { dropAfterBytes = 1_500_000 }
        val s1 = session(c)
        val out = ByteArrayOutputStream()
        var written = 0L
        try {
            runBlocking { Downloader(s1.client).download(1, 0, data.size.toLong(), out) { written = it } }
            fail("expected drop")
        } catch (_: Exception) {
        }
        assertTrue(written in 1..1_500_000)
        assertEquals(written, out.size().toLong())
        Thread.sleep(200)
        val s2 = session(c)
        runBlocking { Downloader(s2.client).download(1, written, data.size.toLong(), out) { written = it } }
        assertArrayEquals(data, out.toByteArray())
    }

    @Test fun restrictedProfilePairsThenOpens() {
        val c = camera(1 to FakeCamera.Obj("DSC_0004.JPG", ByteArray(10))) { restricted = true }
        val s = session(c)
        assertTrue(s.restricted)
        assertEquals("4719", s.startPairing())
        s.confirmPairing()
        assertTrue(c.paired)
        s.close()
        Thread.sleep(200) // the fake camera frees its single command slot asynchronously
        val s2 = session(c)
        assertFalse(s2.restricted)
        assertEquals(1, runBlocking { s2.listHandles() }.size)
    }

    @Test fun retriesBusyObjectInfo() {
        val c = camera(1 to FakeCamera.Obj("DSC_0005.JPG", ByteArray(10))) { busyInfoCount = 3 }
        val s = session(c)
        assertEquals("DSC_0005.JPG", runBlocking { s.objectInfo(1) }?.fileName)
    }

    @Test fun initFailIsReported() {
        val c = camera { initFailReason = 1 }
        try {
            session(c)
            fail("expected InitFail")
        } catch (e: InitFailException) {
            assertEquals(1, e.reason)
        }
    }

    @Test fun refusedParallelLinkKeepsPrimary() {
        val data = Random(4).nextBytes(200_000)
        val c = camera(1 to FakeCamera.Obj("DSC_0006.JPG", data)) { maxCommandConnections = 1 }
        val s = session(c)
        try {
            session(c)
            fail("second link should be refused")
        } catch (_: InitFailException) {
        }
        val out = ByteArrayOutputStream()
        runBlocking { Downloader(s.client).download(1, 0, data.size.toLong(), out) {} }
        assertArrayEquals(data, out.toByteArray())
    }

    @Test fun parallelLinksWhenAllowed() {
        val c = camera(1 to FakeCamera.Obj("A.JPG", ByteArray(5))) { maxCommandConnections = 3 }
        val s1 = session(c)
        val s2 = session(c)
        assertEquals(1, runBlocking { s1.listHandles() }.size)
        assertEquals(1, runBlocking { s2.listHandles() }.size)
    }

    @Test fun deliversObjectAddedEvent() {
        val c = camera(1 to FakeCamera.Obj("A.JPG", ByteArray(5)))
        val got = CountDownLatch(1)
        var handle = 0
        session(c, onEvent = { e -> if (e.code == Ptp.EC_OBJECT_ADDED) { handle = e.params[0]; got.countDown() } })
        Thread.sleep(100)
        c.emitObjectAdded(0x77)
        assertTrue(got.await(3, TimeUnit.SECONDS))
        assertEquals(0x77, handle)
    }

    @Test fun reportsLostConnection() {
        val c = camera(1 to FakeCamera.Obj("A.JPG", ByteArray(5)))
        val lost = CountDownLatch(1)
        session(c, onClosed = { lost.countDown() })
        c.close()
        assertTrue(lost.await(3, TimeUnit.SECONDS))
    }
}

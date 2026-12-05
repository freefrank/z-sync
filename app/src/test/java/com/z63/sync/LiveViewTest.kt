package com.z63.sync

import com.z63.sync.ptp.LiveView
import com.z63.sync.ptp.Ptp
import com.z63.sync.ptp.PtpIpClient
import com.z63.sync.sync.CameraSession
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory

class LiveViewTest {
    private var cam: FakeCamera? = null
    @After fun tearDown() { cam?.close() }

    private fun open(c: FakeCamera, events: MutableList<PtpIpClient.Event> = CopyOnWriteArrayList()): CameraSession = runBlocking {
        CameraSession.open("127.0.0.1", SocketFactory.getDefault(), ByteArray(16), "test",
            onEvent = { events += it }, onClosed = {}, attempts = 1, port = c.port)
    }

    @Test fun liveViewFocusAndRelease() {
        val c = FakeCamera(remote = true).also { cam = it }
        val events = CopyOnWriteArrayList<PtpIpClient.Event>()
        val s = open(c, events)
        val lv = LiveView(s.client, s.info.operations.toSet())
        assertTrue(lv.supported)
        lv.start()
        val f = lv.frame()!!
        assertEquals(384, f.jpegOffset)
        assertEquals(6048, f.wholeW)
        assertEquals(4032, f.wholeH)
        assertArrayEquals(intArrayOf(3024, 2016, 600, 400), f.af)

        assertTrue(lv.focusAt(1000, 2000))
        assertEquals(1000, c.afX)
        assertEquals(2000, c.afY)
        assertEquals(2, lv.frame()!!.focus)
        c.focusOk = false
        assertFalse(lv.focusAt(5000, 300))

        assertEquals(listOf("M", "1/250", "F2.8", "ISO 400", "-0.3", "电量 80%", "剩 1234"), lv.exposure())

        lv.capture()
        assertArrayEquals(intArrayOf(0xFFFFFFFF.toInt(), 0), c.captureParams.single())
        try {
            lv.frame(); fail("live view should have ended")
        } catch (e: LiveView.Refused) {
            assertEquals(LiveView.RC_NOT_LIVE_VIEW, e.code)
        }
        lv.start()
        assertTrue(lv.frame() != null)
        Thread.sleep(200)
        assertTrue(events.any { it.code == Ptp.EC_OBJECT_ADDED })
        lv.stop()
        assertFalse(c.liveOn)
        s.close()
    }

    @Test fun parsesBothHeaderLayoutsAndFallsBackToSoi() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDB.toByte(), 1, 2)
        val h1024 = ByteBuffer.allocate(1024).apply {
            putShort(16, 6048); putShort(18, 3400); put(42, 2); put(44, 1)
            putShort(48, 500); putShort(50, 300); putShort(52, 1200); putShort(54, 900)
        }.array()
        val f = LiveView.parse(h1024 + jpeg)
        assertEquals(1024, f.jpegOffset)
        assertEquals(6048, f.wholeW)
        assertArrayEquals(intArrayOf(1200, 900, 500, 300), f.af)
        assertEquals(2, f.focus)

        val odd = LiveView.parse(ByteArray(200) + jpeg)
        assertEquals(200, odd.jpegOffset)
        assertEquals(0, odd.wholeW)
        assertNull(odd.af)
        assertEquals(-1, LiveView.parse(ByteArray(100)).jpegOffset)
    }

    @Test fun shutterText() {
        assertEquals("1/250", LiveView.shutterNikon((1L shl 16) or 250))
        assertEquals("2\"", LiveView.shutterNikon((2L shl 16) or 1))
        assertEquals("1.3\"", LiveView.shutterNikon((13L shl 16) or 10))
        assertEquals("B", LiveView.shutterNikon(0xFFFFFFFFL))
        assertEquals("1/125", LiveView.shutterStd(80))
        assertEquals("1\"", LiveView.shutterStd(10000))
    }
}

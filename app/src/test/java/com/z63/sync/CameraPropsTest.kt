package com.z63.sync

import com.z63.sync.ptp.Control
import com.z63.sync.ptp.LiveView
import com.z63.sync.ptp.PropDesc
import com.z63.sync.ptp.Ptp
import com.z63.sync.ptp.PtpIpClient
import com.z63.sync.ptp.PtpWriter
import com.z63.sync.sync.CameraSession
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory

class CameraPropsTest {
    private var cam: FakeCamera? = null
    @After fun tearDown() { cam?.close() }

    @Test fun parsesEnumsRangesAndSignedValues() {
        val u16 = PtpWriter().u16(0x5007).u16(4).u8(1).u16(180).u16(560).u8(2).u16(3).u16(180).u16(560).u16(1100).toByteArray()
        val a = PropDesc.parse(u16)!!
        assertEquals(0x5007, a.code)
        assertTrue(a.writable)
        assertEquals(560L, a.current)
        assertEquals(listOf(180L, 560L, 1100L), a.values)

        val i16 = PtpWriter().u16(0x5010).u16(3).u8(1).u16(0).u16(-667).u8(2).u16(3).u16(-667).u16(0).u16(333).toByteArray()
        val b = PropDesc.parse(i16)!!
        assertEquals(-667L, b.current)
        assertEquals(listOf(-667L, 0L, 333L), b.values)

        val u32 = PtpWriter().u16(0xD100).u16(6).u8(0).u32(0x100FA).u32(0x80000001.toInt()).u8(2).u16(1).u32(0x80000001.toInt()).toByteArray()
        val c = PropDesc.parse(u32)!!
        assertFalse(c.writable)
        assertEquals(0x80000001L, c.current)

        val range = PtpWriter().u16(0x500F).u16(4).u8(1).u16(100).u16(200).u8(1).u16(100).u16(400).u16(100).toByteArray()
        val r = PropDesc.parse(range)!!
        assertEquals(1, r.form)
        assertEquals(listOf(100L, 200L, 300L, 400L), r.values)

        assertNull(PropDesc.parse(PtpWriter().u16(0x5003).u16(0xFFFF).u8(0).toByteArray()))
        assertEquals(listOf<Byte>(0x99.toByte(), 0xFD.toByte()), PropDesc.encode(3, -615).toList())
    }

    @Test fun formatsValuesAndGatesByMode() {
        assertEquals("F0.95", Control.APERTURE.format(0x5007, 95))
        assertEquals("F5.6", Control.APERTURE.format(0x5007, 560))
        assertEquals("F11", Control.APERTURE.format(0x5007, 1100))
        assertEquals("+0.3", Control.EV.format(0x5010, 333))
        assertEquals("-0.7", Control.EV.format(0x5010, -667))
        assertEquals("±0", Control.EV.format(0x5010, 0))
        assertEquals("+1", Control.EV.format(0x5010, 1000))
        assertEquals("-2", Control.EV.format(0x5010, -2000))
        assertEquals("+1.3", Control.EV.format(0x5010, 1333))
        // Whole stops get the long ticks on the dial.
        assertEquals(listOf(true, false, false, true), listOf(0L, 333L, -667L, -1000L).map { Control.EV.major(0x5010, it) })
        assertEquals(listOf(true, false, true), listOf(560L, 630L, 1100L).map { Control.APERTURE.major(0x5007, it) })
        assertEquals(listOf(true, false, true), listOf(100L, 125L, 6400L).map { Control.ISO.major(0x500F, it) })
        assertEquals(listOf(true, false), listOf(0x1007DL, 0x100A0L).map { Control.SHUTTER.major(0xD100, it) })
        assertEquals("1/4000", Control.SHUTTER.format(0xD100, 0x10FA0))
        assertEquals("30\"", Control.SHUTTER.format(0xD100, 0x1E0001))
        assertEquals("1/125", Control.SHUTTER.format(0x500D, 80))
        assertEquals("阴天", Control.WB.format(0x5005, 0x8010))
        assertEquals("AF-C", Control.FOCUS.format(0x500A, 0x8011))

        assertTrue(Control.SHUTTER.allowedIn(Control.MODE_S))
        assertFalse(Control.SHUTTER.allowedIn(Control.MODE_A))
        assertTrue(Control.APERTURE.allowedIn(Control.MODE_A))
        assertFalse(Control.APERTURE.allowedIn(Control.MODE_P))
        assertTrue(Control.ISO.allowedIn(Control.MODE_P))
        assertTrue(Control.APERTURE.allowedIn(null))
        assertTrue(Control.SHUTTER.allowedIn(0x8050)) // U1: left to the camera
        assertFalse(Control.APERTURE.allowedIn(0x8010)) // AUTO
        assertEquals("X", Control.SHUTTER.format(0xD100, 0xFFFFFFFEL))
        assertEquals(
            listOf(0x100FAL, 0xFFFFFFFEL),
            Control.SHUTTER.offered(0xD100, listOf(0x100FAL, 0xFFFFFFFFL, 0xFFFFFFFEL, 0xFFFFFFFDL)),
        )
    }

    @Test fun setsReadsBackAndReportsRefusals() {
        val c = FakeCamera(remote = true).also { cam = it }
        val events = CopyOnWriteArrayList<PtpIpClient.Event>()
        val s = runBlocking {
            CameraSession.open("127.0.0.1", SocketFactory.getDefault(), ByteArray(16), "test",
                onEvent = { events += it }, onClosed = {}, attempts = 1, port = c.port)
        }
        assertTrue(0x5007 in s.info.props)
        assertFalse(0xD100 in s.info.props) // vendor properties are not listed, as on the Z6III
        val lv = LiveView(s.client, s.info.operations.toSet())
        assertTrue(lv.vendorCodes().containsAll(listOf(0xD100, 0xD054, 0xD10E)))
        lv.start()

        val f = lv.desc(0x5007)!!
        assertEquals(280L, f.current)
        assertEquals(7, f.values.size)
        lv.set(f, 560)
        assertEquals(560L, lv.desc(0x5007)!!.current)
        assertEquals(0x5007 to 560L, c.sets.single())
        Thread.sleep(200)
        assertTrue(events.any { it.code == Ptp.EC_DEVICE_PROP_CHANGED && it.params.firstOrNull() == 0x5007 })

        val ev = lv.desc(0x5010)!!
        lv.set(ev, 667)
        assertEquals(667L, lv.desc(0x5010)!!.current)

        try {
            lv.set(f, 123); fail("value outside the list")
        } catch (e: LiveView.Refused) {
            assertEquals(LiveView.RC_INVALID_PROP_VALUE, e.code)
        }

        c.mode = Control.MODE_A
        val sh = lv.desc(0xD100)!!
        try {
            lv.set(sh, 0x1007D); fail("shutter speed is locked in A")
        } catch (e: LiveView.Refused) {
            assertEquals(LiveView.RC_INVALID_STATUS, e.code)
            assertTrue(e.message!!.contains("不允许"))
        }
        assertEquals(0x100FAL, lv.desc(0xD100)!!.current)

        assertFalse(lv.desc(0x500A)!!.writable)
        assertNull(lv.desc(0x5003))
        lv.stop()
        s.close()
    }
}

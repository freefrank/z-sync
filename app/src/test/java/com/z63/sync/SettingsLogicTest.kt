package com.z63.sync

import com.z63.sync.data.AppSettings
import com.z63.sync.data.LinkMode
import com.z63.sync.data.PICK_PENDING
import com.z63.sync.data.Pick
import com.z63.sync.sync.describeFailure
import com.z63.sync.ui.setSmall
import com.z63.sync.ui.togglePick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.SocketTimeoutException

class SettingsLogicTest {
    private val base = AppSettings(picks = setOf(Pick.ORIGINAL))

    @Test fun smallCopiesExcludeEachOther() {
        val two = setSmall(base, Pick.MP2, "20261201T100000")!!
        assertEquals(setOf(Pick.ORIGINAL, Pick.MP2), two.picks)
        assertEquals("20261201T100000", two.pickSince[Pick.MP2])
        val eight = setSmall(two, Pick.MP8, null)!!
        assertEquals(setOf(Pick.ORIGINAL, Pick.MP8), eight.picks)
        assertEquals(PICK_PENDING, eight.pickSince[Pick.MP8])
        assertTrue(Pick.MP2 !in eight.pickSince)
        assertEquals(setOf(Pick.ORIGINAL), setSmall(eight, null, null)!!.picks)
    }

    @Test fun somethingAlwaysStays() {
        val onlySmall = AppSettings(picks = setOf(Pick.MP2))
        assertNull(setSmall(onlySmall, null, null))
        assertNull(togglePick(base, Pick.ORIGINAL, null))
        assertEquals(setOf(Pick.MP8), setSmall(onlySmall, Pick.MP8, null)!!.picks)
    }

    @Test fun toggleOriginals() {
        val withRaw = togglePick(base, Pick.RAW, "20261201T100000")!!
        assertEquals(setOf(Pick.ORIGINAL, Pick.RAW), withRaw.picks)
        val back = togglePick(withRaw, Pick.RAW, null)!!
        assertEquals(setOf(Pick.ORIGINAL), back.picks)
        assertTrue(Pick.RAW !in back.pickSince)
    }

    @Test fun cameraClosingBeforeSessionIsExplained() {
        val t = describeFailure(EOFException(), opened = false, mode = LinkMode.AP)
        assertTrue(t, t.startsWith("找到了相机，但相机在建立连接时断开了"))
        assertTrue(t, "Wi-Fi 连接" in t)
    }

    @Test fun timeoutAndLostLinkReadDifferently() {
        assertTrue(describeFailure(SocketTimeoutException("x"), false, LinkMode.STA).startsWith("相机没有回应"))
        assertTrue(describeFailure(EOFException("eof"), true, LinkMode.STA).startsWith("和相机的连接断了"))
    }

    @Test fun refusedSocketIsNotBlamedOnTheCamera() {
        val e = java.net.SocketException("Binding socket to network 478 failed: EPERM (Operation not permitted)")
        val t = describeFailure(e, false, LinkMode.BLE)
        assertTrue(t, t.startsWith("手机不让 Z Sync 使用相机 Wi-Fi"))
        val v = describeFailure(java.io.IOException("x", e), false, LinkMode.BLE, vpn = true)
        assertTrue(v, v.startsWith("VPN 挡住了相机 Wi-Fi"))
    }
}

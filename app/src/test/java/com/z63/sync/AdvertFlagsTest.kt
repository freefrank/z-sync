package com.z63.sync

import com.z63.sync.ble.NikonBle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Flags seen from a Z6III, firmware 2.01. */
class AdvertFlagsTest {
    @Test fun idleCameraIsNotLeftToBluetooth() {
        assertFalse(NikonBle.Advert.offWithPictures(0x1C)) // awake, empty transfer list
        assertFalse(NikonBle.Advert.offWithPictures(0x1D)) // asleep, empty transfer list
    }

    @Test fun awakeWithPicturesGetsWifi() = assertFalse(NikonBle.Advert.offWithPictures(0x1E))

    @Test fun asleepWithPicturesGoesToBluetooth() = assertTrue(NikonBle.Advert.offWithPictures(0x1F))

    /** 0x01 set: connecting failed every time; clear: it authenticated every time. */
    @Test fun onlyAdvertsWithoutDeepSleepAreConnectable() {
        listOf(0x19, 0x1B, 0x1D, 0x1F).forEach { assertFalse("%02X".format(it), NikonBle.Advert.connectable(it)) }
        listOf(0x18, 0x1A, 0x1C, 0x1E).forEach { assertTrue("%02X".format(it), NikonBle.Advert.connectable(it)) }
    }
}

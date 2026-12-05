package com.z63.sync

import com.z63.sync.update.Updater
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test
    fun comparesVersionNames() {
        assertTrue(Updater.newer("0.4.1", "0.4.0"))
        assertTrue(Updater.newer("v0.10.0", "0.9.9"))
        assertTrue(Updater.newer("0.4.0", "0.0.0-ci.23"))
        assertTrue(Updater.newer("1.0", "0.9.9"))
        assertFalse(Updater.newer("0.4.0", "0.4.0"))
        assertFalse(Updater.newer("0.4.0", "0.4.0-ci.5"))
        assertFalse(Updater.newer("0.3.9", "0.4.0"))
    }
}

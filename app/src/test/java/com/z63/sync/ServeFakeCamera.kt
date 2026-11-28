package com.z63.sync

import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Manual end-to-end helper: `FAKECAM_SERVE=1 ./gradlew testDebugUnitTest --tests '*ServeFakeCamera*'`
 * serves a fake camera on port 15740 so the app on an emulator can sync from it (STA mode with
 * the host IP). Skipped in normal runs.
 */
class ServeFakeCamera {
    @Test fun serve() {
        assumeTrue(System.getenv("FAKECAM_SERVE") == "1")
        val rnd = Random(7)
        val objs = linkedMapOf<Int, FakeCamera.Obj>()
        // RAW+JPEG pairs plus one HEIF, shot "earlier today".
        for (i in 1..4) {
            objs[0x09000000 + i] = FakeCamera.Obj("DSC_%04d.JPG".format(i), rnd.nextBytes(2_500_000 + i * 1000), "20261128T08%02d00".format(i))
            objs[0x29000000 + i] = FakeCamera.Obj("DSC_%04d.NEF".format(i), rnd.nextBytes(6_000_000 + i * 1000), "20261128T08%02d00".format(i))
        }
        objs[0x0A000001] = FakeCamera.Obj("DSC_0005.HIF", rnd.nextBytes(1_800_000), "20261128T081000")
        if (System.getenv("FAKECAM_DUAL") == "1") {
            // Second slot in backup mode: identical copies under different handles.
            objs.entries.toList().forEach { (h, o) -> objs[h or 0x40000000] = o }
        }
        val restricted = System.getenv("FAKECAM_RESTRICTED") == "1"
        val cam = FakeCamera(java.util.concurrent.ConcurrentHashMap(objs), restricted = restricted, maxCommandConnections = 2, bindPort = 15740,
            dropAfterBytes = (System.getenv("FAKECAM_DROP") ?: "-1").toLong())
        println("FAKECAM listening on 15740 restricted=$restricted")
        val minutes = (System.getenv("FAKECAM_MINUTES") ?: "20").toLong()
        val end = System.currentTimeMillis() + minutes * 60_000
        var added = 0
        while (System.currentTimeMillis() < end) {
            Thread.sleep(1000)
            val f = java.io.File(System.getProperty("java.io.tmpdir"), "fakecam-shoot")
            if (f.exists()) {
                f.delete()
                added++
                val h = 0x09100000 + added
                cam.objects[h] = FakeCamera.Obj("DSC_%04d.JPG".format(100 + added), rnd.nextBytes(3_000_000), "20261128T1200%02d".format(added))
                cam.emitObjectAdded(h)
                println("FAKECAM shot new photo handle=%08X".format(h))
            }
        }
        cam.close()
    }
}

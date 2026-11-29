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
        // Many small old shots, to time a full listing against an incremental one.
        val many = (System.getenv("FAKECAM_MANY") ?: "0").toInt()
        for (i in 1..many) objs[0x08000000 + i] = FakeCamera.Obj("OLD_%04d.JPG".format(i), rnd.nextBytes(20_000), "20261127T%06d".format(i))
        // Card layout like a real body: DCIM/100NIKON/files, listed folder by folder.
        val tree = System.getenv("FAKECAM_TREE") == "1"
        val fileParent = if (tree) 0x00001001 else 0
        if (tree) {
            objs.entries.toList().forEach { (h, o) -> objs[h] = FakeCamera.Obj(o.name, o.data, o.captured, o.format, fileParent) }
            objs[0x00001000] = FakeCamera.Obj("DCIM", ByteArray(0), "20260101T000000", 0x3001, 0)
            objs[0x00001001] = FakeCamera.Obj("100NIKON", ByteArray(0), "20260101T000000", 0x3001, 0x00001000)
        }
        val restricted = System.getenv("FAKECAM_RESTRICTED") == "1"
        var cam = FakeCamera(java.util.concurrent.ConcurrentHashMap(objs), restricted = restricted, maxCommandConnections = 2, bindPort = 15740,
            dropAfterBytes = (System.getenv("FAKECAM_DROP") ?: "-1").toLong())
        println("FAKECAM listening on 15740 restricted=$restricted")
        val minutes = (System.getenv("FAKECAM_MINUTES") ?: "20").toLong()
        val end = System.currentTimeMillis() + minutes * 60_000
        var added = 0
        while (System.currentTimeMillis() < end) {
            Thread.sleep(1000)
            val tmp = System.getProperty("java.io.tmpdir")
            java.io.File(tmp, "fakecam-off").takeIf { it.exists() }?.let {
                // Power off: the port goes away entirely for 20 s, then the camera comes back.
                it.delete(); val keep = cam.objects; cam.close(); println("FAKECAM powered off")
                Thread.sleep(20_000)
                cam = FakeCamera(keep, maxCommandConnections = 2, bindPort = 15740)
                println("FAKECAM powered on")
            }
            java.io.File(tmp, "fakecam-busy").takeIf { it.exists() }?.let {
                it.delete(); cam.busyInfoCount = 40; println("FAKECAM busy for 40 GetObjectInfo")
            }
            java.io.File(tmp, "fakecam-drop").takeIf { it.exists() }?.let {
                it.delete(); cam.dropConnections(); println("FAKECAM dropped connections")
            }
            java.io.File(tmp, "fakecam-swap").takeIf { it.exists() }?.let {
                // Card swap while disconnected: same handles, different files.
                it.delete()
                cam.objects.keys.toList().forEach { h ->
                    val o = cam.objects.getValue(h)
                    if (o.format == 0x3001) return@forEach
                    cam.objects[h] = FakeCamera.Obj("SWP_" + o.name.takeLast(8), o.data.copyOf(o.data.size / 2), "20261129T0%05d".format(h and 0xFFFF), parent = o.parent)
                }
                cam.dropConnections(); println("FAKECAM swapped card and dropped connections")
            }
            val f = java.io.File(tmp, "fakecam-shoot")
            if (f.exists()) {
                f.delete()
                added++
                val h = 0x09100000 + added
                cam.objects[h] = FakeCamera.Obj("DSC_%04d.JPG".format(100 + added), rnd.nextBytes(3_000_000), "20261128T1200%02d".format(added), parent = fileParent)
                cam.emitObjectAdded(h)
                println("FAKECAM shot new photo handle=%08X".format(h))
            }
        }
        cam.close()
    }
}

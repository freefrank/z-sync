package com.z63.sync.data

import android.content.Context
import android.os.Build
import com.z63.sync.ptp.PtpIpClient
import java.util.UUID

/**
 * The PTP/IP client identity (GUID + friendly name). Nikon stores pairing trust against both, so
 * they are generated once and never rotated; a new identity means re-pairing on the camera.
 */
class Identity(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("identity", Context.MODE_PRIVATE)

    val uuid: UUID
    val name: String

    init {
        val saved = prefs.getString("guid", null)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        uuid = saved ?: UUID.randomUUID()
        name = prefs.getString("name", null) ?: "ZSync ${Build.MODEL}".take(30)
        if (saved == null || !prefs.contains("name")) {
            prefs.edit().putString("guid", uuid.toString()).putString("name", name).commit()
        }
    }

    val guidBytes: ByteArray get() = PtpIpClient.guidFrom(uuid)

    companion object {
        /**
         * Identity SnapBridge itself presents in camera-hotspot mode (static analysis of 2.13.3).
         * Using it keeps AP mode working on bodies that expect the smart-device client.
         */
        val AP_GUID: ByteArray = PtpIpClient.guidFrom(UUID.fromString("00112233-4455-6677-8899-aabbccddeeff"))
        const val AP_NAME = "Android Device"
    }

    /** Per-camera memory of how many PTP/IP links the camera accepted (null = untested). */
    fun parallelMax(cameraId: String): Int? = prefs.getInt("parallel_$cameraId", 0).takeIf { it > 0 }
    fun setParallelMax(cameraId: String, n: Int) { prefs.edit().putInt("parallel_$cameraId", n).apply() }
    fun resetParallel() {
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith("parallel_") }.forEach { e.remove(it) }
        e.apply()
    }
}

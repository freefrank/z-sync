package com.z63.sync.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.nikon.LsSec.jniLsSec
import com.z63.sync.App
import com.z63.sync.ble.LsSec
import com.z63.sync.ble.LsSec.Companion.hex
import com.z63.sync.sync.LogBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Debug-build test hooks (no camera needed):
 * - LSS_TEST: runs the phone side of LSS against the camera side of the same native library,
 *   including the session key and the CONNECTION_CONFIGURATION cipher.
 * - BTC_TEST: runs a full Bluetooth auto-transfer session against [FakeBtcCamera] over a local
 *   TCP socket, writing the received pictures to the configured destination.
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    "LSS_TEST" -> LogBook.i("test", "LSS 结果：" + lssTest())
                    "BTC_TEST" -> btcTest(intent.getStringExtra("mode") ?: "preview")
                }
            } catch (t: Throwable) {
                LogBook.e("test", "测试失败", t)
            } finally {
                pending.finish()
            }
        }
    }

    /** Full handshake phone ↔ simulated camera, then camera-side Encipher vs our Decipher. */
    private fun lssTest(): String {
        val out = ArrayList<String>()
        for (order in listOf("phone,cam", "cam,phone")) {
            val phone = LsSec.load() ?: return "未加载"
            val cam = jniLsSec()
            phone.init(1111)
            val pn = phone.stage1()
            cam.init(2222, true)
            val camNonce = ByteArray(8); val mac2 = ByteArray(8)
            val r2 = cam.Stage2nd(pn, camNonce, mac2)
            val mac3 = phone.stage3(camNonce, pn, mac2) ?: return "stage3 拒绝 rc2=$r2 0x%X".format(phone.lastError)
            val r4 = cam.Stage4th(camNonce, pn, mac3)
            if (r4 != 0) return "Stage4th 拒绝 0x%X".format(r4)
            val phoneDev = "PHONEID1".toByteArray()
            val camDev = "CAMDEV01".toByteArray()
            if (!phone.generateKey(camDev, phoneDev)) return "phone GenerateKey 0x%X".format(phone.lastError)
            val snap = phone.snapshot()
            val (a, b) = if (order == "phone,cam") phoneDev to camDev else camDev to phoneDev
            val rk = cam.GenerateKey(a, b, true)
            val ssid = "Z6_3_1234567".toByteArray().copyOf(32)
            val pass = "secretpass88".toByteArray().copyOf(64)
            val es = ByteArray(32); val ep = ByteArray(64)
            cam.Encipher(ssid, es, 32.toChar(), true)
            cam.Encipher(pass, ep, 64.toChar(), true)
            phone.restore(snap)
            val ds = phone.decipher(es)
            val dp = phone.decipher(ep)
            val ok = ds.contentEquals(ssid) && dp.contentEquals(pass)
            out += "$order: camKey=$rk 解密${if (ok) "一致" else "不同"}" + if (!ok) " ssid=${ds.copyOf(12).hex()} enc=${es.copyOf(8).hex()}" else ""
        }
        return out.joinToString(" | ")
    }

    private suspend fun btcTest(mode: String) {
        val app = App.instance
        app.settings.update { it.copy(btSize = if (mode == "original") com.z63.sync.data.BtImageSize.ORIGINAL else com.z63.sync.data.BtImageSize.PREVIEW) }
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val cam = FakeBtcCamera(server, app.ble.deviceId)
        Thread { cam.run() }.start()
        val s = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        val sec = LsSec.load() ?: throw IllegalStateException("缺少 libLsSec")
        app.bt.runSession(s.getInputStream(), s.getOutputStream(), { s.close() }, sec)
        LogBook.i("test", "BTC 测试结束：相机剩余 ${cam.remaining()} 项，收到命令 ${cam.ops}")
        server.close()
    }
}
